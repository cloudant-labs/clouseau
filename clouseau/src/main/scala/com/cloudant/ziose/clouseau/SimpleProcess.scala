package com.cloudant.ziose.clouseau

import com.cloudant.ziose.core.{ActorBuilder, ActorResult, Codec, ProcessContext}
import com.cloudant.ziose.scalang
import zio._

class SimpleProcess(fun: scalang.Process => Unit)(implicit adapter: scalang.Adapter)
    extends scalang.Process()(adapter) {
  override def onInit(ctx: ProcessContext): ZIO[Any, Throwable, _ <: ActorResult] = {
    ZIO.succeedBlocking {
      fun(this)
      ActorResult.Stop()
    }
  }
  override def onTermination(reason: Codec.ETerm, ctx: ProcessContext): UIO[Unit] = {
    ZIO.logTrace(s"reason = ${reason}")
  }
}

object SimpleProcess {
  def make(node: scalang.SNode, fun: scalang.Process => Unit) = {
    def maker(process_context: ProcessContext): scalang.Process = {
      new SimpleProcess(fun)(scalang.Adapter(process_context, node, ClouseauTypeFactory))
    }
    ActorBuilder()
      // TODO get capacity from config
      .withCapacity(16)
      .withMaker(maker)
  }
}
