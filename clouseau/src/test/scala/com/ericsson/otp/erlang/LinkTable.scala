package com.ericsson.otp.erlang

/*
 * Test-only window onto OtpCookedConnection.links, which is package scope.
 */
object LinkTable {

  /** Entries in the link table of the connection from `mbox`'s node to `peerNode`, or 0 if not connected. */
  def size(mbox: OtpMbox, peerNode: String): Int = {
    val conn = mbox.home.getConnection(peerNode)
    if (conn == null) 0 else conn.links.count
  }
}
