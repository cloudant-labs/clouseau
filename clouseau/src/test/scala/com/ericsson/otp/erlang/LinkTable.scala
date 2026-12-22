package com.ericsson.otp.erlang

/*
 * Test-only window onto OtpCookedConnection.links, which is package scope.
 */
object LinkTable {

  /**
   * Entries in the link table of the connection from `mbox`'s node to `peerNode`. Fails if there is no such connection,
   * rather than opening a new one, whose empty table would make a leak check pass.
   */
  def size(mbox: OtpMbox, peerNode: String): Int = {
    val conn = mbox.home.findConnection(peerNode)
    if (conn == null) throw new IllegalStateException(s"${mbox.home.node()} has no connection to $peerNode")
    conn.links.size()
  }
}
