/*
 * Copyright 2021 - 2023 Sporta Technologies PVT LTD & the ZIO HTTP contributors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package zio.http.h1

import java.util.concurrent.atomic.AtomicInteger

import zio._
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h1.H1RawClientFixture._
import zio.http.{BindAddress, Body, Connector, Method, Protocol, Request, Response, Route, Routes, Status, handler}

/**
 * Head-first dispatch over real sockets: routing happens from the request head,
 * a rejection consumes exactly the declared body and keeps the connection in
 * sync, and the interim `100 Continue` is an event the driver applies in wire
 * order.
 */
object H1HeadFirstDispatchSpec extends ZIOSpecDefault {

  private val counter = new AtomicInteger(0)

  private val routes: Routes[Any] = Routes(
    Route(
      RoutePattern.GET,
      handler { (_: Request) =>
        counter.incrementAndGet()
        responseAsResult(Response(status = Status.Ok, body = Body.fromString("ok")))
      },
    ),
    Route(
      RoutePattern(Method.POST, "/echo"),
      handler { (req: Request) =>
        counter.incrementAndGet()
        responseAsResult(Response(status = Status.Ok, body = req.body))
      },
    ),
  )

  private def smallBodyConnector: Connector =
    Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C(), maxRequestBodySize = 8L)

  /** Reads one interim response head (status line + headers + blank line). */
  private def readInterimHead(client: RawH1Client): String = {
    val buf  = new StringBuilder
    var done = false
    while (!done) {
      val b = client.readByte()
      if (b < 0) done = true
      else {
        buf.append(b.toChar)
        done = buf.length >= 4 &&
          buf.charAt(buf.length - 4) == '\r' && buf.charAt(buf.length - 3) == '\n' &&
          buf.charAt(buf.length - 2) == '\r' && buf.charAt(buf.length - 1) == '\n'
      }
    }
    buf.toString
  }

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1HeadFirstDispatchSpec")(
      test("a 404 with a fixed body discards it and serves the next keep-alive request") {
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              counter.set(0)
              client.sendRaw(
                "POST /missing HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 5\r\n\r\nhello" +
                  "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
              )
              val notFound = client.readResponse()
              val followUp = client.readResponse()
              assertTrue(
                notFound.status == 404,
                followUp.status == 200,
                followUp.bodyText == "ok",
                counter.get() == 1,
              )
            } finally client.close()
          }
        }
      },
      test("a 404 with a chunked body discards it and serves the next keep-alive request") {
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              counter.set(0)
              client.sendRaw(
                "POST /missing HTTP/1.1\r\nHost: 127.0.0.1\r\nTransfer-Encoding: chunked\r\n\r\n" +
                  "5\r\nhello\r\n0\r\n\r\n" +
                  "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n",
              )
              val notFound = client.readResponse()
              val followUp = client.readResponse()
              assertTrue(
                notFound.status == 404,
                followUp.status == 200,
                followUp.bodyText == "ok",
                counter.get() == 1,
              )
            } finally client.close()
          }
        }
      },
      test("Expect 100-continue is sent before the body arrives") {
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              counter.set(0)
              client.sendRaw(
                "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\n",
              )
              val interim  = readInterimHead(client)
              client.sendRaw("hello")
              val response = client.readResponse()
              assertTrue(
                interim == "HTTP/1.1 100 Continue\r\n\r\n",
                response.status == 200,
                response.bodyText == "hello",
                counter.get() == 1,
              )
            } finally client.close()
          }
        }
      },
      test("pipelined Expect requests interleave each interim before its final response") {
        withH1Server(routes) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              counter.set(0)
              val one      =
                "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\nhello"
              client.sendRaw(one + one)
              val interim1 = readInterimHead(client)
              val first    = client.readResponse()
              val interim2 = readInterimHead(client)
              val second   = client.readResponse()
              assertTrue(
                interim1 == "HTTP/1.1 100 Continue\r\n\r\n",
                first.bodyText == "hello",
                interim2 == "HTTP/1.1 100 Continue\r\n\r\n",
                second.bodyText == "hello",
                counter.get() == 2,
              )
            } finally client.close()
          }
        }
      },
      test("an oversize Expect body is rejected without an interim 100 and without reading it") {
        withH1Server(routes, smallBodyConnector) { port =>
          ZIO.attemptBlocking {
            val client = new RawH1Client(port)
            try {
              counter.set(0)
              // Head only: the engine must answer 413 and close without
              // inviting the 100-byte body it would never read.
              client.sendRaw(
                "POST /echo HTTP/1.1\r\nHost: 127.0.0.1\r\nExpect: 100-continue\r\nContent-Length: 100\r\n\r\n",
              )
              val response = client.readResponse()
              val eof      = client.readByte()
              assertTrue(response.status == 413, eof == -1, counter.get() == 0)
            } finally client.close()
          }
        }
      },
    ) @@ sequential
}
