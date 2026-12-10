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
import com.cloudant.ziose.clouseau.helpers.FakeCouchDB.{atom, bin, tuple}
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
      )(10.seconds) *>
      ZIO.succeed(couchdb.links)

  /** Link table entries before and after a scenario, and the most it held while indexes were open. */
  case class LinkCounts(before: Int, peak: Int, after: Int)

  /**
   * Starts an index manager with the given cache size and a fake CouchDB connected to it. Runs `body`, then returns the
   * link counts around it.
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
        _      <- ZIO.attemptBlocking(body(couchdb))
        after  <- awaitLinks(couchdb, before + atMost)
        _      <- manager.exit(Codec.fromScala('normal))
      } yield LinkCounts(before, couchdb.peakLinks, after)
    }

  val suiteTests: Spec[Any, Throwable] = {
    suite("index link table")(
      test("cache evictions") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 3)) { d =>
            // every open past the third evicts the oldest index
            (1 to N).foreach(i => d.open(s"leak_evict_$i"))
          }(atMost = 4)
        } yield assertTrue(r.peak > r.before, r.after <= r.before + 4)
      },
      test("clouseau closes every index, CouchDB peers still alive") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { d =>
            (1 to N).foreach(i => d.open(s"leak_close_$i"))
            d.rpc(d.node.createMbox(), atom("close_lru"))
          }(atMost = 0)
        } yield assertTrue(r.peak > r.before, r.after == r.before)
      },
      test("CouchDB side exits first (shutdown)") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { d =>
            (1 to N).map(i => d.open(s"leak_peerexit_$i")).foreach(_.exit("shutdown"))
          }(atMost = 0)
        } yield assertTrue(r.peak > r.before, r.after == r.before)
      },
      test("CouchDB side exits first (normal)") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { d =>
            (1 to N).map(i => d.open(s"leak_peernormal_$i")).foreach(_.exit("normal"))
          }(atMost = 0)
        } yield assertTrue(r.peak > r.before, r.after == r.before)
      },
      test("CouchDB side exits first (error reason)") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { d =>
            (1 to N)
              .map(i => d.open(s"leak_peererr_$i"))
              .foreach(_.exit(tuple(atom("index_died"), atom("boom"))))
          }(atMost = 0)
        } yield assertTrue(r.peak > r.before, r.after == r.before)
      },
      test("clouseau closes idle indexes") {
        // An index closes on the first or second close_if_idle tick without activity, so with a 1 second interval this
        // takes 1-2 seconds. awaitLinks polls for that, and fails if the links don't drop.
        for {
          r <- scenario(
            ClouseauConfiguration(max_indexes_open = 1000, close_if_idle = true, idle_check_interval_secs = 1)
          ) { d =>
            (1 to N).foreach(i => d.open(s"leak_idle_$i"))
          }(atMost = 0)
        } yield assertTrue(r.peak > r.before, r.after == r.before)
      },
      test("index deleted") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { d =>
            (1 to N).foreach { i =>
              val p = s"leak_delete_$i"
              d.open(p)
              // Not from the index mailbox: it is linked to the index, which exits with 'deleted'
              d.rpc(d.node.createMbox(), tuple(atom("delete"), bin(p)))
            }
          }(atMost = 0)
        } yield assertTrue(r.peak > r.before, r.after == r.before)
      }
    ).provideLayer(environment) @@ TestAspect.withLiveClock @@ TestAspect.sequential
  }

  def spec: Spec[Any, Throwable] = suite("IndexLinksLeakSpec")(suiteTests) @@ TestAspect.timeout(TIMEOUT_SUITE)
}
