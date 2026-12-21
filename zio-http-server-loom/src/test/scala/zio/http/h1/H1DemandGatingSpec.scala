package zio.http.h1

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import zio._
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.ResultType._
import zio.http.h1.H1RawClientFixture._
import zio.http.h2.PeerInfo
import zio.http.{
  BindAddress,
  Connector,
  DefectHandler,
  Handler,
  Method,
  Protocol,
  Request,
  Response,
  Route,
  Routes,
  Status,
  handler,
}

/**
 * Demand-gated H1 reads.
 *
 * The trace cases drive the real [[H1Transport]] over a scripted socket stream
 * so every `input.read(_, _, len)` request is recorded: the request length is
 * the machine's inbound `demand` bounded by the adaptive buffer, the retention
 * room and the route's remaining body allowance. The live cases prove the same
 * contract over loopback sockets: a paused consumer stops socket progress,
 * prefetch still buffers small declared bodies before dispatch, and pipelining
 * stays aligned after a streamed body.
 */
object H1DemandGatingSpec extends ZIOSpecDefault {

  private val ascii = StandardCharsets.US_ASCII

  private def wire(text: String): Array[Byte] = text.getBytes(ascii)

  private val body100k: Array[Byte] = Array.fill[Byte](100000)(0x41.toByte)
  private val body200k: Array[Byte] = Array.fill[Byte](200000)(0x41.toByte)

  private val okRoute: Route[Any] =
    Route(
      RoutePattern(Method.GET, "/ok"),
      handler { (_: Request) => responseAsResult(Response.text("ok")) },
    )

  private def streamingConnector: Connector =
    Connector(
      bind = BindAddress.localhost(0),
      protocol = Protocol.H1C(),
      prefetchThresholdBytes = 0L,
    )

  private def prefetchConnector: Connector =
    Connector(
      bind = BindAddress.localhost(0),
      protocol = Protocol.H1C(),
      prefetchThresholdBytes = Connector.DefaultPrefetchThresholdBytes,
    )

  /**
   * Socket stand-in that exposes each byte segment as it becomes readable and
   * records every requested read length. A segment shorter than the request is
   * returned in full (a partial read, like an uncoalesced TCP segment); a
   * segment longer than the request is split across reads.
   */
  private final class ScriptedInputStream(segments: List[Array[Byte]]) extends InputStream {
    private val arrays = segments.toArray
    private val log    = new CopyOnWriteArrayList[(Int, Int)]
    private var index  = 0
    private var offset = 0

    def reads: List[(Int, Int)] = {
      val out = List.newBuilder[(Int, Int)]
      val it  = log.iterator()
      while (it.hasNext) out += it.next()
      out.result()
    }

    def positiveReads: List[(Int, Int)] = reads.filter(_._2 > 0)

    def requestLengths: List[Int] = positiveReads.map(_._1)

    override def read(): Int = {
      val one = new Array[Byte](1)
      val n   = read(one, 0, 1)
      if (n < 0) -1 else one(0) & 0xff
    }

    override def read(b: Array[Byte], off: Int, len: Int): Int =
      if (len <= 0) 0
      else if (index >= arrays.length) {
        log.add((len, -1))
        -1
      } else {
        val segment = arrays(index)
        val n       = math.min(len, segment.length - offset)
        java.lang.System.arraycopy(segment, offset, b, off, n)
        offset += n
        if (offset == segment.length) {
          index += 1
          offset = 0
        }
        log.add((len, n))
        n
      }
  }

  private def statusOf(raw: String): Int =
    raw.split("\r\n", 2)(0).split(" ", 3)(1).toInt

  private def serveDirect(
    transport: H1Transport[Any],
    input: InputStream,
  ): (ByteArrayOutputStream, String) = {
    val output = new ByteArrayOutputStream()
    transport.serveConnection(input, output, PeerInfo("127.0.0.1", None))
    (output, new String(output.toByteArray, StandardCharsets.ISO_8859_1))
  }

  private def directTransport(routes: Routes[Any], connector: Connector): H1Transport[Any] =
    new H1Transport[Any](routes, Context.empty, connector, DefectHandler.default)

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H1DemandGatingSpec")(
      suite("demand-sized reads on the transport")(
        test("a streaming consumer pulling one chunk at a time does not read ahead beyond demand") {
          ZIO.attemptBlocking {
            val firstByte = new CountDownLatch(1)
            val resume    = new CountDownLatch(1)
            val total     = new java.util.concurrent.atomic.AtomicLong(0L)
            val routes    = Routes(
              Route(
                RoutePattern(Method.POST, "/stream"),
                handler { (req: Request) =>
                  req.body.toStream.runForeach { _ =>
                    total.incrementAndGet()
                    if (firstByte.getCount > 0) {
                      firstByte.countDown()
                      resume.await(5, TimeUnit.SECONDS)
                    }
                  } match {
                    case Right(_)         => responseAsResult(Response.text(total.get().toString))
                    case Left(impossible) => throw impossible
                  }
                },
              ),
            )
            val head      =
              "POST /stream HTTP/1.1\r\nHost: x\r\nContent-Length: 100000\r\nConnection: close\r\n\r\n"
            val input     = new ScriptedInputStream(List(wire(head), body100k))
            val output    = new ByteArrayOutputStream()
            val transport = directTransport(routes, streamingConnector)
            val server    = new Thread(() => transport.serveConnection(input, output, PeerInfo("127.0.0.1", None)))
            server.setDaemon(true)
            server.start()
            val gotFirst  = firstByte.await(5, TimeUnit.SECONDS)
            val whileHeld = input.requestLengths
            resume.countDown()
            server.join(5000)
            (gotFirst, whileHeld, input.requestLengths, server.isAlive, total.get())
          }.map { case (gotFirst, whileHeld, allReads, alive, total) =>
            assertTrue(
              gotFirst,
              !alive,
              // header read is 1 KiB; the first paused body read is demand/buffer bounded at 1 KiB
              whileHeld == List(1024, 1024),
              // 1 KiB header, then 1 KiB, 2, 4, 8, 16, 32 KiB body reads, then the 35488-byte tail demand
              allReads == List(1024, 1024, 2048, 4096, 8192, 16384, 32768, 35488),
              allReads.drop(1).sum == 100000,
              allReads.drop(1).forall(_ <= 65536),
              total == 100000L,
            )
          }
        },
        test("a large chunked chunk streams in demand-capped slices") {
          ZIO.attemptBlocking {
            val total       = new java.util.concurrent.atomic.AtomicLong(0L)
            val routes      = Routes(
              Route(
                RoutePattern(Method.POST, "/chunked"),
                handler { (req: Request) =>
                  req.body.toStream.runForeach { _ => total.incrementAndGet() } match {
                    case Right(_)         => responseAsResult(Response.text(total.get().toString))
                    case Left(impossible) => throw impossible
                  }
                },
              ),
            )
            val head        =
              "POST /chunked HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
            val input       = new ScriptedInputStream(
              List(
                wire(head),
                wire("30d40\r\n"),
                body200k,
                wire("\r\n0\r\n\r\n"),
              ),
            )
            val (_, output) = serveDirect(directTransport(routes, streamingConnector), input)
            (input.requestLengths, total.get(), statusOf(output))
          }.map { case (allReads, total, status) =>
            assertTrue(
              status == 200,
              total == 200000L,
              allReads == List(1024, 1024, 1024, 2048, 4096, 8192, 16384, 32768, 65536, 65536, 4416, 65536),
              allReads.drop(2).forall(_ <= 65536),
            )
          }
        },
        test("a per-route body limit caps wire reads at the remaining allowance") {
          ZIO.attemptBlocking {
            val routes      = Routes(
              Route(
                RoutePattern(Method.POST, "/limited"),
                handler { (_: Request) => responseAsResult(Response.text("ignored")) },
              ).bodyLimit(8L),
            )
            val head        =
              "POST /limited HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
            val input       = new ScriptedInputStream(
              List(
                wire(head),
                wire("400\r\n") ++ Array.fill[Byte](1024)(0x41.toByte),
              ),
            )
            val (_, output) = serveDirect(directTransport(routes, streamingConnector), input)
            (input.requestLengths, statusOf(output))
          }.map { case (allReads, status) =>
            assertTrue(
              status == 413,
              // 1 KiB header read, then 8 bytes (the route allowance), 5 remaining body bytes, 1 crossing byte
              allReads == List(1024, 8, 5, 1),
            )
          }
        },
        test("prefetch still reads a small declared body eagerly within its demand") {
          ZIO.attemptBlocking {
            val readsAtDispatch = new AtomicInteger(-1)
            val seen            = new java.util.concurrent.atomic.AtomicReference("")
            val input           = new ScriptedInputStream(
              List(
                wire("POST /prefetched HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\nConnection: close\r\n\r\n"),
                Array.fill[Byte](12)(0x42.toByte),
              ),
            )
            val routes          = Routes(
              Route(
                RoutePattern(Method.POST, "/prefetched"),
                handler { (req: Request) =>
                  readsAtDispatch.set(input.positiveReads.size)
                  val length = req.body.toChunk.length
                  seen.set(s"${req.body.length.toOption.getOrElse(-1)}:$length")
                  responseAsResult(Response.text(seen.get()))
                },
              ),
            )
            val (_, output)     = serveDirect(directTransport(routes, prefetchConnector), input)
            (input.requestLengths, readsAtDispatch.get(), seen.get(), statusOf(output))
          }.map { case (allReads, atDispatch, seen, status) =>
            assertTrue(
              status == 200,
              seen == "12:12",
              allReads == List(1024, 12),
              atDispatch == 2,
            )
          }
        },
        test("pipelined requests after a streamed body keep their pairing") {
          ZIO.attemptBlocking {
            val countRoute  = Route(
              RoutePattern(Method.POST, "/count"),
              handler { (req: Request) =>
                var total = 0L
                req.body.toStream.runForeach { _ => total += 1L } match {
                  case Right(_)         => responseAsResult(Response.text(total.toString))
                  case Left(impossible) => throw impossible
                }
              },
            )
            val input       = new ScriptedInputStream(
              List(
                wire("POST /count HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\n"),
                wire("hello"),
                wire("GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"),
              ),
            )
            val (_, output) = serveDirect(directTransport(Routes(countRoute, okRoute), streamingConnector), input)
            (input.requestLengths, output)
          }.map { case (allReads, output) =>
            assertTrue(
              output.contains("HTTP/1.1 200 OK\r\n") && output.contains("\r\n\r\n5") && output.endsWith("ok"),
              allReads == List(1024, 5, 1024),
            )
          }
        },
      ),
      suite("live wire behavior")(
        test("a slow consumer parks the connection and resumes without losing a byte") {
          val first         = new CountDownLatch(1)
          val resume        = new CountDownLatch(1)
          val total         = new java.util.concurrent.atomic.AtomicLong(0L)
          val routes        = Routes(
            Route(
              RoutePattern(Method.POST, "/slow"),
              handler { (req: Request) =>
                var paused = false
                req.body.toStream.runForeach { _ =>
                  total.incrementAndGet()
                  if (!paused) {
                    paused = true
                    first.countDown()
                    resume.await(10, TimeUnit.SECONDS)
                  }
                } match {
                  case Right(_)         => responseAsResult(Response.text(total.get().toString))
                  case Left(impossible) => throw impossible
                }
              },
            ),
            okRoute,
          )
          val bodyBytes     = 16L * 1024L * 1024L
          val slowConnector =
            streamingConnector.copy(maxRequestBodySize = 32L * 1024L * 1024L)
          withH1Server(routes, slowConnector) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                client.socket.setSoTimeout(30000)
                val out            = client.socket.getOutputStream
                val writerDone     = new CountDownLatch(1)
                val writer         = new Thread(
                  () => {
                    out.write(wire("POST /slow HTTP/1.1\r\nHost: x\r\nContent-Length: " + bodyBytes + "\r\n\r\n"))
                    val chunk = Array.fill[Byte](65536)(0x43.toByte)
                    var left  = bodyBytes
                    while (left > 0L) {
                      val n = math.min(left, chunk.length.toLong).toInt
                      out.write(chunk, 0, n)
                      left -= n.toLong
                    }
                    out.flush()
                    writerDone.countDown()
                  },
                  "h1-demand-writer",
                )
                writer.setDaemon(true)
                writer.start()
                val sawFirst       = first.await(10, TimeUnit.SECONDS)
                // While the handler is parked the writer cannot complete: the
                // engine stops reading and the kernel buffers fill.
                val stillWriting   = !writerDone.await(400, TimeUnit.MILLISECONDS)
                resume.countDown()
                val writerFinished = writerDone.await(15, TimeUnit.SECONDS)
                writer.join(5000)
                val response       = client.readResponse()
                out.write(wire("GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"))
                out.flush()
                val next           = client.readResponse()
                (
                  sawFirst,
                  stillWriting,
                  writerFinished,
                  response.status,
                  response.bodyText,
                  total.get(),
                  next.status,
                  next.bodyText,
                )
              } finally client.close()
            }.map { case (sawFirst, stillWriting, writerFinished, status, body, counted, nextStatus, nextBody) =>
              assertTrue(
                sawFirst,
                stillWriting,
                writerFinished,
                status == 200,
                body == bodyBytes.toString,
                counted == bodyBytes,
                nextStatus == 200,
                nextBody == "ok",
              )
            }
          }
        } @@ TestAspect.timeout(30.seconds),
        test("prefetch still buffers a small declared body before the handler starts") {
          val started = new CountDownLatch(1)
          val routes  = Routes(
            Route(
              RoutePattern(Method.POST, "/prefetched"),
              handler { (req: Request) =>
                started.countDown()
                responseAsResult(Response.text(s"${req.body.length.toOption.getOrElse(-1)}:${req.body.toChunk.length}"))
              },
            ),
          )
          withH1Server(routes, prefetchConnector) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                client.sendRaw("POST /prefetched HTTP/1.1\r\nHost: x\r\nContent-Length: 12\r\n\r\n")
                client.sendRaw(Array.fill[Byte](6)(0x44.toByte))
                val dispatchedEarly = started.await(300, TimeUnit.MILLISECONDS)
                client.sendRaw(Array.fill[Byte](6)(0x45.toByte))
                val response        = client.readResponse()
                assertTrue(!dispatchedEarly, response.status == 200, response.bodyText == "12:12")
              } finally client.close()
            }
          }
        },
        test("pipelined requests after a streamed body stay aligned on the live wire") {
          val countRoute = Route(
            RoutePattern(Method.POST, "/count"),
            handler { (req: Request) =>
              var total = 0L
              req.body.toStream.runForeach { _ => total += 1L } match {
                case Right(_)         => responseAsResult(Response.text(total.toString))
                case Left(impossible) => throw impossible
              }
            },
          )
          withH1Server(Routes(countRoute, okRoute), streamingConnector) { port =>
            ZIO.attemptBlocking {
              val client = new RawH1Client(port)
              try {
                client.sendRaw(
                  "POST /count HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello" +
                    "GET /ok HTTP/1.1\r\nHost: x\r\n\r\n" +
                    "POST /count HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nabcde\r\n0\r\n\r\n",
                )
                val first  = client.readResponse()
                val second = client.readResponse()
                val third  = client.readResponse()
                assertTrue(
                  first.status == 200,
                  first.bodyText == "5",
                  second.status == 200,
                  second.bodyText == "ok",
                  third.status == 200,
                  third.bodyText == "5",
                )
              } finally client.close()
            }
          }
        },
      ),
    ) @@ sequential
}
