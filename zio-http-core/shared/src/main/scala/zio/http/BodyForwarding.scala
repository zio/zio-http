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
package zio.http

import java.lang.ref.{ReferenceQueue, WeakReference}

/**
 * Internal identity tracking for body wrappers created by middleware (for
 * example `requestDump`/`responseDump` tap wrappers). Transports use it to
 * recognise that a response body is still the live request body even after a
 * middleware wrapper, so forwarding keeps streaming the upload instead of
 * draining it first.
 *
 * Keys are weak and compared by reference identity, so wrapper values are not
 * retained after their response/request finishes and two structurally equal
 * bodies are never confused.
 */
private[http] object BodyForwarding {
  private final class IdentityWeakReference(referent: Body, queue: ReferenceQueue[Body])
      extends WeakReference[Body](referent, queue) {
    private val hash = System.identityHashCode(referent)

    override def hashCode: Int = hash

    override def equals(other: Any): Boolean =
      other match {
        case that: IdentityWeakReference =>
          val self = get()
          (self ne null) && (self eq that.get())
        case _                           => false
      }
  }

  private val refQueue = new ReferenceQueue[Body]()
  private val parents  = new java.util.HashMap[IdentityWeakReference, Body]()

  private def purge(): Unit = {
    var ref = refQueue.poll()
    while (ref ne null) {
      parents.remove(ref)
      ref = refQueue.poll()
    }
  }

  def track(wrapped: Body, source: Body): Body = {
    if ((wrapped ne null) && (source ne null) && (wrapped ne source)) parents.synchronized {
      purge()
      parents.put(new IdentityWeakReference(wrapped, refQueue), source)
      ()
    }
    wrapped
  }

  def rootOf(body: Body): Body = {
    var current = body
    var depth   = 0
    while ((current ne null) && depth < 16) {
      val parent = parents.synchronized {
        purge()
        parents.get(new IdentityWeakReference(current, null))
      }
      if ((parent eq null) || (parent eq current)) return current
      current = parent
      depth += 1
    }
    current
  }
}
