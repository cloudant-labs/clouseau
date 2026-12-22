package com.cloudant.ziose.otp

import zio.{&, TaskLayer}

import com.cloudant.ziose.core.{EngineWorker, Node, ActorFactory}

// TODO: I couldn't make it to work, so maybe we need to remove it.

object OTPLayers {
  def liveEngineWorker(
    engineId: Int,
    workerId: Int,
    cfg: OTPNodeConfig
  ) = {
    val name = s"${cfg.name}${engineId}.${workerId}@${cfg.domain}"
    OTPEngineWorker.live(engineId, workerId, name, cfg)
  }
  def liveActorFactory(engineId: Int, workerId: Int, cfg: OTPNodeConfig) = {
    val name = s"${cfg.name}${engineId}.${workerId}@${cfg.domain}"
    OTPActorFactory.live(name, cfg)
  }
  def liveNode(engineId: Int, workerId: Int, cfg: OTPNodeConfig) = {
    val name = s"${cfg.name}${engineId}.${workerId}@${cfg.domain}"
    OTPNode.live(name, engineId, workerId, cfg)
  }

  def nodeLayers(
    engineId: Int,
    workerId: Int,
    nodeCfg: OTPNodeConfig
  ): TaskLayer[EngineWorker & Node & ActorFactory] = {
    val name    = s"${nodeCfg.name}@${nodeCfg.domain}"
    val factory = OTPActorFactory.live(name, nodeCfg)
    val node    = OTPNode.live(name, engineId, workerId, nodeCfg)
    val worker  = OTPEngineWorker.live(engineId, workerId, name, nodeCfg)
    factory >+> node >+> worker
  }
}
