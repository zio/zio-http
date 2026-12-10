package zio.http.h2

/**
 * Per-connection open-addressed table keyed by a primitive `int` (HTTP/2 stream
 * id), replacing the `ConcurrentHashMap[Int, _]` lookups on the connection hot
 * path.
 *
 * Layout: three parallel arrays (keys, values, slot states), linear probing,
 * power-of-two capacity. Keys never box, so a `get` on a dense client stream id
 * is one multiply, one xor-shift, and one array probe per collision instead of
 * a `ConcurrentHashMap.get` (boxed key, per-node volatile reads, hash spread).
 *
 * Slot states are explicit (`Empty`/`Full`/`Tombstone`) rather than a
 * generation counter, so `remove` is O(1) and an id can be re-inserted later
 * without a full rehash: `put` reuses the first tombstone it probed over.
 * Tombstones are dropped by the same rehash that grows the table, and a rehash
 * resets occupancy to the live count, so re-inserting a comparable set of ids
 * (the normal connection pattern) reuses tombstone slots and does not grow the
 * table. Like `ConcurrentHashMap`, the table only grows; it never shrinks.
 *
 * Sizing: capacity starts at the constructor's request (rounded up to a power
 * of two, minimum [[H2IntTable.InitialCapacity]]) and doubles at 3/4 occupancy
 * (live entries plus tombstones), leaving at least a quarter of the slots empty
 * so probes always terminate.
 *
 * Threading: this class is deliberately **not** thread-safe. It is a plain
 * mutable structure with no locks, fences, or concurrent iteration guarantees;
 * every caller must serialize access. Values must be non-null (a `null` return
 * from [[get]]/[[remove]] means "absent"). Both users do:
 *   - [[H2Connection]] owns a private monitor (`streamsLock`) held only for the
 *     duration of one probe (no I/O, no callbacks).
 *   - [[FlowController]] touches its table only while holding its existing
 *     `ReentrantLock`, which already guarded every mutation of the old map.
 *
 * Iteration ([[foreach]]) walks the slot array in physical order and must not
 * be used to mutate the table.
 */
private[http] final class H2IntTable[V <: AnyRef](initialCapacity: Int = H2IntTable.InitialCapacity) {
  import H2IntTable.{Empty, Full, Tombstone}

  private var keys: Array[Int]      = new Array[Int](H2IntTable.capacityFor(initialCapacity))
  private var values: Array[AnyRef] = new Array[AnyRef](keys.length)
  private var states: Array[Byte]   = new Array[Byte](keys.length)
  private var mask: Int             = keys.length - 1
  private var elements: Int         = 0
  private var occupied: Int         = 0

  /** Number of live entries (tombstones excluded). */
  def size: Int = elements

  def isEmpty: Boolean = elements == 0

  /** Slot count: always a power of two. Exposed for tests and benchmarks. */
  def capacity: Int = keys.length

  /** Returns the value mapped to `key`, or `null` when absent. */
  def get(key: Int): V = {
    var index = H2IntTable.index(key, mask)
    var state = states(index)
    while (state != Empty) {
      if (state == Full && keys(index) == key) return values(index).asInstanceOf[V]
      index = (index + 1) & mask
      state = states(index)
    }
    null.asInstanceOf[V]
  }

  def contains(key: Int): Boolean = {
    var index = H2IntTable.index(key, mask)
    var state = states(index)
    while (state != Empty) {
      if (state == Full && keys(index) == key) return true
      index = (index + 1) & mask
      state = states(index)
    }
    false
  }

  /**
   * Maps `key` to `value`, returning the previous value or `null`. Inserting an
   * id that is absent (including one with a tombstone slot) grows `size` by
   * one.
   */
  def put(key: Int, value: V): V = {
    var index    = H2IntTable.index(key, mask)
    var insertAt = -1
    var state    = states(index)
    while (state != Empty) {
      if (state == Full && keys(index) == key) {
        val previous = values(index).asInstanceOf[V]
        values(index) = value
        return previous
      }
      if (state == Tombstone && insertAt < 0) insertAt = index
      index = (index + 1) & mask
      state = states(index)
    }
    if (insertAt >= 0) index = insertAt
    else occupied += 1
    keys(index) = key
    values(index) = value
    states(index) = Full
    elements += 1
    if (occupied >= (keys.length >> 1) + (keys.length >> 2)) rehash()
    null.asInstanceOf[V]
  }

  /** Removes `key`, returning its value or `null` when absent. */
  def remove(key: Int): V = {
    var index = H2IntTable.index(key, mask)
    var state = states(index)
    while (state != Empty) {
      if (state == Full && keys(index) == key) {
        val previous = values(index).asInstanceOf[V]
        values(index) = null
        states(index) = Tombstone
        elements -= 1
        return previous
      }
      index = (index + 1) & mask
      state = states(index)
    }
    null.asInstanceOf[V]
  }

  /** Drops every entry, keeping the current capacity. */
  def clear(): Unit = {
    java.util.Arrays.fill(states, Empty)
    java.util.Arrays.fill(values, null)
    elements = 0
    occupied = 0
  }

  /**
   * Visits every live entry in unspecified (physical slot) order; do not
   * mutate.
   */
  def foreach(f: (Int, V) => Unit): Unit = {
    var index = 0
    while (index < states.length) {
      if (states(index) == Full) f(keys(index), values(index).asInstanceOf[V])
      index += 1
    }
  }

  /**
   * Re-inserts the live entries into a slot array twice the size (capped at
   * [[H2IntTable.MaxCapacity]]), dropping every tombstone. `keys`/`values`/
   * `states` are replaced before any re-insert, so the old arrays stay readable
   * for the whole move.
   */
  private def rehash(): Unit = {
    val oldKeys                   = keys
    val oldValues                 = values
    val oldStates                 = states
    val current                   = oldKeys.length
    val next                      = if (current >= H2IntTable.MaxCapacity) current else current << 1
    val nextKeys: Array[Int]      = new Array[Int](next)
    val nextValues: Array[AnyRef] = new Array[AnyRef](next)
    val nextStates: Array[Byte]   = new Array[Byte](next)
    val nextMask                  = next - 1
    var index                     = 0
    while (index < current) {
      if (oldStates(index) == Full) {
        var target = H2IntTable.index(oldKeys(index), nextMask)
        while (nextStates(target) != Empty) target = (target + 1) & nextMask
        nextKeys(target) = oldKeys(index)
        nextValues(target) = oldValues(index)
        nextStates(target) = Full
      }
      index += 1
    }
    keys = nextKeys
    values = nextValues
    states = nextStates
    mask = nextMask
    occupied = elements
  }
}

private[http] object H2IntTable {

  /**
   * Minimum slot count; a connection table starts at whatever the caller asks
   * for, but never below this.
   */
  val InitialCapacity: Int = 16

  /**
   * Hard cap on slots: only guards the doubling shift against int overflow. Any
   * real connection's live stream count is bounded by the peer's
   * SETTINGS_MAX_CONCURRENT_STREAMS, orders of magnitude below this.
   */
  private val MaxCapacity: Int = 1 << 30

  private val Empty: Byte     = 0
  private val Full: Byte      = 1
  private val Tombstone: Byte = 2

  /** Smallest power of two >= `requested`, floored at [[InitialCapacity]]. */
  def capacityFor(requested: Int): Int = {
    var capacity = InitialCapacity
    while (capacity < requested && capacity < MaxCapacity) capacity <<= 1
    capacity
  }

  /**
   * Multiplicative (Fibonacci) spread, then fold the high bits down, then mask
   * to the slot count (a power of two). Integer multiply distributes the dense,
   * monotonically increasing client stream ids over the slot array without the
   * boxed-key hash the previous map paid per lookup.
   */
  private def index(key: Int, mask: Int): Int = {
    val mixed = key * 0x9e3779b1
    (mixed ^ (mixed >>> 16)) & mask
  }
}
