package example.protobuf

import zio._
import zio.http._
import zio.http.endpoint._

import shop.inventory._

object InventoryClient extends ZIOAppDefault {

  def run =
    ZIO.scoped {
      for {
        client  <- ZIO.service[Client]
        executor = EndpointExecutor(client, url"http://localhost:8080")
        before  <- executor(Inventory.GetStock(StockRequest("apple")))
        _       <- Console.printLine(s"Before: $before")
        after   <- executor(Inventory.Restock(RestockRequest("apple", 5)))
        _       <- Console.printLine(s"After:  $after")
      } yield ()
    }.provide(Client.default)
}
