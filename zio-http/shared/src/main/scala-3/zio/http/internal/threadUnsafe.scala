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

package zio.http.internal

/**
 * Scala 3's `@threadUnsafe`, for lazy vals that are always initialized while
 * their object is, so that no other thread can see them before that. A
 * thread-safe Scala 3 lazy val looks up a `VarHandle` when its class is
 * initialized and compares-and-sets on its first access, which is slow for the
 * thousands of generated media types. On Scala 2 this annotation does nothing.
 */
private[http] type threadUnsafe = scala.annotation.threadUnsafe
