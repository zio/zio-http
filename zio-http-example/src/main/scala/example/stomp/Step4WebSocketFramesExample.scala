//> using scala 2.13.18
//> using dep "dev.zio::zio-http-stomp:3.12.0"
// Run from this folder:  scala-cli run Step4WebSocketFramesExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.stomp.Step4WebSocketFramesExample"

package example.stomp

import zio._

import zio.http._
import zio.http.stomp._

/**
 * Talk STOMP over WebSocket — Carrying STOMP Frames in WebSocket Messages
 *
 * Turns a CONNECT frame into a WebSocket binary frame and back, and shows that
 * `asStompFrame` fails on a WebSocket text frame.
 */
object Step4WebSocketFramesExample extends ZIOAppDefault {
  // Setup from section 3: the CONNECT frame
  val connectFrame: StompFrame =
    StompFrame.connect(host = "localhost")

  def sendStomp(channel: WebSocketChannel, frame: StompFrame): Task[Unit] =
    channel.send(ChannelEvent.Read(frame.toWebSocketFrame))

  val roundTrip: Task[StompFrame] =
    connectFrame.toWebSocketFrame.asStompFrame

  val fromText: Task[StompFrame] =
    WebSocketFrame.text("CONNECT\nhost:localhost\n\n\u0000").asStompFrame

  val run =
    for {
      decoded <- roundTrip
      _       <- Console.printLine(s"roundTrip: $decoded")
      _       <- Console.printLine(s"same frame: ${decoded == connectFrame}")
      failure <- fromText.flip
      _       <- Console.printLine(s"fromText: $failure")
    } yield ()
}
