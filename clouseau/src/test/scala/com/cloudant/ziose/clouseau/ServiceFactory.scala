package com.cloudant.ziose.clouseau

import zio._

import com.cloudant.ziose.core._
import com.cloudant.ziose.otp.{OTPEngineWorker, OTPNodeConfig, OTPProcessContext}
import com.cloudant.ziose.scalang.{Adapter, Service}
import com.ericsson.otp.erlang.OtpNode

object ServiceFactory {
  type TestContext = EngineWorker & Node & ActorFactory & OTPNodeConfig & OtpNode

  private object DummyActorConstructor extends ActorConstructor[Null]

  def makeService(constructor: (Adapter => Service)): ZIO[TestContext & Scope, Throwable, Service] =
    for {
      snode  <- Utils.clouseauNode
      worker <- ZIO.service[EngineWorker]
      node   <- ZIO.service[OtpNode]
      mbox = node.createMbox()
      reg  = Metrics.simpleRegistry
      scope     <- ZIO.scope
      closeable <- scope.fork
      builder = ActorBuilder()
        .withMaker((_: ProcessContext) => null)
        .build(DummyActorConstructor)
      ctx <- OTPProcessContext
        .builder(Symbol("test actor"))
        .withOtpMbox(mbox)
        .withMeterRegistry(reg)
        .withScope(closeable)
        .withWorker(worker.asInstanceOf[OTPEngineWorker])
        .withBuilder(builder)
        .build()
      adapter = Adapter(ctx, snode, ClouseauTypeFactory)
    } yield constructor(adapter)
}
