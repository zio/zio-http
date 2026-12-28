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

import zio.blocks.openapi.OpenAPI
import zio.blocks.schema.json.Json

/** Package-level convenience operations for generated OpenAPI documents. */
package object openapi {

  implicit final class OpenAPIDocumentOps(private val api: OpenAPI) extends AnyVal {

    /**
     * Renders this document as the blocks JSON AST through the OpenAPI codec.
     */
    def toJson: Json = OpenApiGen.toJson(api)

    /** Renders this document as compact OpenAPI JSON text. */
    def toJsonString: String = OpenApiGen.toJsonString(api)
  }
}
