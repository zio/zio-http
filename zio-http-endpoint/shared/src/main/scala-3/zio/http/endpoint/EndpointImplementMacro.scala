/*
 * Copyright 2026 the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package zio.http.endpoint

import scala.quoted.*

import zio.blocks.combinators.Unions
import zio.blocks.context.Context
import zio.blocks.endpoint.{Alternator, AuthType, Endpoint}
import zio.blocks.scope.Scope
import zio.blocks.streams.Stream
import zio.http.{Body, Handler, MultipartForm, Request, Response, Route}

/**
 * Macro backing the `.implement` and `.implementStreaming` extensions in
 * [[EndpointSyntax]]. Not a user-facing entry point.
 *
 * Handler parameters are classified by type and name:
 *   - a parameter whose type is `Body`, `Stream[Nothing, Byte]` or
 *     `MultipartForm` is injected directly from the request instead of decoding
 *     the endpoint's schema body (`Body` and `Stream` receive the raw request
 *     body; `MultipartForm` receives the buffered decoded form)
 *   - a parameter whose type is the endpoint's `Input` receives the complete
 *     decoded input value
 *   - when the endpoint's `Input` is a case class, a parameter whose name
 *     matches a case-class field receives that field projected from the decoded
 *     input (matched by name + type); a field typed `Unused[A]` may be consumed
 *     either as `Unused[A]` or as its unwrapped `A` (via `.value`)
 *   - `Request` / `Scope` parameters are injected from the runtime
 *   - a parameter whose type is the endpoint's `PathInput` receives the path
 *     variables extracted by the route's `RoutePattern`; when `PathInput` is a
 *     case class, a parameter whose name matches a case-class field receives
 *     that field projected from the path variables (matched by name + type)
 *   - a parameter whose type is the endpoint auth's `ClientRequirement`
 *     receives the credential decoded by the auth codec (when the endpoint has
 *     auth)
 *   - any other nominal-typed parameter is a context requirement, resolved via
 *     `Context.get` and accumulated into the resulting `Route`'s `Ctx`
 *
 * Classification precedence: raw body types, whole `Input`, `Request`/`Scope`,
 * whole `PathInput`, then exact field-name matches on `Input` and `PathInput`
 * (so an `Input` field of the same type as an auth credential wins over the
 * auth credential), then auth credentials, then `Context`. An auth credential
 * remains available by choosing a parameter name that does not match an `Input`
 * or `PathInput` field.
 *
 * When a raw body parameter is present without consuming decoded input, schema
 * body decoding is skipped and only query/header parts are validated, so the
 * handler can consume the body incrementally.
 *
 * For a case-class `Input` partially consumed by field name, the macro emits
 * the four-combination `.unused` diagnostics: plain unconsumed fields warn
 * "field X was defined but never used", marked unconsumed fields are silent,
 * and marked consumed fields warn "field X was marked .unused but is
 * referenced". A handler taking the full `Input` suppresses per-field warnings
 * because field use is not statically visible in its signature.
 *
 * A missing context capability is discharged by applying `Middleware` with
 * `@@`; there is no ambient accessor, so every requirement is visible in the
 * handler's own parameter list and therefore in `Route[Ctx]`.
 */
private[endpoint] object EndpointImplementMacro {

  private enum ArgKind {
    case FullInput, Field, RawBody, RawStream, RawMultipart, Request, Scope, PathFull, PathField, Auth, Context
  }

  private def unwrapTerm(using q: Quotes)(term: q.reflect.Term): q.reflect.Term = {
    import q.reflect.*
    term match {
      case Inlined(_, _, inner) => unwrapTerm(inner)
      case Typed(inner, _)      => unwrapTerm(inner)
      case Block(Nil, inner)    => unwrapTerm(inner)
      case _                    => term
    }
  }

  private def extractParams(using q: Quotes)(handler: Expr[Any]): List[(String, q.reflect.TypeRepr)] = {
    import q.reflect.*
    unwrapTerm(handler.asTerm) match {
      case Lambda(ps, _)               => ps.map(p => (p.name, p.tpt.tpe.dealias))
      case Block(stats, Closure(_, _)) =>
        stats.collectFirst { case dd: DefDef => dd } match {
          case Some(defdef) =>
            defdef.paramss.flatMap {
              case TermParamClause(ps) => ps.map(p => (p.name, p.tpt.tpe.dealias))
              case _                   => Nil
            }
          case None         =>
            report.errorAndAbort("Handler must be a function literal")
        }
      case _                           => report.errorAndAbort("Handler must be a function literal")
    }
  }

  private def resolveAuthCredentialType(using q: Quotes)(authTpe: q.reflect.TypeRepr): Option[q.reflect.TypeRepr] = {
    import q.reflect.*

    def resolve(t: TypeRepr): TypeRepr                     = t.dealias match {
      case TypeBounds(_, hi) => resolve(hi)
      case other             => other
    }
    def clientRequirement(tpe: TypeRepr): Option[TypeRepr] =
      tpe.dealias match {
        case Refinement(parent, name, info) if name == "ClientRequirement" =>
          Some(resolve(info))
        case Refinement(parent, _, _)                                      =>
          clientRequirement(parent)
        case other                                                         =>
          other.typeSymbol.typeMembers
            .find(_.name == "ClientRequirement")
            .map(sym => resolve(other.memberType(sym)))
      }
    clientRequirement(authTpe)
      .filterNot(_ =:= TypeRepr.of[Unit])
      .filterNot(_ =:= TypeRepr.of[Any])
  }

  private def unusedClass(using q: Quotes): q.reflect.Symbol =
    q.reflect.Symbol.requiredClass("zio.http.endpoint.Unused")

  private def unusedInnerOf(using q: Quotes)(tpe: q.reflect.TypeRepr): Option[q.reflect.TypeRepr] = {
    import q.reflect.*
    val marker = unusedClass
    tpe.dealias match {
      case AppliedType(tycon, List(arg)) if tycon.typeSymbol == marker => Some(arg.dealias)
      case _                                                           => None
    }
  }

  private def collectInputFields(using
    q: Quotes,
  )(inputTpe: q.reflect.TypeRepr): List[(String, q.reflect.TypeRepr, q.reflect.Symbol, Option[q.reflect.TypeRepr])] = {
    import q.reflect.*
    val sym = inputTpe.typeSymbol
    if (!(sym.isClassDef && sym.flags.is(Flags.Case))) Nil
    else
      sym.caseFields.map { field =>
        val fieldTpe = inputTpe.memberType(field).dealias
        (field.name, fieldTpe, field, unusedInnerOf(fieldTpe))
      }
  }

  private def collectPathFields(using
    q: Quotes,
  )(pathInputTpe: q.reflect.TypeRepr): List[(String, q.reflect.TypeRepr, q.reflect.Symbol)] = {
    import q.reflect.*
    val sym = pathInputTpe.typeSymbol
    if (!(sym.isClassDef && sym.flags.is(Flags.Case))) Nil
    else
      sym.caseFields.map { field =>
        (field.name, pathInputTpe.memberType(field).dealias, field)
      }
  }

  private def isScalarLike(using q: Quotes)(tpe: q.reflect.TypeRepr): Boolean = {
    import q.reflect.*
    List(
      TypeRepr.of[String],
      TypeRepr.of[Int],
      TypeRepr.of[Long],
      TypeRepr.of[Short],
      TypeRepr.of[Byte],
      TypeRepr.of[Boolean],
      TypeRepr.of[Double],
      TypeRepr.of[Float],
      TypeRepr.of[Char],
      TypeRepr.of[BigInt],
      TypeRepr.of[BigDecimal],
      TypeRepr.of[java.util.UUID],
      TypeRepr.of[java.time.Instant],
      TypeRepr.of[java.time.LocalDate],
      TypeRepr.of[java.time.LocalDateTime],
      TypeRepr.of[Unit],
    ).exists(tpe =:= _)
  }

  private def classifyBindings(using
    q: Quotes,
  )(
    params: List[(String, q.reflect.TypeRepr)],
    inputTpe: q.reflect.TypeRepr,
    pathInputTpe: q.reflect.TypeRepr,
    requestTpe: q.reflect.TypeRepr,
    scopeTpe: q.reflect.TypeRepr,
    bodyTpe: q.reflect.TypeRepr,
    streamTpe: q.reflect.TypeRepr,
    multipartFormTpe: q.reflect.TypeRepr,
    authCredentialType: Option[q.reflect.TypeRepr],
    inputFields: List[(String, q.reflect.TypeRepr, q.reflect.Symbol, Option[q.reflect.TypeRepr])],
    pathFields: List[(String, q.reflect.TypeRepr, q.reflect.Symbol)],
  ): List[(String, q.reflect.TypeRepr, ArgKind, Int, Boolean)] = {
    import q.reflect.*

    val fieldIndexByName     = inputFields.zipWithIndex.map { case ((name, _, _, _), index) => name -> index }.toMap
    val pathFieldIndexByName = pathFields.zipWithIndex.map { case ((name, _, _), index) => name -> index }.toMap

    params.map { case (name, tpe) =>
      if (tpe =:= bodyTpe) (name, tpe, ArgKind.RawBody, -1, false)
      else if (tpe =:= streamTpe) (name, tpe, ArgKind.RawStream, -1, false)
      else if (tpe =:= multipartFormTpe) (name, tpe, ArgKind.RawMultipart, -1, false)
      else if (tpe =:= inputTpe) (name, tpe, ArgKind.FullInput, -1, false)
      else if (tpe =:= requestTpe) (name, tpe, ArgKind.Request, -1, false)
      else if (tpe =:= scopeTpe) (name, tpe, ArgKind.Scope, -1, false)
      else if (tpe =:= pathInputTpe) (name, tpe, ArgKind.PathFull, -1, false)
      else
        fieldIndexByName.get(name) match {
          case Some(index) =>
            val (_, fieldTpe, _, unusedInner) = inputFields(index)
            unusedInner match {
              case Some(inner) =>
                if (tpe =:= fieldTpe) (name, tpe, ArgKind.Field, index, false)
                else if (tpe =:= inner) (name, tpe, ArgKind.Field, index, true)
                else
                  report.errorAndAbort(
                    s"Handler parameter `$name: ${tpe.show}` does not match Input field `$name: ${fieldTpe.show}`. " +
                      s"A field marked `.unused` may be consumed as `${fieldTpe.show}` or as its unwrapped value " +
                      s"`${inner.show}`.",
                  )
              case None        =>
                if (tpe =:= fieldTpe) (name, tpe, ArgKind.Field, index, false)
                else
                  report.errorAndAbort(
                    s"Handler parameter `$name: ${tpe.show}` does not match Input field `$name: ${fieldTpe.show}`. " +
                      s"Partial input handlers must match each Input field by name and type.",
                  )
            }
          case None        =>
            pathFieldIndexByName.get(name) match {
              case Some(index) =>
                val (_, fieldTpe, _) = pathFields(index)
                if (tpe =:= fieldTpe) (name, tpe, ArgKind.PathField, index, false)
                else
                  report.errorAndAbort(
                    s"Handler parameter `$name: ${tpe.show}` does not match PathInput field `$name: ${fieldTpe.show}`. " +
                      s"PathInput field handlers must match each field by name and type.",
                  )
              case None        =>
                if (authCredentialType.exists(credential => tpe =:= credential))
                  (name, tpe, ArgKind.Auth, -1, false)
                else {
                  val looksLikeInputField =
                    inputFields.nonEmpty && (
                      isScalarLike(tpe) ||
                        unusedInnerOf(tpe).isDefined ||
                        inputFields.exists { case (_, fieldTpe, _, inner) =>
                          tpe =:= fieldTpe || inner.exists(tpe =:= _)
                        }
                    )
                  if (looksLikeInputField)
                    report.errorAndAbort(
                      s"Handler parameter `$name: ${tpe.show}` does not match any Input field by name. " +
                        s"Declared Input fields: ${inputFields.map { case (n, t, _, _) => s"$n: ${t.show}" }.mkString(", ")}. " +
                        s"If `$name` is a Context requirement, use a capability type distinct from the Input fields.",
                    )
                  else (name, tpe, ArgKind.Context, -1, false)
                }
            }
        }
    }
  }

  private def emitUnusedWarnings(using
    q: Quotes,
  )(
    params: List[(String, q.reflect.TypeRepr)],
    inputTpe: q.reflect.TypeRepr,
    unitTpe: q.reflect.TypeRepr,
    inputFields: List[(String, q.reflect.TypeRepr, q.reflect.Symbol, Option[q.reflect.TypeRepr])],
    bindings: List[(String, q.reflect.TypeRepr, ArgKind, Int, Boolean)],
  ): Unit = {
    import q.reflect.*

    val consumedFieldIndices = bindings.collect { case (_, _, ArgKind.Field, index, _) => index }.toSet
    // A parameter whose type is the whole `Input` consumes every field, even when
    // that type (e.g. `MultipartForm`) is classified as a raw request-body param.
    val hasFullInputParam    = bindings.exists { case (_, tpe, kind, _, _) =>
      kind == ArgKind.FullInput || tpe =:= inputTpe
    }
    val allFieldsAreUnit     =
      inputFields.nonEmpty && inputFields.forall { case (_, fieldTpe, _, inner) =>
        fieldTpe =:= unitTpe || inner.exists(_ =:= unitTpe)
      }
    val suppress             =
      hasFullInputParam || (params.isEmpty && (inputTpe =:= unitTpe || allFieldsAreUnit))

    if (inputFields.nonEmpty && !suppress) {
      // Distinct positions keep dotc's UniqueMessagePositions reporter from dropping
      // all but the first warning emitted by this expansion (mirrors RouteBinding).
      val macroPos = Position.ofMacroExpansion
      inputFields.zipWithIndex.foreach { case ((name, _, _, unusedInner), index) =>
        val offset      = math.min(macroPos.start + index, macroPos.end)
        val distinctPos = Position(macroPos.sourceFile, offset, offset)
        val isMarked    = unusedInner.isDefined
        val isConsumed  = consumedFieldIndices.contains(index)
        if (!isMarked && !isConsumed)
          report.warning(s"field $name was defined but never used", distinctPos)
        else if (isMarked && isConsumed)
          report.warning(s"field $name was marked .unused but is referenced", distinctPos)
      }
    }
  }

  private def collectContextTypes(using
    q: Quotes,
  )(
    bindings: List[(String, q.reflect.TypeRepr, ArgKind, Int, Boolean)],
  ): List[q.reflect.TypeRepr] =
    bindings.foldLeft(List.empty[q.reflect.TypeRepr]) {
      case (seen, (_, tpe, ArgKind.Context, _, _)) =>
        if (seen.exists(_ =:= tpe)) seen else seen :+ tpe
      case (seen, _)                               => seen
    }

  def implementImpl[PathInput, Input, Err, Output, Auth <: AuthType, F[_]](
    endpoint: Expr[Endpoint[PathInput, Input, Err, Output, Auth]],
    handler: Expr[Any],
    resultHandler: Expr[EndpointResultHandler[F]],
    unions: Expr[Unions.Unions.WithOut[Err, Output, Err | Output]],
  )(using
    Quotes,
    Type[PathInput],
    Type[Input],
    Type[Err],
    Type[Output],
    Type[Auth],
    Type[F],
  ): Expr[Route[Nothing]] = {
    val encode: Expr[
      (
        Endpoint[PathInput, Input, Err, Output, Auth],
        Err | Output,
        Alternator.WithOut[Err, Output, Err | Output],
        Request,
      ) => Response,
    ] =
      '{ (ep, result, alternator, request) => EndpointBridge.encodeResultPublic(ep, result, alternator, request) }
    buildRoute[PathInput, Input, Err, Output, Auth, F, Output](
      endpoint,
      handler,
      resultHandler,
      unions,
      encode,
    )
  }

  def implementStreamingImpl[PathInput, Input, Err, Output, Auth <: AuthType, F[_]](
    endpoint: Expr[Endpoint[PathInput, Input, Err, Output, Auth]],
    handler: Expr[Any],
    resultHandler: Expr[EndpointResultHandler[F]],
    unions: Expr[Unions.Unions.WithOut[Err, Body, Err | Body]],
  )(using
    Quotes,
    Type[PathInput],
    Type[Input],
    Type[Err],
    Type[Output],
    Type[Auth],
    Type[F],
  ): Expr[Route[Nothing]] = {
    val encode: Expr[
      (
        Endpoint[PathInput, Input, Err, Output, Auth],
        Err | Body,
        Alternator.WithOut[Err, Body, Err | Body],
        Request,
      ) => Response,
    ] =
      '{ (ep, result, alternator, request) =>
        EndpointBridge.encodeStreamingResultPublic(ep, result, alternator, request)
      }
    buildRoute[PathInput, Input, Err, Output, Auth, F, Body](
      endpoint,
      handler,
      resultHandler,
      unions,
      encode,
    )
  }

  private def buildRoute[PathInput, Input, Err, Output, Auth <: AuthType, F[_], Result](
    endpoint: Expr[Endpoint[PathInput, Input, Err, Output, Auth]],
    handler: Expr[Any],
    resultHandler: Expr[EndpointResultHandler[F]],
    unions: Expr[Unions.Unions.WithOut[Err, Result, Err | Result]],
    encode: Expr[
      (
        Endpoint[PathInput, Input, Err, Output, Auth],
        Err | Result,
        Alternator.WithOut[Err, Result, Err | Result],
        Request,
      ) => Response,
    ],
  )(using
    Quotes,
    Type[PathInput],
    Type[Input],
    Type[Err],
    Type[Output],
    Type[Auth],
    Type[F],
    Type[Result],
  ): Expr[Route[Nothing]] = {
    import quotes.reflect.*

    val inputTpe         = TypeRepr.of[Input].dealias
    val pathInputTpe     = TypeRepr.of[PathInput].dealias
    val requestTpe       = TypeRepr.of[Request]
    val scopeTpe         = TypeRepr.of[Scope]
    val bodyTpe          = TypeRepr.of[Body].dealias
    val streamTpe        = TypeRepr.of[Stream[Nothing, Byte]].dealias
    val multipartFormTpe = TypeRepr.of[MultipartForm].dealias
    val unitTpe          = TypeRepr.of[Unit]

    val paramList      = extractParams(handler)
    val authCredential = resolveAuthCredentialType(TypeRepr.of[Auth])
    val inputFields    = collectInputFields(inputTpe)
    val pathFields     = collectPathFields(pathInputTpe)
    val bindings       = classifyBindings(
      paramList,
      inputTpe,
      pathInputTpe,
      requestTpe,
      scopeTpe,
      bodyTpe,
      streamTpe,
      multipartFormTpe,
      authCredential,
      inputFields,
      pathFields,
    )
    emitUnusedWarnings(paramList, inputTpe, unitTpe, inputFields, bindings)

    val ctxType: TypeRepr = collectContextTypes(bindings) match {
      case Nil          => TypeRepr.of[Any]
      case head :: tail => tail.foldLeft(head)((acc, tpe) => AndType(acc, tpe))
    }

    val hasInputUse        = bindings.exists { case (_, _, kind, _, _) =>
      kind == ArgKind.FullInput || kind == ArgKind.Field
    }
    val hasRawParam        = bindings.exists { case (_, _, kind, _, _) =>
      kind == ArgKind.RawBody || kind == ArgKind.RawStream || kind == ArgKind.RawMultipart
    }
    val needsInputDecode   = hasInputUse || !hasRawParam
    val needsMultipartForm = bindings.exists(_._3 == ArgKind.RawMultipart)

    ctxType.asType match {
      case '[ctxT] =>
        val handlerTerm = unwrapTerm(handler.asTerm)

        def buildArg(
          binding: (String, TypeRepr, ArgKind, Int, Boolean),
          inputE: Option[Expr[Input]],
          pathE: Expr[PathInput],
          requestE: Expr[Request],
          contextE: Expr[Context[ctxT]],
          scopeE: Expr[Scope],
          credentialE: Expr[Any],
          formE: Option[Expr[MultipartForm]],
        ): Term = {
          val (_, paramTpe, kind, fieldIndex, unwrapUnused) = binding
          kind match {
            case ArgKind.RawBody      =>
              paramTpe.asType match {
                case '[tt] => '{ $requestE.body.asInstanceOf[tt] }.asTerm
              }
            case ArgKind.RawStream    =>
              paramTpe.asType match {
                case '[tt] => '{ $requestE.body.toStream.asInstanceOf[tt] }.asTerm
              }
            case ArgKind.RawMultipart =>
              val form = formE.getOrElse(report.errorAndAbort("Missing multipart form injection"))
              paramTpe.asType match {
                case '[tt] => '{ $form.asInstanceOf[tt] }.asTerm
              }
            case ArgKind.FullInput    =>
              inputE.getOrElse(report.errorAndAbort("Missing input injection")).asTerm
            case ArgKind.Request      => requestE.asTerm
            case ArgKind.Scope        => scopeE.asTerm
            case ArgKind.PathFull     => pathE.asTerm
            case ArgKind.PathField    => Select(pathE.asTerm, pathFields(fieldIndex)._3)
            case ArgKind.Auth         =>
              paramTpe.asType match {
                case '[tt] => '{ $credentialE.asInstanceOf[tt] }.asTerm
              }
            case ArgKind.Context      =>
              paramTpe.asType match {
                case '[tt] => '{ $contextE.asInstanceOf[Context[tt]].get[tt] }.asTerm
              }
            case ArgKind.Field        =>
              val input                  = inputE.getOrElse(report.errorAndAbort("Missing input injection"))
              val (_, _, fieldSymbol, _) = inputFields(fieldIndex)
              val selected               = Select(input.asTerm, fieldSymbol)
              if (unwrapUnused) {
                val marker      = unusedClass
                val valueSymbol = marker.caseFields
                  .find(_.name == "value")
                  .orElse(marker.methodMember("value").headOption)
                  .getOrElse(report.errorAndAbort("Unused marker has no `value` member"))
                Select(selected, valueSymbol)
              } else selected
          }
        }

        def invokeHandler(
          ep: Expr[Endpoint[PathInput, Input, Err, Output, Auth]],
          rh: Expr[EndpointResultHandler[F]],
          alternator: Expr[Alternator.WithOut[Err, Result, Err | Result]],
          request: Expr[Request],
          context: Expr[Context[ctxT]],
          scope: Expr[Scope],
          credential: Expr[Any],
          pathE: Expr[PathInput],
          inputE: Option[Expr[Input]],
          formE: Option[Expr[MultipartForm]],
        ): Expr[Response] = {
          val argTerms =
            bindings.map(binding => buildArg(binding, inputE, pathE, request, context, scope, credential, formE))
          val call     = Apply(Select.unique(handlerTerm, "apply"), argTerms)
            .asExprOf[F[Err | Result]]
          '{
            val effect      = $call
            val unionResult = $rh.run(effect)
            $encode($ep, unionResult, $alternator, $request)
          }
        }

        def dispatch(
          ep: Expr[Endpoint[PathInput, Input, Err, Output, Auth]],
          rh: Expr[EndpointResultHandler[F]],
          alternator: Expr[Alternator.WithOut[Err, Result, Err | Result]],
          request: Expr[Request],
          context: Expr[Context[ctxT]],
          scope: Expr[Scope],
          credential: Expr[Any],
          pathE: Expr[PathInput],
          formE: Option[Expr[MultipartForm]],
        ): Expr[Response] =
          if (needsInputDecode)
            '{
              EndpointBridge.decodeRequestOrResponse($ep.input, $request) match {
                case Left(decodeFailure) => decodeFailure
                case Right(input)        =>
                  ${
                    invokeHandler(
                      ep,
                      rh,
                      alternator,
                      request,
                      context,
                      scope,
                      credential,
                      pathE,
                      Some('input),
                      formE,
                    )
                  }
              }
            }
          else
            '{
              EndpointBridge.validateRequestWithoutBody($ep.input, $request) match {
                case Left(decodeFailure) => decodeFailure
                case Right(_)            =>
                  ${
                    invokeHandler(
                      ep,
                      rh,
                      alternator,
                      request,
                      context,
                      scope,
                      credential,
                      pathE,
                      None,
                      formE,
                    )
                  }
              }
            }

        val built: Expr[Route[ctxT]] = '{
          val ep                                    = $endpoint
          val alternator                            = Alternator.fromUnions($unions)
          val rh                                    = $resultHandler
          val httpHandler: Handler[ctxT, PathInput] =
            Handler.extracted[ctxT, PathInput] { (request, context, pathInput, scope) =>
              EndpointBridge.handleAuth(ep, request) match {
                case Left(authFailure) => authFailure
                case Right(credential) =>
                  ${
                    if (needsMultipartForm)
                      '{
                        EndpointBridge.decodeMultipartRequest(request) match {
                          case Left(failure) => failure
                          case Right(form)   =>
                            ${
                              dispatch(
                                'ep,
                                'rh,
                                'alternator,
                                'request,
                                'context,
                                'scope,
                                'credential,
                                'pathInput,
                                Some('form),
                              )
                            }
                        }
                      }
                    else
                      dispatch(
                        'ep,
                        'rh,
                        'alternator,
                        'request,
                        'context,
                        'scope,
                        'credential,
                        'pathInput,
                        None,
                      )
                  }
              }
            }
          Route(ep.route, httpHandler)
        }
        built
    }
  }
}
