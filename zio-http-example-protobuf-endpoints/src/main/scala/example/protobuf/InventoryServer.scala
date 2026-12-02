package example.protobuf

import zio._
import zio.http._

import shop.inventory._

object InventoryServer extends ZIOAppDefault {

  def routes(stock: Ref[Map[String, Int]]): Routes[Any, Response] =
    Routes(
      Inventory.GetStock.implement { request =>
        stock.get.map(levels => StockReply(request.sku, levels.getOrElse(request.sku, 0)))
      },
      Inventory.Restock.implement { request =>
        stock
          .updateAndGet(levels => levels.updated(request.sku, levels.getOrElse(request.sku, 0) + request.quantity))
          .map(levels => StockReply(request.sku, levels(request.sku)))
      },
    )

  def run =
    for {
      stock <- Ref.make(Map("apple" -> 3))
      _     <- Server.serve(routes(stock)).provide(Server.default)
    } yield ()
}
