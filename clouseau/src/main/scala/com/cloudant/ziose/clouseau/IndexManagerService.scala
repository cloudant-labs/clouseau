// Licensed under the Apache License, Version 2.0 (the "License"); you may not
// use this file except in compliance with the License. You may obtain a copy of
// the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
// License for the specific language governing permissions and limitations under
// the License.

package com.cloudant.ziose.clouseau

import java.io.File
import java.io.IOException
import java.time.{ Duration, Instant }
import java.time.temporal.ChronoUnit
import java.util.HashMap
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.{ Map => JMap }
import scala.collection.mutable.{ Map, Set }
import _root_.com.cloudant.ziose.scalang

import scalang._

import scala.collection.JavaConverters._
import java.util.HashSet
import com.cloudant.ziose.core.{Address, ProcessContext, Codec}
import com.cloudant.ziose.otp.OTPProcessContext
import zio.ZIO

class IndexManagerService(ctx: ServiceContext[Configuration])(implicit adapter: Adapter[_, _]) extends Service(ctx) with Instrumented {

  private def isProcessAlive(pid: Pid): Boolean = {
    adapter.ctx match {
      case otpCtx: OTPProcessContext =>
        val address = Address.fromPid(pid.fromScala, adapter.workerId, adapter.workerNodeName)
        otpCtx.worker.processInfo(address).isDefined
      case _ =>
        ping(pid)
    }
  }

  class LRU(initialCapacity: Int = 100, loadFactor: Float = 0.75f, trackIndexAccesses: Boolean = false) {

    class InnerLRU(initialCapacity: Int, loadFactor: Float) extends LinkedHashMap[String, Pid](initialCapacity, loadFactor, true)

    val capacity = ctx.args.clouseau.max_indexes_open
    val lruMisses = metrics.counter("lru.misses")
    val lruEvictions = metrics.counter("lru.evictions")

    val pathToPid: JMap[String, Pid] = new InnerLRU(initialCapacity, loadFactor)
    val pidToPath: JMap[Pid, String] = new HashMap(initialCapacity, loadFactor)
    val indexesSeen: Option[JMap[String, Long]] =
      if (trackIndexAccesses) Some(new ConcurrentHashMap(initialCapacity, loadFactor))
      else None

    def get(path: String): Pid = {
      assert(pathToPid.size == pidToPath.size)
      val pid: Pid = pathToPid.get(path)
      if (!Option(pid).isDefined) {
        lruMisses += 1
      }
      pid
    }

    def put(path: String, pid: Pid) = {
      assert(pathToPid.size == pidToPath.size)
      enforceCapacity
      val prev = pathToPid.put(path, pid)
      pidToPath.remove(prev)
      pidToPath.put(pid, path)
      trackIndexesSeen(path)
    }

    def remove(pid: Pid) = {
      assert(pathToPid.size == pidToPath.size)
      val path = pidToPath.remove(pid)
      pathToPid.remove(path)
      if (Option(path).isDefined) {
        lruEvictions += 1
      }
    }

    def isEmpty: Boolean = {
      pidToPath.isEmpty
    }

    def close() = {
      pidToPath.asScala foreach {
        kv => kv._1 ! ('close, 'closing)
      }
    }

    def closeByPath(path: String) = {
      pidToPath.asScala foreach {
        kv =>
          if (kv._2.startsWith(path)) {
            logger.info("closing lru for " + path)
            kv._1 ! ('close, 'closing)
          }
      }
    }

    private val trackIndexesSeenRange = Duration.ofDays(7).toSeconds

    private def trackIndexesSeen(path: String) = {
      indexesSeen.map({ store =>
        val cutOff = now - trackIndexesSeenRange
        store.asScala.retain { case (_, timestamp) => timestamp >= cutOff }
        store.put(path, now)
      })
    }

    def numberOfIndexesSeenRecently(duration: Long) = indexesSeen match {
      case Some(store) =>
        val reference = now - duration
        store.asScala.count { case (_, timestamp) => timestamp >= reference }
      case None => 0
    }

    private def enforceCapacity() {
      var excess = pathToPid.size - capacity
      if (excess > 0) {
        val it = pathToPid.entrySet.iterator
        while (excess > 0 && it.hasNext) {
          val eldest = it.next
          eldest.getValue ! ('close, 'lru)
          excess -= 1
        }
      }
    }

    private def now: Long = ChronoUnit.SECONDS.between(Instant.EPOCH, Instant.now)

  }

  val logger = LoggerFactory.getLogger("clouseau.main")
  val rootDir = new File(ctx.args.clouseau.dir)
  val openTimer = metrics.timer("opens")
  val trackIndexATimes = ctx.args.clouseau.track_index_atimes
  val lru = new LRU(trackIndexAccesses = trackIndexATimes)
  val waiters = Map[String, List[((Pid, Any), Pid)]]()
  // deletes waiting on an in-flight open or directory delete
  val pendingDeletes = Map[String, List[(Pid, Any)]]()
  // paths whose directory is being removed on a forked fiber
  val deleting = Set[String]()
  // opens that came in during a delete, replayed once it finishes
  val deferredOpens = Map[String, (AnalyzerOptions, List[((Pid, Any), Pid)])]()
  val countLocksEnabled = ctx.args.clouseau.count_locks
  if (countLocksEnabled) {
    val lockClass = Class.forName("org.apache.lucene.store.NativeFSLock")
    val field = lockClass.getDeclaredField("LOCK_HELD")
    field.setAccessible(true)
    val LOCK_HELD = field.get(null).asInstanceOf[HashSet[String]]
    metrics.gauge("NativeFSLock.count")(getNativeFSLockHeldSize(LOCK_HELD.asScala))
  }

  if (trackIndexATimes) {
    val indexRecencyTimes = List(
      ("1m", Duration.ofMinutes(1)),
      ("1h", Duration.ofHours(1)),
      ("1d", Duration.ofDays(1)),
      ("1w", Duration.ofDays(7))
    )

    for ((label, time) <- indexRecencyTimes) {
      metrics.gauge(s"indexes.seen.${label}")(lru.numberOfIndexesSeenRecently(time.toSeconds))
    }
  }

  def getNativeFSLockHeldSize(lockHeld: scala.collection.mutable.Set[String]) = lockHeld.synchronized {
    lockHeld.size
  }

  override def handleInit(): Unit = {
    logger.debug(s"handleInit(capacity = ${adapter.capacity})")
  }

  override def onTermination[PContext <: ProcessContext](reason: Codec.ETerm, ctx: PContext) = {
    ZIO.logTrace("onTermination")
  }

  override def handleCall(tag: (Pid, Any), msg: Any): Any = msg match {
    case OpenIndexMsg(peer: Pid, path: String, options: AnalyzerOptions) =>
      val cachedPid = lru.get(path)
      if (cachedPid != null && isProcessAlive(cachedPid)) {
        node.link(peer, cachedPid)
        ('ok, cachedPid)
      } else {
        if (cachedPid != null) {
          lru.remove(cachedPid)
        }
        if (deleting.contains(path)) {
          // delete in flight for this path; hold the open until it finishes
          val (opts, queued) = deferredOpens.get(path) match {
            case Some((o, q)) => (o, q)
            case None         => (options, Nil)
          }
          deferredOpens.put(path, (opts, (tag, peer) :: queued))
        } else {
          waiters.get(path) match {
            case None =>
              startOpen(path, options)
              waiters.put(path, List((tag, peer)))
            case Some(list) =>
              waiters.put(path, (tag, peer) :: list)
          }
        }
        'noreply
      }
    case ('forward, path: String, msg: Any) =>
      lru.get(path) match {
        case null =>
          // TODO: re-open index? it should not happen
          ('forwarding_error, 'index_unavailable)
        case pid =>
          call(pid, msg)
      }
    case ('get_root_dir) =>
      ('ok, rootDir.getAbsolutePath())
    case DeleteDocMsg(path: String) =>
      lru.get(path) match {
        case null =>
          if (waiters.contains(path) || deleting.contains(path)) {
            // open or delete already in flight; defer the reply, don't report not_found
            pendingDeletes.put(path, tag :: pendingDeletes.getOrElse(path, Nil))
            'noreply
          } else {
            // nothing in flight; remove the directory and reply when it's gone
            startDelete(path)
            pendingDeletes.put(path, List(tag))
            'noreply
          }
        case pid: Pid =>
          pid ! 'delete
          'ok
      }
    case DiskSizeMsg(path: String) =>
      getDiskSize(path)
    case 'close_lru =>
      lru.close()
      'ok
    case CloseLRUByPathMsg(path: String) =>
      lru.closeByPath(path)
      'ok
    case 'version =>
      ('ok, getClass.getPackage.getImplementationVersion)
    case ('create_snapshot, indexName: String, snapshotDir: String) =>
      lru.get(indexName) match {
        case null =>
          createSnapshot(indexName, snapshotDir)
        case pid: Pid =>
          call(pid, ('create_snapshot, snapshotDir))
      }
  }

  override def handleInfo(msg: Any) = msg match {
    case ('open_ok, path: String, pid: Pid) =>
      lru.put(path, pid)
      monitor(pid)
      waiters.remove(path) match {
        case Some(list) =>
          for ((tag, peer) <- list) {
            node.link(peer, pid)
            Service.reply(tag, ('ok, pid))
          }
        case None => ()
      }
      // delete arrived during the open; index exists now, let it delete itself
      applyPendingDeletes(path, pid ! 'delete)
      'noreply
    case ('open_error, path: String, error: Any) =>
      replyAll(path, error)
      // open failed; if a delete was waiting, clean up the partial directory
      if (pendingDeletes.contains(path)) {
        startDelete(path)
      }
      'noreply
    case ('delete_done, path: String) =>
      deleting.remove(path)
      pendingDeletes.remove(path) match {
        case Some(tags) => for (tag <- tags) Service.reply(tag, 'ok)
        case None       => ()
      }
      // deferred opens can run now
      deferredOpens.remove(path) match {
        case Some((options, list)) =>
          startOpen(path, options)
          waiters.put(path, list)
        case None => ()
      }
      'noreply
    case ('touch_lru, path: String) =>
      lru.get(path)
      'noreply
  }

  override def trapMonitorExit(monitored: Any, ref: Reference, reason: Any) = monitored match {
    case pid: Pid =>
      lru.remove(pid)
    case _ =>
      'ignored
  }

  private def getDiskSize(path: String) = {
    val indexDir = new File(rootDir, path)
    val files = indexDir.list()
    if (files != null) {
      val size = files.foldLeft(0L)((acc, fileName) =>
        acc + (new File(indexDir, fileName)).length())
      ('ok, List(('disk_size, size)))
    } else {
      ('ok, List(('disk_size, 0)))
    }
  }

  private def createSnapshot(indexName: String, snapshotDir: String): Any = {
    val originDir = new File(rootDir, indexName)
    // As the index is closed, we snapshot every file.
    val files = originDir.list
    try {
      ExternalSnapshotDeletionPolicy.snapshot(originDir, new File(snapshotDir), files.toSeq.asJavaCollection)
      'ok
    } catch {
      case e: IllegalStateException =>
        ('error, e.getMessage)
      case e: IOException =>
        ('error, e.getMessage)
    }
  }

  private def replyAll(path: String, msg: Any) = {
    waiters.remove(path) match {
      case Some(list) =>
        for ((tag, _) <- list) {
          Service.reply(tag, msg)
        }
      case None =>
        'ok
    }
  }

  // reply 'ok to deletes we held while the open was in flight
  private def applyPendingDeletes(path: String, delete: => Unit): Unit = {
    pendingDeletes.remove(path) match {
      case Some(tags) =>
        delete
        for (tag <- tags) Service.reply(tag, 'ok)
      case None => ()
    }
  }

  // fork the open, report the result back as a message
  private def startOpen(path: String, options: AnalyzerOptions): Unit = {
    val cnode = node.asInstanceOf[ClouseauNode]
    val managerPid = Pid.toScala(self.pid)
    val effect = for {
      timed <- IndexService.openZIO(cnode, ctx.args, path, options).timed
      (timeSpent, result) = timed
      _     <- ZIO.succeed(openTimer.update(timeSpent))
      _ <- result match {
        case ('ok, pid: Pid) =>
          sendZIO(managerPid, ('open_ok, path, pid))
        case error =>
          sendZIO(managerPid, ('open_error, path, error))
      }
    } yield ()
    adapter.forkScoped(effect).unsafeRunWith(cnode.runtime)
  }

  // remove the directory on a forked fiber so the manager never blocks on IO
  private def startDelete(path: String): Unit = {
    val cnode = node.asInstanceOf[ClouseauNode]
    val managerPid = Pid.toScala(self.pid)
    // always report completion so the path can't get stuck in deleting
    val effect = ZIO
      .attemptBlocking(recursivelyDelete(new File(rootDir, path)))
      .ignore
      .ensuring(sendZIO(managerPid, ('delete_done, path)).ignore)
    adapter.forkScoped(effect).unsafeRunWith(cnode.runtime)
    // add after the fork; the single-threaded manager can't see delete_done until this returns
    deleting.add(path)
  }

  private def recursivelyDelete(fileOrDir: File): Unit = {
    if (fileOrDir.isDirectory) {
      for (file <- Option(fileOrDir.listFiles).getOrElse(Array()))
        recursivelyDelete(file)
    }
    fileOrDir.delete
  }

}
