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

import zio._
import zio.test._

import zio.http.netty.client.CustomNettyConnectionPool.PooledConnection

import io.netty.channel.{Channel => JChannel}

object CustomNettyConnectionPoolSpec extends ZIOSpecDefault {

  private def resultMessage(outer: Exit[Any, Exit[Throwable, JChannel]]): String =
    outer match {
      case Exit.Failure(_)     => "interrupted"
      case Exit.Success(inner) =>
        inner match {
          case Exit.Failure(cause) => Option(cause.squash.getMessage).getOrElse(cause.squash.toString)
          case Exit.Success(_)     => "success"
        }
    }

  private def makePool(
    create: ZIO[Any, Throwable, PooledConnection],
  )(implicit trace: Trace): ZIO[Scope, Nothing, CustomNettyConnectionPool.PerKeyPool] =
    for {
      scope       <- ZIO.scope
      invalidated <- Ref.make(Set.empty[JChannel])
      pool        <- CustomNettyConnectionPool.PerKeyPool.make(
        maxItems = 1,
        minItems = 0,
        ttl = Duration.Infinity,
        refreshIdleTimeout = _ => true,
        invalidated = invalidated,
        createConnection = create,
        poolScope = scope,
      )
    } yield pool

  override def spec =
    suite("CustomNettyConnectionPoolSpec")(
      test("does not hand one fiber's acquisition failure to another fiber") {
        ZIO.scoped {
          for {
            attempts     <- Ref.make(0)
            firstStarted <- Promise.make[Nothing, Unit]
            releaseFirst <- Promise.make[Nothing, Unit]
            create = attempts.updateAndGet(_ + 1).flatMap {
              case 1 =>
                firstStarted.succeed(()) *> releaseFirst.await *>
                  ZIO.fail(new RuntimeException("first"))
              case _ =>
                ZIO.fail(new RuntimeException("second"))
            }: ZIO[Any, Throwable, PooledConnection]
            pool <- makePool(create)
            firstFiber   <- ZIO.scoped(pool.get).exit.fork
            _            <- firstStarted.await
            secondFiber  <- ZIO.scoped(pool.get).exit.fork
            _            <- ZIO.sleep(50.millis)
            _            <- releaseFirst.succeed(())
            firstExit    <- firstFiber.await
            secondExit   <- secondFiber.await
            attemptCount <- attempts.get
          } yield assertTrue(
            resultMessage(firstExit) == "first",
            resultMessage(secondExit) == "second",
            attemptCount == 2,
          )
        }
      },
      test("interrupting one acquisition does not interrupt a waiter") {
        ZIO.scoped {
          for {
            attempts     <- Ref.make(0)
            firstStarted <- Promise.make[Nothing, Unit]
            create = attempts.updateAndGet(_ + 1).flatMap {
              case 1 =>
                firstStarted.succeed(()) *> ZIO.never
              case _ =>
                ZIO.fail(new RuntimeException("second"))
            }: ZIO[Any, Throwable, PooledConnection]
            pool <- makePool(create)
            firstFiber   <- ZIO.scoped(pool.get).exit.fork
            _            <- firstStarted.await
            secondFiber  <- ZIO.scoped(pool.get).exit.fork
            _            <- ZIO.sleep(50.millis)
            _            <- firstFiber.interrupt
            secondExit   <- secondFiber.await
            attemptCount <- attempts.get
          } yield assertTrue(
            resultMessage(secondExit) == "second",
            attemptCount == 2,
          )
        }
      },
    ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(10.seconds)
}
