package test.api.v1

import test.component._
import zio.blocks.endpoint.*
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.*
import zio.blocks.schema.Schema
import zio.http.{Method, Status}

object Pets {
  val createPet =
    Endpoint(RoutePattern(Method.POST, PathCodec("api/v1/pets")))
    .in(MediaType("application", "json"), Schema[CreatePet])
    .out(Status.fromInt(201), MediaType("application", "json"), Schema[Pet])
}
