/*
 * Needs epmd (port 4369), which `make build` starts.
 *
 * $ sbt "otp/testOnly com.ericsson.otp.erlang.OtpConnectionFailureSpec"
 *
 * When a connection fails, it must not hold its lock while it tells its
 * mailboxes. That takes each mailbox's lock, and a thread in OtpMbox.link()
 * has that lock while it waits for the connection's.
 */
package com.ericsson.otp.erlang

import java.io.{IOException, InputStream, OutputStream}
import java.util.concurrent.{CompletableFuture, TimeUnit}
import org.junit.Test
import org.junit.Assert.{assertEquals, assertFalse, assertThrows}

class OtpConnectionFailureSpec {
  // The nodes are not closed afterwards: OtpNode.close() can clash with a connection that is still going away
  private val id         = System.nanoTime()
  private val localNode  = new OtpNode(s"local$id@localhost", "cookie")
  private val remoteNode = new OtpNode(s"remote$id@localhost", "cookie")
  private val local      = localNode.createMbox()
  private val remote     = remoteNode.createMbox()
  local.link(remote.self())
  private val conn = localNode.findConnection(remoteNode.node())

  // Set when `local` gets its first message: did the thread that delivered it hold the connection's lock?
  private val lockHeld = new CompletableFuture[Boolean]()
  local.subscribe { () =>
    lockHeld.complete(Thread.holdsLock(conn))
  }

  private def assertToldWithoutLock(): Unit = {
    assertFalse("the connection's lock was held", lockHeld.get(5, TimeUnit.SECONDS))
    val exit = assertThrows(classOf[OtpErlangExit], () => local.receiveMsg())
    assertEquals(new OtpErlangAtom("noconnection"), exit.reason())
  }

  /** Makes writes fail but not reads, so that it is the sender that finds out, not the reader. */
  private def failWrites(): Unit = {
    val socket = conn.socket
    conn.socket = new OtpTransport {
      override def getInputStream(): InputStream   = socket.getInputStream()
      override def getOutputStream(): OutputStream = throw new IOException("write failed")
      override def close(): Unit                   = socket.close()
    }
  }

  @Test def failedMessage(): Unit = {
    failWrites()
    local.send(remote.self(), new OtpErlangAtom("hi"))
    assertToldWithoutLock()
  }

  @Test def failedSignal(): Unit = {
    failWrites()
    conn.unlink(local.self(), remote.self(), 1L)
    assertToldWithoutLock()
  }

  @Test def closedConnection(): Unit = {
    conn.close()
    assertToldWithoutLock()
  }

  @Test def linkWaitsForSendThatFails(): Unit = {
    conn.close()
    conn.join()
    // link() checks this, then waits for the send in progress. If that send fails, the socket is gone by its turn.
    conn.connected = true
    assertThrows(classOf[OtpErlangExit], () => conn.link(local.self(), remote.self()))
  }
}
