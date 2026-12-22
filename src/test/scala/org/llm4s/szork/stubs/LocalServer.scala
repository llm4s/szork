package org.llm4s.szork.stubs

import java.net.{ConnectException, Socket}

object LocalServer {

  /** Waits until something listens on `port`: a WebSocket server's `start` returns before it does. */
  def awaitListening(port: Int): Unit = {
    val deadline = System.currentTimeMillis() + 10000
    def listening =
      try { new Socket("127.0.0.1", port).close(); true }
      catch { case _: ConnectException => false }
    while (!listening)
      if (System.currentTimeMillis() < deadline) Thread.sleep(20)
      else throw new IllegalStateException(s"Nothing listens on port $port")
  }
}
