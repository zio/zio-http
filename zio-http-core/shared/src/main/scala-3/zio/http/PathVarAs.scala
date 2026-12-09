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

import scala.Conversion

/**
 * Converts a decoded path-variable value of type `From` into the handler
 * parameter type `To`.
 *
 * The route-binding macro matches a handler parameter to a pattern variable by
 * NAME. If the types differ, it requires this evidence:
 *
 * {{{
 * final case class CustomerId(value: java.util.UUID)
 *
 * given PathVarAs[java.util.UUID, CustomerId] =
 *   PathVarAs(CustomerId(_))
 *
 * Method.GET / uuid("customerId") ->
 *   handler((customerId: CustomerId) => ...)
 * }}}
 *
 * The preferred alternative is to carry the domain type on the codec itself
 * with `PathCodec.param[CustomerId]("customerId")` or
 * `PathCodec.uuid("customerId").transform(CustomerId(_))(_.value)`, in which
 * case the types already match and no evidence is needed.
 */
trait PathVarAs[From, To] {

  def apply(value: From): To
}

object PathVarAs extends PathVarAsLowPriority {

  /** Builds evidence from a plain function. */
  def apply[From, To](convert: From => To): PathVarAs[From, To] =
    new PathVarAs[From, To] {
      def apply(value: From): To = convert(value)
    }

  /** The identity conversion, used when the handler type already matches. */
  given identity[A]: PathVarAs[A, A] =
    new PathVarAs[A, A] {
      def apply(value: A): A = value
    }
}

trait PathVarAsLowPriority {

  /**
   * Bridges a Scala `Conversion`, so one `given Conversion[From, To]` is
   * enough.
   */
  given fromConversion[From, To](using conversion: Conversion[From, To]): PathVarAs[From, To] =
    new PathVarAs[From, To] {
      def apply(value: From): To = conversion(value)
    }
}
