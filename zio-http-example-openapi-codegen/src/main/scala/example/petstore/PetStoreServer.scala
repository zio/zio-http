package example.petstore

import zio._

import zio.http._

import example.petstore.api.Pets
import example.petstore.api.component._
import example.petstore.api.pets.PetId

object PetStoreServer extends ZIOAppDefault {

  def routes(pets: Ref[Map[Long, Pet]]): Routes[Any, Response] =
    Routes(
      Pets.listPets.implement { limit =>
        pets.get.map(all => Chunk.fromIterable(all.values).sortBy(_.id).take(limit.toInt))
      },
      Pets.createPet.implement { newPet =>
        pets.modify { all =>
          val pet = Pet(all.size + 1L, newPet.name, newPet.tag)
          (pet, all + (pet.id -> pet))
        }
      },
      PetId.getPet.implement { petId =>
        pets.get.flatMap { all =>
          ZIO.fromOption(all.get(petId)).orElseFail(Error(s"No pet has the id $petId"))
        }
      },
    )

  val run =
    Ref
      .make(Map(1L -> Pet(1L, "Rex", Some("dog"))))
      .flatMap(pets => Server.serve(routes(pets)))
      .provide(Server.default)
}
