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
import java.net.Socket
import java.util.concurrent.{CompletableFuture, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.junit.{After, Assume, Before, Test}
import org.junit.Assert.{assertEquals, assertSame, assertTrue}

class OtpLinksLeakSpec {
  private var localNode: OtpNode  = _
  private var remoteNode: OtpNode = _
  // Failed attempts by localNode to open a connection, once setUp has connected it to remoteNode
  private val dials = new AtomicInteger()

  private def epmdRunning(): Boolean = {
    try {
      new Socket("localhost", 4369).close()
      true
    } catch {
      case _: IOException => false
    }
  }

  @Before def setUp(): Unit = {
    Assume.assumeTrue("epmd is not running", epmdRunning())

    val suffix = System.nanoTime().toString
    localNode = new OtpNode(s"local$suffix@localhost", "cookie")
    remoteNode = new OtpNode(s"remote$suffix@localhost", "cookie")
    // Establish the connection
    val peer = remoteNode.createMbox()
    localNode.createMbox().send(peer.self(), new OtpErlangAtom("hi"))
    peer.receive(5000L)

    localNode.registerStatusHandler(new OtpNodeStatus {
      override def connAttempt(node: String, incoming: Boolean, info: Object): Unit = {
        if (!incoming) { dials.incrementAndGet() }
      }
    })
  }

  @After def tearDown(): Unit = {
    if (localNode != null) { localNode.close() }
    if (remoteNode != null) { remoteNode.close() }
  }

  /** Polls for up to 5 seconds until `actual` equals `expected`. Fails with the last value seen if it never does. */
  private def assertEventually[T](expected: T)(actual: => T): Unit = {
    val deadline = System.currentTimeMillis() + 5000
    var last     = actual
    while (last != expected && System.currentTimeMillis() < deadline) {
      Thread.sleep(10)
      last = actual
    }
    assertTrue(s"expected $expected but was $last", last == expected)
  }

  private def connection: OtpCookedConnection = localNode.findConnection(remoteNode.node())

  /** Both ends of the connection end up with `expected` link entries. */
  private def assertConnectionLinksAre(expected: Int): Unit = {
    val local  = connection
    val remote = remoteNode.findConnection(localNode.node())
    assertEventually((expected, expected))((local.links.size(), remote.links.size()))
    assertSame("the connection was replaced", local, connection)
  }

  /** A local and a remote mailbox, with a link made by the local one. */
  private def linkedPair(): (OtpMbox, OtpMbox) = {
    val local  = localNode.createMbox()
    val remote = remoteNode.createMbox()
    local.link(remote.self())
    (local, remote)
  }

  /** Links 200 pairs, runs `endLink` on each, and checks that the connection forgets all of them. */
  private def assertNoLeak(endLink: (OtpMbox, OtpMbox) => Unit): Unit = {
    val pairs = Seq.fill(200)(linkedPair())
    assertConnectionLinksAre(200)
    pairs.foreach { case (local, remote) => endLink(local, remote) }
    assertConnectionLinksAre(0)
  }

  /** Closes the remote node and waits for the local one to drop the connection. */
  private def loseConnection(): Unit = {
    remoteNode.close()
    assertEventually(true)(connection == null)
  }

  @Test def localMailboxClosesFirst(): Unit = {
    assertNoLeak((local, _) => local.close())
  }

  @Test def remotePeerExitsFirst(): Unit = {
    assertNoLeak((_, remote) => remote.exit("shutdown"))
  }

  @Test def localUnlinkIsAcknowledged(): Unit = {
    assertNoLeak((local, remote) => local.unlink(remote.self()))
  }

  @Test def localMailboxClosesBeforeUnlinkAck(): Unit = {
    assertNoLeak { (local, remote) =>
      local.unlink(remote.self())
      local.close()
    }
  }

  @Test def remoteExitDoesNotNeedConnectionLock(): Unit = {
    // A failed send closes the connection while holding its lock, and closing takes the lock of each linked mailbox.
    // Handling an exit holds the mailbox lock, so if it also waited for the connection's, the two could deadlock.
    val (local, remote) = linkedPair()
    val exit            = new OtpMsg(OtpMsg.exitTag, remote.self(), local.self(), new OtpErlangAtom("shutdown"))
    connection.synchronized {
      // Handled on another thread, as it would be by the connection's reader
      val reader = CompletableFuture.runAsync { () =>
        localNode.deliver(exit)
        ()
      }
      reader.get(5, TimeUnit.SECONDS) // throws TimeoutException if it is stuck
    }
    assertEquals(0, connection.links.size())
  }

  @Test def connectionLossDoesNotDial(): Unit = {
    val (local, _) = linkedPair()
    loseConnection()
    // The dropped connection sends the mailbox a 'noconnection' exit
    assertEventually(0)(local.links.size())
    assertEquals(0, dials.get())
  }

  @Test def closingHalfUnlinkedMailboxDoesNotDial(): Unit = {
    val (local, remote) = linkedPair()
    // Waiting for an unlink ack, so it ignores the 'noconnection' exit and keeps the link until it closes
    local.links.setUnlinking(local.self(), remote.self(), 1L)
    loseConnection()
    local.close()
    assertEquals(0, dials.get())
  }

  @Test def demonitorDoesNotDial(): Unit = {
    val local = localNode.createMbox()
    val ref   = local.monitor(remoteNode.createMbox().self())
    loseConnection()
    local.demonitor(ref)
    assertEquals(0, dials.get())
    assertTrue("the monitor was not removed", local.monitors.isEmpty)
  }

  @Test def closingMonitoredMailboxDoesNotDial(): Unit = {
    val local = localNode.createMbox()
    remoteNode.createMbox().monitor(local.self())
    assertEventually(1)(local.monitoredBy.size())
    loseConnection()
    local.close()
    assertEquals(0, dials.get())
  }

  @Test def findConnectionFillsInTheHost(): Unit = {
    // monitorNamed() accepts a node name without a host, and demonitor() looks up the same name
    localNode.connections.put(new OtpPeer("short").node(), connection)
    assertSame(connection, localNode.findConnection("short"))
  }
}
