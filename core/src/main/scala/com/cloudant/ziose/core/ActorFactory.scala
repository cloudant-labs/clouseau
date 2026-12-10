package com.cloudant.ziose.core

import zio._

trait ActorFactory {
  def create(
    builder: ActorBuilder.Sealed,
    ctx: ProcessContext
  ): IO[_ <: Node.Error, AddressableActor]
}

object ActorFactory {
  def create(
    builder: ActorBuilder.Sealed,
    ctx: ProcessContext
  ): ZIO[ActorFactory, _ <: Node.Error, AddressableActor] = {
    ZIO.serviceWithZIO[ActorFactory](_.create(builder, ctx))
  }
}
