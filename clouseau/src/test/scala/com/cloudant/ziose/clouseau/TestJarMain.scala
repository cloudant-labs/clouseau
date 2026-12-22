/*
sbt 'clouseau/runMain com.cloudant.ziose.clouseau.TestJarMain'
 */
package com.cloudant.ziose.clouseau

import zio.{&, RIO, Scope, ZIO, ZIOAppArgs, ZIOAppDefault}

object TestJarMain extends ZIOAppDefault {
  override def run: RIO[ZIOAppArgs & Scope, Unit] =
    for {
      appCfg <- AppCfg.makeConfig()
      nodeIdx = 0
      // Main.app needs the cookie resolved, as Main.run does
      workerCfg <- AppCfg.resolveCookie(appCfg.config(nodeIdx))
      loggerCfg       = appCfg.logger
      metricsRegistry = ClouseauMetrics.makeRegistry
      metricsLayer    = ClouseauMetrics.makeLayer(metricsRegistry)
      _ <- ZIO
        .scoped(Main.app("TestJarMain", workerCfg, metricsRegistry, loggerCfg))
        .provide(
          LoggerFactory.loggerDefault(loggerCfg),
          metricsLayer
        )
    } yield ()
}
