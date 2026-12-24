package org.llm4s.szork

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.nio.channels.SelectionKey
import java.nio.file.Files
import java.util.concurrent.{TimeUnit, TimeoutException}
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration._
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.llm4s.testkit.{Reply, ScriptedLLMClient}
import org.llm4s.szork.api._
import org.llm4s.szork.media.Directories.deleteRecursively
import org.llm4s.szork.stubs.TestWsClient
import org.llm4s.szork.websocket.TypedWebSocketServer

/** Starting the server when one of its two ports is already taken, and its WebSocket server stopping later. */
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
        app.wsServer.failed.isCompleted shouldBe false // a failed start is not also a later failure
      }
    finally taken.close()
  }

  private def wsServer(
    port: Int)(onRun: Option[() => Unit] = None, onAccept: () => Unit = () => ()): TypedWebSocketServer =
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
      // Called on the server's own thread, so throwing here is a failure of the server itself
      override def onConnect(key: SelectionKey): Boolean = {
        onAccept()
        true
      }
    }

  test("an error on a connection, while starting or once started, is not a failure of the server") {
    val port = freePort()
    val server = wsServer(port)()
    try {
      server.onError(new TestWsClient(port), new RuntimeException("one connection"))
      server.startAndAwait()
      server.onError(new TestWsClient(port), new RuntimeException("one connection, after startup"))
      server.failed.isCompleted shouldBe false
      val client = new TestWsClient(port)
      client.connectBlocking(5, TimeUnit.SECONDS) shouldBe true
      client.await("connected")
      client.close()
    } finally server.stop(1000)
  }

  // The two ways the library's thread dies: it reports a RuntimeException to onError, but not an Error
  for (failure <- Seq(new RuntimeException("selector failed"), new Error("selector failed")))
    test(s"a server that dies of a ${failure.getClass.getSimpleName} after starting reports that it failed") {
      val port = freePort()
      val server = wsServer(port)(onAccept = () => throw failure)
      try {
        server.startAndAwait()
        new TestWsClient(port).connect()
        Await.result(server.failed, 5.seconds)
      } finally server.stop(1000)
    }

  test("stopping the server on purpose is not a failure") {
    val server = wsServer(freePort())()
    server.startAndAwait()
    server.stop(1000) // returns once the server's thread has ended
    Thread.sleep(200)
    server.failed.isCompleted shouldBe false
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
