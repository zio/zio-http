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
package zio.http.gen.openapi

import zio.http.gen.openapi.Config.NormalizeFields

/**
 * Configuration for OpenAPI code generation.
 *
 * @param commonFieldsOnSuperType
 *   Reserved for oneOf/allOf inheritance expansion; kept for source
 *   compatibility with the v3 generator.
 * @param generateSafeTypeAliases
 *   Legacy flag kept for source compatibility. Primitive aliases are currently
 *   rendered as their underlying primitive type in v4 generated code.
 * @param fieldNamesNormalization
 *   Controls normalization of OpenAPI property names (for example snake_case)
 *   to Scala camelCase. Original names are preserved with
 *   `@Modifier.rename("original-name")`.
 * @param stringFormatTypes
 *   Optional overrides mapping OpenAPI string `format` values to Scala types.
 *   Mapped values are emitted verbatim as Scala type references (prefer fully
 *   qualified names such as `java.time.OffsetDateTime`); blank keys or values
 *   fail generation with a descriptive error.
 */
final case class Config(
  commonFieldsOnSuperType: Boolean,
  generateSafeTypeAliases: Boolean,
  fieldNamesNormalization: NormalizeFields,
  stringFormatTypes: Map[String, String],
)

object Config {

  /**
   * Field name normalization settings.
   *
   * @param enableAutomatic
   *   Automatically convert field names to camelCase.
   * @param manualOverrides
   *   Explicit original-name to Scala-name replacements that win over automatic
   *   normalization.
   */
  final case class NormalizeFields(
    enableAutomatic: Boolean,
    manualOverrides: Map[String, String],
  )

  val default: Config = Config(
    commonFieldsOnSuperType = false,
    generateSafeTypeAliases = false,
    fieldNamesNormalization = NormalizeFields(
      enableAutomatic = false,
      manualOverrides = Map.empty,
    ),
    stringFormatTypes = Map.empty,
  )
}
