package org.llm4s.szork

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.nio.file.Files
import java.util.concurrent.{TimeUnit, TimeoutException}
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.llm4s.testkit.{Reply, ScriptedLLMClient}
import org.llm4s.szork.api._
import org.llm4s.szork.media.Directories.deleteRecursively
import org.llm4s.szork.stubs.TestWsClient
import org.llm4s.szork.websocket.TypedWebSocketServer

/** Starting the server when one of its two ports is already taken. */
class StartupSpec extends AnyFunSuite with Matchers {

  private def listen(port: Int): ServerSocket = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))

  private def freePort(): Int = {
    val s = listen(0)
    try s.getLocalPort
    finally s.close()
  }

  private def withApp(port: Int, wsPort: Int)(body: SzorkApp => Unit): Unit = {
    val root = Files.createTempDirectory("szork-startup-test")
    val app = new SzorkApp(
      SzorkConfig(
        port = port,
        wsPort = wsPort,
        savesDirectory = root.resolve("saves").toString,
        adventuresDirectory = root.resolve("adventures").toString,
        cache = MediaCacheConfig(directory = root.resolve("cache").toString),
        llmConfig = Some(LLMConfig("openai", "sk-test"))
      ),
      ScriptedLLMClient.respondingTo { case _ => Reply.text("unused") },
      Capabilities(tts = false, stt = false, image = false, music = false),
      (_, _, _, _, _) => Left("unused"),
      sttClient = None,
      tracing = None
    )
    try body(app)
    finally {
      app.stop()
      deleteRecursively(root)
    }
  }

  test("start fails when the WebSocket port is taken") {
    val taken = listen(0)
    try
      withApp(freePort(), taken.getLocalPort) { app =>
        an[Exception] should be thrownBy app.start()
      }
    finally taken.close()
  }

  private def wsServer(port: Int)(onRun: Option[() => Unit] = None): TypedWebSocketServer =
    new TypedWebSocketServer(
      new InetSocketAddress("127.0.0.1", port),
      new SessionManager(),
      Capabilities(tts = false, stt = false, image = false, music = false),
      (_, _, _, _, _) => Left("unused"),
      None,
      _.run(),
      ExecutionContext.global,
      ExecutionContext.global,
      ExecutionContext.global
    ) {
      override def run(): Unit = onRun.fold(super.run())(_())
    }

  test("an error on a connection while starting, or of the server once started, does not stop it") {
    val port = freePort()
    val server = wsServer(port)()
    try {
      server.onError(new TestWsClient(port), new RuntimeException("one connection"))
      server.startAndAwait()
      server.onError(null, new RuntimeException("after startup"))
      val client = new TestWsClient(port)
      client.connectBlocking(5, TimeUnit.SECONDS) shouldBe true
      client.await("connected")
      client.close()
    } finally server.stop(1000)
  }

  test("waiting to start gives up if the server reports neither success nor failure") {
    val server = wsServer(freePort())(Some(() => ()))
    a[TimeoutException] should be thrownBy server.startAndAwait(100.millis)
    server.stop(1000)
  }

  test("a start that fails on the HTTP port closes the WebSocket port") {
    val taken = listen(0)
    val wsPort = freePort()
    try
      withApp(taken.getLocalPort, wsPort) { app =>
        an[Exception] should be thrownBy app.start()
        Thread.sleep(500) // long enough for a server left running to have bound its port
        noException should be thrownBy listen(wsPort).close()
      }
    finally taken.close()
  }
}
