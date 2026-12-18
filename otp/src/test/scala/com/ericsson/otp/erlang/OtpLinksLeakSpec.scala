/*
 * Needs epmd (port 4369), which `make build` starts; skipped otherwise.
 *
 * $ sbt "otp/testOnly com.ericsson.otp.erlang.OtpLinksLeakSpec"
 *
 * The connection-level link table (OtpCookedConnection.links) must not keep
 * entries once a link is gone: nothing else frees them while the connection
 * is up. Cleaning up must not open a new connection to a peer that has just
 * gone away either.
 */
package com.ericsson.otp.erlang

import java.io.IOException
import java.net.{InetSocketAddress, Socket}
import java.util.concurrent.atomic.AtomicInteger
import org.junit.{After, Assume, Before, Test}
import org.junit.Assert.{assertEquals, assertNotNull, assertNull}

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

  private def eventually(done: => Boolean): Unit = {
    val deadline = System.currentTimeMillis() + 5000
    while (!done && System.currentTimeMillis() < deadline) Thread.sleep(10)
  }

  /** Link entries on `from`'s connection to `to`. Fails if there is no such connection, rather than opening one. */
  private def connectionLinks(from: OtpNode, to: OtpNode): Int = {
    val conn = from.findConnection(to.node())
    assertNotNull(s"${from.node()} has no connection to ${to.node()}", conn)
    conn.links.size()
  }

  /** Polls for up to 5 seconds until both ends of the connection hold `expected` link entries, then asserts it. */
  private def assertConnectionLinksAre(expected: Int): Unit = {
    def counts(): (Int, Int) = (connectionLinks(localNode, remoteNode), connectionLinks(remoteNode, localNode))
    eventually(counts() == ((expected, expected)))
    assertEquals((expected, expected), counts())
  }

  /** Polls for up to 5 seconds until `mboxes` hold `expected` links between them, then asserts it. */
  private def assertMailboxLinksAre(expected: Int, mboxes: Seq[OtpMbox]): Unit = {
    def count(): Int = mboxes.map(_.links.size()).sum
    eventually(count() == expected)
    assertEquals(expected, count())
  }

  /** Counts the times `node` opens, or tries to open, a connection to `peer` from now on. */
  private def dialsFrom(node: OtpNode, peer: String): AtomicInteger = {
    val dials = new AtomicInteger()
    node.registerStatusHandler(new OtpNodeStatus {
      override def remoteStatus(n: String, up: Boolean, info: Object): Unit =
        if (n == peer && up) dials.incrementAndGet()
      override def connAttempt(n: String, incoming: Boolean, info: Object): Unit =
        if (n == peer && !incoming) dials.incrementAndGet()
    })
    dials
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

  @Test def connectionLossDoesNotRedial(): Unit = {
    val peer   = remoteNode.node()
    val dials  = dialsFrom(localNode, peer)
    val locals = linkPairs().map(_._1)
    remoteNode.close()
    remoteNode = null
    // The dropped connection sends each local mailbox a 'noconnection' exit
    assertMailboxLinksAre(0, locals)
    assertNull(localNode.findConnection(peer))
    assertEquals(0, dials.get())
  }

  @Test def closingMailboxWithHalfRemovedLinkDoesNotDial(): Unit = {
    // A link that was mid-unlink when its connection dropped ignores the 'noconnection' exit, so it is
    // still in the mailbox when the mailbox closes. Set that up directly, against a node that isn't running.
    val ghost = new OtpErlangPid(s"gone${System.nanoTime()}@localhost", 1, 0, 4)
    val dials = dialsFrom(localNode, ghost.node())
    val local = localNode.createMbox()
    local.links.addLink(local.self(), ghost, true)
    local.links.setUnlinking(local.self(), ghost, 1L)
    local.close() // breaks its links on this thread
    assertEquals(0, dials.get())
  }
}
