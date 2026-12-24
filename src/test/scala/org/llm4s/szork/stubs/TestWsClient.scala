package org.llm4s.szork.stubs

import java.net.URI
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.scalatest.Assertions.fail

/** A WebSocket client of a server on this machine's `port`, keeping what it receives for the test to read. */
final class TestWsClient(port: Int) extends WebSocketClient(new URI(s"ws://127.0.0.1:$port")) {
  val received = new LinkedBlockingQueue[ujson.Value]()
  override def onOpen(handshake: ServerHandshake): Unit = ()
  override def onMessage(message: String): Unit = received.put(ujson.read(message))
  override def onClose(code: Int, reason: String, remote: Boolean): Unit = ()
  override def onError(ex: Exception): Unit = ()

  def sendJson(fields: (String, ujson.Value)*): Unit = send(ujson.write(ujson.Obj.from(fields)))

  /** The next message of type `tpe`, skipping others. */
  def await(tpe: String, seconds: Int = 10): ujson.Value = {
    val deadline = System.currentTimeMillis() + seconds * 1000L
    while (System.currentTimeMillis() < deadline) {
      val msg = received.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS)
      if (msg != null && msg("type").str == tpe) return msg
      if (msg != null && msg("type").str == "error" && tpe != "error") fail(s"unexpected error: $msg")
    }
    fail(s"no '$tpe' message within ${seconds}s")
  }
}
