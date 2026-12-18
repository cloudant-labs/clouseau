package com.cloudant.ziose.core

import zio._

/*
 * - def stream: - is used by Actor to retrieve messages
 *
 * If we want to call handleMessage for each event we can use
 * the following
 *
 * ```
 * for {
 *   actor <- ...
 *   actorLoop = actor.mbox.stream.mapZIO(handleMessage).runDrain.forever
 *   _ <- actorLoop.forkScoped
 * } yield ()
 * ```
 */

trait Mailbox extends ForwardWithId[Address, MessageEnvelope] {
  def nextEvent: UIO[MessageEnvelope]
  def start(scope: Scope.Closeable): UIO[Map[Symbol, Fiber.Runtime[_, _]]]
  def exit(msg: MessageEnvelope.Exit): URIO[Scope, Unit]
  def unlink(to: Codec.EPid): UIO[Unit]
  def link(to: Codec.EPid): IO[Node.Error, Unit]
  def monitor(monitored: Address): ZIO[Node, Node.Error, Codec.ERef]
  def demonitor(ref: Codec.ERef): UIO[Unit]
  def cast(msg: MessageEnvelope.Cast)(implicit trace: zio.Trace): UIO[Unit]
  def send(msg: MessageEnvelope.Send)(implicit trace: zio.Trace): UIO[Unit]
}
