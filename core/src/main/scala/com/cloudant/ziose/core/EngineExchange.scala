package com.cloudant.ziose.core

import com.cloudant.ziose.macros.CheckEnv
import zio.{RIO, Scope, Trace, UIO}

class EngineExchange(
  exchange: Exchange[Engine.WorkerId, MessageEnvelope, EngineWorker]
) extends Exchange.WithConstructor[Engine.WorkerId, MessageEnvelope, EngineWorker] {

  def buildWith(builderFn: Int => RIO[Scope, EngineWorker]) = {
    exchange.buildWith(builderFn)
  }

  def buildAndRegisterZIO[W <: EngineWorker](
    builderFn: Int => RIO[Scope, W]
  ): RIO[Scope, W] = {
    this.buildWith(builderFn).asInstanceOf[RIO[Scope, W]]
  }

  def buildAndRegister[W <: EngineWorker](builderFn: Int => RIO[Scope, W]): Unit = {
    this.buildWith(builderFn)
  }

  def shutdown(implicit trace: Trace): UIO[Unit] = {
    exchange.shutdown
  }
  def forward(msg: MessageEnvelope)(implicit trace: zio.Trace): UIO[Boolean] = {
    exchange.forward(msg)
  }
  def list                                              = exchange.list
  def get(id: Engine.WorkerId)                          = exchange.get(id)
  def foreach(fn: (EngineWorker) => Unit): UIO[Unit]    = exchange.foreach(fn)
  def map[B](fn: (EngineWorker) => B): UIO[Iterable[B]] = exchange.map(fn)

  @CheckEnv(System.getProperty("env"))
  def toStringMacro: List[String] = List(
    s"${getClass.getSimpleName}",
    s"exchange=$exchange"
  )
}

object EngineExchange {
  def make = {
    for {
      exchange <- Exchange.make[Engine.WorkerId, MessageEnvelope, EngineWorker](EngineExchange.getKey)
    } yield new EngineExchange(exchange)
  }

  def getKey(msg: MessageEnvelope) = msg.workerId
}
