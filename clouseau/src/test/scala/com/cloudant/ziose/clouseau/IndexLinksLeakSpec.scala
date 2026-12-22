/*
 * Needs epmd (port 4369), which `make build` starts.
 *
 * sbt 'clouseau/testOnly com.cloudant.ziose.clouseau.IndexLinksLeakSpec'
 *
 * Drives the real IndexManagerService and IndexService from a raw JInterface
 * node that plays CouchDB (see FakeCouchDB), so Clouseau links each new index to
 * a remote pid. Then each test tears the indexes down in a different way and
 * checks that the connection's link table goes back to where it started.
 */
package com.cloudant.ziose.clouseau

import com.cloudant.ziose.clouseau.helpers.FakeCouchDB
import com.cloudant.ziose.clouseau.helpers.FakeCouchDB.{atom, bin, peerExits, tuple}
import com.cloudant.ziose.core.Codec
import com.cloudant.ziose.otp.OTPProcessContext
import com.cloudant.ziose.scalang.ServiceContext
import org.junit.runner.RunWith
import zio._
import zio.test._
import zio.test.junit.{JUnitRunnableSpec, ZTestJUnitRunner}

@RunWith(classOf[ZTestJUnitRunner])
class IndexLinksLeakSpec extends JUnitRunnableSpec {
  val TIMEOUT_SUITE = 5.minutes
  val environment   = Utils.testEnvironment(1, 1, "LinksLeak") ++ Utils.logger
  val N             = 30

  /** Polls until the link table has at most `atMost` entries. Fails if that doesn't happen within 10 seconds. */
  private def awaitLinks(couchdb: FakeCouchDB, atMost: Int) =
    (ZIO.sleep(20.millis) *> ZIO.succeed(couchdb.links))
      .repeatUntil(_ <= atMost)
      .timeoutFail(
        new IllegalStateException(s"Link table did not drop to $atMost entries within 10 seconds (${couchdb.links})")
      )(10.seconds)
      .unit

  /** Link table size before the scenario, the most it reached, and how long the scenario took. */
  case class LinkCounts(before: Int, peak: Int, elapsedMillis: Long)

  /**
   * Starts an index manager and a fake CouchDB connected to it, runs `body`, then waits for the link table to get back
   * to within `atMost` of where it started.
   */
  private def scenario(clouseauCfg: ClouseauConfiguration)(body: FakeCouchDB => Unit)(atMost: Int) =
    ZIO.scoped {
      for {
        node <- Utils.clouseauNode
        cfg  <- Utils.mkConfig(clouseauCfg)
        val ctx = new ServiceContext[Configuration] { val args: Configuration = cfg }
        manager <- node.spawnServiceZIO[IndexManagerService, Configuration](
          IndexManagerServiceBuilder.make(node, ctx)
        )
        couchdb <- ZIO.acquireRelease(
          ZIO.attemptBlocking(new FakeCouchDB(manager.ctx.asInstanceOf[OTPProcessContext]))
        )(d => ZIO.attemptBlockingInterrupt(d.close()).timeout(5.seconds).ignore)
        // establish the connection and note what is there before any index is opened
        _      <- ZIO.attemptBlocking(couchdb.rpc(couchdb.node.createMbox(), atom("ping")))
        before <- ZIO.succeed(couchdb.links)
        start  <- Clock.nanoTime
        _      <- ZIO.attemptBlocking(body(couchdb))
        _      <- awaitLinks(couchdb, before + atMost)
        end    <- Clock.nanoTime
        _      <- manager.exit(Codec.fromScala('normal))
      } yield LinkCounts(before, couchdb.peakLinks, (end - start) / 1000000)
    }

  /** Runs a scenario and checks that the link table grew while the indexes were open. */
  private def leakTest(name: String, cfg: ClouseauConfiguration, atMost: Int = 0)(body: FakeCouchDB => Unit) =
    test(name) {
      scenario(cfg)(body)(atMost).map(r => assertTrue(r.peak > r.before))
    }

  private def roomyCache = ClouseauConfiguration(max_indexes_open = 1000)

  val suiteTests: Spec[Any, Throwable] = {
    val tests = Seq(
      // The eviction check runs before the new index is added, so the cache settles at max_indexes_open + 1.
      leakTest("cache evictions", ClouseauConfiguration(max_indexes_open = 3), atMost = 4) { d =>
        (1 to N).foreach(i => d.open(s"leak_evict_$i"))
      },
      leakTest("clouseau closes every index, CouchDB peers still alive", roomyCache) { d =>
        (1 to N).foreach(i => d.open(s"leak_close_$i"))
        d.rpc(d.node.createMbox(), atom("close_lru"))
      },
      leakTest("index deleted", roomyCache) { d =>
        (1 to N).foreach { i =>
          val p = s"leak_delete_$i"
          d.open(p)
          // Not from the index mailbox: it is linked to the index, which exits with 'deleted'
          d.rpc(d.node.createMbox(), tuple(atom("delete"), bin(p)))
        }
      },
      test("clouseau closes idle indexes") {
        // A new index counts as idle and the timer first fires after one interval, so each index closes on its first
        // tick, which is at least 1 second away. awaitLinks polls rather than sleeping, so the test doesn't depend on
        // that; the elapsed check just confirms the idle timer did it, since the cache is too big to evict anything.
        scenario(ClouseauConfiguration(max_indexes_open = 1000, close_if_idle = true, idle_check_interval_secs = 1)) {
          d => (1 to N).foreach(i => d.open(s"leak_idle_$i"))
        }(atMost = 0).map(r => assertTrue(r.peak > r.before, r.elapsedMillis >= 1000))
      }
    ) ++ peerExits.map { case (label, reason) =>
      leakTest(s"CouchDB side exits first ($label)", roomyCache) { d =>
        (1 to N).map(i => d.open(s"leak_peerexit_${label.replace(' ', '_')}_$i")).foreach(_.exit(reason))
      }
    }
    suite("index link table")(tests: _*)
      .provideLayer(environment) @@ TestAspect.withLiveClock @@ TestAspect.sequential
  }

  def spec: Spec[Any, Throwable] = suite("IndexLinksLeakSpec")(suiteTests) @@ TestAspect.timeout(TIMEOUT_SUITE)
}
