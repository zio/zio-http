//> using scala 2.13.18
//> using dep "dev.zio::zio-http-stomp:3.12.0"
// Run from this folder:  scala-cli run Step8TextFramesExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.stomp.Step8TextFramesExample"

package example.stomp

import zio._

import zio.http._
import zio.http.stomp._

/**
 * Talk STOMP over WebSocket — Talking to a Peer That Sends Text Frames
 *
 * Decodes a STOMP frame that arrives in a WebSocket text frame, with
 * `StompFrame.decode` and with the `stompFromText` effect.
 */
object Step8TextFramesExample extends ZIOAppDefault {
  def stompFromText(frame: WebSocketFrame.Text): IO[String, StompFrame] =
    ZIO.fromEither(StompFrame.decode(Chunk.fromArray(frame.text.getBytes(Charsets.Utf8))))

  def stompToText(frame: StompFrame): WebSocketFrame =
    WebSocketFrame.text(frame.encode.asString(Charsets.Utf8))

  val textFrame =
    WebSocketFrame.Text("MESSAGE\ndestination:/topic/greetings\nsubscription:sub-0\nmessage-id:1\n\nHi\u0000")

  val decoded: Either[String, StompFrame] =
    StompFrame.decode(Chunk.fromArray(textFrame.text.getBytes(Charsets.Utf8)))

  val run =
    for {
      _     <- Console.printLine(s"command: ${decoded.map(_.command)}")
      _     <- Console.printLine(s"body: ${decoded.map(_.body.map(_.asString(Charsets.Utf8)))}")
      frame <- stompFromText(textFrame)
      _     <- Console.printLine(s"stompFromText: ${frame.command}, ${frame.header("destination")}")
    } yield ()
}
