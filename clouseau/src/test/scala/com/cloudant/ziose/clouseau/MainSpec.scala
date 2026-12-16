/*
sbt 'clouseau/testOnly com.cloudant.ziose.clouseau.MainSpec'
 */
package com.cloudant.ziose.clouseau

import com.cloudant.ziose.otp.OTPNodeConfig
import com.cloudant.ziose.test.helpers.TestRunner
import org.junit.runner.RunWith
import pureconfig.ConfigReader
import pureconfig.error.ConfigReaderException
import zio.test.Assertion.{anything, isSubtype}
import zio.test.TestSystem.Data
import zio.test.{assert, _}
import zio.test.junit.{JUnitRunnableSpec, ZTestJUnitRunner}
import zio.{Chunk, Task, ZEnvironment, ZIO, ZIOAppArgs}

import java.io.{File, FileWriter, IOException}
import java.nio.file.Paths
import scala.util.Using

@RunWith(classOf[ZTestJUnitRunner])
class MainSpec extends JUnitRunnableSpec {
  val getConfigSuite: Spec[Any, Throwable] = {
    suite("readConfig")(
      test("readConfig success: config file exists") {
        for {
          cfg <- AppCfg.makeConfig()
          List(node1Config, node2Config) = cfg.config
        } yield assertTrue(
          node1Config.node.name == "ziose1",
          node1Config.node.domain == "127.0.0.1",
          !node1Config.clouseau.close_if_idle,
          node1Config.clouseau.max_indexes_open == 10,
          node2Config.node.name == "ziose2",
          node2Config.node.domain == "bss1.cloudant.com",
          node2Config.clouseau.count_locks,
          node2Config.clouseau.dir_class == "com.cloudant.ziose.store.NIOFSDirectory",
          node2Config.clouseau.lock_class == "com.cloudant.ziose.store.NativeFSLockFactory",
          node2Config.clouseau.dir == "ziose/src"
        )
      }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf")))),
      test("getConfig success: config file without cookie") {
        for {
          exitCode <- AppCfg.makeConfig().exit
        } yield assertTrue(exitCode.isSuccess)
      }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testNoCookieApp.conf")))),
      test("Can get logger config") {
        for {
          appCfg <- AppCfg.makeConfig()
        } yield assertTrue(appCfg.logger.level == zio.LogLevel.Debug)
      }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf")))),
      test("getConfig success: config file is empty") {
        for {
          exitCode <- AppCfg.makeConfig().exit
        } yield assertTrue(exitCode.isSuccess)
      }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testEmpty.conf")))),
      test("getConfig failure: config file where config is an empty list") {
        for {
          exitCode <- AppCfg.makeConfig().exit
        } yield assertTrue(exitCode.isFailure)
      }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testConfigIsEmptyList.conf")))),
      test("getConfig failure: malformed config file") {
        for {
          exitCode <- AppCfg.makeConfig.exit
        } yield assertTrue(exitCode.isFailure)
      }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testMalformedApp.conf"))))
    )
  }

  private val defaultClouseauConfig: ClouseauConfiguration = ClouseauConfiguration()

  val expectedDir: String        = defaultClouseauConfig.dir * 2
  val expectedCloseFlag: Boolean = !defaultClouseauConfig.close_if_idle
  val expectedInterval: Int      = defaultClouseauConfig.idle_check_interval_secs - 1
  val expectedTimeout: Long      = defaultClouseauConfig.search_allowed_timeout_msecs - 1

  val patchClouseau: Task[ConfigReader.Result[ClouseauConfiguration]] =
    AppCfg.patchClouseauConfig(defaultClouseauConfig)

  val mergeConfigWithPropsSuite: Spec[Any, Throwable] = {
    suite("Patch config file with system properties")(
      test("Set a string property") {
        for {
          patchResult <- patchClouseau
        } yield assertTrue(patchResult.is(_.right).dir == expectedDir) &&
          assert(expectedDir)(isSubtype[String](anything))
      },
      test("Set a Boolean property") {
        for {
          patchResult <- patchClouseau
        } yield assertTrue(patchResult.is(_.right).close_if_idle == expectedCloseFlag) &&
          assert(expectedCloseFlag)(isSubtype[Boolean](anything))
      },
      test("Set an integer property") {
        for {
          patchResult <- patchClouseau
        } yield assertTrue(patchResult.is(_.right).idle_check_interval_secs == expectedInterval) &&
          assert(expectedInterval)(isSubtype[Int](anything))
      },
      test("Set a long property") {
        for {
          patchResult <- patchClouseau
        } yield assertTrue(patchResult.is(_.right).search_allowed_timeout_msecs == expectedTimeout) &&
          assert(expectedTimeout)(isSubtype[Long](anything))
      },
      test("Set multiple properties") {
        for {
          patchResult <- patchClouseau
        } yield assertTrue(patchResult.is(_.right).dir == expectedDir) &&
          assertTrue(patchResult.is(_.right).search_allowed_timeout_msecs == expectedTimeout)
      }
    ).provideLayer(
      TestSystem.live(
        Data(properties =
          Map(
            "clouseau.dir"                          -> expectedDir,
            "clouseau.close_if_idle"                -> expectedCloseFlag.toString,
            "clouseau.idle_check_interval_secs"     -> expectedInterval.toString,
            "clouseau.search_allowed_timeout_msecs" -> expectedTimeout.toString
          )
        )
      )
    )
  }

  val badOverrideSuite: Spec[Any, Throwable] =
    suite("Invalid system property overrides")(
      test("An override of the wrong type fails startup") {
        for {
          exit <- Main.patchConfig(Configuration()).exit
        } yield assertTrue(
          exit.is(_.failure).isInstanceOf[ConfigReaderException[_]],
          exit.is(_.failure).getMessage.contains("clouseau.max_indexes_open")
        )
      }.provideLayer(TestSystem.live(Data(properties = Map("clouseau.max_indexes_open" -> "many")))),
      test("A bad override fails startup even when other overrides are valid") {
        for {
          exit <- Main.patchConfig(Configuration()).exit
        } yield assertTrue(exit.isFailure)
      }.provideLayer(
        TestSystem.live(
          Data(properties = Map("clouseau.max_indexes_open" -> "5", "clouseau.commit_interval_secs" -> "x"))
        )
      ),
      test("Valid overrides are applied") {
        for {
          cfg <- Main.patchConfig(Configuration())
        } yield assertTrue(cfg.clouseau.max_indexes_open == 5)
      }.provideLayer(TestSystem.live(Data(properties = Map("clouseau.max_indexes_open" -> "5"))))
    )

  val defaultConfigFile: File = Paths.get(".", "clouseau.conf").toFile
  val testNodeName: String    = "TestNodeName"
  val testConfig: AppCfg      = AppCfg().copy(config = List(Configuration(node = OTPNodeConfig("TestNodeName"))))

  def ensureDefaultConfFile(conf: AppCfg): Unit = {
    if (!defaultConfigFile.exists()) {
      Using(new FileWriter(defaultConfigFile))(openFile =>
        openFile.write(AppCfg.appConfigWriter.to(conf).render(AppCfg.formatOptions))
      )
    } else {
      throw new IOException(s"${defaultConfigFile.getAbsolutePath} exists. Please remove before testing")
    }
  }

  def ensureNoDefaultConfFile(): Unit =
    if (defaultConfigFile.exists())
      defaultConfigFile.delete()

  def cleanUpConfigFile(): Unit =
    defaultConfigFile.delete()

  val boostrapSuite: Spec[Any, Throwable] =
    suite("Clouseau bootstrap tests")(
      suite("Config file tests")(
        test("Clouseau reads default config file if started without arguments") {
          for {
            config <- AppCfg.makeConfig()
          } yield assertTrue(config.config.headOption.is(_.some).node.name == testNodeName)
        }
          .provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk())))
          @@ TestAspect.before(ZIO.attemptBlockingIO(ensureDefaultConfFile(testConfig)))
          @@ TestAspect.afterSuccess(ZIO.attemptBlockingIO(cleanUpConfigFile())),
        test("Clouseau reads config file set as argument") {
          for {
            config <- AppCfg.makeConfig()
          } yield assertTrue(config.config.headOption.is(_.some).node.name == "ziose1")
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf")))),
        test("Clouseau fails to start when default config file is missing and no argument is set") {
          for {
            exitCode <- AppCfg.makeConfig().exit
          } yield assertTrue(exitCode.isFailure)
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk())))
          @@ TestAspect.before(ZIO.attemptBlockingIO(ensureNoDefaultConfFile())),
        test("Clouseau fails to start when nonexistent config file is set as argument") {
          for {
            exitCode <- AppCfg.makeConfig().exit
          } yield assertTrue(exitCode.isFailure)
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/nonexistent.conf"))))
      ) @@ TestAspect.sequential,
      suite("System property tests")(
        test("Clouseau picks up node index from system properties") {
          for {
            config <- AppCfg.makeConfig()
          } yield assertTrue(config.configIndex == 1)
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf"))))
          .provideLayer(TestSystem.live(Data(properties = Map("node" -> "2")))),
        test("Clouseau fails to start when node index is out of bounds") {
          for {
            exitCode <- AppCfg.makeConfig().exit
          } yield assertTrue(exitCode.isFailure)
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf"))))
          .provideLayer(TestSystem.live(Data(properties = Map("node" -> "3")))),
        test("Node index uses every trailing digit, not just the last one") {
          assertTrue(
            AppCfg.parseNodeIndex("node1") == Right(0),
            AppCfg.parseNodeIndex("node2") == Right(1),
            AppCfg.parseNodeIndex("node10") == Right(9),
            AppCfg.parseNodeIndex("node11") == Right(10),
            AppCfg.parseNodeIndex("node12") == Right(11),
            AppCfg.parseNodeIndex("7") == Right(6)
          )
        },
        test("Node index rejects names without a positive number") {
          assertTrue(
            AppCfg.parseNodeIndex("").isLeft,
            AppCfg.parseNodeIndex("node").isLeft,
            AppCfg.parseNodeIndex("node0").isLeft,
            AppCfg.parseNodeIndex("node1x").isLeft,
            AppCfg.parseNodeIndex("node99999999999").isLeft
          )
        },
        test("Clouseau reports an invalid node property as a failure, not a defect") {
          for {
            exit <- AppCfg.makeConfig().exit
          } yield assertTrue(
            exit.is(_.failure).getMessage.contains("Usage: -Dnode=node<number>")
          )
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf"))))
          .provideLayer(TestSystem.live(Data(properties = Map("node" -> "abc")))),
        test("Clouseau does not mistake node11 for node1") {
          for {
            exit <- AppCfg.makeConfig().exit
          } yield assertTrue(exit.is(_.failure).getMessage.contains("Invalid index 11"))
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf"))))
          .provideLayer(TestSystem.live(Data(properties = Map("node" -> "node11")))),
        test("Node index defaults to 0 if not set in system properties") {
          for {
            config <- AppCfg.makeConfig()
          } yield assertTrue(config.configIndex == 0)
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf")))),
        test("Clouseau can handle conflicting property keys") {
          for {
            exitCode <- AppCfg.makeConfig().exit
          } yield assertTrue(exitCode.isSuccess)
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf"))))
          .provideLayer(
            TestSystem.live(Data(properties = Map("java.version.date" -> "2026.08.03", "java.version" -> "21.0.2")))
          ),
        test("Clouseau can handle nonexistent property key") {
          for {
            exitCode <- AppCfg.makeConfig().exit
          } yield assertTrue(exitCode.isSuccess)
        }.provideEnvironment(ZEnvironment(ZIOAppArgs(Chunk("src/test/resources/testApp.conf"))))
          .provideLayer(TestSystem.live(Data(properties = Map("clouseau.magic" -> "0x1234"))))
      )
    )

  def spec: Spec[Any, Throwable] =
    suite("MainSpec")(getConfigSuite, mergeConfigWithPropsSuite, badOverrideSuite, boostrapSuite)
}

/**
 * ```shell
 * rm artifacts/clouseau_*.jar ; make jartest
 * java -cp artifacts/clouseau_*_test.jar com.cloudant.ziose.clouseau.MainSpecMain
 * ```
 */
object MainSpecMain {
  def main(args: Array[String]): Unit = {
    TestRunner.runSpec("MainSpec", zio.test.suite("MainSpec")(new MainSpec().spec))
  }
}
