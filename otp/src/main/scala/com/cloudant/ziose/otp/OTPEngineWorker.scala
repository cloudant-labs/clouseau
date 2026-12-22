package com.cloudant.ziose.otp

import com.cloudant.ziose.core.Engine
import com.cloudant.ziose.core.EngineWorker
import com.cloudant.ziose.core.ActorBuilder
import com.cloudant.ziose.core.Node
import com.cloudant.ziose.core.EngineWorkerExchange
import com.cloudant.ziose.core.AddressableActor
import com.cloudant.ziose.macros.CheckEnv
import zio.{&, UIO, ZIO, ZLayer}

final class OTPEngineWorker private (
  val engineId: Engine.EngineId,
  workerId: Engine.WorkerId,
  val nodeName: Symbol,
  node: Node,
  val exchange: EngineWorkerExchange
) extends EngineWorker {
  type Context = OTPProcessContext
  val id                 = workerId
  def acquire: UIO[Unit] = {
    ZIO.logDebug(s"Acquired ${nodeName.name}")
  }
  def release: UIO[Unit] = exchange.shutdown
  def spawn(builder: ActorBuilder.Sealed): ZIO[Node & EngineWorker, _ <: Node.Error, AddressableActor] = {
    // TODO call .withEngineId and .withWorkerId here???
    for {
      addressable <- ZIO.scoped(node.spawn(builder))
    } yield addressable
  }

  @CheckEnv(System.getProperty("env"))
  def toStringMacro: List[String] = List(
    s"${getClass.getSimpleName}",
    s"engineId=$engineId",
    s"workerId=$workerId",
    s"nodeName=$nodeName",
    s"node=$node",
    s"exchange=$exchange"
  )
}

object OTPEngineWorker {
  def live(
    engineId: Engine.EngineId,
    workerId: Engine.WorkerId,
    name: String,
    cfg: OTPNodeConfig
  ): ZLayer[Node, Throwable, EngineWorker] = ZLayer.scoped {
    for {
      node     <- ZIO.service[Node]
      exchange <- EngineWorkerExchange.make()
      service = new OTPEngineWorker(engineId, workerId, Symbol(name), node, exchange)
      _ <- service.acquire
      _ <- ZIO.addFinalizer(service.release)
      _ <- ZIO.logDebug("Adding to the environment")
    } yield service
  }
}
