/*
 * $ sbt "otp/testOnly com.ericsson.otp.erlang.LinksSpec"
 */

// Links is package private, so the test lives in the same package.
package com.ericsson.otp.erlang

import org.junit.Assert.{assertArrayEquals, assertEquals, assertFalse, assertNull, assertTrue}
import org.junit.Test

class LinksSpec {
  private def pid(node: String, id: Int) = new OtpErlangPid(node, id, 0, 1)
  private val a                          = pid("clouseau@host", 1)
  private val b                          = pid("couchdb@host", 2)

  @Test def addLinkIsIdempotentAndSymmetric(): Unit = {
    val links = new Links(10)
    assertTrue(links.addLink(a, b, true))
    assertFalse(links.addLink(a, b, true))
    assertFalse(links.addLink(b, a, true))
    assertEquals(1, links.size())
  }

  @Test def removeActiveLinkOnlyRemovesActiveLinks(): Unit = {
    val links = new Links(10)
    assertFalse(links.removeActiveLink(a, b))
    links.addLink(a, b, true)
    assertTrue(links.setUnlinking(a, b, 7L))
    assertFalse(links.removeActiveLink(a, b))
    assertEquals(1, links.size())
    assertTrue(links.removeUnlinkingLink(a, b, 7L))
    assertEquals(0, links.size())
  }

  @Test def removeUnlinkingLinkNeedsMatchingId(): Unit = {
    val links = new Links(10)
    links.addLink(a, b, true)
    assertFalse(links.removeUnlinkingLink(a, b, 7L))
    links.setUnlinking(a, b, 7L)
    assertFalse(links.removeUnlinkingLink(a, b, 0L))
    assertFalse(links.removeUnlinkingLink(a, b, 8L))
    assertTrue(links.removeUnlinkingLink(a, b, 7L))
    assertEquals(0, links.size())
  }

  @Test def forceReactivatesUnlinkingLink(): Unit = {
    val links = new Links(10)
    links.addLink(a, b, true)
    links.setUnlinking(a, b, 7L)
    assertFalse(links.addLink(a, b, false))
    assertTrue(links.addLink(a, b, true))
    assertArrayEquals(Array[AnyRef](b), links.remotePids().asInstanceOf[Array[AnyRef]])
  }

  @Test def removeLinkReportsWhetherItWasActive(): Unit = {
    val links = new Links(10)
    links.addLink(a, b, true)
    assertTrue(links.removeLink(a, b))
    links.addLink(a, b, true)
    links.setUnlinking(a, b, 7L)
    assertFalse(links.removeLink(a, b))
    assertEquals(0, links.size())
  }

  @Test def remotePidsSkipsUnlinkingLinks(): Unit = {
    val links = new Links(10)
    assertNull(links.remotePids())
    val c = pid("couchdb@host", 3)
    links.addLink(a, b, true)
    links.addLink(a, c, true)
    links.setUnlinking(a, b, 7L)
    assertArrayEquals(Array[AnyRef](c), links.remotePids().asInstanceOf[Array[AnyRef]])
  }

  // remotePids() sizes its array from the active count, so any removal path that
  // lets the count drift shows up as a null slot or an exception here.
  @Test def everyRemovalKeepsTheActiveCountInStep(): Unit = {
    val links = new Links(10)
    val c     = pid("couchdb@host", 3)
    val onlyC = Array[AnyRef](c)
    links.addLink(a, c, true)

    links.addLink(a, b, true)
    assertTrue(links.removeActiveLink(a, b))
    assertArrayEquals(onlyC, links.remotePids().asInstanceOf[Array[AnyRef]])

    links.addLink(a, b, true)
    links.setUnlinking(a, b, 7L)
    assertArrayEquals(onlyC, links.remotePids().asInstanceOf[Array[AnyRef]])
    assertFalse(links.removeLink(a, b))
    assertArrayEquals(onlyC, links.remotePids().asInstanceOf[Array[AnyRef]])

    links.addLink(a, b, true)
    links.setUnlinking(a, b, 8L)
    assertTrue(links.removeUnlinkingLink(a, b, 8L))
    assertArrayEquals(onlyC, links.remotePids().asInstanceOf[Array[AnyRef]])
    assertEquals(1, links.size())
  }

  @Test def anUnlinkIdOfZeroChangesNothing(): Unit = {
    val links = new Links(10)
    links.addLink(a, b, true)
    assertFalse(links.setUnlinking(a, b, 0L))
    assertFalse(links.removeUnlinkingLink(a, b, 0L))
    assertEquals(1, links.size())
    assertArrayEquals(Array[AnyRef](b), links.remotePids().asInstanceOf[Array[AnyRef]])
  }

  @Test def lookupsDoNotDependOnTheOrderOfThePair(): Unit = {
    val links = new Links(10)
    links.addLink(a, b, true)
    assertTrue(links.setUnlinking(b, a, 7L))
    assertTrue(links.removeUnlinkingLink(b, a, 7L))
    links.addLink(b, a, true)
    assertTrue(links.removeActiveLink(a, b))
    links.addLink(a, b, true)
    assertTrue(links.removeLink(b, a))
    assertEquals(0, links.size())
  }

  @Test def clearLinksReturnsEverythingIncludingUnlinking(): Unit = {
    val links = new Links(10)
    assertNull(links.clearLinks())
    links.addLink(a, b, true)
    links.addLink(a, pid("couchdb@host", 3), true)
    links.setUnlinking(a, b, 7L)
    assertEquals(2, links.clearLinks().length)
    assertEquals(0, links.size())
    assertNull(links.remotePids())
  }
}
