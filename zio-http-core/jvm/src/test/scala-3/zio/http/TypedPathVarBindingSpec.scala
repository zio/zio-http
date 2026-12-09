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
import zio.blocks.endpoint.PathCodec._
import zio.blocks.endpoint.RoutePattern.{MethodSyntax, RoutePatternOps}
import zio.blocks.scope.Scope
import zio.http.RouteBinding._
import zio.test._

import java.util.UUID

/**
 * Handler binding for typed path parameters: a handler parameter is a path
 * variable by NAME, its type may come from `PathCodec.param` / `transform` or
 * from `PathVarAs` evidence, and a name that the pattern does not declare is
 * resolved from Context.
 */
object TypedPathVarBindingSpec extends ZIOSpecDefault {

  final case class CustomerId(value: UUID)
  final case class OrderId(value: Long)
  final case class BasketId(value: String)

  private given PathVarAs[UUID, CustomerId] = PathVarAs(CustomerId(_))

  private val customerUuid = UUID.fromString("550e8400-e29b-41d4-a716-446655440000")

  private def run[Ctx](route: Route[Ctx], context: Context[Ctx], path: Path): Response | Halt = {
    val extracted = route.pattern.decode(Method.GET, path).getOrElse(throw new RuntimeException("path did not match"))
    route.handler.handle(Request.get(URL.root.copy(path = path)), context, extracted, Scope.global)
  }

  private def urlPath(segments: String*): Path =
    segments.foldLeft(Path.root)(_ / _)

  def spec: Spec[Any, Nothing] =
    suite("typed path variable binding")(
      test("PathCodec.param carries the domain type and binds by name") {
        val route = Method.GET / param[CustomerId]("customerId") ->
          handler((customerId: CustomerId) => Response.text(customerId.value.toString))
        assertTrue(run(route, Context.empty, urlPath(customerUuid.toString)) == Response.text(customerUuid.toString))
      },
      test("a transformed codec binds its domain type") {
        val route = Method.GET / uuid("customerId").transform(CustomerId(_))(_.value) ->
          handler((customerId: CustomerId) => Response.text(customerId.value.toString))
        assertTrue(run(route, Context.empty, urlPath(customerUuid.toString)) == Response.text(customerUuid.toString))
      },
      test("PathVarAs converts a plain path variable to the handler type") {
        val route = Method.GET / uuid("customerId") ->
          handler((customerId: CustomerId) => Response.text(customerId.value.toString))
        assertTrue(run(route, Context.empty, urlPath(customerUuid.toString)) == Response.text(customerUuid.toString))
      },
      test("typed params bind in any order") {
        val route    = Method.GET / param[CustomerId]("customerId") / param[OrderId]("orderId") ->
          handler((orderId: OrderId, customerId: CustomerId) =>
            Response.text(s"order=${orderId.value} customer=${customerId.value}"),
          )
        val expected = s"order=7 customer=$customerUuid"
        assertTrue(run(route, Context.empty, urlPath(customerUuid.toString, "7")) == Response.text(expected))
      },
      test("a name not declared by the pattern resolves from Context") {
        val route = Method.GET / int("id") ->
          handler((id: Int, basket: BasketId) => Response.text(s"$id:${basket.value}"))
        assertTrue(
          run(route, Context(BasketId("cart-1")), urlPath("42")) == Response.text("42:cart-1"),
        )
      },
    )
}
