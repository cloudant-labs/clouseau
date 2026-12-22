/*
sbt 'clouseau/runMain com.cloudant.ziose.clouseau.Main'
 */
package com.cloudant.ziose.clouseau

import com.cloudant.ziose.core.{ActorFactory, EngineWorker, Node}
import com.cloudant.ziose.otp.OTPLayers
import com.cloudant.ziose.scalang.ScalangMeterRegistry
import pureconfig.error.ConfigReaderException
import zio.{&, RIO, Scope, Task, ZIO, ZIOAppArgs, ZIOAppDefault, Runtime, RuntimeFlag}

object Main extends ZIOAppDefault {
  override val bootstrap = Runtime.disableFlags(RuntimeFlag.FiberRoots)

  private def main(
    workerCfg: Configuration,
    metricsRegistry: ScalangMeterRegistry,
    loggerCfg: LogConfiguration
  ): RIO[Scope & EngineWorker & Node & ActorFactory, Unit] = {
    for {
      runtime  <- ZIO.runtime[EngineWorker & Node & ActorFactory]
      otp_node <- ZIO.service[Node]
      remote_node = s"node${workerCfg.node.name.last}@${workerCfg.node.domain}"
      _ <- otp_node.monitorRemoteNode(
        remote_node,
        workerCfg.node.ping_timeout,
        workerCfg.node.ping_interval
      )
      worker     <- ZIO.service[EngineWorker]
      node       <- ZIO.succeed(new ClouseauNode()(runtime, worker, metricsRegistry, loggerCfg.level))
      supervisor <- ClouseauSupervisor.start(node, workerCfg)
      _          <- ZIO.addFinalizer(worker.shutdown *> supervisor.shutdown *> otp_node.shutdown)
      _          <- supervisor.awaitShutdown
    } yield ()
  }

  private val workerId: Int = 1
  private val engineId: Int = 1

  def app(
    entryPoint: String,
    workerConfig: Configuration,
    metricsRegistry: ScalangMeterRegistry,
    loggerCfg: LogConfiguration
  ): Task[Unit] = {
    val otpConfig   = workerConfig.node
    val name        = s"${otpConfig.name}@${otpConfig.domain}"
    val clouseauCfg = workerConfig.clouseau
    for {
      _ <- ZIO.when(clouseauCfg.close_if_idle) {
        val idleTimeout = clouseauCfg.idle_check_interval_secs
        ZIO.logInfo(s"Idle timeout is enabled and will check the indexer idle status every $idleTimeout seconds")
      }
      _ <- ZIO.logInfo(s"Clouseau running as ${name} from ${entryPoint}")
      _ <- ZIO
        .scoped(main(workerConfig, metricsRegistry, loggerCfg))
        .provide(OTPLayers.nodeLayers(engineId, workerId, otpConfig))
    } yield ()
  }

  private[clouseau] def patchConfig(config: Configuration): Task[Configuration] =
    for {
      parseResult <- AppCfg.patchClouseauConfig(config.clouseau)
      patchResult <- parseResult.fold(
        err => ZIO.fail(ConfigReaderException[PropertyConfiguration](err)),
        patchedClouseauConfig => ZIO.succeed(config.copy(clouseau = patchedClouseauConfig))
      )
    } yield patchResult

  override def run: RIO[ZIOAppArgs & Scope, Unit] =
    for {
      appCfg     <- AppCfg.makeConfig()
      patchedCfg <- patchConfig(appCfg.config(appCfg.configIndex))
      workerCfg  <- AppCfg.resolveCookie(patchedCfg)
      loggerCfg = appCfg.logger
      _ <- ZIO.logInfo(s"Resolved configuration: ${appCfg.copy(config = List(workerCfg))}")
      metricsRegistry = ClouseauMetrics.makeRegistry
      metricsLayer    = ClouseauMetrics.makeLayer(metricsRegistry)
      _ <- ZIO
        .scoped(app("Main", workerCfg, metricsRegistry, loggerCfg))
        .provide(
          LoggerFactory.loggerDefault(loggerCfg),
          metricsLayer
        )
    } yield ()
}
