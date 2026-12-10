package zio.http.h1

import java.io.IOException

import zio._
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.{Handler, Method, Request, Response, Route, Routes, Status, handler}

/**
 * The terminal status of a malformed message must come from *that* message.
 *
 * `H1Transport.applyTerminalOut` used to read the status from the sink's last
 * non-abort effects. That coupled a codec-syntax failure (which has no machine
 * event) to whatever the previous message left behind. The transport now uses
 * the sink's current failure and falls back to the codec error, so a bare-LF
 * request line after a legal `Expect` request is a 400 - never a stale 417 or
 * 413 - and the connection still closes.
 *
 * The pipelined pair is deliberately written in one syscall: the decoder emits
 * the first request's head/body events, then fails on the second request line,
 * which is exactly the path where stale sink effects used to be consulted.
 */
object H1TerminalStatusIsolationSpec extends ZIOSpecDefault {

  private val RoutesUnderTest: Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.POST, "/echo"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = request.body))
        },
      ),
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1TerminalStatusIsolationSpec")(
      test("a bare-LF request line after a legal Expect request answers 400 and closes") {
        H1RawClientFixture.withH1Server(RoutesUnderTest) { port =>
          ZIO.attemptBlocking {
            val client = new H1RawClientFixture.RawH1Client(port)
            try {
              // Request 1 is legal and already carries its body; request 2 has
              // a bare-LF request line, so it fails in the codec, not the
              // machine. Its status must be 400 from that codec error.
              val legal  =
                "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\nhello"
              val broken = "GET / HTTP/1.1\nHost: 127.0.0.1\r\n\r\n"
              client.sendRaw(legal + broken)

              val terminal =
                try client.readResponse()
                catch { case _: java.io.EOFException => null }
              val eof      =
                try client.readByte() == -1
                catch { case _: IOException => true }

              println(
                s"[H1TerminalStatusIsolationSpec] terminal=${if (terminal == null) "eof" else terminal.status.toString} " +
                  s"connection=${terminal.header("connection")} eof=$eof",
              )
              assertTrue(
                terminal != null,
                terminal.status == 400,
                terminal.header("connection").exists(_.equalsIgnoreCase("close")),
                eof,
              )
            } finally client.close()
          }
        }
      },
    ) @@ sequential
}
