/*
sbt 'clouseau/testOnly com.cloudant.ziose.clouseau.IndexManagerServiceSpec'
 */
package com.cloudant.ziose.clouseau

import org.junit.runner.RunWith
import zio._
import zio.test.junit.{JUnitRunnableSpec, ZTestJUnitRunner}

import org.apache.lucene.document.Document
import org.apache.lucene.index.{IndexWriter, IndexWriterConfig}
import org.apache.lucene.store.NIOFSDirectory

import java.io.File
import com.cloudant.ziose.core._
import com.cloudant.ziose.otp.OTPNodeConfig
import com.cloudant.ziose.scalang.{Adapter, Pid, Reference, Service, ServiceContext}
import zio.test._
import zio.test.Assertion.{equalTo, hasSize}
import zio.test.TestAspect
import com.cloudant.ziose.test.helpers.TestRunner
import com.ericsson.otp.erlang.OtpNode

@RunWith(classOf[ZTestJUnitRunner])
class IndexManagerServiceSpec extends JUnitRunnableSpec {
  val TIMEOUT_SUITE = 5.minutes
  val environment   =
    Utils.testEnvironment(1, 1, "IndexManager") ++ Utils.logger ++ ZLayer.succeed(new OtpNode("IndexManager@127.0.0.1"))
  val adapter = Adapter.mockAdapterWithFactory(ClouseauTypeFactory)

  val indexDir = new File("target", "indexes")

  if (indexDir.exists) {
    for (f <- indexDir.listFiles) {
      f.delete
    }
  }

  val foodir = new File(indexDir, "foo.1234567890")

  if (!foodir.exists) {
    foodir.mkdirs
  }

  val foo2dir = new File(indexDir, "foo.0987654321")

  if (!foo2dir.exists) {
    foo2dir.mkdirs
  }

  val foo2indexDir = new File(new File(indexDir, "foo.0987654321"), "5838a59330e52227a58019dc1b9edd6e")

  if (!foo2indexDir.exists) {
    foo2indexDir.mkdirs
  }

  type TestContext = EngineWorker & Node & ActorFactory & OTPNodeConfig & OtpNode

  val makeIndexManager: ZIO[TestContext, Throwable, Service] =
    for {
      cfg <- Utils.defaultConfig
      sc = new ServiceContext[Configuration] {
        override def args: Configuration = cfg
      }
      manager <- ZIO.scoped(ServiceFactory.makeService(adapter => new IndexManagerService(sc)(adapter)))
    } yield manager

  val makeMessageCollector: ZIO[TestContext, Throwable, MessageCollector] = {
    for {
      node <- ZIO.service[OtpNode]
      receiverMBox = node.createMbox()
      receiverPid  = Codec.EPid(receiverMBox.self())
      engine <- ZIO.service[EngineWorker]
      collector = new MessageCollector(Address.fromPid(receiverPid, engine.id, engine.nodeName), receiverPid)
      _ <- engine.register(collector)
    } yield collector
  }

  val makeNewPid: URIO[TestContext, Pid] =
    for {
      node <- ZIO.service[OtpNode]
    } yield Pid.e2pid(Codec.EPid(node.createMbox().self()))

  val startIndexManager: ZIO[TestContext, Throwable, AddressableActor[IndexManagerService, _ <: ProcessContext]] = {
    for {
      node   <- Utils.clouseauNode
      worker <- ZIO.service[EngineWorker]
      cfg    <- Utils.defaultConfig
      val ctx = new ServiceContext[Configuration] { val args: Configuration = cfg }
      service <- node.spawnServiceZIO[IndexManagerService, Configuration](
        IndexManagerServiceBuilder.make(node, ctx)
      )
    } yield service
  }

  def handleCall(manager: Service, from: Pid, payload: ClouseauMessage): ZIO[TestContext, Throwable, Any] =
    for {
      node <- ZIO.service[OtpNode]
      newRef = Reference.toScala(Codec.ERef(node.createRef()))
      resp <- ZIO.attempt(manager.handleCall((from, newRef), payload))
    } yield resp

  def handleInfo(manager: Service, payload: Any): ZIO[TestContext, Throwable, Any] =
    ZIO.attempt(manager.handleInfo(payload))

  def fullyOpenIndex(manager: Service, requestor: Pid, indexPid: Pid): ZIO[TestContext, Throwable, Any] =
    for {
      _        <- handleCall(manager, requestor, OpenIndexMsg(requestor, path, analyzerOptions))
      openResp <- handleInfo(manager, (Symbol("open_ok"), path, indexPid))
    } yield openResp

  def callIndexManager(manager: AddressableActor[_, _], msg: Any) = {
    for {
      result <- manager
        .doTestCallTimeout(adapter.fromScala(msg), 3.seconds)
        .delay(100.millis)
        .repeatUntil(_.isSuccess)
        .map(result => result.payload.get)
        .timeout(3.seconds)
    } yield result
  }

  def stopIndexManager(manager: AddressableActor[_, _]) = {
    for {
      _ <- callIndexManager(manager, 'close_lru)
      _ <- manager.exit(adapter.fromScala('normal))
    } yield ()
  }

  def openIndex(
    manager: AddressableActor[_, _],
    peer: AddressableActor[_, _],
    path: String,
    options: AnalyzerOptions
  ) = {
    for {
      result <- callIndexManager(manager, ('open, peer.self.pid, path, options.toMap))
    } yield (result match {
      case Some(value) =>
        adapter.toScala(value) match {
          case ('ok, pid) => Some(pid)
          case _          => None
        }
      case _ => None
    })
  }

  def diskSize(path: String) = {
    for {
      manager <- startIndexManager
      result  <- callIndexManager(manager, ('disk_size, path))
      _       <- stopIndexManager(manager)
    } yield (result match {
      case Some(value) =>
        adapter.toScala(value) match {
          case ('ok, sizeInfo) => Some(sizeInfo)
          case _               => None
        }
      case _ => None
    })
  }

  def startPeer(name: String = "dummy") = {
    for {
      node <- Utils.clouseauNode
      peer <- TestService.start(node, name)
    } yield peer.actor
  }

  def stopActor(actor: AddressableActor[_, _]) = {
    for {
      _ <- actor.exit(adapter.fromScala('normal))
    } yield ()
  }

  val analyzerOptions = AnalyzerOptions.fromAnalyzerName("standard")
  val path            = "SOMEPATH"

  val isResponse = CustomAssertion.make[MessageEnvelope] {
    case MessageEnvelope.Response(_, _, _, _, _, Some(payload), _, _) => Right(Codec.toScala(payload))
    case _                                                            => Left("Not a response with a payload")
  }

  val isSendMessage = CustomAssertion.make[MessageEnvelope] {
    case MessageEnvelope.Send(_, _, payload, _) => Right(Codec.toScala(payload))
    case _                                      => Left("Not a send")
  }

  val indexManagerSuite: Spec[Any, Throwable] = {
    suite("index manager")(
      test("opens an index when asked")(
        for {
          peer    <- startPeer("peer_open")
          manager <- startIndexManager
          pid     <- openIndex(manager, peer, "foo", analyzerOptions)
          _       <- stopActor(peer)
          _       <- stopIndexManager(manager)
        } yield assertTrue(pid.isDefined)
      ),
      test("starts opening an index without reply")(
        for {
          manager   <- makeIndexManager
          collector <- makeMessageCollector
          resp      <- handleCall(manager, collector.self, OpenIndexMsg(collector.self, path, analyzerOptions))
        } yield assert(resp)(equalTo(Symbol("noreply"))) &&
          assert(collector.capturedMessages)(hasSize(equalTo(0)))
      ),
      test("puts waiters in a queue and notifies them when index is open")(
        for {
          manager      <- makeIndexManager
          collector    <- makeMessageCollector
          mockIndexPid <- makeNewPid
          openCall = OpenIndexMsg(collector.self, path, analyzerOptions)
          _        <- handleCall(manager, collector.self, openCall)
          resp     <- handleCall(manager, collector.self, openCall)
          openResp <- handleInfo(manager, (Symbol("open_ok"), path, mockIndexPid))
        } yield {
          val messages = collector.capturedMessages
          assert(resp)(equalTo(Symbol("noreply"))) &&
          assert(openResp)(equalTo(Symbol("noreply"))) &&
          assert(messages)(hasSize(equalTo(2))) &&
          assertTrue(messages.forall(_.is(_.custom(isResponse)) == (Symbol("ok"), mockIndexPid.fromScala)))
        }
      ),
      test("defers delete until index is fully initialised")(
        for {
          manager            <- makeIndexManager
          collector          <- makeMessageCollector
          mockIndexCollector <- makeMessageCollector
          openCall = OpenIndexMsg(collector.self, path, analyzerOptions)
          _ <- handleCall(manager, collector.self, openCall)
          deleteCall = DeleteDocMsg(path)
          deleteResp <- handleCall(manager, collector.self, deleteCall)
          openResp   <- handleInfo(manager, (Symbol("open_ok"), path, mockIndexCollector.self))
        } yield {
          val messages      = collector.capturedMessages
          val indexMessages = mockIndexCollector.capturedMessages
          assert(deleteResp)(equalTo(Symbol("noreply"))) &&
          assert(openResp)(equalTo(Symbol("noreply"))) &&
          assert(messages)(hasSize(equalTo(2))) &&
          assertTrue(
            messages.exists(_.is(_.custom(isResponse)) == (Symbol("ok"), mockIndexCollector.self.fromScala))
          ) &&
          assertTrue(messages.exists(_.is(_.custom(isResponse)) == Symbol("ok"))) &&
          assert(indexMessages)(hasSize(equalTo(1))) &&
          assertTrue(indexMessages.forall(_.is(_.custom(isSendMessage)) == Symbol("delete")))
        }
      ),
      test("reports 'ok when asked to delete an index fully initialized")(
        for {
          manager      <- makeIndexManager
          collector    <- makeMessageCollector
          mockIndexPid <- makeNewPid
          openResp     <- fullyOpenIndex(manager, collector.self, mockIndexPid)
          deleteCall = DeleteDocMsg(path)
          deleteResp <- handleCall(manager, collector.self, deleteCall)
        } yield {
          val messages = collector.capturedMessages
          assert(deleteResp)(equalTo(Symbol("ok"))) &&
          assert(messages)(hasSize(equalTo(1))) &&
          assertTrue(messages.forall(_.is(_.custom(isResponse)) == (Symbol("ok"), mockIndexPid.fromScala)))
        }
      ),
      test("sends 'delete to fully initialized index when asked to delete")(
        for {
          manager            <- makeIndexManager
          collector          <- makeMessageCollector
          mockIndexCollector <- makeMessageCollector
          openResp           <- fullyOpenIndex(manager, collector.self, mockIndexCollector.self)
          deleteCall = DeleteDocMsg(path)
          deleteResp <- handleCall(manager, collector.self, deleteCall)
        } yield {
          val indexMessages = mockIndexCollector.capturedMessages
          assert(openResp)(equalTo(Symbol("noreply"))) &&
          assert(deleteResp)(equalTo(Symbol("ok"))) &&
          assert(indexMessages)(hasSize(equalTo(1))) &&
          assertTrue(indexMessages.forall(_.is(_.custom(isSendMessage)) == Symbol("delete")))
        }
      ),
      test("puts waiters in a queue and notifies them when index is deleted")(
        for {
          manager            <- makeIndexManager
          collector          <- makeMessageCollector
          deletingClient     <- makeMessageCollector
          mockIndexCollector <- makeMessageCollector
          openCall = OpenIndexMsg(collector.self, path, analyzerOptions)
          _ <- handleCall(manager, collector.self, openCall)
          deleteCall = DeleteDocMsg(path)
          _             <- handleCall(manager, collector.self, deleteCall)
          _             <- handleCall(manager, deletingClient.self, deleteCall)
          indexOpenResp <- handleInfo(manager, (Symbol("open_ok"), path, mockIndexCollector.self))
        } yield {
          val messages         = collector.capturedMessages
          val deletingMessages = deletingClient.capturedMessages
          assert(indexOpenResp)(equalTo(Symbol("noreply"))) &&
          assert(messages)(hasSize(equalTo(2))) &&
          assertTrue(messages.exists(_.is(_.custom(isResponse)) == Symbol("ok"))) &&
          assertTrue(
            messages.exists(_.is(_.custom(isResponse)) == (Symbol("ok"), mockIndexCollector.self.fromScala))
          ) && // TODO isOpen -> isOpen, isDelete
          assert(deletingMessages)(hasSize(equalTo(1))) &&
          assertTrue(deletingMessages.forall(_.is(_.custom(isResponse)) == Symbol("ok")))
        }
      ),
      test("returns the same index if it's already open")(
        for {
          peer    <- startPeer("peer_same")
          manager <- startIndexManager
          pid1    <- openIndex(manager, peer, "foo", analyzerOptions)
          pid2    <- openIndex(manager, peer, "foo", analyzerOptions)
          _       <- stopActor(peer)
          _       <- stopIndexManager(manager)
        } yield assertTrue(
          pid1.isDefined,
          pid2.isDefined,
          pid1.get == pid2.get
        )
      ),
      test("concurrent openers should all be linked to the index process and receive same pid")(
        for {
          peer1   <- startPeer("peer1_conc")
          peer2   <- startPeer("peer2_conc")
          manager <- startIndexManager
          fiber1  <- openIndex(manager, peer1, "concurrent_foo", analyzerOptions).fork
          fiber2  <- openIndex(manager, peer2, "concurrent_foo", analyzerOptions).fork
          pid1Opt <- fiber1.join
          pid2Opt <- fiber2.join
          _       <- stopActor(peer1)
          _       <- stopActor(peer2)
          _       <- stopIndexManager(manager)
        } yield assertTrue(
          pid1Opt.isDefined,
          pid2Opt.isDefined,
          pid1Opt.get == pid2Opt.get
        )
      ),
      test("reopen after actor killed should eagerly evict stale PID and return fresh index")(
        for {
          peer1   <- startPeer("peer1_stale")
          peer2   <- startPeer("peer2_stale")
          manager <- startIndexManager
          pid1Opt <- openIndex(manager, peer1, "stale_race_foo", analyzerOptions)
          _       <- assertTrue(pid1Opt.isDefined)
          pid1 = pid1Opt.get
          // Terminate pid1 by deleting the doc/closing index actor directly
          _ <- callIndexManager(manager, ('delete, "stale_race_foo"))
          // Immediately open same index from peer2 before monitor cleanup trap runs
          pid2Opt <- openIndex(manager, peer2, "stale_race_foo", analyzerOptions)
          _       <- stopActor(peer2)
          _       <- stopIndexManager(manager)
        } yield assertTrue(
          pid2Opt.isDefined,
          pid2Opt.get != pid1
        )
      ),
      test("delete of an unopened index removes its directory and replies ok")(
        for {
          manager <- startIndexManager
          sigPath = "delete_me.1234567890/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          sigDir  = new File(indexDir, sigPath)
          _       = sigDir.mkdirs()
          _       = new File(sigDir, "segments_1").createNewFile()
          reply <- callIndexManager(manager, ('delete, sigPath))
          _     <- stopIndexManager(manager)
        } yield assertTrue(
          reply.isDefined,
          adapter.toScala(reply.get) == 'ok,
          !sigDir.exists
        )
      ),
      test("delete racing an in-flight open replies ok, not not_found")(
        for {
          peer     <- startPeer("peer_race_del")
          manager  <- startIndexManager
          openF    <- openIndex(manager, peer, "race_del_foo", analyzerOptions).fork
          delReply <- callIndexManager(manager, ('delete, "race_del_foo"))
          openPid  <- openF.join
          _        <- stopActor(peer)
          _        <- stopIndexManager(manager)
        } yield assertTrue(
          openPid.isDefined,
          delReply.isDefined,
          adapter.toScala(delReply.get) == 'ok
        )
      ),
      test("snapshot closed index with relative clouseau.dir")(
        for {
          manager <- startIndexManager
          sigPath     = "potato.1234567890/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
          sigDir      = new File(indexDir, sigPath)
          _           = sigDir.mkdirs()
          _           = new File(sigDir, "segments_1").createNewFile()
          snapshotDir = new File(indexDir, "potato." + java.lang.System.currentTimeMillis())
          result <- callIndexManager(manager, ('create_snapshot, sigPath, snapshotDir.getAbsolutePath))
          _      <- stopIndexManager(manager)
        } yield assertTrue(
          result.isDefined,
          adapter.toScala(result.get) == 'ok,
          new File(snapshotDir, "segments_1").isFile
        )
      ),
      test("snapshot open index with relative clouseau.dir")(
        for {
          peer    <- startPeer("peer_snapshot")
          manager <- startIndexManager
          path     = "banana." + java.lang.System.currentTimeMillis()
          analyzer = SupportedAnalyzers.createAnalyzer(analyzerOptions).get
          writer   = new IndexWriter(
            new NIOFSDirectory(new File(indexDir, path)),
            new IndexWriterConfig(IndexService.version, analyzer)
          )
          _ = writer.addDocument(new Document())
          _ = writer.close()
          pid <- openIndex(manager, peer, path, analyzerOptions)
          snapshotDir = new File(indexDir, path + ".snapshot")
          result <- callIndexManager(manager, ('create_snapshot, path, snapshotDir.getAbsolutePath))
          _      <- stopActor(peer)
          _      <- stopIndexManager(manager)
        } yield assertTrue(
          pid.isDefined,
          result.isDefined,
          adapter.toScala(result.get) == 'ok,
          snapshotDir.list.sorted.sameElements(Array("_0.cfe", "_0.cfs", "_0.si", "segments_1"))
        )
      ),
      test("return error when we snapshot a missing index dir")(
        for {
          manager <- startIndexManager
          val snapshotDir = new File(indexDir, "missing.snapshot").getAbsolutePath
          result <- callIndexManager(manager, ('create_snapshot, "missing.1234567890", snapshotDir))
          _      <- stopIndexManager(manager)
        } yield assertTrue(
          result.isDefined,
          adapter.toScala(result.get) match {
            case ('error, _: String) => true
            case _                   => false
          }
        )
      )
    ).provideLayer(environment) @@ TestAspect.withLiveClock @@ TestAspect.sequential
  }

  val diskSizeSuite: Spec[Any, Throwable] = {
    suite("disk size service")(
      test("return 0 for (db) when index directory is missing")(
        for {
          result <- diskSize("foo.1234567890")
        } yield assertTrue(
          result.isDefined,
          result.get.equals(List(('disk_size, 0)))
        )
      ),
      test("return 0 for (db/index) when index directory is missing")(
        for {
          result <- diskSize("foo.1234567890/5838a59330e52227a58019dc1b9edd6e")
        } yield assertTrue(
          result.isDefined,
          result.get.equals(List(('disk_size, 0)))
        )
      ),
      test("should not return 0 for (db) when index directory is not missing")(
        for {
          result <- diskSize("foo.0987654321")
        } yield assertTrue(
          result.isDefined,
          !result.get.equals(List(('disk_size, 0)))
        )
      ),
      test("return 0 for (db/index) when index directory is not missing but empty")(
        for {
          result <- diskSize("foo.0987654321/5838a59330e52227a58019dc1b9edd6e")
        } yield assertTrue(
          result.isDefined,
          result.get.equals(List(('disk_size, 0)))
        )
      )
    ).provideLayer(environment) @@ TestAspect.withLiveClock @@ TestAspect.sequential
  }

  def spec: Spec[Any, Throwable] = {
    suite("IndexManagerServiceSpec")(
      indexManagerSuite,
      diskSizeSuite
    ) @@ TestAspect.timeout(TIMEOUT_SUITE)
  }
}

/**
 * ```shell
 * rm artifacts/clouseau_*.jar ; make jartest
 * java -cp artifacts/clouseau_*_test.jar com.cloudant.ziose.clouseau.IndexManagerServiceSpecMain
 * ```
 */
object IndexManagerServiceSpecMain {
  def main(args: Array[String]): Unit = {
    TestRunner.runSpec("IndexManagerServiceSpec", new IndexManagerServiceSpec().spec)
  }
}
