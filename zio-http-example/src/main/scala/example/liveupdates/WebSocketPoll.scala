//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"
//> using dep "dev.zio::zio-schema-derivation:1.9.2"
//> using file Tally.scala
// Run from this folder:  scala-cli run WebSocketPoll.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.liveupdates.WebSocketPoll"

package example.liveupdates

import zio._

import zio.stream.SubscriptionRef

import zio.schema.codec.JsonCodec

import zio.http.ChannelEvent.{Read, UserEvent, UserEventTriggered}
import zio.http._
import zio.http.template2._

/**
 * Push Live Updates to the Browser — Send and Receive over a WebSocket
 *
 * Every browser that opens http://localhost:8080 opens one WebSocket to
 * `/votes`. The browser sends its votes over the socket, and the server sends
 * the new totals back over the same socket to every open page.
 */
object WebSocketPoll extends ZIOAppDefault {

  val page: Dom =
    html(
      head(title("Tabs or spaces?")),
      body(
        h1("Tabs or spaces?"),
        p("Tabs: ", span(id := "tabs", "0"), ", spaces: ", span(id := "spaces", "0")),
        button(id := "vote-tabs", "Vote for tabs"),
        button(id := "vote-spaces", "Vote for spaces"),
        script.inlineJs(
          """
          const socket = new WebSocket('ws://' + location.host + '/votes');
          socket.onmessage = (event) => {
            const tally = JSON.parse(event.data);
            document.getElementById('tabs').textContent = tally.tabs;
            document.getElementById('spaces').textContent = tally.spaces;
          };
          for (const choice of ['tabs', 'spaces']) {
            document.getElementById('vote-' + choice).onclick = () => socket.send(choice);
          }
          """,
        ),
      ),
    )

  private val tallyEncoder = JsonCodec.jsonEncoder(Tally.schema)

  def socket(poll: SubscriptionRef[Tally]): WebSocketApp[Any] =
    Handler.webSocket { channel =>
      channel.receiveAll {
        case UserEventTriggered(UserEvent.HandshakeComplete) =>
          poll.changes.runForeach { tally =>
            val json = tallyEncoder.encodeJson(tally, None).toString
            channel.send(Read(WebSocketFrame.text(json)))
          }.fork
        case Read(WebSocketFrame.Text(choice))               =>
          poll.update(_.vote(choice))
        case _                                               =>
          ZIO.unit
      }
    }

  def routes(poll: SubscriptionRef[Tally]): Routes[Any, Response] =
    Routes(
      Method.GET / Root    -> handler(Response.html(page)),
      Method.GET / "votes" -> handler(socket(poll).toResponse),
    )

  def run =
    SubscriptionRef
      .make(Tally.empty)
      .flatMap(poll => Server.serve(routes(poll)))
      .provide(Server.default)
}
