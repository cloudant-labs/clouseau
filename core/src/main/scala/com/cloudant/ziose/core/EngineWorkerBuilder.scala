package com.cloudant.ziose.core

import zio._

trait EngineWorkerBuilder[W <: EngineWorker] {
  type Type = W
  def build(engineId: Int, workerId: Int): RIO[Scope, W]
}
