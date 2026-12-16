package com.cloudant.ziose.core

import zio._

import Codec._

case class ProcessInfo(
  pid: PID,
  name: Option[Symbol],
  tags: List[String],
  queueLength: Int
) {
  def asETerm = {
    val nameAtom = name.getOrElse(Symbol("none"))
    ETuple(
      EAtom("process_info"),
      Codec.fromScala(
        Map(
          Symbol("pid")               -> pid.pid,
          Symbol("name")              -> EAtom(nameAtom),
          Symbol("tags")              -> Codec.fromScala(tags),
          Symbol("message_queue_len") -> ENumber(queueLength)
        )
      )
    )
  }

  /*
   * This is used for cases where we print terms on the console and want to make it machine-readable.
   * Special handling is done to:
   *   - pid
   *   - binaries
   */
  def asPrettyPrintedETerm = {
    val nameAtom = name.getOrElse(Symbol("none"))
    ETuple(
      EAtom("process_info"),
      Codec.fromScala(
        Map(
          Symbol("pid")               -> EString(pid.pid.toString()),
          Symbol("name")              -> EAtom(nameAtom),
          Symbol("tags")              -> EList(tags.map(EString(_))),
          Symbol("message_queue_len") -> ENumber(queueLength)
        )
      )
    )
  }

}

object ProcessInfo {
  def from(actor: AddressableActor[_ <: Actor, _ <: ProcessContext]): UIO[ProcessInfo] = for {
    queueLength <- actor.messageQueueLength()
  } yield ProcessInfo(actor.self, actor.name.map(Symbol(_)), actor.getTags, queueLength)

  /*
   * None if the actor terminated while we were asking about it.
   *
   * A terminated actor has its mailbox queues shut down, and `Queue.size` on a shut down
   * queue interrupts the calling fiber. `EngineWorker.processInfo` runs this through
   * `unsafeRunAndGet`, so the interrupt is thrown into the caller. In the index manager (`main`)
   * that crashes it with `HandleCallCBError ... Interrupted by thread "zio-fiber-N"`. CouchDB
   * then sees search requests that were waiting on the manager fail with HTTP 500, and the
   * supervisor restarts the manager with an empty index cache, so indexes opened before the crash
   * are no longer tracked and are not evicted by `max_indexes_open`.
   */
  def fromOption(actor: AddressableActor[_ <: Actor, _ <: ProcessContext]): UIO[Option[ProcessInfo]] =
    from(actor).asSome.catchAllCause { cause =>
      if (cause.isInterruptedOnly) ZIO.none else ZIO.refailCause(cause)
    }

  def valueFun(key: Symbol) = key match {
    case Symbol("message_queue_len") => Some((_: ProcessInfo).queueLength)
    case _                           => None
  }
}
