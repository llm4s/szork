package org.llm4s.szork.api

import org.slf4j.LoggerFactory
import scala.concurrent.ExecutionContext
import scala.util.control.NonFatal

/** Starts the server from the environment's configuration (see [[SzorkConfig.load]]). */
object SzorkServer {
  private val logger = LoggerFactory.getLogger(getClass.getSimpleName)

  def main(args: Array[String]): Unit = {
    import SzorkConfig.ConfigOps
    val config = SzorkConfig.load()
    config.logConfiguration(logger)
    config.warnings.foreach(warning => logger.warn(warning))
    config.validate().left.foreach { error =>
      logger.error("The server cannot start with this configuration:")
      error.message.split("\n").foreach(line => logger.error(s"  - $line"))
      sys.exit(1)
    }

    SzorkApp.fromConfig(config) match {
      case Left(error) =>
        // Without an LLM there is no game to play
        logger.error(s"Failed to initialize LLM client: $error")
        sys.exit(1)
      case Right(app) =>
        try app.start()
        catch {
          case NonFatal(e) =>
            logger.error(s"The server cannot start (HTTP port ${config.port}, WebSocket port ${config.wsPort})", e)
            // Explicit, as threads already started would keep the process alive
            sys.exit(1)
        }
        sys.addShutdownHook(app.stop())
        app.wsServer.failed.foreach { _ =>
          // Without the game socket nobody can play, so do not stay up looking healthy
          logger.error(s"The WebSocket server (port ${config.wsPort}) has stopped: shutting down")
          sys.exit(1)
        }(using ExecutionContext.global)
        logger.info(s"Szork server started on http://${config.host}:${config.port}")
    }
  }
}
