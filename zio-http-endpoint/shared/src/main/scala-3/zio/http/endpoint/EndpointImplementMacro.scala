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
 *   - a parameter whose type is the endpoint's `Input` is decoded from the wire
 *   - `Request` / `Scope` parameters are injected from the runtime
 *   - a parameter whose type is the endpoint's `PathInput` receives the path
 *     variables extracted by the route's `RoutePattern`
 *   - when `PathInput` is a case class, a parameter whose name matches a
 *     case-class field receives that field projected from the path variables
 *     (matched by name + type)
 *   - a parameter whose type is the endpoint auth's `ClientRequirement`
 *     receives the credential decoded by the auth codec (when the endpoint has
 *     auth)
 *   - any other nominal-typed parameter is a context requirement, resolved via
 *     `Context.get` and accumulated into the resulting `Route`'s `Ctx`
 *
 * When a raw body parameter is present without an `Input` parameter, schema
 * body decoding is skipped and only query/header parts are validated, so the
 * handler can consume the body incrementally.
 *
 * A missing context capability is discharged by applying `Middleware` with
 * `@@`; there is no ambient accessor, so every requirement is visible in the
 * handler's own parameter list and therefore in `Route[Ctx]`.
 */
private[endpoint] object EndpointImplementMacro {

  private enum ArgKind {
    case RawBody, RawStream, RawMultipart, Input, Request, Scope, PathFull, PathField, Auth, Context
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

    val authCredentialType: Option[TypeRepr] = {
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
      clientRequirement(TypeRepr.of[Auth])
        .filterNot(_ =:= TypeRepr.of[Unit])
        .filterNot(_ =:= TypeRepr.of[Any])
    }

    def unwrap(t: Term): Term = t match {
      case Inlined(_, _, inner) => unwrap(inner)
      case Typed(inner, _)      => unwrap(inner)
      case Block(Nil, inner)    => unwrap(inner)
      case _                    => t
    }

    val params = unwrap(handler.asTerm) match {
      case Lambda(ps, _)                              => ps.map(p => (p.name, p.tpt.tpe.dealias))
      case Block(List(defdef: DefDef), Closure(_, _)) =>
        defdef.paramss.flatMap {
          case TermParamClause(ps) => ps.map(p => (p.name, p.tpt.tpe.dealias))
          case _                   => Nil
        }
      case _                                          => report.errorAndAbort("Handler must be a function literal")
    }

    val pathFields: List[(String, TypeRepr, Symbol)] = {
      val sym = pathInputTpe.typeSymbol
      if (sym.isClassDef && sym.flags.is(Flags.Case))
        sym.caseFields.map(field => (field.name, pathInputTpe.memberType(field).dealias, field))
      else Nil
    }

    val bindings: List[(String, TypeRepr, ArgKind, Int)] = params.map { case (name, tpe) =>
      if (tpe =:= bodyTpe) (name, tpe, ArgKind.RawBody, -1)
      else if (tpe =:= streamTpe) (name, tpe, ArgKind.RawStream, -1)
      else if (tpe =:= multipartFormTpe) (name, tpe, ArgKind.RawMultipart, -1)
      else if (tpe =:= inputTpe) (name, tpe, ArgKind.Input, -1)
      else if (tpe =:= requestTpe) (name, tpe, ArgKind.Request, -1)
      else if (tpe =:= scopeTpe) (name, tpe, ArgKind.Scope, -1)
      else if (tpe =:= pathInputTpe) (name, tpe, ArgKind.PathFull, -1)
      else {
        val pathIndex = pathFields.indexWhere(_._1 == name)
        if (pathIndex >= 0) {
          val (_, fieldTpe, _) = pathFields(pathIndex)
          if (tpe =:= fieldTpe) (name, tpe, ArgKind.PathField, pathIndex)
          else
            report.errorAndAbort(
              s"Handler parameter `$name: ${tpe.show}` does not match PathInput field `$name: ${fieldTpe.show}`. " +
                s"PathInput field handlers must match each field by name and type.",
            )
        } else if (authCredentialType.exists(credentialType => tpe =:= credentialType))
          (name, tpe, ArgKind.Auth, -1)
        else (name, tpe, ArgKind.Context, -1)
      }
    }

    val ctxTypes: List[TypeRepr] = {
      val seen = scala.collection.mutable.ListBuffer.empty[TypeRepr]
      bindings.foreach { case (_, tpe, kind, _) =>
        if (kind == ArgKind.Context && !seen.exists(_ =:= tpe)) seen += tpe
      }
      seen.toList
    }

    val ctxType: TypeRepr = ctxTypes match {
      case Nil          => TypeRepr.of[Any]
      case head :: tail => tail.foldLeft(head)((acc, t) => AndType(acc, t))
    }

    val hasInputParam      = bindings.exists(_._3 == ArgKind.Input)
    val hasRawParam        = bindings.exists { case (_, _, kind, _) =>
      kind == ArgKind.RawBody || kind == ArgKind.RawStream || kind == ArgKind.RawMultipart
    }
    val needsInputDecode   = hasInputParam || !hasRawParam
    val needsMultipartForm = bindings.exists(_._3 == ArgKind.RawMultipart)

    ctxType.asType match {
      case '[ctxT] =>
        def buildArg(
          binding: (String, TypeRepr, ArgKind, Int),
          inputE: Option[Expr[Input]],
          pathE: Expr[PathInput],
          requestE: Expr[Request],
          contextE: Expr[Context[ctxT]],
          scopeE: Expr[Scope],
          credentialE: Expr[Any],
          formE: Option[Expr[MultipartForm]],
        ): Term = {
          val (_, paramTpe, kind, fieldIndex) = binding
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
            case ArgKind.Input        =>
              val input = inputE.getOrElse(report.errorAndAbort("Missing input injection"))
              input.asTerm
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
          val call     = Apply(Select.unique(unwrap(handler.asTerm), "apply"), argTerms)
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
