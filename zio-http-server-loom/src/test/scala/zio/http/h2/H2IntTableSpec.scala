package zio.http.h2

import scala.collection.mutable
import scala.util.Random

import zio._
import zio.test._

/**
 * Behavior of the per-connection int-keyed stream table: id insert/lookup/
 * remove/reinsert, growth, tombstone purge, high stream ids, iteration, and a
 * randomized model check against a `Map[Int, String]` oracle.
 *
 * The table is not thread-safe by design (see [[H2IntTable]]); the callers'
 * serialization is exercised by the connection and flow-control suites.
 */
object H2IntTableSpec extends ZIOSpecDefault {

  override def spec: Spec[TestEnvironment & Scope, Any] =
    suite("H2IntTableSpec")(
      test("put returns the previous value and get reads the latest one") {
        val table = new H2IntTable[String]()
        val first = table.put(1, "a")
        val again = table.put(1, "b")

        assertTrue(
          first == null,
          again == "a",
          table.get(1) == "b",
          table.size == 1,
          table.contains(1),
        )
      },
      test("remove returns the value, forgets the id and allows reinsertion") {
        val table = new H2IntTable[String]()
        table.put(1, "a")
        table.put(3, "c")

        val removed             = table.remove(1)
        val afterRemoveGetOne   = table.get(1)
        val afterRemoveGetThree = table.get(3)
        val afterRemoveContains = table.contains(1)
        val afterRemoveSize     = table.size
        val secondRemove        = table.remove(1)
        val unknownRemove       = table.remove(99)

        val reinserted        = table.put(1, "again")
        val afterReinsertGet  = table.get(1)
        val afterReinsertSize = table.size
        val reinsertedRemove  = table.remove(1)
        val afterFinalGet     = table.get(1)

        assertTrue(
          removed == "a",
          afterRemoveGetOne == null,
          afterRemoveGetThree == "c",
          !afterRemoveContains,
          afterRemoveSize == 1,
          secondRemove == null,
          unknownRemove == null,
          reinserted == null,
          afterReinsertGet == "again",
          afterReinsertSize == 2,
          reinsertedRemove == "again",
          afterFinalGet == null,
        )
      },
      test("an empty table reports empty and misses every id") {
        val table = new H2IntTable[String]()

        assertTrue(
          table.isEmpty,
          table.size == 0,
          table.get(0) == null,
          table.get(1) == null,
          table.get(Int.MaxValue) == null,
          !table.contains(7),
        )
      },
      test("growth past the initial slot count keeps every live id") {
        val table = new H2IntTable[String]()

        var id = 1
        while (id < 2000) {
          table.put(id, "s" + id)
          id += 2
        }

        var missing = 0
        id = 1
        while (id < 2000) {
          if (table.get(id) != "s" + id) missing += 1
          id += 2
        }

        assertTrue(
          table.size == 1000,
          missing == 0,
          table.capacity > H2IntTable.InitialCapacity,
          table.get(2000) == null,
        )
      },
      test("high-water stream ids stay addressable next to small ones") {
        val table = new H2IntTable[String]()
        val ids   = List(1, 3, 1 << 20, (1 << 30) + 1, Int.MaxValue - 4, Int.MaxValue)

        ids.foreach(id => table.put(id, "id-" + id))

        val wrong = ids.filter(id => table.get(id) != "id-" + id)
        val extra = ids.map(id => table.remove(id)).filter(_ == null)

        assertTrue(
          wrong.isEmpty,
          extra.isEmpty,
          table.size == 0,
          table.isEmpty,
        )
      },
      test("foreach visits every live entry exactly once and skips removed ones") {
        val table = new H2IntTable[String]()
        val live  = mutable.Map.empty[Int, String]

        var id = 1
        while (id < 200) {
          table.put(id, "s" + id)
          live.update(id, "s" + id)
          id += 2
        }
        // Leave tombstones behind, then delete a couple of still-live ids.
        List(5, 47, 101).foreach { removed =>
          table.remove(removed)
          live.remove(removed)
        }

        val seen = mutable.Map.empty[Int, String]
        table.foreach((key, value) => seen.update(key, value))

        assertTrue(
          seen == live,
          seen.size == table.size,
        )
      },
      test("id churn keeps size exact and capacity bounded by the reused slot set") {
        val table = new H2IntTable[String]()

        var round = 0
        while (round < 20) {
          var id = 1
          while (id < 200) {
            table.put(id, "round" + round + "-" + id)
            id += 2
          }
          id = 1
          while (id < 200) {
            table.remove(id)
            id += 2
          }
          round += 1
        }

        val afterChurnEmpty = table.isEmpty
        val afterChurnSize  = table.size
        // 20 rounds of the same 100 ids: capacity settles at 256 slots for 100
        // live entries. It only stays there because re-inserting an id reuses a
        // tombstone slot; a table that instead charged a fresh slot per churn
        // round would need > 4096 slots by now.
        val afterChurnCap   = table.capacity
        table.put(1, "fresh")
        val freshValue      = table.get(1)
        val freshSize       = table.size

        assertTrue(
          afterChurnEmpty,
          afterChurnSize == 0,
          afterChurnCap <= 512,
          freshValue == "fresh",
          freshSize == 1,
        )
      },
      test("clear drops every entry but keeps the slot count") {
        val table    = new H2IntTable[String]()
        table.put(1, "a")
        table.put(3, "b")
        table.put(5, "c")
        val capacity = table.capacity

        table.clear()

        val clearedEmpty    = table.isEmpty
        val clearedSize     = table.size
        val clearedCapacity = table.capacity
        val clearedOne      = table.get(1)
        val clearedThree    = table.get(3)
        val clearedFive     = table.get(5)

        table.put(3, "again")
        val revivedValue = table.get(3)
        val revivedSize  = table.size

        assertTrue(
          clearedEmpty,
          clearedSize == 0,
          clearedCapacity == capacity,
          clearedOne == null,
          clearedThree == null,
          clearedFive == null,
          revivedValue == "again",
          revivedSize == 1,
        )
      },
      test("requested capacity is rounded up to a power of two, floored at the minimum") {
        assertTrue(
          H2IntTable.capacityFor(0) == H2IntTable.InitialCapacity,
          H2IntTable.capacityFor(1) == H2IntTable.InitialCapacity,
          H2IntTable.capacityFor(H2IntTable.InitialCapacity) == H2IntTable.InitialCapacity,
          H2IntTable.capacityFor(H2IntTable.InitialCapacity + 1) == H2IntTable.InitialCapacity * 2,
          H2IntTable.capacityFor(100) == 128,
          new H2IntTable[String](3).capacity == H2IntTable.InitialCapacity,
          new H2IntTable[String](100).capacity == 128,
        )
      },
      test("randomized put/remove/get sequence matches a Map oracle") {
        val random     = new Random(20260518L)
        val table      = new H2IntTable[String]()
        val oracle     = mutable.Map.empty[Int, String]
        var mismatches = List.empty[String]
        var step       = 0
        while (step < 5000 && mismatches.isEmpty) {
          val key    = randomKey(random)
          val before = oracle.getOrElse(key, null)
          random.nextInt(100) match {
            case n if n < 45 =>
              val value  = "v" + step
              val actual = table.put(key, value)
              if (actual != before) mismatches = s"put($key) returned $actual, expected $before" :: mismatches
              oracle.update(key, value)
            case n if n < 75 =>
              val actual = table.remove(key)
              if (actual != before) mismatches = s"remove($key) returned $actual, expected $before" :: mismatches
              oracle.remove(key)
            case _           =>
              val actual = table.get(key)
              if (actual != before) mismatches = s"get($key) returned $actual, expected $before" :: mismatches
          }
          if (table.contains(key) != oracle.contains(key))
            mismatches = s"contains($key) disagreed at step $step" :: mismatches
          if (table.size != oracle.size)
            mismatches = s"size ${table.size} != oracle ${oracle.size} at step $step" :: mismatches
          step += 1
        }
        assertTrue(
          mismatches.isEmpty,
          table.size == oracle.size,
          table.isEmpty == oracle.isEmpty,
        )
      },
      test("randomized grow/shrink churn drains to empty and still serves every id") {
        val random     = new Random(787L)
        val table      = new H2IntTable[String]()
        val oracle     = mutable.Map.empty[Int, String]
        var mismatches = List.empty[String]

        var cycle = 0
        while (cycle < 12) {
          val live = 1 + random.nextInt(400)
          var i    = 0
          while (i < live) {
            val key   = 2 * random.nextInt(4096) + 1
            val value = "c" + cycle + "-" + i
            table.put(key, value)
            oracle.update(key, value)
            i += 1
          }
          oracle.keys.toList.foreach { key =>
            if (table.remove(key) != oracle(key))
              mismatches = s"drain remove($key) returned an unexpected value" :: mismatches
            oracle.remove(key)
          }
          if (!table.isEmpty) mismatches = s"cycle $cycle left ${table.size} entries" :: mismatches
          if (!mismatches.isEmpty) cycle = 12 else cycle += 1
        }

        assertTrue(mismatches.isEmpty, table.isEmpty, table.size == 0)
      },
    )

  /** Dense odd client ids mixed with sparse and near-overflow ids. */
  private def randomKey(random: Random): Int =
    random.nextInt(5) match {
      case 0 => 2 * random.nextInt(32) + 1
      case 1 => 2 * random.nextInt(4096) + 1
      case 2 => 2 * random.nextInt(16384) + 1
      case 3 => (Int.MaxValue - random.nextInt(1024)) | 1
      case _ => 2 * random.nextInt(200) + 1
    }
}
