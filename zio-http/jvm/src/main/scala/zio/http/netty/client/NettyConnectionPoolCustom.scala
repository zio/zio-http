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

package zio.http.netty.client

import java.net.InetSocketAddress

import zio._
import zio.stacktracer.TracingImplicits.disableAutoTrace

import zio.http._
import zio.http.netty.Names
import zio.http.netty.client.NettyConnectionPool.PoolKey

import io.netty.channel.{Channel => JChannel}

private[netty] object CustomNettyConnectionPool {

  final case class PooledConnection(channel: JChannel, scope: Scope.Closeable)

  private final case class IdleConnection(connection: PooledConnection, lastUsed: Long)

  private final case class State(total: Int, idle: List[IdleConnection])

  private sealed trait AcquireAction
  private object AcquireAction {
    final case class Use(connection: PooledConnection) extends AcquireAction
    case object Create                                 extends AcquireAction
    case object Wait                                   extends AcquireAction
  }

  final class PerKeyPool private (
    maxItems: Int,
    minItems: Int,
    ttl: Duration,
    refreshIdleTimeout: JChannel => Boolean,
    invalidated: Ref[Set[JChannel]],
    createConnection: ZIO[Any, Throwable, PooledConnection],
    state: Ref[State],
    waiters: Queue[Promise[Nothing, Unit]],
    poolScope: Scope,
  )(implicit trace: Trace) {
    import AcquireAction._

    private val tick: Duration =
      if (ttl == Duration.Infinity) 1.second
      else if (ttl < 100.millis) 100.millis
      else ttl

    def get: ZIO[Scope, Throwable, JChannel] =
      ZIO.uninterruptibleMask { restore =>
        ZIO.acquireRelease(restore(acquireChecked))(release).map(_.channel)
      }

    private def acquireChecked: ZIO[Any, Throwable, PooledConnection] =
      acquire.flatMap { connection =>
        if (refreshIdleTimeout(connection.channel)) ZIO.succeed(connection)
        else (closeConnection(connection) *> decrementTotal *> signalWaiter).uninterruptible *> acquireChecked
      }

    def startMaintenance: UIO[Unit] =
      poolScope.extend(loop.forkScoped).unit

    private def acquire: ZIO[Any, Throwable, PooledConnection] =
      state.modify { current =>
        current.idle match {
          case head :: tail                    =>
            (Use(head.connection), current.copy(idle = tail))
          case Nil if current.total < maxItems =>
            (Create, current.copy(total = current.total + 1))
          case Nil                             =>
            (Wait, current)
        }
      }.flatMap {
        case Use(connection) =>
          invalidated.get.flatMap { invalid =>
            if (!invalid.contains(connection.channel) && reusable(connection)) ZIO.succeed(connection)
            else (closeConnection(connection) *> decrementTotal *> signalWaiter).uninterruptible *> acquire
          }
        case Create          =>
          createReserved
        case Wait            =>
          waitForWaiter *> acquire
      }

    private def createReserved: ZIO[Any, Throwable, PooledConnection] =
      ZIO.uninterruptibleMask { restore =>
        restore(createConnection).exit.flatMap {
          case Exit.Success(connection) => ZIO.succeed(connection)
          case Exit.Failure(cause)      => decrementTotal *> signalWaiter *> ZIO.failCause(cause)
        }
      }

    private def release(connection: PooledConnection): UIO[Unit] =
      invalidated.get.flatMap { invalid =>
        if (!invalid.contains(connection.channel) && reusable(connection)) {
          state.update(current =>
            current.copy(idle = IdleConnection(connection, java.lang.System.nanoTime()) :: current.idle),
          ) *> signalWaiter
        } else {
          closeConnection(connection) *> decrementTotal *> signalWaiter
        }
      }

    private def loop: UIO[Unit] =
      warm *> pruneClosed *> evictExpired *> ZIO.sleep(tick) *> loop

    private def warm: UIO[Unit] =
      state.get.flatMap { current =>
        if (current.total >= minItems || current.total >= maxItems) ZIO.unit
        else
          state.modify { latest =>
            if (latest.total < minItems && latest.total < maxItems)
              (true, latest.copy(total = latest.total + 1))
            else (false, latest)
          }.flatMap {
            case false => ZIO.unit
            case true  =>
              createConnection.foldCauseZIO(
                _ => decrementTotal *> signalWaiter,
                connection =>
                  state.update(current =>
                    current.copy(idle = IdleConnection(connection, java.lang.System.nanoTime()) :: current.idle),
                  ) *> signalWaiter *> warm,
              )
          }
      }

    private def pruneClosed: UIO[Unit] =
      state.modify { current =>
        val (closed, open) = current.idle.partition(!_.connection.channel.isOpen)
        (closed, current.copy(idle = open, total = math.max(0, current.total - closed.size)))
      }.flatMap { closed =>
        ZIO.foreachDiscard(closed)(connection => closeConnection(connection.connection)) *>
          ZIO.when(closed.nonEmpty)(signalWaiter).unit
      }

    private def evictExpired: UIO[Unit] =
      if (ttl == Duration.Infinity) ZIO.unit
      else {
        val now      = java.lang.System.nanoTime()
        val ttlNanos = ttl.toNanos

        state.modify { current =>
          val canEvict               = math.max(0, current.total - minItems)
          val (expired, fresh)       = current.idle.partition(connection => now - connection.lastUsed >= ttlNanos)
          val (evicted, keepExpired) = expired.splitAt(canEvict)
          (
            evicted,
            current.copy(idle = fresh ++ keepExpired, total = current.total - evicted.size),
          )
        }.flatMap { evicted =>
          ZIO.foreachDiscard(evicted)(connection => closeConnection(connection.connection)) *>
            ZIO.when(evicted.nonEmpty)(signalWaiter).unit
        }
      }

    private def waitForWaiter: UIO[Unit] =
      Promise.make[Nothing, Unit].flatMap { promise =>
        waiters.offer(promise) *> state.get.flatMap { current =>
          if (current.idle.nonEmpty || current.total < maxItems) promise.succeed(()).unit
          else promise.await.onInterrupt(promise.succeed(()).unit)
        }
      }

    private def signalWaiter: UIO[Unit] =
      waiters.poll.flatMap {
        case Some(promise) =>
          promise.isDone.flatMap { done =>
            if (done) signalWaiter else promise.succeed(()).unit
          }
        case None          => ZIO.unit
      }

    private def closeConnection(connection: PooledConnection): UIO[Unit] =
      invalidated.update(_ - connection.channel) *> connection.scope.close(Exit.unit).ignore

    private def reusable(connection: PooledConnection): Boolean =
      connection.channel.isOpen &&
        connection.channel.pipeline().get(Names.WebSocketClientProtocolHandler) == null

    private def decrementTotal: UIO[Unit] =
      state.update(current => current.copy(total = math.max(0, current.total - 1)))
  }

  object PerKeyPool {
    def make(
      maxItems: Int,
      minItems: Int,
      ttl: Duration,
      refreshIdleTimeout: JChannel => Boolean,
      invalidated: Ref[Set[JChannel]],
      createConnection: ZIO[Any, Throwable, PooledConnection],
      poolScope: Scope,
    )(implicit trace: Trace): UIO[PerKeyPool] =
      for {
        state   <- Ref.make(State(0, Nil))
        waiters <- Queue.unbounded[Promise[Nothing, Unit]]
        pool = new PerKeyPool(
          maxItems,
          minItems,
          ttl,
          refreshIdleTimeout,
          invalidated,
          createConnection,
          state,
          waiters,
          poolScope,
        )
        _ <- pool.startMaintenance
      } yield pool
  }
}

private[netty] final class CustomNettyConnectionPool(
  pools: Ref[Map[PoolKey, Promise[Nothing, CustomNettyConnectionPool.PerKeyPool]]],
  invalidated: Ref[Set[JChannel]],
  poolScope: Scope,
  maxItems: PoolKey => Int,
  minItems: PoolKey => Int,
  ttl: PoolKey => Duration,
  createConnection: PoolKey => ZIO[Any, Throwable, CustomNettyConnectionPool.PooledConnection],
)(implicit trace: Trace)
    extends NettyConnectionPool {

  import CustomNettyConnectionPool.PerKeyPool

  override def get(
    location: URL.Location.Absolute,
    proxy: Option[Proxy],
    sslOptions: ClientSSLConfig,
    maxInitialLineLength: Int,
    maxHeaderSize: Int,
    decompression: Decompression,
    idleTimeout: Option[Duration],
    connectionTimeout: Option[Duration],
    localAddress: Option[InetSocketAddress] = None,
  )(implicit trace: Trace): ZIO[Scope, Throwable, JChannel] = {
    val key = PoolKey(
      location,
      proxy,
      sslOptions,
      maxInitialLineLength,
      maxHeaderSize,
      decompression,
      idleTimeout,
      connectionTimeout,
      localAddress,
    )

    poolFor(key).flatMap(_.get)
  }

  override def invalidate(channel: JChannel)(implicit trace: Trace): ZIO[Any, Nothing, Unit] =
    invalidated.update(_ + channel) *> ZIO.attempt(channel.close()).ignore

  override val enableKeepAlive: Boolean = true

  private def poolFor(key: PoolKey): UIO[PerKeyPool] =
    pools.get.flatMap { current =>
      current.get(key) match {
        case Some(promise) => promise.await
        case None          =>
          Promise.make[Nothing, PerKeyPool].flatMap { promise =>
            pools.modify { latest =>
              latest.get(key) match {
                case Some(existing) => (existing, latest)
                case None           => (promise, latest.updated(key, promise))
              }
            }.flatMap { chosen =>
              if (chosen eq promise)
                PerKeyPool
                  .make(
                    maxItems(key),
                    minItems(key),
                    ttl(key),
                    channel =>
                      key.idleTimeout
                        .fold(true)(timeout => NettyConnectionPool.refreshIdleTimeoutHandler(channel, timeout)),
                    invalidated,
                    createConnection(key),
                    poolScope,
                  )
                  .tap(pool => promise.succeed(pool))
              else chosen.await
            }
          }
      }
    }
}
