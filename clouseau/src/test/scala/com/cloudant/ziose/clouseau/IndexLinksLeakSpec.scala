/*
 * Needs epmd (port 4369), which `make build` starts.
 *
 * sbt 'clouseau/testOnly com.cloudant.ziose.clouseau.IndexLinksLeakSpec'
 *
 * Drives the real IndexManagerService and IndexService from a raw JInterface
 * node that plays dbcore: it sends the same `{'$gen_call', ..., {open, ...}}`
 * over the wire, so Clouseau links the new index to a remote pid. Then each
 * test tears the indexes down in a different way and checks that the
 * connection's link table goes back to where it started.
 */
package com.cloudant.ziose.clouseau

import com.cloudant.ziose.core.Codec
import com.cloudant.ziose.otp.OTPProcessContext
import com.cloudant.ziose.scalang.ServiceContext
import com.ericsson.otp.erlang._
import org.junit.runner.RunWith
import zio._
import zio.test._
import zio.test.junit.{JUnitRunnableSpec, ZTestJUnitRunner}

@RunWith(classOf[ZTestJUnitRunner])
class IndexLinksLeakSpec extends JUnitRunnableSpec {
  val TIMEOUT_SUITE = 5.minutes
  val environment   = Utils.testEnvironment(1, 1, "LinksLeak") ++ Utils.logger
  val N             = 30

  private def atom(s: String)                                            = new OtpErlangAtom(s)
  private def bin(s: String)                                             = new OtpErlangBinary(s.getBytes("UTF-8"))
  private def tuple(elems: OtpErlangObject*)                             = new OtpErlangTuple(elems.toArray)
  private def call(mb: OtpMbox, ref: OtpErlangRef, req: OtpErlangObject) =
    tuple(atom("$gen_call"), tuple(mb.self, ref), req)

  /** A fake dbcore: one OtpNode, one mailbox per open index (the dreyfus_index process). */
  class Dbcore(manager: OtpErlangPid) {
    @volatile var linkCount: () => Int = () => 0
    @volatile var peak                 = 0
    // keep the mailboxes reachable: a collected OtpMbox closes itself and looks like dbcore exiting
    val mailboxes = new java.util.concurrent.CopyOnWriteArrayList[OtpMbox]()
    val node      = new OtpNode(s"dbcore${java.lang.System.nanoTime}@127.0.0.1", "testCookie")

    def rpc(mb: OtpMbox, req: OtpErlangObject): OtpErlangObject = {
      val ref = node.createRef()
      mb.send(manager, call(mb, ref, req))
      val reply = mb.receive(10000).asInstanceOf[OtpErlangTuple]
      if (reply.elementAt(0) != ref) throw new IllegalStateException(s"unexpected reply $reply")
      reply.elementAt(1)
    }

    def open(path: String): OtpMbox = {
      val mb = node.createMbox()
      val r  = rpc(mb, tuple(atom("open"), mb.self, bin(path), bin("standard"))).asInstanceOf[OtpErlangTuple]
      if (r.elementAt(0) != atom("ok")) throw new IllegalStateException(s"open failed: $r")
      mailboxes.add(mb)
      peak = peak max linkCount()
      mb
    }

    def close(): Unit = node.close()
  }

  /** Link table entries Clouseau holds for the connection to the fake dbcore. */
  private def links(manager: OTPProcessContext, dbcore: Dbcore): Int =
    LinkTable.size(manager.mailbox.mbox, dbcore.node.node())

  private def awaitLinks(manager: OTPProcessContext, dbcore: Dbcore, atMost: Int) = ZIO.attemptBlocking {
    val deadline = java.lang.System.currentTimeMillis() + 10000
    while (links(manager, dbcore) > atMost && java.lang.System.currentTimeMillis() < deadline) Thread.sleep(20)
    links(manager, dbcore)
  }

  /**
   * Starts an index manager with the given cache size and a fake dbcore connected to it. Runs `body`, then returns the
   * link count after it.
   */
  private def scenario(clouseauCfg: ClouseauConfiguration)(body: (Dbcore, OtpErlangPid) => Unit)(atMost: Int) =
    ZIO.scoped {
      for {
        node <- Utils.clouseauNode
        cfg  <- Utils.mkConfig(clouseauCfg)
        val ctx = new ServiceContext[Configuration] { val args: Configuration = cfg }
        manager <- node.spawnServiceZIO[IndexManagerService, Configuration](
          IndexManagerServiceBuilder.make(node, ctx)
        )
        mctx       = manager.ctx.asInstanceOf[OTPProcessContext]
        managerPid = manager.self.pid.toOtpErlangObject.asInstanceOf[OtpErlangPid]
        dbcore <- ZIO.acquireRelease(ZIO.attemptBlocking(new Dbcore(managerPid)))(d =>
          ZIO.attemptBlockingInterrupt(d.close()).timeout(5.seconds).ignore
        )
        // establish the connection and note what is there before any index is opened
        _ <- ZIO.attemptBlocking(dbcore.rpc(dbcore.node.createMbox(), atom("ping")))
        before = links(mctx, dbcore)
        _      = dbcore.linkCount = () => links(mctx, dbcore)
        _     <- ZIO.attemptBlocking(body(dbcore, managerPid))
        after <- awaitLinks(mctx, dbcore, before + atMost)
        _     <- manager.exit(Codec.fromScala('normal))
      } yield (before, dbcore.peak, after)
    }

  val suiteTests: Spec[Any, Throwable] = {
    suite("index link table")(
      test("cache evictions") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 3)) { (d, _) =>
            // every open past the third evicts the oldest index
            (1 to N).foreach(i => d.open(s"leak_evict_$i"))
          }(atMost = 4)
        } yield assertTrue(r._2 > r._1, r._3 <= r._1 + 4)
      },
      test("clouseau closes every index, dbcore peers still alive") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { (d, _) =>
            (1 to N).foreach(i => d.open(s"leak_close_$i"))
            d.rpc(d.node.createMbox(), atom("close_lru"))
          }(atMost = 0)
        } yield assertTrue(r._2 > r._1, r._3 == r._1)
      },
      test("dbcore side exits first (shutdown)") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { (d, _) =>
            (1 to N).map(i => d.open(s"leak_peerexit_$i")).foreach(_.exit("shutdown"))
          }(atMost = 0)
        } yield assertTrue(r._2 > r._1, r._3 == r._1)
      },
      test("dbcore side exits first (normal)") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { (d, _) =>
            (1 to N).map(i => d.open(s"leak_peernormal_$i")).foreach(_.exit("normal"))
          }(atMost = 0)
        } yield assertTrue(r._2 > r._1, r._3 == r._1)
      },
      test("dbcore side exits first (error reason)") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { (d, _) =>
            (1 to N)
              .map(i => d.open(s"leak_peererr_$i"))
              .foreach(_.exit(tuple(atom("index_died"), atom("boom"))))
          }(atMost = 0)
        } yield assertTrue(r._2 > r._1, r._3 == r._1)
      },
      test("clouseau closes idle indexes") {
        for {
          r <- scenario(
            ClouseauConfiguration(max_indexes_open = 1000, close_if_idle = true, idle_check_interval_secs = 1)
          ) { (d, _) =>
            (1 to N).foreach(i => d.open(s"leak_idle_$i"))
          }(atMost = 0)
        } yield assertTrue(r._2 > r._1, r._3 == r._1)
      },
      test("index deleted") {
        for {
          r <- scenario(ClouseauConfiguration(max_indexes_open = 1000)) { (d, _) =>
            (1 to N).foreach { i =>
              val p = s"leak_delete_$i"
              d.open(p)
              // Not from the index mailbox: it is linked to the index, which exits with 'deleted'
              d.rpc(d.node.createMbox(), tuple(atom("delete"), bin(p)))
            }
          }(atMost = 0)
        } yield assertTrue(r._2 > r._1, r._3 == r._1)
      }
    ).provideLayer(environment) @@ TestAspect.withLiveClock @@ TestAspect.sequential
  }

  def spec: Spec[Any, Throwable] = suite("IndexLinksLeakSpec")(suiteTests) @@ TestAspect.timeout(TIMEOUT_SUITE)
}
