/*
 * $ sbt "otp/testOnly com.ericsson.otp.erlang.LinkSpec"
 */

// Link is package private, so the test lives in the same package.
package com.ericsson.otp.erlang

import org.junit.Assert.{assertEquals, assertFalse, assertNotEquals, assertTrue}
import org.junit.Test

class LinkSpec {
  private def pid(node: String, id: Int, serial: Int = 0, creation: Int = 1) =
    new OtpErlangPid(node, id, serial, creation)
  private val a = pid("clouseau@host", 1)
  private val b = pid("couchdb@host", 2)

  @Test def theOrderOfThePairDoesNotMatter(): Unit = {
    assertEquals(new Link(a, b), new Link(b, a))
    assertEquals(new Link(a, b).hashCode, new Link(b, a).hashCode)
  }

  // The table is keyed on these, so a field that is ignored merges two links
  @Test def everyFieldOfAPidTellsLinksApart(): Unit = {
    val base = new Link(a, b)
    assertNotEquals(base, new Link(a, pid("couchdb@host", 3)))
    assertNotEquals(base, new Link(a, pid("couchdb@host", 2, serial = 1)))
    assertNotEquals(base, new Link(a, pid("couchdb@host", 2, creation = 2)))
    assertNotEquals(base, new Link(a, pid("other@host", 2)))
  }

  @Test def isNotEqualToNullOrAnotherType(): Unit = {
    assertFalse(new Link(a, b).equals(null))
    assertFalse(new Link(a, b).equals("link"))
  }

  @Test def theUnlinkStateIsNotPartOfTheKey(): Unit = {
    val link = new Link(a, b)
    val hash = link.hashCode
    link.setUnlinking(7L)
    assertEquals(new Link(a, b), link)
    assertEquals(hash, link.hashCode)
  }

  // A constant or badly mixed hash would turn the table back into a list
  @Test def hashesSpreadOverManyLinks(): Unit = {
    val hashes = for {
      n <- 1 to 100
      m <- 1 to 100
    } yield new Link(pid("clouseau@host", n), pid("couchdb@host", m)).hashCode
    assertTrue(hashes.distinct.size >= 9900)
  }
}
