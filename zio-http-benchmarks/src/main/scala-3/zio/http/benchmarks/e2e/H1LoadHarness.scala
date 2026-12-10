/*
 * Copyright 2026 the ZIO HTTP contributors.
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

package zio.http.benchmarks.e2e

import java.io.EOFException
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Locale
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicLong

import zio.blocks.context.Context
import zio.blocks.endpoint.RoutePattern
import zio.blocks.streams.Stream

import zio.http.ResultType.responseAsResult
import zio.http.{
  BindAddress,
  Body,
  BoundAddress,
  Connector,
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
 * End-to-end loopback load harness for the real Loom H1 engine.
 *
 * The component benchmarks in this module time one codec step at a time. This
 * harness instead stands up an actual [[LoomServer]] with a cleartext
 * `Protocol.H1C` connector, opens one blocking TCP socket per worker thread and
 * keeps it alive, then measures complete request/response round trips:
 *
 *   - `get-small` – keep-alive `GET /small` with a fixed two-byte body
 *   - `post-fixed` – `POST /fixed` with a fixed `Content-Length` request body
 *   - `get-chunked` – `GET /stream` answered with `Transfer-Encoding: chunked`
 *   - `pipelined-pair` – two `GET /small` requests written in one syscall
 *   - `not-found-discard` – `POST /missing` with a body the engine discards
 *     after rejecting the unknown route
 *
 * Timing is deliberately naive and honest: the clock starts immediately before
 * the first request byte is written and stops only after the last response byte
 * (including a chunked terminator) has been parsed. Socket setup, connection
 * establishment and warmup requests happen before the clock starts and are
 * never counted. For `pipelined-pair` one sample covers both responses, so the
 * reported percentiles are per pair while throughput counts both requests.
 *
 * Standing caveats are printed with the table: traffic never leaves the
 * loopback interface, the client workers and the server share one JVM and one
 * CPU, and latency includes the client-side parser. GC pauses are sampled from
 * the JVM's collector beans; a scenario whose collectors were paused for ten
 * percent or more of the measured wall time is flagged as possibly
 * GC-dominated. Allocation is read from `ThreadMXBean.getThreadAllocatedBytes`
 * when the JVM exposes it (all live platform threads, not just the workers).
 *
 * Run it with:
 * {{{
 * ./mill 'benchmarks.jvm[3.9.0].runMain' zio.http.benchmarks.e2e.H1LoadHarness \
 *   --scenario get-small --connections 32 --requests 20000
 * }}}
 */
object H1LoadHarness {

  // ---------------------------------------------------------------------------
  // Scenarios and configuration
  // ---------------------------------------------------------------------------

  sealed abstract class Scenario(
    val id: String,
    val tableLabel: String,
    val requestsPerSample: Int,
    val expectedStatus: Int,
  )

  object Scenario {
    case object GetSmall        extends Scenario("get-small", "GET small keep-alive", 1, 200)
    case object PostFixed       extends Scenario("post-fixed", "POST fixed body", 1, 200)
    case object GetChunked      extends Scenario("get-chunked", "GET chunked stream", 1, 200)
    case object PipelinedPair   extends Scenario("pipelined-pair", "pipelined GET pair", 2, 200)
    case object NotFoundDiscard extends Scenario("not-found-discard", "POST 404 + discard", 1, 404)

    val all: List[Scenario] = List(GetSmall, PostFixed, GetChunked, PipelinedPair, NotFoundDiscard)

    def parse(value: String): Option[List[Scenario]] =
      value match {
        case "all" => Some(all)
        case other => all.find(_.id == other).map(List(_))
      }
  }

  final case class HarnessConfig(
    scenarios: List[Scenario] = List(Scenario.GetSmall),
    connections: Int = 32,
    requests: Long = 32000L,
    durationSeconds: Double = 0.0,
    payloadBytes: Int = 1024,
    warmupRequests: Long = 1000L,
    serverPort: Int = 0,
    jsonPath: Option[Path] = None,
  ) {

    /**
     * A non-empty duration wins over `requests`; both are validated either way.
     */
    def validate: Either[String, HarnessConfig] =
      if (scenarios.isEmpty) Left("at least one scenario is required")
      else if (connections <= 0) Left("--connections must be positive")
      else if (requests <= 0) Left("--requests must be positive")
      else if (durationSeconds < 0.0) Left("--duration must not be negative")
      else if (payloadBytes < 0 || payloadBytes > 1024 * 1024) Left("--payload must be between 0 and 1048576")
      else if (warmupRequests < 0) Left("--warmup must not be negative")
      else if (serverPort < 0 || serverPort > 65535) Left("--port must be between 0 and 65535")
      else Right(this)
  }

  object HarnessConfig {

    val usage: String =
      """Usage: H1LoadHarness [options]
        |
        |  --scenario <id>    get-small | post-fixed | get-chunked | pipelined-pair |
        |                     not-found-discard | all   (repeatable, default: get-small)
        |  --connections <n>  worker threads / keep-alive sockets (default: 32)
        |  --requests <n>     total HTTP requests; rounded to whole samples (default: 32000)
        |  --duration <secs>  time-boxed run; overrides --requests when > 0
        |  --payload <bytes>  request/response payload size (default: 1024)
        |  --warmup <n>       unmeasured warmup requests, distributed over connections (default: 1000)
        |  --port <n>         server port; 0 picks an ephemeral port (default: 0)
        |  --json <path>      also write the report as JSON
        |  --help             print this message
        |""".stripMargin

    def parse(args: Array[String]): Either[String, HarnessConfig] = {
      var config    = HarnessConfig(scenarios = Nil)
      var collected = List.empty[Scenario]
      var index     = 0
      var failure   = Option.empty[String]
      while (index < args.length && failure.isEmpty) {
        val flag                  = args(index)
        def value: Option[String] =
          if (index + 1 < args.length) Some(args(index + 1))
          else {
            failure = Some("missing value for " + flag)
            None
          }
        flag match {
          case "--scenario"    =>
            value match {
              case Some(raw) =>
                Scenario.parse(raw) match {
                  case Some(parsed) => collected = collected ++ parsed
                  case None         => failure = Some("unknown scenario: " + raw)
                }
              case None      => ()
            }
            index += 2
          case "--connections" =>
            value.foreach(raw => config = config.copy(connections = raw.toIntOption.getOrElse(-1)))
            index += 2
          case "--requests"    =>
            value.foreach(raw => config = config.copy(requests = raw.toLongOption.getOrElse(-1L)))
            index += 2
          case "--duration"    =>
            value.foreach(raw => config = config.copy(durationSeconds = raw.toDoubleOption.getOrElse(-1.0)))
            index += 2
          case "--payload"     =>
            value.foreach(raw => config = config.copy(payloadBytes = raw.toIntOption.getOrElse(-1)))
            index += 2
          case "--warmup"      =>
            value.foreach(raw => config = config.copy(warmupRequests = raw.toLongOption.getOrElse(-1L)))
            index += 2
          case "--port"        =>
            value.foreach(raw => config = config.copy(serverPort = raw.toIntOption.getOrElse(-1)))
            index += 2
          case "--json"        =>
            value.foreach(raw => config = config.copy(jsonPath = Some(Path.of(raw))))
            index += 2
          case "--help"        =>
            failure = Some(usage)
            index += 1
          case other           =>
            failure = Some("unknown option: " + other)
            index += 1
        }
      }
      failure match {
        case Some(message) => Left(message)
        case None          =>
          val scenarios = if (collected.isEmpty) List(Scenario.GetSmall) else collected.distinct
          Right(config.copy(scenarios = scenarios))
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Report model
  // ---------------------------------------------------------------------------

  final case class Percentiles(p50Nanos: Long, p90Nanos: Long, p99Nanos: Long, p999Nanos: Long)

  object Percentiles {
    val empty: Percentiles = Percentiles(0L, 0L, 0L, 0L)

    /** Nearest-rank percentiles over an already sorted array. */
    def fromSorted(sorted: Array[Long]): Percentiles =
      if (sorted.isEmpty) empty
      else
        Percentiles(
          percentile(sorted, 0.50),
          percentile(sorted, 0.90),
          percentile(sorted, 0.99),
          percentile(sorted, 0.999),
        )

    def percentile(sorted: Array[Long], q: Double): Long = {
      require(sorted.nonEmpty, "percentile of an empty sample set")
      require(q > 0.0 && q <= 1.0, "percentile must be in (0, 1]")
      val rank = math.ceil(q * sorted.length).toInt
      val idx  = math.max(0, math.min(sorted.length - 1, rank - 1))
      sorted(idx)
    }
  }

  final case class ScenarioResult(
    scenario: Scenario,
    connections: Int,
    requests: Long,
    errors: Long,
    wallNanos: Long,
    percentiles: Percentiles,
    allocatedBytes: Option[Long],
    gcCount: Long,
    gcTimeMs: Long,
    errorSamples: List[String],
  ) {

    def requestsPerSecond: Double =
      if (wallNanos <= 0L) 0.0 else requests.toDouble * 1e9 / wallNanos.toDouble

    def allocationPerRequest: Option[Double] =
      allocatedBytes.map(bytes => if (requests == 0L) 0.0 else bytes.toDouble / requests.toDouble)

    def gcPauseShare: Double =
      if (wallNanos <= 0L) 0.0 else gcTimeMs.toDouble * 1e6 / wallNanos.toDouble

    def warnings: List[String] = {
      val gcWarning    =
        if (gcPauseShare >= 0.10)
          List(
            f"GC collectors paused for ${gcPauseShare * 100.0}%.1f%% of wall time; p99 may be GC-dominated",
          )
        else Nil
      val tailWarning  =
        if (percentiles.p50Nanos > 0L && percentiles.p999Nanos >= percentiles.p50Nanos * 20L)
          List(
            f"p999/p50 ratio is ${percentiles.p999Nanos.toDouble / percentiles.p50Nanos.toDouble}%.1f; heavy tail",
          )
        else Nil
      val errorWarning =
        if (errors > 0L) List(s"$errors request(s) failed; see error samples") else Nil
      // Loopback + a response split over several writes + a peer that only ACKs
      // on its 40ms timer makes Nagle hold later segments. Flag the tell-tale
      // band instead of silently reporting kernel timer latency as engine cost.
      val delayedAck   =
        if (percentiles.p50Nanos >= 35000000L && percentiles.p50Nanos <= 45000000L)
          List(
            "p50 sits on Linux's 40ms delayed-ACK timer; the response is written in several TCP segments, " +
              "so Nagle/delayed-ACK likely dominates this scenario",
          )
        else Nil
      gcWarning ++ tailWarning ++ errorWarning ++ delayedAck
    }
  }

  final case class LoadReport(config: HarnessConfig, results: List[ScenarioResult]) {

    def totalErrors: Long = results.map(_.errors).sum

    val caveats: List[String] = List(
      "loopback TCP only: no NIC, no kernel bypass, no external load generator",
      "client workers and server share one JVM and one set of CPUs",
      "latency includes client-side response parsing and syscall time",
      "percentiles are per sample; pipelined-pair samples cover two requests",
      "scenarios run sequentially in one invocation, so later scenarios also benefit from earlier JIT warmup",
    )

    def renderTable: String = {
      val out = new StringBuilder
      out.append("# zio-http H1 loopback load harness\n")
      out.append(
        f"# connections=${config.connections} requests=${config.requests} duration=${config.durationSeconds}%.2fs " +
          f"payload=${config.payloadBytes}B warmup=${config.warmupRequests}\n",
      )
      out.append(caveats.map(c => "# caveat: " + c).mkString("", "\n", "\n"))
      out.append(
        String.format(
          Locale.ROOT,
          "%-26s %5s %10s %7s %10s %9s %9s %9s %9s %11s %7s%n",
          "scenario",
          "conns",
          "requests",
          "errors",
          "rps",
          "p50us",
          "p90us",
          "p99us",
          "p999us",
          "allocB/req",
          "gcMs",
        ),
      )
      results.foreach { result =>
        val p     = result.percentiles
        val alloc = result.allocationPerRequest.map(v => f"$v%.1f").getOrElse("n/a")
        out.append(
          String.format(
            Locale.ROOT,
            "%-26s %5d %10d %7d %10.0f %9.1f %9.1f %9.1f %9.1f %11s %7d%n",
            result.scenario.tableLabel,
            Int.box(result.connections),
            Long.box(result.requests),
            Long.box(result.errors),
            Double.box(result.requestsPerSecond),
            Double.box(p.p50Nanos / 1000.0),
            Double.box(p.p90Nanos / 1000.0),
            Double.box(p.p99Nanos / 1000.0),
            Double.box(p.p999Nanos / 1000.0),
            alloc,
            Long.box(result.gcTimeMs),
          ),
        )
      }
      results.foreach { result =>
        result.warnings.foreach(w => out.append("!! [" + result.scenario.id + "] " + w + "\n"))
        result.errorSamples.foreach(e => out.append("!! [" + result.scenario.id + "] " + e + "\n"))
      }
      out.toString
    }

    def renderJson: String = {
      val out = new StringBuilder
      out.append("{\n")
      out.append("  \"harness\": \"zio-http-h1-loopback\",\n")
      out.append("  \"config\": {\n")
      out.append("    \"connections\": ").append(config.connections).append(",\n")
      out.append("    \"requests\": ").append(config.requests).append(",\n")
      out.append("    \"durationSeconds\": ").append(jsonNumber(config.durationSeconds)).append(",\n")
      out.append("    \"payloadBytes\": ").append(config.payloadBytes).append(",\n")
      out.append("    \"warmupRequests\": ").append(config.warmupRequests).append(",\n")
      out.append("    \"serverPort\": ").append(config.serverPort).append("\n")
      out.append("  },\n")
      out.append("  \"caveats\": [")
      out.append(caveats.map(c => "\"" + jsonEscape(c) + "\"").mkString(", "))
      out.append("],\n")
      out.append("  \"results\": [\n")
      results.zipWithIndex.foreach { case (result, index) =>
        val p = result.percentiles
        out.append("    {\n")
        out.append("      \"scenario\": \"").append(result.scenario.id).append("\",\n")
        out.append("      \"connections\": ").append(result.connections).append(",\n")
        out.append("      \"requests\": ").append(result.requests).append(",\n")
        out.append("      \"requestsPerSample\": ").append(result.scenario.requestsPerSample).append(",\n")
        out.append("      \"errors\": ").append(result.errors).append(",\n")
        out.append("      \"requestsPerSecond\": ").append(jsonNumber(result.requestsPerSecond)).append(",\n")
        out.append("      \"latencyUnit\": \"nanoseconds\",\n")
        out.append("      \"p50\": ").append(p.p50Nanos).append(",\n")
        out.append("      \"p90\": ").append(p.p90Nanos).append(",\n")
        out.append("      \"p99\": ").append(p.p99Nanos).append(",\n")
        out.append("      \"p999\": ").append(p.p999Nanos).append(",\n")
        out.append("      \"gcCount\": ").append(result.gcCount).append(",\n")
        out.append("      \"gcTimeMs\": ").append(result.gcTimeMs).append(",\n")
        out.append("      \"gcPauseShare\": ").append(jsonNumber(result.gcPauseShare)).append(",\n")
        result.allocationPerRequest match {
          case Some(perRequest) =>
            out.append("      \"allocatedBytesPerRequest\": ").append(jsonNumber(perRequest)).append(",\n")
          case None             =>
            out.append("      \"allocatedBytesPerRequest\": null,\n")
        }
        out.append("      \"warnings\": [")
        out.append(result.warnings.map(w => "\"" + jsonEscape(w) + "\"").mkString(", "))
        out.append("]\n")
        out.append("    }")
        if (index != results.length - 1) out.append(",")
        out.append("\n")
      }
      out.append("  ]\n")
      out.append("}\n")
      out.toString
    }

    private def jsonNumber(value: Double): String =
      if (value.isNaN || value.isInfinite) "0" else String.format(Locale.ROOT, "%.3f", Double.box(value))

    private def jsonEscape(value: String): String = {
      val out = new StringBuilder(value.length + 8)
      value.foreach {
        case '"'  => out.append("\\\"")
        case '\\' => out.append("\\\\")
        case '\n' => out.append("\\n")
        case '\r' => out.append("\\r")
        case '\t' => out.append("\\t")
        case c    => out.append(c)
      }
      out.toString
    }
  }

  // ---------------------------------------------------------------------------
  // Entry points
  // ---------------------------------------------------------------------------

  def main(args: Array[String]): Unit = {
    if (args.contains("--help") || args.isEmpty) {
      println(HarnessConfig.usage)
      return
    }
    HarnessConfig.parse(args) match {
      case Left(message) =>
        System.err.println(message)
        System.err.println(HarnessConfig.usage)
        sys.exit(2)
      case Right(config) =>
        config.validate match {
          case Left(message) =>
            System.err.println("invalid configuration: " + message)
            sys.exit(2)
          case Right(valid)  =>
            val report = run(valid)
            println(report.renderTable)
            valid.jsonPath.foreach { path =>
              Option(path.getParent).foreach(parent => Files.createDirectories(parent))
              Files.writeString(path, report.renderJson, StandardCharsets.UTF_8)
              println("# json written to " + path.toAbsolutePath)
            }
            if (report.totalErrors > 0L) sys.exit(1)
        }
    }
  }

  /** Measures every configured scenario against one freshly bound server. */
  def run(config: HarnessConfig): LoadReport = {
    config.validate match {
      case Left(message) => throw new IllegalArgumentException(message)
      case Right(valid)  =>
        val payload = Array.tabulate(valid.payloadBytes)(index => (index % 251).toByte)
        val server  = startServer(valid.serverPort, payload)
        try {
          val results = valid.scenarios.map(scenario => runScenario(server.port, scenario, valid, payload))
          LoadReport(valid, results)
        } finally server.handle.shutdownAndWait()
    }
  }

  // ---------------------------------------------------------------------------
  // Server
  // ---------------------------------------------------------------------------

  private final case class RunningServer(handle: ServerHandle, port: Int)

  private def startServer(port: Int, payload: Array[Byte]): RunningServer = {
    val connector = Connector(bind = BindAddress.localhost(port), protocol = Protocol.H1C())
    val handle    = LoomServer(connector).serve(routesFor(payload), Context.empty)
    val boundPort = handle.bindings.head.address match {
      case BoundAddress.Tcp(_, actual) => actual
      case other                       => throw new IllegalStateException("expected a TCP binding, found: " + other)
    }
    RunningServer(handle, boundPort)
  }

  private def routesFor(payload: Array[Byte]): Routes[Any] =
    Routes(
      Route(
        RoutePattern(Method.GET, "/small"),
        handler((_: Request) => responseAsResult(Response(Status.Ok, body = Body.fromString("ok")))),
      ),
      Route(
        RoutePattern(Method.POST, "/fixed"),
        handler((_: Request) => responseAsResult(Response(Status.Ok, body = Body.fromString("ok")))),
      ),
      Route(
        RoutePattern(Method.GET, "/stream"),
        handler((_: Request) => responseAsResult(Response(Status.Ok, body = chunkedBody(payload)))),
      ),
    )

  /**
   * Unknown-length byte stream: the H1 transport re-chunks it into 16 KiB
   * frames, so this exercises the real `Transfer-Encoding: chunked` writer.
   */
  private def chunkedBody(payload: Array[Byte]): Body =
    Body.fromStream(
      Stream.unfold(0) { index =>
        if (index >= payload.length) None
        else Some((payload(index), index + 1))
      },
    )

  // ---------------------------------------------------------------------------
  // Measurement
  // ---------------------------------------------------------------------------

  private final case class PreparedRequest(
    bytes: Array[Byte],
    responses: Int,
    expectedStatus: Int,
    requestsPerSample: Int,
  )

  private def prepare(scenario: Scenario, payload: Array[Byte]): PreparedRequest = {
    val getSmall     = ascii("GET /small HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
    val getStream    = ascii("GET /stream HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
    val postFixed    = ascii("POST /fixed HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/octet-stream\r\n")
    val postNotFound = ascii("POST /missing HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/octet-stream\r\n")
    scenario match {
      case Scenario.GetSmall        => PreparedRequest(getSmall, 1, 200, 1)
      case Scenario.PostFixed       => PreparedRequest(withFixedBody(postFixed, payload), 1, 200, 1)
      case Scenario.GetChunked      => PreparedRequest(getStream, 1, 200, 1)
      case Scenario.PipelinedPair   => PreparedRequest(getSmall ++ getSmall, 2, 200, 2)
      case Scenario.NotFoundDiscard => PreparedRequest(withFixedBody(postNotFound, payload), 1, 404, 1)
    }
  }

  private def withFixedBody(head: Array[Byte], payload: Array[Byte]): Array[Byte] =
    head ++ ascii("Content-Length: " + payload.length.toString + "\r\n\r\n") ++ payload

  private def ascii(value: String): Array[Byte] =
    value.getBytes(StandardCharsets.US_ASCII)

  private def runScenario(
    port: Int,
    scenario: Scenario,
    config: HarnessConfig,
    payload: Array[Byte],
  ): ScenarioResult = {
    val prepared      = prepare(scenario, payload)
    val connections   = config.connections
    val durationNanos = if (config.durationSeconds > 0.0) (config.durationSeconds * 1e9).toLong else 0L
    val plannedOps    =
      if (durationNanos > 0L) Array.fill(connections)(0L)
      else distribute(math.max(1L, config.requests / scenario.requestsPerSample), connections)
    // Warmup is a total, spread over connections so every socket has spoken at
    // least once (when the budget allows) before the barrier releases.
    val warmupOps     = distribute(config.warmupRequests / scenario.requestsPerSample, connections)

    val ready    = new CountDownLatch(connections)
    val start    = new CountDownLatch(1)
    val deadline = new AtomicLong(Long.MaxValue)
    val results  = Array.fill(connections)(new WorkerResult)
    val errorLog = new ConcurrentLinkedQueue[String]()

    val threads = (0 until connections).map { worker =>
      val thread = new Thread(
        () =>
          runWorker(
            worker,
            port,
            prepared,
            plannedOps(worker),
            warmupOps(worker),
            durationNanos,
            deadline,
            ready,
            start,
            results(worker),
            errorLog,
          ),
        "h1-load-worker-" + worker,
      )
      thread.setDaemon(true)
      thread.start()
      thread
    }

    if (!ready.await(60L, TimeUnit.SECONDS)) {
      throw new IllegalStateException("load workers did not finish connecting and warming up within 60s")
    }
    val gcBefore    = GcStats.capture()
    val allocBefore = Allocations.capture()
    val wallStart   = System.nanoTime()
    if (durationNanos > 0L) deadline.set(wallStart + durationNanos)
    start.countDown()
    threads.foreach(_.join())
    val wallEnd     = System.nanoTime()
    val allocAfter  = Allocations.capture()
    val gcAfter     = GcStats.capture()

    val samples = mergeSamples(results)
    java.util.Arrays.sort(samples)

    ScenarioResult(
      scenario,
      connections,
      results.map(_.requests).sum,
      results.map(_.errors).sum,
      wallEnd - wallStart,
      Percentiles.fromSorted(samples),
      for {
        before <- allocBefore
        after  <- allocAfter
      } yield math.max(0L, after - before),
      math.max(0L, gcAfter.count - gcBefore.count),
      math.max(0L, gcAfter.timeMs - gcBefore.timeMs),
      drain(errorLog),
    )
  }

  private final class WorkerResult {
    var samples: Array[Long] = new Array[Long](1024)
    var sampleCount: Int     = 0
    var requests: Long       = 0L
    var errors: Long         = 0L
  }

  private final class ClientConnection(val socket: Socket) {
    val out: java.io.OutputStream = socket.getOutputStream
    val reader: H1ResponseReader  = new H1ResponseReader(socket.getInputStream)
    def close(): Unit             = socket.close()
  }

  private def runWorker(
    worker: Int,
    port: Int,
    prepared: PreparedRequest,
    plannedOps: Long,
    warmupOps: Long,
    durationNanos: Long,
    deadline: AtomicLong,
    ready: CountDownLatch,
    start: CountDownLatch,
    result: WorkerResult,
    errorLog: ConcurrentLinkedQueue[String],
  ): Unit = {
    var connection: ClientConnection = null
    var setupOk                      = true
    try {
      connection = connect(port)
      var warmup = 0L
      while (warmup < warmupOps) {
        execute(connection, prepared)
        warmup += 1L
      }
    } catch {
      case e: Exception =>
        result.errors += 1L
        setupOk = false
        recordError(errorLog, worker, e)
    } finally {
      // Always release the barrier, including on an unexpected Error.
      ready.countDown()
    }
    var proceed                      = setupOk
    try start.await()
    catch {
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        proceed = false
    }
    if (proceed && connection != null) {
      var samples   = result.samples
      var count     = 0
      var ops       = 0L
      var requests  = 0L
      var errors    = 0L
      var measuring = true
      while (measuring) {
        if (durationNanos > 0L) {
          if (System.nanoTime() >= deadline.get()) measuring = false
        } else if (ops >= plannedOps) measuring = false
        if (measuring) {
          try {
            val elapsed = execute(connection, prepared)
            if (count == samples.length) samples = java.util.Arrays.copyOf(samples, samples.length * 2)
            samples(count) = elapsed
            count += 1
            requests += prepared.requestsPerSample.toLong
          } catch {
            case e: Exception =>
              errors += 1L
              recordError(errorLog, worker, e)
              try connection.close()
              catch {
                case _: Exception => ()
              }
              connection = null
              try connection = connect(port)
              catch {
                case reconnect: Exception =>
                  errors += 1L
                  recordError(errorLog, worker, reconnect)
                  measuring = false
              }
          }
          ops += 1L
        }
      }
      result.samples = samples
      result.sampleCount = count
      result.requests = requests
      result.errors += errors
    }
    if (connection != null) {
      try connection.close()
      catch {
        case _: Exception => ()
      }
    }
  }

  private def connect(port: Int): ClientConnection = {
    val socket = new Socket()
    socket.setTcpNoDelay(true)
    socket.setSoTimeout(30000)
    socket.connect(new InetSocketAddress("127.0.0.1", port), 10000)
    new ClientConnection(socket)
  }

  /**
   * One measured round trip: from before the write to after the last body byte.
   */
  private def execute(connection: ClientConnection, prepared: PreparedRequest): Long = {
    val started  = System.nanoTime()
    connection.out.write(prepared.bytes)
    connection.out.flush()
    var response = 0
    while (response < prepared.responses) {
      connection.reader.readResponse(prepared.expectedStatus)
      response += 1
    }
    System.nanoTime() - started
  }

  private def distribute(totalOps: Long, workers: Int): Array[Long] = {
    val base      = totalOps / workers
    val remainder = (totalOps % workers).toInt
    Array.tabulate(workers)(index => base + (if (index < remainder) 1L else 0L))
  }

  private def mergeSamples(results: Array[WorkerResult]): Array[Long] = {
    val total = results.map(_.sampleCount).sum
    val out   = new Array[Long](total)
    var at    = 0
    results.foreach { result =>
      if (result.sampleCount > 0) {
        System.arraycopy(result.samples, 0, out, at, result.sampleCount)
        at += result.sampleCount
      }
    }
    out
  }

  private def recordError(log: ConcurrentLinkedQueue[String], worker: Int, error: Exception): Unit =
    if (log.size < 5) {
      val message = Option(error.getMessage).getOrElse("")
      log.add("worker " + worker + ": " + error.getClass.getSimpleName + (if (message.isEmpty) "" else ": " + message))
    }

  private def drain(queue: ConcurrentLinkedQueue[String]): List[String] = {
    val builder = List.newBuilder[String]
    var next    = queue.poll()
    while (next != null) {
      builder += next
      next = queue.poll()
    }
    builder.result()
  }

  // ---------------------------------------------------------------------------
  // GC and allocation snapshots
  // ---------------------------------------------------------------------------

  private final case class GcSnapshot(count: Long, timeMs: Long)

  private object GcStats {
    def capture(): GcSnapshot = {
      val beans    = ManagementFactory.getGarbageCollectorMXBeans
      val iterator = beans.iterator()
      var count    = 0L
      var timeMs   = 0L
      while (iterator.hasNext) {
        val bean      = iterator.next()
        val beanCount = bean.getCollectionCount
        val beanTime  = bean.getCollectionTime
        if (beanCount > 0L) count += beanCount
        if (beanTime > 0L) timeMs += beanTime
      }
      GcSnapshot(count, timeMs)
    }
  }

  private object Allocations {

    private val threadBean       = ManagementFactory.getThreadMXBean
    private val getAllThreadIds  = classOf[java.lang.management.ThreadMXBean].getMethod("getAllThreadIds")
    private val allocatedBytesFn =
      try
        Some(
          Class
            .forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes", classOf[Array[Long]]),
        )
      catch {
        case _: Throwable => None
      }

    /**
     * Sum of allocated bytes over live platform threads; `None` when
     * unsupported.
     */
    def capture(): Option[Long] =
      allocatedBytesFn.flatMap { method =>
        try {
          val ids    = getAllThreadIds.invoke(threadBean).asInstanceOf[Array[Long]]
          val values = method.invoke(threadBean, ids.asInstanceOf[AnyRef]).asInstanceOf[Array[Long]]
          var total  = 0L
          var index  = 0
          while (index < values.length) {
            if (values(index) > 0L) total += values(index)
            index += 1
          }
          Some(total)
        } catch {
          case _: Throwable => None
        }
      }
  }

  // ---------------------------------------------------------------------------
  // Minimal HTTP/1.1 response parser
  // ---------------------------------------------------------------------------

  /**
   * Byte-oriented response reader: understands status lines, `Content-Length`
   * and `Transfer-Encoding: chunked`, discards the body, and allocates nothing
   * per header. An unexpected status or unframed body fails the sample so a
   * broken engine response is counted as an error instead of being timed.
   */
  private final class H1ResponseReader(input: InputStream) {

    private val buffer   = new Array[Byte](65536)
    private var position = 0
    private var limit    = 0
    private var line     = new Array[Byte](256)

    def readResponse(expectedStatus: Int): Unit = {
      val statusLength  = readLine()
      if (statusLength < 12 || !startsWithHttp(statusLength)) {
        throw new IllegalStateException("malformed HTTP status line")
      }
      val status        = parseStatusCode(statusLength)
      if (status != expectedStatus) {
        throw new IllegalStateException("expected status " + expectedStatus + " but received " + status)
      }
      var contentLength = -1L
      var chunked       = false
      var headerLength  = readLine()
      while (headerLength > 0) {
        val colon = indexOf(headerLength, ':')
        if (colon > 0) {
          if (nameEquals(colon, "content-length")) contentLength = parseLongValue(colon + 1, headerLength)
          else if (nameEquals(colon, "transfer-encoding") && valueContains(colon + 1, headerLength, "chunked")) {
            chunked = true
          }
        }
        headerLength = readLine()
      }
      if (chunked) readChunkedBody()
      else if (contentLength > 0L) skip(contentLength)
      else if (contentLength < 0L && status != 204 && status != 304) {
        throw new IllegalStateException("response carries no content-length and no chunked framing")
      }
    }

    private def startsWithHttp(length: Int): Boolean =
      length >= 12 &&
        line(0) == 'H' && line(1) == 'T' && line(2) == 'T' && line(3) == 'P' && line(4) == '/' &&
        line(5) == '1' && line(6) == '.' && line(7) == '1' && line(8) == ' '

    private def parseStatusCode(length: Int): Int = {
      if (length < 12 || !isDigit(line(9)) || !isDigit(line(10)) || !isDigit(line(11))) {
        throw new IllegalStateException("malformed HTTP status code")
      }
      (line(9) - '0') * 100 + (line(10) - '0') * 10 + (line(11) - '0')
    }

    private def isDigit(value: Byte): Boolean = value >= '0' && value <= '9'

    private def indexOf(length: Int, needle: Byte): Int = {
      var index = 0
      while (index < length) {
        if (line(index) == needle) return index
        index += 1
      }
      -1
    }

    private def nameEquals(end: Int, expected: String): Boolean =
      end == expected.length && regionMatches(0, end, expected)

    private def regionMatches(start: Int, end: Int, expected: String): Boolean = {
      var index = start
      while (index < end) {
        val actual = line(index).toChar
        val wanted = expected.charAt(index - start)
        if (lowerAscii(actual) != lowerAscii(wanted)) return false
        index += 1
      }
      true
    }

    private def lowerAscii(value: Char): Char =
      if (value >= 'A' && value <= 'Z') (value + 32).toChar else value

    private def valueContains(from: Int, end: Int, needle: String): Boolean = {
      var start = from
      while (start < end && (line(start) == ' ' || line(start) == '\t')) start += 1
      var index = start
      while (index + needle.length <= end) {
        if (regionMatches(index, index + needle.length, needle)) return true
        index += 1
      }
      false
    }

    private def parseLongValue(from: Int, end: Int): Long = {
      var index  = from
      while (index < end && (line(index) == ' ' || line(index) == '\t')) index += 1
      var value  = 0L
      var digits = 0
      while (index < end && isDigit(line(index))) {
        value = value * 10L + (line(index) - '0').toLong
        digits += 1
        index += 1
      }
      if (digits == 0) throw new IllegalStateException("malformed Content-Length")
      value
    }

    private def readChunkedBody(): Unit = {
      var done = false
      while (!done) {
        val size = parseChunkSize(readLine())
        if (size == 0L) {
          var trailer = readLine()
          while (trailer > 0) trailer = readLine()
          done = true
        } else {
          skip(size)
          if (readLine() != 0) throw new IllegalStateException("chunk data missing CRLF")
        }
      }
    }

    private def parseChunkSize(length: Int): Long = {
      var index  = 0
      var value  = 0L
      var digits = 0
      var done   = false
      while (index < length && !done) {
        val char  = line(index).toChar
        val digit =
          if (char >= '0' && char <= '9') char - '0'
          else if (char >= 'a' && char <= 'f') char - 'a' + 10
          else if (char >= 'A' && char <= 'F') char - 'A' + 10
          else if (char == ';') -1
          else -2
        if (digit == -1) done = true
        else if (digit < 0) throw new IllegalStateException("malformed chunk size")
        else {
          value = value * 16L + digit.toLong
          digits += 1
        }
        index += 1
      }
      if (digits == 0) throw new IllegalStateException("empty chunk size")
      value
    }

    private def skip(count: Long): Unit = {
      var remaining = count
      while (remaining > 0L) {
        if (position >= limit && !fill()) throw new EOFException("EOF with " + remaining + " body bytes remaining")
        val available = limit - position
        val take      = math.min(remaining, available.toLong).toInt
        position += take
        remaining -= take.toLong
      }
    }

    private def readLine(): Int = {
      var length = 0
      var value  = readByte()
      if (value < 0) throw new EOFException("EOF before an H1 response line")
      while (value != '\n') {
        if (value < 0) throw new EOFException("EOF inside an H1 response line")
        if (value != '\r') {
          if (length == line.length) line = java.util.Arrays.copyOf(line, line.length * 2)
          line(length) = value.toByte
          length += 1
        }
        value = readByte()
      }
      length
    }

    private def readByte(): Int = {
      if (position >= limit) {
        if (!fill()) return -1
      }
      val value = buffer(position) & 0xff
      position += 1
      value
    }

    private def fill(): Boolean = {
      limit = input.read(buffer, 0, buffer.length)
      position = 0
      limit > 0
    }
  }
}
