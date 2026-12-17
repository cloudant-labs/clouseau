package com.cloudant.ziose.core

import com.cloudant.ziose.macros.CheckEnv
import zio.{Duration, FiberId, ZIO, UIO}
import zio.Trace

trait Node {
  def spawn[A <: Actor](
    builder: ActorBuilder.Sealed[A]
  ): ZIO[EngineWorker, _ <: Node.Error, AddressableActor[A, _ <: ProcessContext]]
  def ping(nodeName: String, timeout: Option[Duration] = None): ZIO[Node, _ <: Node.Error, Boolean]
  def monitorRemoteNode(name: String, interval: Duration, timeout: Duration): ZIO[Node, _ <: Node.Error, Unit]
  def makeRef(): ZIO[Any, _ <: Node.Error, Codec.ERef]
  def shutdown(implicit trace: Trace): UIO[Unit]
}

object Node {
  trait Error extends Throwable

  object Error {
    case class Disconnected()          extends Error
    case class NoSuchActor()           extends Error
    case class NameInUse(name: String) extends Error with Codec.FromScala {
      def fromScala: Codec.ETerm = Codec.fromScala((Symbol("name_in_use"), Symbol(name)))

      @CheckEnv(System.getProperty("env"))
      def toStringMacro: List[String] = List(
        s"Error.${getClass.getSimpleName}",
        s"name=$name"
      )
    }
    case class Constructor(err: Throwable) extends Error with Codec.FromScala {
      def fromScala: Codec.ETerm = Codec.fromScala((Symbol("bad_constructor"), err.getMessage()))

      @CheckEnv(System.getProperty("env"))
      def toStringMacro: List[String] = List(
        s"Error.${getClass.getSimpleName}",
        s"err=${err.getMessage}"
      )
    }
    case class Unknown(err: Throwable)         extends Error
    case class Interrupt(fiberId: FiberId)     extends Error
    case class Nothing()                       extends Error
    case class Timeout(duration: Duration)     extends Error
    case class ConnectionError(err: Throwable) extends Error
  }
}
