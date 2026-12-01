package example.petstore

import zio._

import zio.http._
import zio.http.endpoint.EndpointExecutor

import example.petstore.api.Pets
import example.petstore.api.component._
import example.petstore.api.pets.PetId

object PetStoreClient extends ZIOAppDefault {

  val calls: ZIO[Client & Scope, Throwable, Unit] =
    for {
      client  <- ZIO.service[Client]
      executor = EndpointExecutor(client, url"http://localhost:8080")
      created <- executor(Pets.createPet(NewPet("Whiskers", Some("cat"))))
      _       <- Console.printLine(s"created: $created")
      pets    <- executor(Pets.listPets(10L))
      _       <- Console.printLine(s"pets: $pets")
      missing <- executor(PetId.getPet(42L)).either
      _       <- Console.printLine(s"pet 42: $missing")
    } yield ()

  val run = ZIO.scoped(calls).provide(Client.default)
}
