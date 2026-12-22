package com.cloudant.ziose.core

import zio.{&, Trace, UIO, ZIO}

sealed trait EngineWorkerError            extends Exception
case class NameAlreadyInUse(name: String) extends EngineWorkerError

trait EngineWorker extends ForwardWithId[Engine.WorkerId, MessageEnvelope] with ZioSupport {
  val id: Engine.WorkerId
  val nodeName: Symbol
  val engineId: Engine.EngineId
  val exchange: EngineWorkerExchange
  def acquire: UIO[Unit]
  def release: UIO[Unit]
  def register(entity: ForwardWithId[Address, MessageEnvelope]): UIO[Unit]            = exchange.add(entity)
  def unregister(addr: Address): UIO[Option[ForwardWithId[Address, MessageEnvelope]]] = {
    exchange.remove(addr)
  }
  def spawn(builder: ActorBuilder.Sealed): ZIO[Node & EngineWorker, _ <: Node.Error, AddressableActor]
  def shutdown(implicit trace: Trace): UIO[Unit]                         = exchange.shutdown
  def forward(msg: MessageEnvelope)(implicit trace: Trace): UIO[Boolean] = exchange.forward(msg)

  def processInfoZIO(addr: Address): UIO[Option[ProcessInfo]] = {
    exchange.info(addr)
  }

  def processInfo(addr: Address): Option[ProcessInfo] = {
    processInfoZIO(addr).unsafeRunAndGet
  }

  def actorMetersZIO(addr: Address): UIO[Option[List[ActorMeterInfo]]] = {
    exchange.actorMeters(addr)
  }

  def actorMeters(addr: Address): Option[List[ActorMeterInfo]] = {
    actorMetersZIO(addr).unsafeRunAndGet
  }

  def processInfoTopKZIO(
    valueFun: ProcessInfo => Int
  ): UIO[List[ProcessInfo]] = {
    var acc = TopK[ProcessInfo, Long](10)
    exchange.foreachZIO(it => {
      // we know our exchange holds AddressableActor instances
      val actor = it.asInstanceOf[AddressableActor]
      for {
        info <- ProcessInfo.fromOption(actor)
        _ = info.foreach(i => acc.add(i, valueFun(i)))
      } yield ()
    }) *> ZIO.succeed(acc.asList.unzip._1)
  }

  def processInfoTopK(valueFun: ProcessInfo => Int): List[ProcessInfo] = {
    processInfoTopKZIO(valueFun).unsafeRunAndGet
  }

  def actorMeterInfoTopKZIO(
    query: ActorMeterInfo.Query[Double]
  ): UIO[List[ActorMeterInfo]] = {
    var acc = TopK[ActorMeterInfo, Double](10)
    exchange.foreachZIO(it => {
      // we know our exchange holds AddressableActor instances
      val actor  = it.asInstanceOf[AddressableActor]
      val search = query.select(actor)
      val value  = query.run(search)
      for {
        info <- ActorMeterInfo.from(actor, query, value)
        _ = acc.add(info, value)
      } yield ()
    }) *> ZIO.succeed(acc.asList.unzip._1)
  }

  def actorMeterInfoTopK(query: ActorMeterInfo.Query[Double]): List[ActorMeterInfo] = {
    actorMeterInfoTopKZIO(query).unsafeRunAndGet
  }
}
