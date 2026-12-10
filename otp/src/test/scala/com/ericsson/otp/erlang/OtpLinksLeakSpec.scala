/*
 * Needs epmd (port 4369), which `make build` starts; skipped otherwise.
 *
 * $ sbt "otp/testOnly com.ericsson.otp.erlang.OtpLinksLeakSpec"
 *
 * The connection-level link table (OtpCookedConnection.links) must not keep
 * entries once a link is gone. Stale entries make later link operations
 * slower, and they run under the connection monitor that all traffic to the
 * peer shares.
 */
package com.ericsson.otp.erlang

import java.io.IOException
import java.net.{InetSocketAddress, Socket}
import org.junit.{After, Assume, Before, Test}
import org.junit.Assert.assertEquals

class OtpLinksLeakSpec {
  private val N                      = 200
  private var localNode: OtpNode     = _
  private var remoteNode: OtpNode    = _
  private var epmdAvailable: Boolean = false

  @Before def setUp(): Unit = {
    val s = new Socket()
    try {
      s.connect(new InetSocketAddress("localhost", 4369), 500)
      epmdAvailable = true
    } catch {
      case _: IOException => epmdAvailable = false
    } finally s.close()
    Assume.assumeTrue("epmd is not running", epmdAvailable)

    val suffix = System.nanoTime().toString
    localNode = new OtpNode(s"local$suffix@localhost", "cookie")
    remoteNode = new OtpNode(s"remote$suffix@localhost", "cookie")
    // Establish the connection
    val boot = localNode.createMbox()
    val peer = remoteNode.createMbox()
    boot.send(peer.self(), new OtpErlangAtom("hi"))
    peer.receive(5000L)
  }

  @After def tearDown(): Unit = {
    if (localNode != null) localNode.close()
    if (remoteNode != null) remoteNode.close()
  }

  private def connectionLinks: Int = localNode.getConnection(remoteNode.node()).links.size

  /** Polls for up to 5 seconds until the connection holds `expected` link entries, then asserts that it does. */
  private def assertConnectionLinksAre(expected: Int): Unit = {
    val deadline = System.currentTimeMillis() + 5000
    while (connectionLinks != expected && System.currentTimeMillis() < deadline) Thread.sleep(10)
    assertEquals(expected, connectionLinks)
  }

  private def linkPairs(): Seq[(OtpMbox, OtpMbox)] = {
    val pairs = (1 to N).map { _ =>
      val remote = remoteNode.createMbox()
      val local  = localNode.createMbox()
      local.link(remote.self())
      (local, remote)
    }
    assertConnectionLinksAre(N)
    pairs
  }

  @Test def localMailboxClosesFirst(): Unit = {
    linkPairs().foreach { case (local, remote) =>
      local.exit("normal")
      remote.close()
    }
    assertConnectionLinksAre(0)
  }

  @Test def remotePeerExitsFirst(): Unit = {
    linkPairs().foreach { case (_, remote) => remote.exit("shutdown") }
    assertConnectionLinksAre(0)
  }

  @Test def localUnlinkIsAcknowledged(): Unit = {
    linkPairs().foreach { case (local, remote) => local.unlink(remote.self()) }
    assertConnectionLinksAre(0)
  }

  @Test def localMailboxClosesBeforeUnlinkAck(): Unit = {
    linkPairs().foreach { case (local, remote) =>
      local.unlink(remote.self())
      local.exit("normal")
    }
    assertConnectionLinksAre(0)
  }
}
