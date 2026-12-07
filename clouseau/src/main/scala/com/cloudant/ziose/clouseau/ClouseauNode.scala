package com.cloudant.ziose.clouseau

import com.cloudant.ziose.macros.CheckEnv
import com.cloudant.ziose.{core, scalang}
import core.{ActorBuilder, AddressableActor, EngineWorker, Node, Result}
import scalang.{Adapter, Pid, Process, SNode, ScalangMeterRegistry}
import zio.Exit.{Failure, Success}
import zio.{&, LogLevel, Runtime, ZIO}

class ClouseauNode(implicit
  override val runtime: Runtime[EngineWorker & Node],
  worker: EngineWorker,
  metricsRegistry: ScalangMeterRegistry,
  logLevel: LogLevel
) extends SNode(metricsRegistry, logLevel)(runtime) {
  val workerId = worker.id

  override def spawn(fun: Process => Unit): Pid = {
    val addressableActor: AddressableActor = (
      for {
        addressable <- worker.spawn(SimpleProcess.make(this, fun))
      } yield addressable
    ).unsafeRunAndGetWith(runtime)
    addressableActor.self
  }

  override def spawnService(
    builder: ActorBuilder.Sealed
  )(implicit adapter: Adapter): Result[Node.Error, AddressableActor] = {
    val result = spawnServiceZIO(builder).unsafeRunWith(runtime) // TODO: kill the caller
    result match {
      case Failure(cause) if cause.isFailure     => core.Failure(cause.failureOption.get)
      case Failure(cause) if cause.isDie         => core.Failure(Node.Error.Unknown(cause.dieOption.get))
      case Failure(cause) if cause.isInterrupted => core.Failure(Node.Error.Interrupt(cause.interruptOption.get))
      case Failure(cause: Node.Error)            => core.Failure(cause)
      case Failure(cause)                        => core.Failure(Node.Error.Unknown(new Throwable(cause.prettyPrint)))
      case Success(actor)                        => core.Success(actor)
    }
  }

  override def spawnService(
    builder: ActorBuilder.Sealed,
    reentrant: Boolean
  )(implicit adapter: Adapter): Result[Node.Error, AddressableActor] = {
    // TODO Handle reentrant argument
    val result = spawnServiceZIO(builder, reentrant).unsafeRunWith(runtime) // TODO: kill the caller
    result match {
      case Failure(cause) if cause.isFailure     => core.Failure(cause.failureOption.get)
      case Failure(cause) if cause.isDie         => core.Failure(Node.Error.Unknown(cause.dieOption.get))
      case Failure(cause) if cause.isInterrupted => core.Failure(Node.Error.Interrupt(cause.interruptOption.get))
      case Failure(cause: Node.Error)            => core.Failure(cause)
      case Failure(cause)                        => core.Failure(Node.Error.Unknown(new Throwable(cause.prettyPrint)))
      case Success(actor)                        => core.Success(actor)
    }
  }

  override def spawnServiceZIO(
    builder: ActorBuilder.Sealed
  ): ZIO[Node & EngineWorker, _ <: Node.Error, AddressableActor] = {
    for {
      addressable <- worker.spawn(builder)
    } yield addressable
  }

  override def spawnServiceZIO(
    builder: ActorBuilder.Sealed,
    reentrant: Boolean
  ): ZIO[Node & EngineWorker, _ <: Node.Error, AddressableActor] = {
    // TODO Handle reentrant argument
    for {
      addressable <- worker.spawn(builder)
    } yield addressable
  }

  @CheckEnv(System.getProperty("env"))
  def toStringMacro: List[String] = List(
    s"${getClass.getSimpleName}",
    s"runtime=$runtime",
    s"worker=$worker",
    s"metricsRegistry=$metricsRegistry"
  )
}
