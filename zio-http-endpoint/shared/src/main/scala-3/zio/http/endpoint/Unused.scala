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

import zio.blocks.schema.Schema
import zio.blocks.typeid.{Owner, TypeId}

/**
 * Marker for endpoint input fields that are intentionally unused.
 *
 * Use it as the type of a field in an endpoint's `Input` case class to tell the
 * `.implement` macro that a handler intentionally does not consume that field:
 * {{{
 * case class MyInput(
 *   userId: Int,
 *   debugFlag: Unused[Boolean] = Unused(false), // marked, unconsumed -> no warning
 * )
 * }}}
 *
 * A field can also be marked with the `.unused` extension syntax:
 * {{{
 * import zio.http.endpoint.*
 *
 * case class MyInput(userId: Int, debugFlag: Unused[Boolean] = false.unused)
 * }}}
 *
 * The marker is a schema wrapper around `A`: it encodes and decodes exactly as
 * `A` on the wire, and [[Unused#value]] exposes the wrapped value.
 *
 * `.implement` emits four `(isMarked, consumed)` diagnostic combinations for
 * the fields of a case-class `Input` when the handler consumes a subset of
 * fields by name:
 *   - plain, unconsumed -> warning "field X was defined but never used"
 *   - plain, consumed -> no warning (normal)
 *   - marked, unconsumed -> no warning (suppressed)
 *   - marked, consumed -> warning "field X was marked .unused but is
 *     referenced"
 *
 * A handler parameter consuming a marked field may declare either the field's
 * declared `Unused[A]` type or the unwrapped `A` type; the latter is projected
 * through `.value` at runtime.
 */
final case class Unused[A](value: A)

object Unused {

  /**
   * Derives the wire schema of [[Unused]] by delegating to the wrapped value's
   * schema, so a marked field has exactly the same representation as `A`.
   *
   * The derived schema's `TypeId` is per-element (its name embeds the wrapped
   * type's `TypeId`), so `Unused[Boolean]` and `Unused[Int]` in the same
   * `Input` do not collide in schema registries or generated OpenAPI
   * components.
   */
  given schema[A](using element: Schema[A]): Schema[Unused[A]] = {
    val elementId = element.reflect.typeId
    val typeId    = TypeId
      .nominal[Any](s"Unused[${elementId.toString}]", Owner.fromPackagePath("zio.http.endpoint"))
      .asInstanceOf[TypeId[Unused[A]]]
    element.transform(Unused(_), _.value)(using typeId)
  }

  implicit final class UnusedOps[A](a: A) {
    def unused: Unused[A] = Unused(a)
  }
}

/**
 * Marks a value as intentionally unused when placed in an endpoint `Input`
 * field. Available after `import zio.http.endpoint.*`.
 */
extension [A](a: A) {
  def unused: Unused[A] = Unused(a)
}
