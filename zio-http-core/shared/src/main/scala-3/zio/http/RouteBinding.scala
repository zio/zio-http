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
package zio.http

import zio.blocks.context.Context
import zio.blocks.endpoint.PathVar
import zio.blocks.endpoint.RoutePattern
import zio.blocks.maybe.Maybe
import zio.blocks.scope.Scope
import zio.http.schema.{BodyCodec, BodyDecodeError}

import scala.quoted._

/**
 * Scala 3 implementation of the FINAL two-phase `pattern -> handler(fn)` design
 * (D9/D12 in `.omo/drafts/route-pattern-typed-vars.md`).
 *
 * ==Why this is ONE macro pass triggered at `->`, not two independently-typed phases==
 *
 * The draft describes `handler(fn)` as returning a precisely-typed
 * `Handler[Ctx, RequiredVars]` that `->` then matches against the pattern by
 * INSPECTING THAT TYPE. That is not implementable as written on Scala 3:
 * `handler`'s precise return type is only known after inlining it (it is a
 * `transparent inline` macro), but Scala resolves which `->` overload/extension
 * applies to its result BEFORE forcing that inlining, using `handler`'s
 * non-transparent declared type (`Any`) for the applicability check. Every
 * overload of `->` requiring `h: Handler[Ctx, Req]` therefore fails to apply to
 * a `handler(fn)` argument, and calls silently fall back to
 * `scala.Predef.ArrowAssoc` (building a plain `(RoutePattern, Handler)` tuple
 * instead of a `Route`) - a real, reproduced failure mode during this
 * implementation, not a hypothetical one.
 *
 * The fix: `->` is a SINGLE macro over an unconstrained `inline h: Any`
 * parameter (so it always applies, and - being an explicit-import extension -
 * takes priority over `Predef.ArrowAssoc` regardless of `h`'s shape). It
 * inspects `h`'s raw syntax tree: if `h` is itself a call to
 * [[RouteBinding.handler]], `->` extracts the ORIGINAL function literal from
 * that call and runs the full name/type classification (D7) and
 * pattern-matching (D6) in one pass, directly building the final
 * `Handler[Ctx, A]`. Otherwise `h` is treated as an already-built
 * `Handler[Ctx, A]` value (e.g. `Handler.succeed(...)`) and passed straight
 * through to `Route.apply`, unmodified. [[RouteBinding.handler]] itself remains
 * a correct, independently-typed `transparent inline` macro for any OTHER
 * (non-`->`) use of its result.
 *
 * ==Why the Context-vs-PathVar decision is made against the pattern==
 *
 * For every parameter of `fn` that is not `Request`/`Scope`-typed, the
 * classifier must decide whether it is a path-variable requirement (matched
 * against the pattern by NAME) or a `Context`-tier capability (resolved via
 * `Context[Ctx].get[T]`). The type alone cannot decide this: a path segment may
 * be decoded as any domain type through `PathCodec.param`/`transform` (for
 * example `CustomerId`), and that same type is also a perfectly valid Context
 * capability. The rule is therefore:
 *
 *   - a parameter whose NAME is declared by the pattern is a path variable; if
 *     its type differs from the pattern variable's type, a
 *     `PathVarAs[From, To]` instance is required (the macro reports a compile
 *     error otherwise);
 *   - a parameter whose name the pattern does not declare is a request body
 *     parameter when an implicit `BodyCodec[T]` resolves for its type (with
 *     `BodyCodec.derived` this includes any type with a `Schema[T]` in implicit
 *     scope, and an explicit `BodyCodec[T]` takes precedence); at most one such
 *     parameter is allowed per handler;
 *   - any other parameter whose name the pattern does not declare is resolved
 *     from `Context`, even when its type is one of the primitive path-segment
 *     types.
 *
 * A path-variable name match always wins over body and context classification,
 * even when the path variable's type also has a `Schema`/`BodyCodec`. For an
 * unmatched parameter, a type that has a `Schema`/`BodyCodec` is classified as
 * the body rather than as a context capability (wrap a context value in a
 * schema-less type if both would otherwise apply).
 *
 * `handler(fn)` cannot see the pattern, so it keeps every non-Request/Scope
 * parameter in `Vars`; `->` performs this name/type-safe classification and
 * injects Context values and the decoded body into the same value tuple before
 * calling the handler. A body is decoded with the resolved `BodyCodec` before
 * the handler runs; decode failures short-circuit to a 400 (malformed body) or
 * 415 (unsupported media type) `Halt` without invoking the handler.
 */
object RouteBinding {

  /**
   * Reads `fn`'s parameter names and types via `quotes.reflect`, resolves
   * `Request`/`Scope`-typed parameters (D7 tier 3) EAGERLY, and keeps every
   * other parameter as an open `PathVar[Name,Type]` entry in the returned
   * `Handler`'s `Vars` tuple type, in `fn`'s own declared parameter order. When
   * combined immediately with `->` (as in every worked example), `->` bypasses
   * this intermediate `Handler` entirely and classifies those parameters in one
   * pass (see the module doc above) - this method also stands on its own for
   * any other use of a name-classified `Handler`.
   */
  transparent inline def handler[H](inline fn: H): Any =
    ${ RouteBindingMacros.handlerImpl[H]('fn) }

  extension [A, PV](pattern: RoutePattern[A] { type PathVars = PV }) {

    /**
     * Builds a `Route[Ctx]` from `pattern` and `h`. If `h` is a `handler(fn)`
     * call, matches `fn`'s parameters against `PV` by NAME, in any order (D6),
     * converting a matched path variable to the handler type via `PathVarAs`
     * when the types differ, classifies each unmatched parameter as the request
     * body when an implicit `BodyCodec[T]` resolves (at most one body per
     * handler; wrap multiple body fields in a single case class) or else as a
     * context capability, rewires each match to direct positional access into
     * the pattern's real runtime value tuple, decodes the body before invoking
     * the handler (400/415 `Halt` on decode failures), resolves unmatched
     * context names from `Context`, warns (via `quotes.reporting.warning`) on
     * every `PV` entry no parameter consumes (D4), and raises a compile error
     * if a matched `.unused` variable is referenced or a type conversion is
     * missing. Otherwise `h` is treated as an already-built `Handler[Ctx, A]`
     * value (e.g. `Handler.succeed(...)`) and passed straight through to the
     * existing `Route.apply`.
     */
    transparent inline def ->(inline h: Any): Route[Nothing] =
      ${ RouteBindingMacros.arrowImpl[A, PV]('pattern, 'h) }
  }
}

private[http] object RouteBindingMacros {

  private def unwrapTerm(using q: Quotes)(t: q.reflect.Term): q.reflect.Term = {
    import q.reflect._
    t match {
      case Inlined(_, _, inner) => unwrapTerm(inner)
      case Typed(inner, _)      => unwrapTerm(inner)
      case Block(Nil, inner)    => unwrapTerm(inner)
      case _                    => t
    }
  }

  private def extractParams(using q: Quotes)(term: q.reflect.Term): List[(String, q.reflect.TypeRepr)] = {
    import q.reflect._

    def paramsOf(defdef: DefDef): List[(String, TypeRepr)] =
      defdef.paramss.flatMap {
        case TermParamClause(params) => params.map(p => (p.name, p.tpt.tpe))
        case _                       => Nil
      }

    unwrapTerm(term) match {
      case Block(List(defdef: DefDef), Closure(_, _)) => paramsOf(defdef)
      case Block(stats, Closure(_, _))                =>
        stats.collectFirst { case defdef: DefDef => defdef } match {
          case Some(defdef) => paramsOf(defdef)
          case None         =>
            report.errorAndAbort("handler(...) requires a plain function literal, e.g. handler((id: Int) => ...)")
        }
      case other                                      =>
        report.errorAndAbort(
          s"handler(...) requires a plain function literal, e.g. handler((id: Int) => ...); got: ${other.show}",
        )
    }
  }

  private def pathVarSymbol(using q: Quotes) =
    q.reflect.Symbol.requiredClass("zio.blocks.endpoint.PathVar")

  /**
   * The sibling (NOT a subtype of [[pathVarSymbol]]) marker
   * `zio.blocks.endpoint.PathVar.Ignored` that `SegmentCodec`'s `.unused`
   * builder relabels a leaf segment's `PathVars` entry to (see zio-blocks' own
   * `PathVar.scala` doc). Only ever appears on the PATTERN side (a `PV`
   * decomposed by [[decomposePathVarTuple]]) - a `handler(fn)`'s own declared
   * parameter can never itself be "marked unused", so
   * [[tryDecomposePathVarTuple]] (which decomposes the HANDLER's `RequiredVars`
   * tuple) deliberately does NOT recognize this symbol.
   */
  private def pathVarIgnoredSymbol(using q: Quotes) =
    q.reflect.Symbol.requiredClass("zio.blocks.endpoint.PathVar.Ignored")

  /**
   * Decomposes an ordered
   * `PathVar[N0,T0] *: PathVar.Ignored[N1,T1] *: ... *: EmptyTuple` tuple type
   * (or `EmptyTuple`) into a `List[(name, type, isIgnored)]`, preserving order.
   * `isIgnored` is `true` for a `PathVar.Ignored[Name,Type]` element (a segment
   * marked `.unused` in the route pattern DSL, e.g. `string("b").unused`) and
   * `false` for a plain `PathVar[Name,Type]` element. An `Ignored` entry
   * occupies a REAL slot in the resulting list, at the SAME position it has in
   * the pattern's real runtime value tuple - callers must never filter it out,
   * since doing so would silently shift every subsequent entry's index and
   * corrupt positional runtime binding (see `arrowImpl`'s
   * `positions`/`isIdentity` logic, which indexes into this list's FULL
   * length).
   */
  private def decomposePathVarTuple(using
    q: Quotes,
  )(tpe: q.reflect.TypeRepr): List[(String, q.reflect.TypeRepr, Boolean)] = {
    import q.reflect._

    val pvSym        = pathVarSymbol
    val pvIgnoredSym = pathVarIgnoredSymbol

    // `PV` is frequently a deeply-nested, un-reduced `PathVarTuples.Concat[L, R]` match-type
    // alias (from chained `/`/`~` composition, often over path-dependent operands like
    // `RoutePattern.GET.pathCodec.PathVars`) rather than an already-flattened tuple. A single
    // `.dealias`/`.simplified` pass does not fully reduce these - iterate to a fixpoint.
    def fullyReduce(t: TypeRepr): TypeRepr = {
      val next = t.dealias.simplified.dealias
      if (next =:= t) next else fullyReduce(next)
    }

    def literalName(nameTpe: TypeRepr): String =
      nameTpe.dealias match {
        case ConstantType(StringConstant(s)) => s
        case other                           =>
          report.errorAndAbort(s"Expected a literal string Name in PathVar, got: ${other.show}")
      }

    // Resolves ONE element type to a single `(name, type, isIgnored)` entry. Shared by all three
    // element-producing cases in `loop` below (native `*:`-cons, nominal `TupleN`, and the bare
    // single-value case), so the `PathVar`/`PathVar.Ignored` matching logic is written once, not
    // triplicated. `elem` is expected to be a `PathVar[Name,Type]` or `PathVar.Ignored[Name,Type]`
    // application; anything else is a genuinely malformed `PathVars` type and aborts.
    def resolveEntry(elem: TypeRepr): (String, TypeRepr, Boolean) =
      elem.dealias match {
        case AppliedType(pvTycon, List(nameTpe, valTpe)) if pvTycon.typeSymbol == pvSym        =>
          (literalName(nameTpe), valTpe, false)
        case AppliedType(pvTycon, List(nameTpe, valTpe)) if pvTycon.typeSymbol == pvIgnoredSym =>
          (literalName(nameTpe), valTpe, true)
        case other                                                                             =>
          report.errorAndAbort(
            s"Expected a PathVar[Name,Type] or PathVar.Ignored[Name,Type] entry, got: ${other.show}",
          )
      }

    // `true` iff `sym` is one of `scala.Tuple1` .. `scala.Tuple22` (a NOMINAL tuple case class),
    // detected by fully-qualified symbol name (the nominal tuple detection style). This is
    // DISTINCT from the `*:`-cons chain handled
    // separately below: zio-blocks' `combinators.Tuples` Scala 3 givens produce their multi-value
    // results as literal `(L, R)`/`Tuple2`/... syntax (nominal case classes), and `.dealias`/
    // `.simplified` does NOT collapse a `Tuple2[A,B]` TypeRepr into an `A *: B *: EmptyTuple` chain -
    // it stays an `AppliedType` whose type symbol name is `"Tuple2"` (etc.), never `"*:"`.
    def isNominalTuple(sym: Symbol): Boolean =
      sym.fullName.matches("scala\\.Tuple[0-9]+")

    def loop(t: TypeRepr): List[(String, TypeRepr, Boolean)] = {
      val dt = fullyReduce(t)
      if (dt =:= TypeRepr.of[EmptyTuple]) Nil
      else
        dt match {
          // Native `*:`-cons chain (`A *: B *: EmptyTuple`) - some `combinators.Tuples` givens may
          // still produce genuine cons-chains depending on which given fires, so keep handling it.
          case AppliedType(consTycon, List(head, tail)) if consTycon.typeSymbol.name == "*:"                =>
            resolveEntry(head) :: loop(tail)
          // Nominal `TupleN` (N = 1..22), e.g. `scala.Tuple2[PathVar[..], PathVar[..]]` or
          // `scala.Tuple1[PathVar[..]]` - the shape `combinators.Tuples`' Scala 3 multi-value
          // fallback givens produce now that the old `*:`-chain-producing `PathVarTuples` type is
          // gone. Each `typeArg` is one ordered `PathVar`/`PathVar.Ignored` element.
          case _ if isNominalTuple(dt.typeSymbol)                                                           =>
            dt.typeArgs.map(resolveEntry)
          // A BARE single captured var: a lone `PathVar[Name,Type]` / `PathVar.Ignored[Name,Type]`
          // with NO tuple wrapper at all - zio-blocks now encodes a single captured segment's
          // `PathVars` as the bare `PathVar`, not `Tuple1[PathVar]`/`PathVar *: EmptyTuple`. Treat
          // `dt` itself as the sole entry.
          case AppliedType(pvTycon, _) if pvTycon.typeSymbol == pvSym || pvTycon.typeSymbol == pvIgnoredSym =>
            List(resolveEntry(dt))
          case other                                                                                        =>
            report.errorAndAbort(s"Expected an ordered PathVar tuple, got: ${other.show}")
        }
    }

    loop(tpe)
  }

  def handlerImpl[H: Type](fnExpr: Expr[H])(using quotes: Quotes): Expr[Any] = {
    import quotes.reflect._

    val params = extractParams(fnExpr.asTerm)

    val requestTpe = TypeRepr.of[Request]
    val scopeTpe   = TypeRepr.of[Scope]

    // `-1` marks Request/Scope params (resolved eagerly); a value `>= 0` is this parameter's
    // index among the non-Request/Scope params, in declaration order.
    //
    // A `handler(fn)` cannot see the route pattern, so every non-Request/Scope parameter is kept
    // in `Vars` as a potential path variable. `->` reclassifies them by NAME against the pattern:
    // a matched name becomes a path variable (optionally converted), and an unmatched one is
    // resolved from Context and injected into the same `vars` tuple. Keeping every parameter in
    // `Vars` is what lets `->` perform that reclassification without re-deriving `fn`.
    var pvCounter                 = 0
    val pathVarIndexOf: List[Int] = params.map { case (_, tpe) =>
      if (tpe =:= requestTpe || tpe =:= scopeTpe) -1
      else { val i = pvCounter; pvCounter += 1; i }
    }
    val ctxType: TypeRepr         = TypeRepr.of[Any]

    val pathVarEntries: List[(String, TypeRepr)] =
      params.filterNot { case (_, tpe) => tpe =:= requestTpe || tpe =:= scopeTpe }

    def pathVarEntryType(name: String, tpe: TypeRepr): TypeRepr =
      TypeRepr.of[PathVar].appliedTo(List(ConstantType(StringConstant(name)), tpe))

    val reqVarsType: TypeRepr = pathVarEntries.foldRight(TypeRepr.of[EmptyTuple]) { case ((name, tpe), acc) =>
      TypeRepr.of[*:].appliedTo(List(pathVarEntryType(name, tpe), acc))
    }

    ctxType.asType match {
      case '[ctxT] =>
        reqVarsType.asType match {
          case '[reqVarsT] =>
            def buildArg(
              tpe: TypeRepr,
              maybeCtxTpe: Option[TypeRepr],
              pvIndex: Int,
              requestE: Expr[Request],
              contextE: Expr[Context[ctxT]],
              varsE: Expr[reqVarsT],
              scopeE: Expr[Scope],
            ): Term =
              if (tpe =:= requestTpe) requestE.asTerm
              else if (tpe =:= scopeTpe) scopeE.asTerm
              else
                maybeCtxTpe match {
                  case Some(t) =>
                    // ctxT is opaque here, so `t >: ctxT` (always true by construction: `t` is
                    // one of the conjuncts folded into ctxT above) isn't visible to the checker.
                    t.asType match {
                      case '[tt] => '{ $contextE.asInstanceOf[Context[tt]].get[tt] }.asTerm
                    }
                  case None    =>
                    // Unlike the route pattern's real value tuple `A` (which zio-blocks leaves
                    // unwrapped for a single capture), `reqVarsT` is ALWAYS a genuine tuple - a
                    // ONE-element `PathVar[N,T] *: EmptyTuple` for a single entry, never `T`
                    // directly (see PathVar.scala's "always a tuple" invariant) - so `vars` is
                    // ALWAYS accessed positionally here, regardless of arity.
                    tpe.asType match {
                      case '[tt] =>
                        '{ $varsE.asInstanceOf[Product].productElement(${ Expr(pvIndex) }).asInstanceOf[tt] }.asTerm
                    }
                }

            '{
              Handler.extracted[ctxT, reqVarsT]((request, context, vars, scope) =>
                ${
                  val argTerms = params.indices.toList.map { i =>
                    val (_, tpe) = params(i)
                    buildArg(tpe, None, pathVarIndexOf(i), 'request, 'context, 'vars, 'scope)
                  }
                  MacroUtils.buildFunctionCall(using quotes)(fnExpr.asTerm, argTerms).asExprOf[Response | Halt]
                },
              )
            }
        }
    }
  }

  /**
   * Like [[decomposePathVarTuple]], but returns `None` (via ordinary pattern
   * matching, never `report.errorAndAbort` - which aborts the whole compilation
   * and is not something a `try`/`catch` can intercept) instead of a compile
   * error when `tpe` does not reduce to an ordered `PathVar` tuple. Used to
   * tell a `handler(fn)`-derived `Handler[Ctx, RequiredVars]` (whose `Vars` is
   * ALWAYS such a tuple, by construction in [[handlerImpl]]) apart from an
   * already-built `Handler[Ctx, V]` value (e.g. `Handler.succeed(...)`), whose
   * `Vars` generally is not.
   *
   * Deliberately does NOT recognize `PathVar.Ignored` (unlike
   * [[decomposePathVarTuple]]): this decomposes the HANDLER's own declared
   * parameter tuple (built exclusively from plain `PathVar[Name,Type]` entries
   * by [[handlerImpl]]'s `pathVarEntryType`), never the route pattern's
   * `PathVars` registry - a handler parameter can never itself be "marked
   * unused", only a pattern-side `PathVars` entry can be.
   */
  private def tryDecomposePathVarTuple(using
    quotes: Quotes,
  )(tpe: quotes.reflect.TypeRepr): Option[List[(String, quotes.reflect.TypeRepr)]] = {
    import quotes.reflect._

    def fullyReduce(t: TypeRepr): TypeRepr = {
      val next = t.dealias.simplified.dealias
      if (next =:= t) next else fullyReduce(next)
    }

    def loop(t: TypeRepr): Option[List[(String, TypeRepr)]] = {
      val dt = fullyReduce(t)
      if (dt =:= TypeRepr.of[EmptyTuple]) Some(Nil)
      else
        dt match {
          case AppliedType(consTycon, List(head, tail)) if consTycon.typeSymbol.name == "*:" =>
            head.dealias match {
              case AppliedType(pvTycon, List(nameTpe, valTpe)) if pvTycon.typeSymbol == pathVarSymbol =>
                nameTpe.dealias match {
                  case ConstantType(StringConstant(s)) => loop(tail).map((s, valTpe) :: _)
                  case _                               => None
                }
              case _                                                                                  => None
            }
          case _                                                                             => None
        }
    }

    loop(tpe)
  }

  private def pathVarAs(using
    q: Quotes,
  )(
    from: q.reflect.TypeRepr,
    to: q.reflect.TypeRepr,
  ): Option[q.reflect.Term] = {
    import q.reflect._
    val pvaType = TypeRepr.of[PathVarAs[Any, Any]].typeSymbol.typeRef
    Implicits.search(pvaType.appliedTo(List(from, to))) match {
      case success: ImplicitSearchSuccess => Some(success.tree)
      case _                              => None
    }
  }

  private def buildTuple(using q: Quotes)(elems: List[q.reflect.Term]): q.reflect.Term = {
    import q.reflect._
    elems match {
      case Nil          => '{ EmptyTuple }.asTerm
      case head :: tail =>
        '{ ${ head.asExprOf[Any] } *: ${ buildTuple(using q)(tail).asExprOf[Tuple] } }.asTerm
    }
  }

  private def decodeBodyAndInvoke[T: Type](using
    q: Quotes,
  )(
    codecE: Expr[BodyCodec[T]],
    requestE: Expr[Request],
    invoke: Expr[Any] => Expr[Response | Halt],
  ): Expr[Response | Halt] = {
    val decodedE: Expr[T | BodyDecodeError] = '{
      $codecE.decode($requestE.body, Maybe.present($requestE.contentType))
    }
    '{
      $decodedE match {
        case error: BodyDecodeError =>
          error match {
            case BodyDecodeError.Malformed(message, _)      =>
              Halt(Response.text(Status.BadRequest, message))
            case BodyDecodeError.UnsupportedMediaType(_, _) =>
              Halt(Response(Status.UnsupportedMediaType))
          }
        case value                  =>
          ${ invoke('value.asInstanceOf[Expr[Any]]) }
      }
    }
  }

  /**
   * Note on why this inspects `h`'s TYPE rather than its syntax tree: an
   * earlier version tried to detect "is `h` syntactically a call to
   * `RouteBinding.handler`" from the raw AST. That does not work: since
   * [[RouteBinding.handler]] is itself `transparent inline`, Scala fully
   * expands it (to determine its precise type) as an ordinary part of
   * elaborating `->`'s `inline h: Any` argument, BEFORE this macro body ever
   * runs - by the time `arrowImpl` inspects `h`, its syntax tree is already the
   * fully-expanded `Handler.extracted[Ctx, RequiredVars](...)` call, not the
   * original `handler(fn)` call. Inspecting `h`'s resulting TYPE instead is
   * exactly as precise (`RequiredVars` is uniquely and only ever a `PathVar`
   * tuple when produced by [[handlerImpl]]) and is robust to however the
   * expansion happens to be represented.
   */
  def arrowImpl[A: Type, PV: Type](
    patternExpr: Expr[RoutePattern[A] { type PathVars = PV }],
    hExpr: Expr[Any],
  )(using quotes: Quotes): Expr[Route[Nothing]] =
    new ArrowInvocation[A, PV](patternExpr, hExpr).generate

  private final class ArrowInvocation[A: Type, PV: Type](
    patternExpr: Expr[RoutePattern[A] { type PathVars = PV }],
    hExpr: Expr[Any],
  )(using q: Quotes) {
    import q.reflect._

    private sealed trait Source
    private final case class FromPath(
      runtimePosition: Int,
      conversion: Option[(TypeRepr, TypeRepr, Term)],
    ) extends Source
    private final case class FromContext(tpe: TypeRepr)           extends Source
    private final case class FromBody(tpe: TypeRepr, codec: Term) extends Source

    private final case class Classification(
      sources: List[Source],
      ctxTypes: List[TypeRepr],
      consumed: Set[Int],
      ignoredReferences: List[(String, TypeRepr)],
    )

    def generate: Expr[Route[Nothing]] = {
      val hType      = hExpr.asTerm.tpe.widen
      val handlerSym = Symbol.requiredClass("zio.http.Handler")

      hType.baseType(handlerSym) match {
        case AppliedType(_, List(ctxArg, varsArg)) =>
          tryDecomposePathVarTuple(varsArg) match {
            case Some(reqEntries) =>
              val pvEntries                      = decomposePathVarTuple(TypeRepr.of[PV])
              // zio-blocks' `.unused` decodes to `Unit`, and `Tuples` treats `Unit` as the neutral
              // element when it joins path values. An ignored registry entry therefore does NOT
              // occupy a slot in the pattern's runtime value tuple: runtime positions count only
              // the non-ignored entries, in pattern order.
              val runtimePosition: Map[Int, Int] =
                pvEntries.zipWithIndex.iterator.filterNot { case ((_, _, isIgnored), _) =>
                  isIgnored
                }.zipWithIndex.map { case (((_, _, _), pvIdx), runtimeIdx) => pvIdx -> runtimeIdx }.toMap
              buildRoute(reqEntries, ctxArg, varsArg, pvEntries, runtimePosition)
            case None             =>
              ctxArg.asType match {
                case '[ctxT] =>
                  val built: Expr[Route[ctxT]] = '{ Route($patternExpr, $hExpr.asInstanceOf[Handler[ctxT, A]]) }
                  built
              }
          }
        case _                                     =>
          report.errorAndAbort(
            "`->` expects either a `handler(...)`-wrapped function or an existing `Handler[Ctx, V]` " +
              s"value (e.g. `Handler.succeed(...)`); got a value of type: ${hType.show}",
          )
      }
    }

    private def buildRoute(
      reqEntries: List[(String, TypeRepr)],
      ctxArg: TypeRepr,
      varsArg: TypeRepr,
      pvEntries: List[(String, TypeRepr, Boolean)],
      runtimePosition: Map[Int, Int],
    ): Expr[Route[Nothing]] = {
      val classified = classifySources(reqEntries, pvEntries, runtimePosition)
      emitDiagnostics(pvEntries, classified)

      val n                 = pvEntries.count { case (_, _, isIgnored) => !isIgnored }
      val pathSources       = classified.sources.collect { case path: FromPath => path }
      val isIdentity        =
        n >= 2 &&
          pathSources.size == n &&
          pathSources.size == classified.sources.size &&
          pathSources.forall(_.conversion.isEmpty) &&
          pathSources.map(_.runtimePosition) == List.range(0, n)
      val ctxType: TypeRepr = classified.ctxTypes match {
        case Nil          => TypeRepr.of[Any]
        case head :: tail => tail.foldLeft(head)((acc, tpe) => AndType(acc, tpe))
      }
      val bodySource        = classified.sources.collectFirst { case body: FromBody => body }

      generateRoute(classified.sources, ctxType, varsArg, bodySource, n, isIdentity)
    }

    private def bodyCodecFor(tpe: TypeRepr): Option[Term] =
      Implicits.search(TypeRepr.of[BodyCodec].appliedTo(List(tpe))) match {
        case success: ImplicitSearchSuccess => Some(success.tree)
        case _                              => None
      }

    private def classifySources(
      reqEntries: List[(String, TypeRepr)],
      pvEntries: List[(String, TypeRepr, Boolean)],
      runtimePosition: Map[Int, Int],
    ): Classification = {
      var consumed          = Set.empty[Int]
      val ignoredReferences = scala.collection.mutable.ListBuffer.empty[(String, TypeRepr)]
      val ctxTypes          = scala.collection.mutable.ListBuffer.empty[TypeRepr]
      val bodyParams        = scala.collection.mutable.ListBuffer.empty[(String, TypeRepr)]

      // Classification is by NAME first: a handler parameter whose name is declared by the
      // pattern is a path variable (converted when its type differs). An unmatched parameter
      // with an implicit BodyCodec is the request body; every other unmatched parameter is
      // resolved from Context.
      val sources: List[Source] = reqEntries.map { case (name, tpe) =>
        pvEntries.zipWithIndex.find { case ((pvName, _, _), idx) =>
          pvName == name && !consumed.contains(idx)
        } match {
          case Some((_, idx)) if pvEntries(idx)._3 =>
            consumed += idx
            ignoredReferences += ((name, tpe))
            FromPath(0, None)
          case Some((_, idx))                      =>
            consumed += idx
            val pvTpe = pvEntries(idx)._2
            val pos   = runtimePosition(idx)
            if (pvTpe =:= tpe) FromPath(pos, None)
            else
              pathVarAs(using q)(pvTpe, tpe) match {
                case Some(conversion) => FromPath(pos, Some((pvTpe, tpe, conversion)))
                case None             =>
                  report.errorAndAbort(
                    s"PathVar `$name: ${pvTpe.show}` cannot be bound as `${tpe.show}`. " +
                      s"Add `given PathVarAs[${pvTpe.show}, ${tpe.show}]`, use " +
                      s"`PathCodec.param[${tpe.show}](\"$name\")`, or transform the codec.",
                  )
              }
          case None                                =>
            bodyCodecFor(tpe) match {
              case Some(codec) =>
                bodyParams += ((name, tpe))
                FromBody(tpe, codec)
              case None        =>
                if (!ctxTypes.exists(_ =:= tpe)) ctxTypes += tpe
                FromContext(tpe)
            }
        }
      }

      if (bodyParams.size > 1) {
        val rendered = bodyParams.map { case (name, tpe) => s"$name: ${tpe.show}" }.mkString(", ")
        report.errorAndAbort(
          s"handler has multiple request body parameters ($rendered); at most one unmatched parameter " +
            s"with a BodyCodec/Schema may bind the request body. " +
            s"Wrap the body fields in a single case class with a Schema/BodyCodec.",
        )
      }

      Classification(sources, ctxTypes.toList, consumed, ignoredReferences.toList)
    }

    private def emitDiagnostics(
      pvEntries: List[(String, TypeRepr, Boolean)],
      classified: Classification,
    ): Unit = {
      // Each warned-about entry must be reported at a DISTINCT `Position`: dotc's default
      // reporter (`UniqueMessagePositions`) silently drops any diagnostic whose position was
      // already seen, regardless of message text - calling `report.warning(msg)` (no explicit
      // position) for every entry reports them all at the SAME default macro-expansion
      // position, so only the FIRST of several unused-var warnings ever surfaced (confirmed via
      // a real `-Werror` compile: 2 unused vars produced only 1 warning, not 2 - a real Todo 6
      // finding, not a hypothetical). Fix: nudge each entry's position by its index within the
      // macro-expansion range (clamped to stay inside that range) so every entry gets a position
      // the reporter has not already recorded.
      val macroPos            = Position.ofMacroExpansion
      val hasIgnoredReference = classified.ignoredReferences.nonEmpty

      pvEntries.zipWithIndex.foreach { case ((name, tpe, isIgnored), idx) =>
        val offset      = math.min(macroPos.start + idx, macroPos.end)
        val distinctPos = Position(macroPos.sourceFile, offset, offset)
        val displayType = tpe.show.split('.').last
        if (!isIgnored && !classified.consumed.contains(idx)) {
          // When the same expansion already reports an ignored-reference error, dotc
          // suppresses warnings from that expansion; emit this independent diagnostic as an
          // error too so it is still visible (the build is failing either way).
          val message = s"Variable $name:$displayType was defined in the path but is never used"
          if (hasIgnoredReference) report.error(message, distinctPos) else report.warning(message, distinctPos)
        }
      }

      classified.ignoredReferences.zipWithIndex.foreach { case ((name, tpe), referenceIndex) =>
        val offset = math.min(macroPos.start + pvEntries.length + referenceIndex, macroPos.end)
        report.error(
          s"PathVar `$name: ${tpe.show.split('.').last}` is marked .unused in the route pattern and its value " +
            s"is not available to the handler; remove the parameter or remove `.unused`.",
          Position(macroPos.sourceFile, offset, offset),
        )
      }
    }

    private def buildElemTerms[Ctx: Type](
      contextE: Expr[Context[Ctx]],
      aE: Expr[A],
      sources: List[Source],
      n: Int,
      bodyValue: Option[Expr[Any]],
    ): List[Term] =
      sources.map {
        case FromPath(pos, None)                               =>
          if (n <= 1) aE.asTerm
          else '{ $aE.asInstanceOf[Product].productElement(${ Expr(pos) }) }.asTerm
        case FromPath(pos, Some((fromTpe, toTpe, conversion))) =>
          val base =
            if (n <= 1) aE.asTerm
            else '{ $aE.asInstanceOf[Product].productElement(${ Expr(pos) }) }.asTerm
          fromTpe.asType match {
            case '[from] =>
              toTpe.asType match {
                case '[to] =>
                  val conversionE = conversion.asExprOf[PathVarAs[from, to]]
                  '{ ${ conversionE }.apply(${ base.asExprOf[from] }) }.asTerm
              }
          }
        case FromContext(tpe)                                  =>
          tpe.asType match {
            case '[t] =>
              '{ $contextE.asInstanceOf[Context[t]].get[t] }.asTerm
          }
        case FromBody(_, _)                                    =>
          bodyValue match {
            case Some(valueE) => valueE.asTerm
            case None         => report.errorAndAbort("internal error: body parameter without a decoded value")
          }
      }

    private def invokeHandler[Ctx: Type, Vars: Type](
      hE: Expr[Handler[Ctx, Vars]],
      requestE: Expr[Request],
      contextE: Expr[Context[Ctx]],
      aE: Expr[A],
      scopeE: Expr[Scope],
      sources: List[Source],
      n: Int,
      isIdentity: Boolean,
      bodyValue: Option[Expr[Any]],
    ): Expr[Response | Halt] = {
      val varsTuple: Expr[Vars] =
        if (isIdentity) '{ $aE.asInstanceOf[Vars] }
        else {
          val elemTerms    = buildElemTerms(contextE, aE, sources, n, bodyValue)
          val varsTupleAny = buildTuple(using q)(elemTerms).asExprOf[Any]
          '{ $varsTupleAny.asInstanceOf[Vars] }
        }
      '{ $hE.handle($requestE, $contextE, $varsTuple, $scopeE) }
    }

    private def generateRoute(
      sources: List[Source],
      ctxType: TypeRepr,
      varsArg: TypeRepr,
      bodySource: Option[Source],
      n: Int,
      isIdentity: Boolean,
    ): Expr[Route[Nothing]] =
      ctxType.asType match {
        case '[ctxT] =>
          varsArg.asType match {
            case '[varsT] =>
              val hE: Expr[Handler[ctxT, varsT]] = hExpr.asExprOf[Handler[ctxT, varsT]]
              val built: Expr[Route[ctxT]]       = bodySource match {
                case None                               =>
                  '{
                    Route(
                      $patternExpr,
                      Handler.extracted[ctxT, A]((request, context, a, scope) =>
                        ${ invokeHandler(hE, 'request, 'context, 'a, 'scope, sources, n, isIdentity, None) },
                      ),
                    )
                  }
                case Some(FromBody(bodyTpe, codecTerm)) =>
                  bodyTpe.asType match {
                    case '[bt] =>
                      val codecE: Expr[BodyCodec[bt]] = codecTerm.asExprOf[BodyCodec[bt]]
                      '{
                        Route(
                          $patternExpr,
                          Handler.extracted[ctxT, A]((request, context, a, scope) =>
                            ${
                              val requestE                                         = 'request
                              val contextE                                         = 'context
                              val aE                                               = 'a
                              val scopeE                                           = 'scope
                              def onBody(valueE: Expr[Any]): Expr[Response | Halt] =
                                invokeHandler(hE, requestE, contextE, aE, scopeE, sources, n, isIdentity, Some(valueE))
                              decodeBodyAndInvoke[bt](codecE, requestE, onBody)
                            },
                          ),
                        )
                      }
                  }
                case Some(_)                            =>
                  report.errorAndAbort("internal error: unexpected body source")
              }
              built
          }
      }
  }
}
