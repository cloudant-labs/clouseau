package com.cloudant.ziose.clouseau.helpers

import com.cloudant.ziose.otp.OTPProcessContext
import com.ericsson.otp.erlang._

import scala.collection.mutable.ArrayBuffer

/*
 * Needs epmd (port 4369), which `make build` starts.
 *
 * Plays CouchDB's dreyfus application against a running IndexManagerService.
 * It is a raw JInterface node that sends the same `{'$gen_call', ..., {open, ...}}`
 * messages dreyfus does, so Clouseau links each new index to a remote pid, just
 * like it does in production.
 *
 * The mailbox returned by `open` stands for the dreyfus_index process: exiting it
 * is what CouchDB closing an index looks like to Clouseau.
 */
class FakeCouchDB(manager: OTPProcessContext) {
  import FakeCouchDB._

  private val managerPid = manager.mailbox.mbox.self()
  // Hold the mailboxes: a collected OtpMbox closes itself, which looks like CouchDB exiting.
  private val mailboxes = ArrayBuffer.empty[OtpMbox]

  val node = new OtpNode(s"couchdb${java.lang.System.nanoTime}@127.0.0.1", "testCookie")

  /** Most link table entries seen right after an `open`. */
  @volatile var peakLinks = 0

  /** Entries in Clouseau's link table for its connection to this node. Fails if they are not connected. */
  def links: Int = LinkTable.size(manager.mailbox.mbox, node.node())

  def rpc(mb: OtpMbox, req: OtpErlangObject): OtpErlangObject = {
    val ref = node.createRef()
    mb.send(managerPid, tuple(atom("$gen_call"), tuple(mb.self, ref), req))
    mb.receive(10000) match {
      case reply: OtpErlangTuple if reply.arity == 2 && reply.elementAt(0) == ref => reply.elementAt(1)
      case other => throw new IllegalStateException(s"unexpected reply $other")
    }
  }

  def open(path: String): OtpMbox = {
    val mb = node.createMbox()
    rpc(mb, tuple(atom("open"), mb.self, bin(path), bin("standard"))) match {
      case reply: OtpErlangTuple if reply.elementAt(0) == atom("ok") =>
        mailboxes += mb
        peakLinks = peakLinks max links
        mb
      case other => throw new IllegalStateException(s"open failed: $other")
    }
  }

  def close(): Unit = node.close()
}

object FakeCouchDB {
  def atom(s: String)                = new OtpErlangAtom(s)
  def bin(s: String)                 = new OtpErlangBinary(s.getBytes("UTF-8"))
  def tuple(elems: OtpErlangObject*) = new OtpErlangTuple(elems.toArray)

  /** Ways the dreyfus_index process behind an `open` mailbox can exit, with a name for each. */
  val peerExits: Seq[(String, OtpErlangObject)] = Seq(
    "shutdown"     -> atom("shutdown"),
    "normal"       -> atom("normal"),
    "error reason" -> tuple(atom("index_died"), atom("boom"))
  )
}
