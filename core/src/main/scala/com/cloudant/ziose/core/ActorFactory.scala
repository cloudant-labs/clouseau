package com.cloudant.ziose.core

import zio._

trait ActorFactory {
  def create[A <: Actor, C <: ProcessContext](
    builder: ActorBuilder.Sealed[A],
    ctx: C
  ): IO[Node.Error, AddressableActor[A, _ <: ProcessContext]]
}

object ActorFactory {
  def create[A <: Actor, C <: ProcessContext](
    builder: ActorBuilder.Sealed[A],
    ctx: C
  ): ZIO[ActorFactory, Node.Error, AddressableActor[A, _ <: ProcessContext]] = {
    ZIO.serviceWithZIO[ActorFactory](_.create(builder, ctx))
  }
}
