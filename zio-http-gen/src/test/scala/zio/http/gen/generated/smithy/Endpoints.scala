package zio.http.gen.generated.smithy

import zio.blocks.endpoint.*
import zio.blocks.mediatype.MediaType
import zio.blocks.schema.*
import zio.blocks.schema.Schema
import zio.http.gen.generated.smithy.component._
import zio.http.{Method, Status}

object Endpoints {

  /** Create a new pet */
  val createPet =
    Endpoint(RoutePattern(Method.POST, PathCodec("pets")))
      .in(MediaType("application", "json"), Schema[CreatePetInput])
      .out(Status.fromInt(200), MediaType("application", "json"), Schema[CreatePetOutput])
      .outError(Status.fromInt(400), MediaType("application", "json"), Schema[ValidationError])

  /** Delete a pet by ID */
  val deletePet =
    Endpoint(RoutePattern(Method.DELETE, PathCodec("pets") / PathCodec.string("petId")))
      .out(Status.fromInt(200), MediaType("application", "json"), Schema[DeletePetOutput])
      .outError(Status.fromInt(404), MediaType("application", "json"), Schema[PetNotFound])

  /** Get a pet by ID */
  val getPet =
    Endpoint(RoutePattern(Method.GET, PathCodec("pets") / PathCodec.string("petId")))
      .out(Status.fromInt(200), MediaType("application", "json"), Schema[GetPetOutput])
      .outError(Status.fromInt(404), MediaType("application", "json"), Schema[PetNotFound])

  /** List all pets with pagination */
  val listPets =
    Endpoint(RoutePattern(Method.GET, PathCodec("pets")))
      .query("maxResults", Schema[Int])
      .query("nextToken", Schema[String])
      .query("species", Schema[String])
      .out(Status.fromInt(200), MediaType("application", "json"), Schema[ListPetsOutput])
}
