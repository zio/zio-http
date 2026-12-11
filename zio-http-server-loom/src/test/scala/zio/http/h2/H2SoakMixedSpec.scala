package zio.http.h2

import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong}

import zio._
import zio.blocks.chunk.Chunk
import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.test.TestAspect.sequential
import zio.test._

import zio.http.h1.H1RawClientFixture.RawH1Client
import zio.http.h2.SlicedH2Client._
import zio.http.ResultType._
import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
  DefectHandler,
  Handler,
  LoomServer,
  Method,
  Protocol,
  Request,
  Response,
  Route,
  Routes,
  ServerHandle,
  Status,
  handler,
}

/**
 * Mixed H1/H2 soak, gated behind `H2_SOAK_MINUTES`.
 *
 * One process, one H2 connection carrying rounds of 8 concurrent 1 MiB uploads,
 * periodic aborted uploads (RST mid-body), a continuous H1 GET/POST load on a
 * second listener, then a 2 GiB sequential cumulative run. Every round records
 * DATA/WU frame counts, elapsed time and old-gen usage so the log is a
 * timeline, not just a pass/fail.
 *
 * Run:
 * {{{
 * H2_SOAK_MINUTES=10 ./mill 'serverLoom.jvm[3.9.0].test.testOnly' \
 *   'zio.http.h2.H2SoakMixedSpec'
 * }}}
 */
object H2SoakMixedSpec extends ZIOSpecDefault {

  private val MiB = 1024 * 1024

  private val H1Routes: Routes[Any] =
    Routes(
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
      Route(
        RoutePattern(Method.POST, "/fixed"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
    )

  private val H2Routes: Routes[Any] =
    Routes(
      Route(RoutePattern.GET, Handler.succeed(Response.ok)),
      Route(
        RoutePattern(Method.POST, "/count"),
        handler { (request: Request) =>
          responseAsResult(Response(status = Status.Ok, body = Body.fromString(request.body.toChunk.length.toString)))
        },
      ),
    )

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2SoakMixedSpec")(
      test("mixed H1/H2 soak with aborted uploads and a 2 GiB cumulative run") {
        soaky()
      } @@ TestAspect.timeout(45.minutes)
        @@ sequential
        @@ (if (java.lang.System.getenv("H2_SOAK_MINUTES") != null) TestAspect.identity else TestAspect.ignore),
    )

  private def soaky(): ZIO[Scope, Throwable, TestResult] =
    ZIO.attemptBlocking {
      val minutes           = Option(java.lang.System.getenv("H2_SOAK_MINUTES")).flatMap(_.toIntOption).getOrElse(10)
      val cumulativeUploads =
        Option(java.lang.System.getenv("H2_SOAK_UPLOADS")).flatMap(_.toIntOption).getOrElse(2048)
      val deadline          = java.lang.System.currentTimeMillis() + minutes.toLong * 60000L

      val h1     = LoomServer(
        Connector(bind = BindAddress.localhost(0), protocol = Protocol.H1C()),
      ).serve(H1Routes, Context.empty)
      val h2     = ServerHandle.live(
        List(
          new H2Transport(H2Routes, Context.empty, Connector(bind = BindAddress.localhost(0)), DefectHandler.default)
            .start(),
        ),
      )
      val h1Port = portOf(h1.bindings.head.address)
      val h2Port = portOf(h2.bindings.head.address)

      val h1Running  = new AtomicBoolean(true)
      val h1Requests = new AtomicLong(0L)
      val h1Errors   = new AtomicLong(0L)
      val h1Threads  = (1 to 2).map { worker =>
        Thread
          .ofVirtual()
          .start(() => {
            val client = new RawH1Client(h1Port)
            val body   = "x" * 1024
            try
              while (h1Running.get()) {
                client.sendRaw("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                val get  = client.readResponse()
                if (get.status != 200) h1Errors.incrementAndGet()
                client.sendRaw(
                  "POST /fixed HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " + body.length + "\r\n\r\n" + body,
                )
                val post = client.readResponse()
                if (post.status != 200 || post.bodyText != "1024") h1Errors.incrementAndGet()
                h1Requests.incrementAndGet()
              }
            catch { case _: Throwable => h1Errors.incrementAndGet() }
            finally client.close()
          })
      }

      val h2Client   = new SlicedH2Client(h2Port, sliceBytes = 16384)
      val body       = Array.fill[Byte](MiB)(0x44.toByte)
      var nextStream = 1

      var round          = 0
      var totalUploads   = 0L
      var totalBody      = 0L
      var totalData      = 0L
      var totalWu        = 0L
      var aborted        = 0
      var unexpected     = List.empty[String]
      var minRatio       = Double.MaxValue
      var maxRatio       = 0.0
      var oldGenBaseline = oldGenUsed()
      var oldGenMax      = oldGenBaseline

      try {
        while (java.lang.System.currentTimeMillis() < deadline) {
          val started = java.lang.System.nanoTime()
          val streams = (0 until 8).map(offset => nextStream + 2 * offset).toList
          nextStream += 16
          val before  = h2Client.events.length
          val outs    = h2Client.uploadMany("/count", body, streams)
          val elapsed = (java.lang.System.nanoTime() - started) / 1000000L
          val events  = h2Client.events.drop(before)
          val data    = events.count(_.isInstanceOf[DataSent])
          val wu      = events.count(_.isInstanceOf[WindowUpdateFrame])
          val ratio   = if (data == 0) 0.0 else wu.toDouble / data.toDouble
          if (ratio > 0.0) {
            minRatio = math.min(minRatio, ratio)
            maxRatio = math.max(maxRatio, ratio)
          }
          if (!outs.values.forall(o => o.completed && o.status == 200 && o.bodyText == MiB.toString))
            unexpected ::= s"round $round upload outcome ${outs.values.map(o => (o.status, o.completed))}"
          if (h2Client.resets.nonEmpty) unexpected ::= s"round $round resets ${h2Client.resets}"
          if (h2Client.goAway.nonEmpty) unexpected ::= s"round $round goAway ${h2Client.goAway}"
          totalUploads += streams.length
          totalBody += body.length.toLong * streams.length
          totalData += data
          totalWu += wu

          // Periodic aborted upload: HEADERS + DATA, then RST mid-body on its
          // own connection. The server must drop the tail without GOAWAY.
          if (round % 5 == 0) {
            val abort = new H2RawWindowClient(h2Port)
            try {
              abort.sendUncheckedHeaders("POST", "/count", streamId = 1, endStream = false)
              abort.sendUnchecked(H2Frame.Data(1, Chunk.fill(4096)(0x55.toByte), endStream = false))
              abort.sendUnchecked(H2Frame.RstStream(1, H2Error.Code.CANCEL))
              abort.sendUnchecked(H2Frame.Data(1, Chunk.fill(4096)(0x55.toByte), endStream = false))
              abort.readUntilQuiet(100)
              if (abort.goAway.nonEmpty) unexpected ::= s"round $round abort goAway ${abort.goAway}"
              aborted += 1
            } finally abort.close()
          }

          if (round % 10 == 0) {
            oldGenMax = math.max(oldGenMax, oldGenUsed())
            println(
              s"[H2SoakMixedSpec] t=${(deadline - java.lang.System.currentTimeMillis()) / 1000}s " +
                s"round=$round uploads=$totalUploads bodyBytes=$totalBody dataFrames=$data wuFrames=$wu " +
                s"ratio=${f"$ratio%.3f"} elapsedMs=$elapsed h1Requests=${h1Requests.get()} " +
                s"h1Errors=${h1Errors.get()} aborts=$aborted oldGenDelta=${oldGenMax - oldGenBaseline} " +
                s"unexpected=${unexpected.size}",
            )
          }
          round += 1
        }

        h1Running.set(false)
        h1Threads.foreach(_.join(5000L))

        // 2 GiB cumulative credit on one connection.
        val cumulative        = new SlicedH2Client(h2Port, sliceBytes = 16384)
        var index             = 0
        var streamId          = 1
        var cumulativeWus     = 0
        val cumulativeStarted = java.lang.System.nanoTime()
        try
          while (index < cumulativeUploads) {
            val outcome = cumulative.upload("/count", body, streamId)
            if (!outcome.completed || outcome.status != 200 || outcome.bodyText != MiB.toString)
              unexpected ::= s"cumulative stream $streamId status=${outcome.status} completed=${outcome.completed}"
            cumulativeWus += cumulative.windowUpdatesFor(streamId).length
            streamId += 2
            index += 1
          }
        finally cumulative.close()
        val cumulativeMs      = (java.lang.System.nanoTime() - cumulativeStarted) / 1000000L
        val cumulativeData    = cumulativeDataFrames(cumulative)
        oldGenMax = math.max(oldGenMax, oldGenUsed())

        println(
          s"[H2SoakMixedSpec] FINAL mixedRounds=$round uploads=$totalUploads bodyBytes=$totalBody " +
            s"dataFrames=$totalData wuFrames=$totalWu ratioRange=${f"$minRatio%.3f"}..${f"$maxRatio%.3f"} " +
            s"h1Requests=${h1Requests.get()} h1Errors=${h1Errors.get()} aborts=$aborted " +
            s"oldGenDelta=${oldGenMax - oldGenBaseline} unexpected=${unexpected.take(5)} " +
            s"cumulativeBytes=${cumulativeUploads.toLong * MiB} cumulativeWuFrames=$cumulativeWus " +
            s"cumulativeDataFrames=$cumulativeData cumulativeMs=$cumulativeMs",
        )

        assertTrue(
          unexpected.isEmpty,
          h1Errors.get() == 0L,
          h1Requests.get() > 0L,
          totalData > 0L,
          totalWu > 0L,
          // WU frames amortise at half a window; the ratio stays around one WU
          // per two DATA frames and never trends into a flood.
          minRatio >= 0.25,
          maxRatio <= 2.0,
          oldGenMax - oldGenBaseline < 256L * 1024L * 1024L,
        )
      } finally {
        h1Running.set(false)
        h2Client.close()
        try h2.shutdownAndWait()
        catch { case _: Throwable => () }
        try h1.shutdownAndWait()
        catch { case _: Throwable => () }
      }
    }

  private def cumulativeDataFrames(client: SlicedH2Client): Int = client.dataFramesSent

  private def oldGenUsed(): Long = {
    var used = 0L
    val it   = java.lang.management.ManagementFactory.getMemoryPoolMXBeans.iterator()
    while (it.hasNext) {
      val pool = it.next()
      val name = pool.getName
      if (
        pool.getType == java.lang.management.MemoryType.HEAP &&
        (name.contains("Old") || name.contains("Tenured"))
      ) used += pool.getUsage.getUsed
    }
    used
  }

  private def portOf(address: BoundAddress): Int =
    address match {
      case BoundAddress.Tcp(_, port) => port
      case other                     => throw new AssertionError("Expected TCP binding: " + other)
    }
}
