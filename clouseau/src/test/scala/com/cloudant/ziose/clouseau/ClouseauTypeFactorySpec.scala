package com.cloudant.ziose.clouseau

/*
 * sbt -DZIOSE_TEST_DEBUG=true "testOnly com.cloudant.ziose.clouseau.ClouseauTypeFactorySpec"
 */

import ClouseauTypeFactory._
import org.apache.lucene.document.Field._
import com.cloudant.ziose.core.Codec._
import com.cloudant.ziose.scalang.Adapter
import com.cloudant.ziose.test.helpers.Utils
import helpers.Generators._
import org.junit.runner.RunWith
import zio._
import zio.test._
import zio.test.Assertion._
import zio.test.junit._
import zio.ZIO._
import com.cloudant.ziose.test.helpers.TestRunner

@RunWith(classOf[ZTestJUnitRunner])
class ClouseauTypeFactorySpec extends JUnitRunnableSpec {
  val TIMEOUT_SUITE = 5.minutes
  val environment   = ZLayer.succeed(Clock.ClockLive) ++ ZLayer.succeed(Random.RandomLive) ++ Utils.logger
  val adapter       = Adapter.mockAdapterWithFactory(ClouseauTypeFactory)

  val termEncodingSuite: Spec[Any, Throwable] = {
    suite("TypeFactory term encoding")(
      test("Correctly create clouseau type from ETerm")(
        check(anyMessagePairGen(4)) { case (term, msg) =>
          for {
            _     <- logDebug(term.toString)
            event <- succeed(parse(term)(adapter))
          } yield assertTrue(
            event.isDefined,
            event.get.isInstanceOf[ClouseauMessage],
            event.get == msg
          )
        }
      ).provideLayer(environment),
      test("Undefined ClouseauMessage type should return None") {
        for {
          event <- succeed(parse(ETuple(EAtom("wrong")))(adapter))
        } yield assertTrue(event.isEmpty)
      },
      test("update_batch of updates and deletes is parsed in order, with its sequence") {
        val batch = ETuple(
          EAtom("update_batch"),
          EList(
            ETuple(EAtom("delete"), EBinary("a")),
            ETuple(EAtom("update"), EBinary("b"), EList()),
            ETuple(EAtom("delete"), EBinary("c"))
          ),
          ENumber(7)
        )
        val (ids, seq) = parse(batch)(adapter) match {
          case Some(UpdateBatchMsg(ops, seq)) =>
            (ops.collect { case DeleteDocMsg(id) => id; case UpdateDocMsg(id, _) => id }, seq)
          case _ => (Nil, -1L)
        }
        assertTrue(ids == List("a", "b", "c"), seq == 7L)
      },
      test("update_batch that does not hold only updates and deletes with a sequence is not parsed") {
        val del = ETuple(EAtom("delete"), EBinary("a"))
        val bad = List(
          "no sequence"           -> ETuple(EAtom("update_batch"), EList(del)),
          "sequence not a number" -> ETuple(EAtom("update_batch"), EList(del), EAtom("seven")),
          "ops not a list"        -> ETuple(EAtom("update_batch"), EBinary("a"), ENumber(1)),
          "ops improper list"     -> ETuple(EAtom("update_batch"), EListImproper(del, EAtom("b")), ENumber(1)),
          "another call"          -> ETuple(
            EAtom("update_batch"),
            EList(del, ETuple(EAtom("commit"), ENumber(1))),
            ENumber(1)
          ),
          "nested batch" -> ETuple(
            EAtom("update_batch"),
            EList(ETuple(EAtom("update_batch"), EList(del), ENumber(1))),
            ENumber(2)
          )
        )
        assertTrue(bad.filter { case (_, term) => parse(term)(adapter).isDefined }.map(_._1) == Nil)
      }
    )
  }

  val legacySuite: Spec[Any, Throwable] = {
    suite("Legacy scenarios")(
      test("support true for store")(
        assert(toStore(Map("store" -> true)))(equalTo(Store.YES))
      ),
      test("support false for store")(
        assert(toStore(Map("store" -> false)))(equalTo(Store.NO))
      ),
      test("support all enumeration values for store") {
        val converted = Store.values.map(store => toStore(Map("store" -> store.name)))
        val names     = Store.values.map(store => Store.valueOf(store.name))
        assert(converted)(equalTo(names))
      },
      test("support all enumeration values for store (case insensitively)") {
        val converted = Store.values.map(store => toStore(Map("store" -> store.name.toLowerCase)))
        val names     = Store.values.map(store => Store.valueOf(store.name))
        assert(converted)(equalTo(names))
      },
      test("use the default if store string is not recognized")(
        assert(toStore(Map("store" -> "hello")))(equalTo(Store.NO))
      ),
      test("use the default if store value is not recognized")(
        assert(toStore(Map("store" -> 12)))(equalTo(Store.NO))
      ),
      test("support true for index")(
        assert(toIndex(Map("index" -> true)))(equalTo(Index.ANALYZED))
      ),
      test("support false for index")(
        assert(toIndex(Map("index" -> false)))(equalTo(Index.NO))
      ),
      test("support all enumeration values for index") {
        val converted = Index.values.map(index => toIndex(Map("index" -> index.name)))
        val names     = Index.values.map(index => Index.valueOf(index.name))
        assert(converted)(equalTo(names))
      },
      test("support all enumeration values for index (case insensitively)") {
        val converted = Index.values.map(index => toIndex(Map("index" -> index.name.toLowerCase)))
        val names     = Index.values.map(index => Index.valueOf(index.name))
        assert(converted)(equalTo(names))
      },
      test("use the default if index string is not recognized")(
        assert(toIndex(Map("index" -> "hello")))(equalTo(Index.ANALYZED))
      ),
      test("use the default if index value is not recognized")(
        assert(toIndex(Map("index" -> 12)))(equalTo(Index.ANALYZED))
      )
    )
  }

  def spec: Spec[Any, Throwable] = {
    suite("ClouseauTypeFactorySpec")(
      termEncodingSuite,
      legacySuite
    ) @@ TestAspect.timeout(TIMEOUT_SUITE)
  }
}

/**
 * ```shell
 * rm artifacts/clouseau_*.jar ; make jartest
 * java -cp artifacts/clouseau_*_test.jar com.cloudant.ziose.clouseau.ClouseauTypeFactorySpecMain
 * ```
 */
object ClouseauTypeFactorySpecMain {
  def main(args: Array[String]): Unit = {
    TestRunner.runSpec("ClouseauTypeFactorySpec", new ClouseauTypeFactorySpec().spec)
  }
}
