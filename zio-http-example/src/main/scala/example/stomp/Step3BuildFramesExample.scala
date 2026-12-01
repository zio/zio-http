//> using scala 2.13.18
//> using dep "dev.zio::zio-http-stomp:3.12.0"
// Run from this folder:  scala-cli run Step3BuildFramesExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.stomp.Step3BuildFramesExample"

package example.stomp

import zio._

import zio.http._
import zio.http.stomp._

/**
 * Talk STOMP over WebSocket — Building STOMP Frames
 *
 * Builds the CONNECT, SUBSCRIBE and SEND frames of the guide's client and
 * prints the encoded SEND frame, with the NUL byte shown as `^@`.
 */
object Step3BuildFramesExample extends ZIOAppDefault {
  val connectFrame: StompFrame =
    StompFrame.connect(host = "localhost")

  val subscribeFrame: StompFrame =
    StompFrame.subscribe(destination = "/topic/greetings", id = "sub-0")

  val sendFrame: StompFrame =
    StompFrame.send("/topic/greetings", "Hello, STOMP!", Some("text/plain"), Map.empty[String, String])

  val run =
    Console.printLine(sendFrame.encode.asString(Charsets.Utf8).replace("\u0000", "^@"))
}
