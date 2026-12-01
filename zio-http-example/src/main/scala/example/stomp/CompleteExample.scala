//> using scala 2.13.18
//> using dep "dev.zio::zio-http-stomp:3.12.0"
// Run from this folder:  scala-cli run CompleteExample.scala
// Or from the repository root:  sbt "zioHttpExample/runMain example.stomp.CompleteExample"

package example.stomp

import zio._

import zio.http._
import zio.http.stomp._

/**
 * Talk STOMP over WebSocket — Putting It Together
 *
 * Serves a small STOMP endpoint on a free port, connects a STOMP client to it,
 * subscribes to `/topic/greetings`, sends one message there, receives it back,
 * disconnects, and exits.
 */
object CompleteExample extends ZIOAppDefault {
  val connectFrame: StompFrame =
    StompFrame.connect(host = "localhost")

  val subscribeFrame: StompFrame =
    StompFrame.subscribe(destination = "/topic/greetings", id = "sub-0")

  val sendFrame: StompFrame =
    StompFrame.send("/topic/greetings", "Hello, STOMP!", Some("text/plain"), Map.empty[String, String])

  def sendStomp(channel: WebSocketChannel, frame: StompFrame): Task[Unit] =
    channel.send(ChannelEvent.Read(frame.toWebSocketFrame))

  val stompServer: WebSocketApp[Any] =
    Handler.webSocket { channel =>
      Ref.make(Map.empty[String, String]).flatMap { subscriptions =>
        channel.receiveAll {
          case ChannelEvent.Read(frame: WebSocketFrame.Binary) =>
            frame.asStompFrame.flatMap { stomp =>
              stomp.command match {
                case StompCommand.Connect    =>
                  sendStomp(channel, StompFrame.connected(session = Some("session-1")))
                case StompCommand.Subscribe  =>
                  val destination = stomp.header("destination").getOrElse("")
                  val id          = stomp.header("id").getOrElse("")
                  subscriptions.update(_ + (destination -> id))
                case StompCommand.Send       =>
                  val destination = stomp.header("destination").getOrElse("")
                  subscriptions.get.flatMap { subs =>
                    ZIO.foreachDiscard(subs.get(destination)) { subscriptionId =>
                      Random.nextUUID.flatMap { messageId =>
                        sendStomp(
                          channel,
                          StompFrame.message(
                            destination = destination,
                            messageId = messageId.toString,
                            subscription = subscriptionId,
                            body = stomp.body.getOrElse(Chunk.empty),
                            contentType = stomp.header("content-type"),
                          ),
                        )
                      }
                    }
                  }
                case StompCommand.Disconnect =>
                  ZIO.foreachDiscard(stomp.header("receipt")) { receiptId =>
                    sendStomp(channel, StompFrame.receipt(receiptId))
                  }
                case _                       =>
                  ZIO.unit
              }
            }
          case _                                               =>
            ZIO.unit
        }
      }
    }

  val routes: Routes[Any, Response] =
    Routes(Method.GET / "stomp" -> handler(stompServer.toResponse))

  def stompClient(
    received: Promise[Nothing, StompFrame],
    disconnected: Promise[Nothing, Unit],
  ): WebSocketApp[Any] =
    Handler.webSocket { channel =>
      channel.receiveAll {
        case ChannelEvent.UserEventTriggered(ChannelEvent.UserEvent.HandshakeComplete) =>
          sendStomp(channel, connectFrame)
        case ChannelEvent.Read(frame: WebSocketFrame.Binary)                           =>
          frame.asStompFrame.flatMap { stomp =>
            stomp.command match {
              case StompCommand.Connected =>
                Console.printLine(s"connected, session ${stomp.header("session").getOrElse("none")}") *>
                  sendStomp(channel, subscribeFrame) *>
                  sendStomp(channel, sendFrame)
              case StompCommand.Message   =>
                received.succeed(stomp) *>
                  sendStomp(channel, StompFrame.disconnect(receipt = Some("disconnect-1")))
              case StompCommand.Receipt   =>
                disconnected.succeed(()) *> channel.shutdown
              case _                      =>
                ZIO.unit
            }
          }
        case _                                                                         =>
          ZIO.unit
      }
    }

  val conversation: ZIO[Server with Client, Throwable, Unit] =
    for {
      port         <- Server.install(routes)
      received     <- Promise.make[Nothing, StompFrame]
      disconnected <- Promise.make[Nothing, Unit]
      message      <- ZIO.scoped {
        stompClient(received, disconnected).connect(s"ws://localhost:$port/stomp") *>
          received.await <* disconnected.await
      }
      _            <- Console.printLine(s"received on ${message.header("destination").getOrElse("?")}")
      _            <- Console.printLine(s"subscription: ${message.header("subscription").getOrElse("?")}")
      _            <- Console.printLine(s"body: ${message.body.getOrElse(Chunk.empty).asString(Charsets.Utf8)}")
    } yield ()

  val run =
    conversation.provide(Server.defaultWith(_.onAnyOpenPort), Client.default)
}
