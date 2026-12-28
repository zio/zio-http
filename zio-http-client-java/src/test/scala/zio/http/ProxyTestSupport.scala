package zio.http

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters._

/**
 * Test-only raw CONNECT proxy for proxy specs.
 *
 * Records every proxy request (line, target, lower-cased headers), tunnels
 * accepted CONNECT requests byte-for-byte to the target, and can simulate proxy
 * auth challenges (407), raw non-2xx/malformed responses, or a stalled
 * handshake. All handlers run on virtual threads; `close()` shuts down the
 * acceptor and every open socket.
 */
private[http] object ProxyTestSupport {

  final case class ProxyRequest(requestLine: String, target: String, headers: Map[String, String]) {
    def header(name: String): Option[String] = headers.get(name.toLowerCase)
  }

  final case class StubProxyConfig(
    expectedAuthorization: Option[String] = None,
    rawResponse: Option[String] = None,
    stallConnect: Boolean = false,
    overrideTarget: Option[InetSocketAddress] = None,
  )

  final class StubProxy(
    val port: Int,
    val requests: ConcurrentLinkedQueue[ProxyRequest],
    val acceptedConnections: AtomicInteger,
    val tunnels: AtomicInteger,
    val activeTunnels: AtomicInteger,
    stop: () => Unit,
  ) {
    def close(): Unit = stop()

    def requestList: List[ProxyRequest] = requests.asScala.toList
  }

  def startStubProxy(config: StubProxyConfig = StubProxyConfig()): StubProxy = {
    val serverSocket  = new ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
    val requests      = new ConcurrentLinkedQueue[ProxyRequest]()
    val accepted      = new AtomicInteger(0)
    val tunnels       = new AtomicInteger(0)
    val activeTunnels = new AtomicInteger(0)
    val running       = new AtomicBoolean(true)
    val shutdown      = new CountDownLatch(1)
    val openSockets   = new ConcurrentLinkedQueue[Socket]()
    val acceptor      = Thread
      .ofVirtual()
      .name("proxy-test-acceptor")
      .start(() => {
        while (running.get()) {
          try {
            val client = serverSocket.accept()
            accepted.incrementAndGet()
            openSockets.add(client)
            Thread
              .ofVirtual()
              .name("proxy-test-conn")
              .start(() =>
                handleConnection(client, config, requests, tunnels, activeTunnels, shutdown, openSockets, running),
              )
          } catch {
            case _: java.net.SocketException => ()
          }
        }
      })
    new StubProxy(
      serverSocket.getLocalPort,
      requests,
      accepted,
      tunnels,
      activeTunnels,
      () => {
        running.set(false)
        shutdown.countDown()
        try serverSocket.close()
        catch { case _: Throwable => () }
        openSockets.asScala.foreach(closeQuietly)
        acceptor.join(5000L)
      },
    )
  }

  private def handleConnection(
    client: Socket,
    config: StubProxyConfig,
    requests: ConcurrentLinkedQueue[ProxyRequest],
    tunnels: AtomicInteger,
    activeTunnels: AtomicInteger,
    shutdown: CountDownLatch,
    openSockets: ConcurrentLinkedQueue[Socket],
    running: AtomicBoolean,
  ): Unit = {
    var targetSocket: Socket = null
    var tunnelled            = false
    try {
      client.setSoTimeout(15000)
      val head = readHead(client.getInputStream)
      head match {
        case None      => ()
        case Some(raw) =>
          val lines       = raw.split("\r\n", -1).toList
          val requestLine = lines.headOption.getOrElse("")
          val tokens      = requestLine.split(" ")
          val method      = tokens.headOption.getOrElse("")
          val target      = tokens.drop(1).headOption.getOrElse("")
          val headers     = lines
            .drop(1)
            .flatMap { line =>
              val colon = line.indexOf(':')
              if (colon > 0) Some(line.substring(0, colon).trim.toLowerCase -> line.substring(colon + 1).trim)
              else None
            }
            .toMap
          requests.add(ProxyRequest(requestLine, target, headers))

          if (config.stallConnect) {
            shutdown.await(60L, TimeUnit.SECONDS)
          } else if (
            config.expectedAuthorization.exists(expected => !headers.get("proxy-authorization").contains(expected))
          ) {
            writeAll(
              client,
              "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                "Proxy-Authenticate: Basic realm=\"test\"\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n",
            )
          } else if (config.rawResponse.isDefined) {
            writeAll(client, config.rawResponse.get)
          } else if (method != "CONNECT") {
            writeAll(client, "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
          } else {
            val destination = config.overrideTarget.getOrElse(parseTarget(target))
            targetSocket = new Socket()
            openSockets.add(targetSocket)
            targetSocket.connect(destination, 5000)
            writeAll(client, "HTTP/1.1 200 Connection Established\r\n\r\n")
            tunnels.incrementAndGet()
            activeTunnels.incrementAndGet()
            tunnelled = true
            val fromClient  = Thread
              .ofVirtual()
              .name("proxy-test-c2s")
              .start(() => pipe(client.getInputStream, targetSocket.getOutputStream, client, targetSocket))
            val fromTarget  = Thread
              .ofVirtual()
              .name("proxy-test-s2c")
              .start(() => pipe(targetSocket.getInputStream, client.getOutputStream, client, targetSocket))
            fromClient.join()
            fromTarget.join()
          }
      }
    } catch {
      case _: Throwable => ()
    } finally {
      if (tunnelled) activeTunnels.decrementAndGet()
      closeQuietly(client)
      closeQuietly(targetSocket)
    }
  }

  private def parseTarget(target: String): InetSocketAddress = {
    if (target.startsWith("[")) {
      val close = target.indexOf(']')
      val host  = target.substring(1, close)
      val port  = target.substring(close + 2).toInt
      new InetSocketAddress(host, port)
    } else {
      val colon = target.lastIndexOf(':')
      if (colon < 0) throw new IllegalArgumentException("CONNECT target has no port: " + target)
      new InetSocketAddress(target.substring(0, colon), target.substring(colon + 1).toInt)
    }
  }

  private def readHead(input: InputStream): Option[String] = {
    val buffer = new ByteArrayOutputStream()
    val tail   = new Array[Int](4)
    var seen   = 0
    var done   = false
    var eof    = false
    while (!done && !eof) {
      val next = input.read()
      if (next < 0) eof = true
      else {
        buffer.write(next)
        if (buffer.size() > 32 * 1024) return None
        tail(3) = tail(2)
        tail(2) = tail(1)
        tail(1) = tail(0)
        tail(0) = next
        seen += 1
        if (
          seen >= 4 && tail(3) == '\r'.toInt && tail(2) == '\n'.toInt && tail(1) == '\r'.toInt && tail(0) == '\n'.toInt
        )
          done = true
      }
    }
    if (!done) None
    else {
      val raw = new String(buffer.toByteArray, StandardCharsets.ISO_8859_1)
      Some(raw.substring(0, raw.length - 4))
    }
  }

  private def writeAll(socket: Socket, text: String): Unit = {
    val output = socket.getOutputStream
    output.write(text.getBytes(StandardCharsets.ISO_8859_1))
    output.flush()
  }

  private def pipe(input: InputStream, output: OutputStream, client: Socket, target: Socket): Unit = {
    val buffer = new Array[Byte](8192)
    try {
      var read = input.read(buffer)
      while (read >= 0) {
        if (read > 0) {
          output.write(buffer, 0, read)
          output.flush()
        }
        read = input.read(buffer)
      }
    } catch {
      case _: Throwable => ()
    } finally {
      closeQuietly(client)
      closeQuietly(target)
    }
  }

  private def closeQuietly(socket: Socket): Unit =
    if (socket != null) {
      try socket.close()
      catch { case _: Throwable => () }
    }

  def awaitCondition(timeoutMs: Long)(condition: => Boolean): Boolean = {
    val deadline = System.nanoTime() + timeoutMs * 1000000L
    var ok       = condition
    while (!ok && System.nanoTime() < deadline) {
      Thread.sleep(20L)
      ok = condition
    }
    ok
  }
}
