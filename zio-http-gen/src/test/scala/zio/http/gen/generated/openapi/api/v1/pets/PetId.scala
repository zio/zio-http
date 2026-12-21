package zio.http.gen.generated.openapi.api.v1.pets

import zio.blocks.endpoint.*
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.*
import zio.blocks.schema.Schema
import zio.http.gen.generated.openapi.component._
import zio.http.{Method, Status}

object PetId {

  /** Get a pet */
  val getPet =
    Endpoint(RoutePattern(Method.GET, PathCodec("api/v1/pets") / PathCodec.int("petId")))
      .query("limit", Schema[Int])
      .header("x-trace", Schema[String])
      .out(Status.fromInt(200), MediaType("application", "json"), Schema[Pet])
      .outError(Status.fromInt(404), MediaType("application", "json"), Schema[ApiError])
      .auth(AuthType.Bearer)
}
