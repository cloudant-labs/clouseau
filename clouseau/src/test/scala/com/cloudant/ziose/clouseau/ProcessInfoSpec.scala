/*
 * Guards against the Clouseau index manager (`main`) crashing when a cached index terminates
 * while the manager asks whether it is still alive. The manager failed with
 *
 *   HandleCallCBError.onMessage[$gen_call] (err=Interrupted by thread "zio-fiber-N")
 *
 * because `Queue.size` on the terminated actor's shut down mailbox queue interrupts the caller.
 * For CouchDB this means HTTP 500 on the search requests waiting on the manager, and a manager
 * restarted with an empty index cache that no longer enforces `max_indexes_open` for the
 * indexes that were already open.
 *
 * The race cannot be forced, so these tests use a stale actor reference: the state the manager
 * is in when the actor terminates between the exchange lookup and the queue size read.
 *
 *   sbt 'clouseau/testOnly com.cloudant.ziose.clouseau.ProcessInfoSpec'
 */
package com.cloudant.ziose.clouseau

import org.junit.runner.RunWith
import zio._
import zio.test._
import zio.test.junit.{JUnitRunnableSpec, ZTestJUnitRunner}

import com.cloudant.ziose.core
import com.cloudant.ziose.core.ZioSupport
import com.cloudant.ziose.test.helpers.TestRunner

@RunWith(classOf[ZTestJUnitRunner])
class ProcessInfoSpec extends JUnitRunnableSpec with ZioSupport {
  val WAIT = 500.milliseconds

  private def actorOf(handle: TestServiceHandle) =
    handle.actor.asInstanceOf[core.AddressableActor[_ <: core.Actor, _ <: core.ProcessContext]]

  val suiteSpec: Spec[Any, Throwable] =
    suite("process info of terminated actors")(
      test("a live actor has process info")(
        for {
          node  <- Utils.clouseauNode
          actor <- TestService.start(node, "ProcessInfo.Live")
          info  <- core.ProcessInfo.fromOption(actorOf(actor))
          _     <- actor.stopWithReason("normal")
        } yield assertTrue(info.isDefined)
      ),
      test("a terminated actor is reported as gone, not as an interrupt")(
        for {
          node  <- Utils.clouseauNode
          actor <- TestService.start(node, "ProcessInfo.Terminated")
          _     <- actor.exit(core.Codec.EAtom("some_reason"))
          _     <- ZIO.sleep(WAIT)
          // the interrupt the manager died of
          raw  <- core.ProcessInfo.from(actorOf(actor)).exit
          info <- core.ProcessInfo.fromOption(actorOf(actor))
        } yield assertTrue(raw.isFailure, info.isEmpty)
      ),
      test("unsafeRunAndGet of a terminated actor does not throw into the caller")(
        for {
          node  <- Utils.clouseauNode
          actor <- TestService.start(node, "ProcessInfo.Blocking")
          _     <- actor.exit(core.Codec.EAtom("some_reason"))
          _     <- ZIO.sleep(WAIT)
          // same call shape as IndexManagerService.isProcessAlive
          res <- ZIO.attemptBlocking(core.ProcessInfo.fromOption(actorOf(actor)).unsafeRunAndGet).either
        } yield assertTrue(res == Right(None))
      )
    ).provideLayer(Utils.testEnvironment(1, 1, "ProcessInfo")) @@ TestAspect.withLiveClock @@ TestAspect.sequential

  def spec: Spec[Any, Throwable] = suite("ProcessInfoSpec")(suiteSpec)
}

object ProcessInfoSpecMain {
  def main(args: Array[String]): Unit = {
    TestRunner.runSpec("ProcessInfoSpec", new ProcessInfoSpec().spec)
  }
}
