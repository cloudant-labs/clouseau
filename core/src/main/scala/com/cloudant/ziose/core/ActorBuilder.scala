package com.cloudant.ziose.core

import com.cloudant.ziose.macros.CheckEnv

object ActorBuilder {
  type Sealed = Builder[State.Spawnable]
  sealed trait State
  object State {
    sealed trait Initial extends State
    sealed trait Maker   extends State
    type Ready     = Initial with Maker
    type Spawnable = Ready
  }

  case class Builder[S <: State] private (
    capacity: Option[Int] = None,
    name: Option[String] = None,
    maker: Option[ProcessContext => Actor] = None
  ) {
    /*
     * Specify the size of the message queue of an actor.
     * When actor would reach the configured threshold
     * the sender of a new message would be blocked.
     */
    def withCapacity(capacity: Int): Builder[S] = {
      this.copy(capacity = Some(capacity))
    }

    /*
     * Specify the size of the message queue of an actor.
     * When actor would reach the configured threshold
     * the sender of a new message would be blocked.
     */
    def withOptionalCapacity(capacity: Option[Int]): Builder[S] = {
      this.copy(capacity = capacity)
    }

    /*
     * Specify the size of the message queue of an actor using exponent.
     * When actor would reach the configured threshold
     * the sender of a new message would be blocked.
     */
    def withOptionalCapacityExponent(exponent: Option[Exponent]): Builder[S] = {
      this.copy(capacity = exponent.map(_.toInt))
    }

    /*
     * Specify the name of a registered actor.
     */
    def withName(name: String): Builder[S] = {
      this.copy(name = Some(name))
    }

    /*
     * This function must be called from the actor constructor to specify a
     * signature of the actor class.
     *
     * Let's say we have following class to be used as an Actor.
     *
     * ```scala
     * case class MyActor(foo: String, bar: Int)(implicit ctx: ProcessContext) extends Actor {
     *   def onMessage(msg: MessageEnvelope): UIO[Unit] =
     *     ZIO.succeed(())
     *   def onTermination(reason: Codec.ETerm): UIO[Unit] =
     *     ZIO.succeed(())
     * }
     * ```
     *
     * Since the number and type of parameters in the class is unique for each actor type we need
     * to pass a callback function which would create an actor of desired type.
     * This callback function for our particular example is specified as
     * ```scala
     * def make(foo: String, bar: Int) = {
     *    def maker(ctx: PContext): MyActor =
     *         MyActor(foo, bar)(ctx)
     *
     *     ActorBuilder()
     *       ...
     *       .withMaker(maker)
     *       ...
     * ```
     *
     * The complete constructor might look like
     *
     * ```scala
     * object MyActor {
     *   def make(foo: String, bar: Int) = {
     *     def maker(ctx: PContext): MyActor =
     *       MyActor(foo, bar)(ctx)
     *
     *     ActorBuilder()
     *       .withCapacity(16)
     *       .withMaker(maker)
     *   }
     * }
     * ```
     */
    def withMaker(maker: ProcessContext => Actor): Builder[S with State.Maker] = {
      this.copy(maker = Some(maker))
    }

    /*
     * Given an `ActorBuilder` (in `Sealed` state) creates the object of a class which
     * extends the `Actor`.
     * This function is not supposed to be called directly.
     * It is used by classes which extend `ActorFactory` trait.
     */
    def toActor(ctx: ProcessContext)(implicit ev: S =:= State.Spawnable): AddressableActor = {
      val constructor = maker.get
      AddressableActor(constructor(ctx), ctx)
    }

    @CheckEnv(System.getProperty("env"))
    def toStringMacro: List[String] = List(
      s"${getClass.getSimpleName}",
      s"capacity=$capacity",
      s"name=$name",
      s"maker=$maker"
    )
  }

  object Builder {
    def apply() = new Builder[State.Initial]()
  }

  def apply() = Builder()
}
