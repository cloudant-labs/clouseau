/*
sbt 'clouseau/testOnly com.cloudant.ziose.clouseau.ConfigSpec'
 */
package com.cloudant.ziose.clouseau

import com.cloudant.ziose.core.Exponent
import com.cloudant.ziose.otp.OTPNodeConfig
import com.cloudant.ziose.test.helpers.TestRunner
import org.junit.runner.RunWith
import pureconfig.ConfigSource
import pureconfig.error.{ConvertFailure, ConfigReaderException}
import zio.{LogLevel, ZIO, durationInt}
import zio.test.junit.{JUnitRunnableSpec, ZTestJUnitRunner}
import zio.test._

import java.nio.file.{Files, Path}

@RunWith(classOf[ZTestJUnitRunner])
class ConfigSpec extends JUnitRunnableSpec {
  def spec: Spec[Any, Throwable] = {
    suite("ConfigSpec")(
      suite(s"configSuite for exponent type")(
        test(s"Ensure we can parse lower bound")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testCapacity_LowerBound.conf")
          } yield {
            assertTrue(appCfg.config.head.capacity.main_exponent.is(_.some) == Exponent(1))
          }
        ),
        test(s"Ensure we can parse upper bound")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testCapacity_UpperBound.conf")
          } yield {
            assertTrue(appCfg.config.head.capacity.main_exponent.is(_.some) == Exponent(16))
          }
        ),
        test(s"Ensure we can parse config file when no capacity specified")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testCapacity_NoCapacity.conf")
          } yield assertTrue(
            appCfg.config.head.capacity.main_exponent.isEmpty
          ) ?? s"Expected capacity should be None"
        ),
        test(s"Ensure we return error when capacity above upper limit")(
          for {
            exitCode <- AppCfg.fromHoconFile("src/test/resources/testCapacity_Invalid_TooHigh.conf").exit
          } yield (assertTrue(
            exitCode.is(_.failure).asInstanceOf[ConfigReaderException[AppCfg]].failures.toList.size == 1,
            exitCode
              .is(_.failure)
              .asInstanceOf[ConfigReaderException[AppCfg]]
              .failures
              .toList
              .head
              .asInstanceOf[ConvertFailure]
              .path == "config.0.capacity.main_exponent"
          ) ?? "Expect error to be for 'config.0.capacity.main_exponent' path")
            && assertTrue(
              exitCode
                .is(_.failure)
                .asInstanceOf[ConfigReaderException[AppCfg]]
                .failures
                .toList
                .head
                .asInstanceOf[ConvertFailure]
                .reason
                .description == "Cannot convert '17' to Exponent: Exponent must be between 1 and 16 inclusive."
            ) ?? s"Expect error message to include actual value from the file"
        ),
        test(s"Ensure we return error when capacity below lower limit")(
          for {
            exitCode <- AppCfg.fromHoconFile("src/test/resources/testCapacity_Invalid_TooLow.conf").exit
          } yield assertTrue(
            exitCode.is(_.failure).asInstanceOf[ConfigReaderException[AppCfg]].failures.toList.size == 1,
            exitCode
              .is(_.failure)
              .asInstanceOf[ConfigReaderException[AppCfg]]
              .failures
              .toList
              .head
              .asInstanceOf[ConvertFailure]
              .path == "config.0.capacity.main_exponent"
          )
            ?? "Expect error to be for 'config.0.capacity.main_exponent' path"
            && assertTrue(
              exitCode
                .is(_.failure)
                .asInstanceOf[ConfigReaderException[AppCfg]]
                .failures
                .toList
                .head
                .asInstanceOf[ConvertFailure]
                .reason
                .description == "Cannot convert '0' to Exponent: Exponent must be between 1 and 16 inclusive."
            ) ?? s"Expect error message to include actual value from the file"
        )
      ),
      suite("configSuite for 'logger.level'")(
        test("Ensure we can parse log level ALL - mixed case & comma at end")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testLogLevel_All.conf")
          } yield assertTrue(
            appCfg.logger.level == LogLevel.All
          ) ?? s"Expected Some(${LogLevel.All.label})"
        ),
        test("Ensure we can parse log level DEBUG - upper case & comma at end")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testLogLevel_Debug.conf")
          } yield assertTrue(
            appCfg.logger.level == LogLevel.Debug
          ) ?? s"Expected Some(${LogLevel.Debug.label})"
        ),
        test("Ensure we can parse log level NONE - lower case")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testLogLevel_None.conf")
          } yield assertTrue(
            appCfg.logger.level == LogLevel.None
          ) ?? s"Expected Some(${LogLevel.None.label})"
        ),
        test("Ensure we return 'InvalidData' error - typo")(
          for {
            exitCode <- AppCfg.fromHoconFile("src/test/resources/testLogLevel_Invalid.conf").exit
          } yield (
            assertTrue(
              exitCode
                .is(_.failure)
                .asInstanceOf[ConfigReaderException[AppCfg]]
                .failures
                .toList
                .head
                .asInstanceOf[ConvertFailure]
                .path == "logger.level"
            )
              ?? "Expect error to be for 'logger.level' path"
              && (assertTrue(
                exitCode
                  .is(_.failure)
                  .asInstanceOf[ConfigReaderException[AppCfg]]
                  .failures
                  .toList
                  .head
                  .asInstanceOf[ConvertFailure]
                  .reason
                  .description
                  .startsWith("Cannot convert '")
              )
                ?? s"Expect error message to include actual value")
              && assertTrue(
                exitCode
                  .is(_.failure)
                  .asInstanceOf[ConfigReaderException[AppCfg]]
                  .failures
                  .toList
                  .head
                  .asInstanceOf[ConvertFailure]
                  .reason
                  .description
                  .contains("ALL|FATAL|ERROR|WARNING|INFO|DEBUG|TRACE|NONE")
              )
          ) ?? "Expect error message to contain hint of supported levels"
        )
      ),
      suite("configSuite for node ping settings")(
        test("ping_timeout and ping_interval are read from the config file")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testPingSettings.conf")
          } yield {
            val node = appCfg.config.head.node
            assertTrue(node.ping_timeout == 7.seconds, node.ping_interval == 2.minutes)
          }
        ),
        test("ping settings survive a write and read round trip")(
          for {
            appCfg <- AppCfg.fromHoconFile("src/test/resources/testPingSettings.conf")
            rendered = AppCfg.otpNodeConfigWriter.to(appCfg.config.head.node.copy(ping_timeout = 1500.millis)).render()
            reread   = ConfigSource.string(rendered).load[OTPNodeConfig](AppCfg.otpNodeConfigReader)
          } yield assertTrue(reread.map(n => (n.ping_timeout, n.ping_interval)) == Right((1500.millis, 2.minutes)))
        )
      ),
      suite("configSuite for cookie")(
        test("Cookie is hidden in toString") {
          assertTrue(!OTPNodeConfig(cookie = Some("testcookie")).toString.contains("testcookie"))
        },
        test("Default cookie value is empty") {
          assertTrue(OTPNodeConfig().cookie.isEmpty, Configuration().node.cookie.isEmpty)
        },
        test("Loading a config does not look up or generate a cookie") {
          withCookieEnv { home =>
            for {
              withCookie    <- AppCfg.fromHoconFile("src/test/resources/testApp.conf")
              withoutCookie <- AppCfg.fromHoconFile("src/test/resources/testNoCookieApp.conf")
              created = home.resolve(".erlang.cookie").toFile.exists
            } yield assertTrue(
              withCookie.config.head.node.cookie == Some("cookie"),
              withoutCookie.config.head.node.cookie.isEmpty,
              !created
            )
          }
        },
        test("Loading a config with a cookie works when the home directory is unusable") {
          withCookieEnv { home =>
            // a regular file can't contain ~/.erlang.cookie, so any lookup would fail
            val notADir = home.resolve("not-a-dir")
            for {
              _        <- ZIO.attempt(Files.createFile(notADir))
              _        <- ZIO.attempt(System.setProperty("user.home", notADir.toString))
              appCfg   <- AppCfg.fromHoconFile("src/test/resources/testApp.conf")
              resolved <- AppCfg.resolveCookie(appCfg.config.head)
            } yield assertTrue(resolved.node.cookie == Some("cookie"))
          }
        },
        test("resolveCookie keeps a configured cookie and does not touch the home directory") {
          withCookieEnv { home =>
            for {
              resolved <- AppCfg.resolveCookie(Configuration(node = OTPNodeConfig(cookie = Some("configured"))))
              created = home.resolve(".erlang.cookie").toFile.exists
            } yield assertTrue(resolved.node.cookie == Some("configured"), !created)
          }
        },
        test("resolveCookie generates and persists a cookie when none is configured") {
          withCookieEnv { home =>
            for {
              first  <- AppCfg.resolveCookie(Configuration())
              second <- AppCfg.resolveCookie(Configuration())
              created = home.resolve(".erlang.cookie").toFile.exists
            } yield assertTrue(
              first.node.cookie.exists(_.nonEmpty),
              first.node.cookie == second.node.cookie,
              created
            )
          }
        },
        test("resolveCookie uses -Dcookie when none is configured") {
          withCookieEnv { home =>
            for {
              _        <- ZIO.attempt(System.setProperty("cookie", "fromProperty"))
              resolved <- AppCfg.resolveCookie(Configuration())
              created = home.resolve(".erlang.cookie").toFile.exists
            } yield assertTrue(resolved.node.cookie == Some("fromProperty"), !created)
          }
        },
        test("Cookie is optional in the config file") {
          for {
            withCookie    <- AppCfg.fromHoconFile("src/test/resources/testApp.conf")
            withoutCookie <- AppCfg.fromHoconFile("src/test/resources/testNoCookieApp.conf")
          } yield assertTrue(
            withCookie.config.head.node.cookie == Some("cookie"),
            withoutCookie.config.head.node.cookie.isEmpty
          )
        },
        test("Cookie is hidden in JSON format") {
          assertTrue(
            !AppCfg.otpNodeConfigWriter.to(OTPNodeConfig(cookie = Some("testcookie"))).render().contains("testcookie")
          )
        },
        test("Resolved cookie is masked in the printed config") {
          for {
            resolved <- AppCfg.resolveCookie(Configuration(node = OTPNodeConfig(cookie = Some("secretcookie"))))
            printed = AppCfg(config = List(resolved)).toString
          } yield assertTrue(printed.contains("****"), !printed.contains("secretcookie"))
        }
      ) @@ TestAspect.sequential // the cookie lookup tests change system properties
    )
  }

  /**
   * Runs `body` with `user.home` pointing at an empty temporary directory and without `-Dcookie` or `-Dcookie.file`, so
   * that the cookie lookup can be observed without touching the real home directory. The properties are restored
   * afterwards.
   */
  private def withCookieEnv[A](body: Path => ZIO[Any, Throwable, A]): ZIO[Any, Throwable, A] = {
    val keys    = List("user.home", "cookie", "cookie.file")
    val acquire = ZIO.attempt {
      val saved = keys.map(k => k -> Option(System.getProperty(k)))
      val home  = Files.createTempDirectory("clouseau-cookie-test")
      System.setProperty("user.home", home.toString)
      System.clearProperty("cookie")
      System.clearProperty("cookie.file")
      (saved, home)
    }
    ZIO.acquireReleaseWith(acquire) { case (saved, home) =>
      ZIO.succeed {
        saved.foreach { case (k, v) => v.fold(System.clearProperty(k))(System.setProperty(k, _)) }
        Option(home.toFile.listFiles).foreach(_.foreach(_.delete()))
        home.toFile.delete()
      }
    } { case (_, home) => body(home) }
  }
}

/**
 * ```shell
 * rm artifacts/clouseau_*.jar ; make jartest
 * java -cp artifacts/clouseau_*_test.jar com.cloudant.ziose.clouseau.ConfigSpecMain
 * ```
 */
object ConfigSpecMain {
  def main(args: Array[String]): Unit = {
    TestRunner.runSpec("ConfigSpec", new ConfigSpec().spec)
  }
}
