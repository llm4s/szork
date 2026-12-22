package org.llm4s.szork.persistence

import org.llm4s.szork.error.*
import org.llm4s.szork.error.ErrorHandling.*
import ujson.*
import org.llm4s.szork.game.IdGenerator
import org.llm4s.szork.media.AtomicFiles
import java.nio.file.{Files, LinkOption, Path, Paths, StandardCopyOption}
import java.nio.charset.StandardCharsets
import org.slf4j.{Logger, LoggerFactory}
import scala.util.{Try, Using}
import scala.jdk.CollectionConverters.*

/** Step-based game persistence.
  *
  * Each game is stored as a directory with numbered step subdirectories.
  *
  * Directory structure:
  * ```
  * szork-saves/{game-id}/
  *   game.json              # GameMetadata
  *   step-0001/
  *     state.json           # GameState, with the agent's whole conversation (agentMessages)
  *   step-0002/
  *     ...
  * ```
  *
  * Only the last [[KeptSteps]] steps are kept: a game is played on from its latest step, and the ones before it are a
  * fallback for when that cannot be read.
  */
object StepPersistence {
  private val logger: Logger = LoggerFactory.getLogger(getClass.getSimpleName)
  // Where games are saved: the server's SzorkConfig.savesDirectory, set at startup. Tests use a temporary directory.
  @volatile private var saveRoot: Path = Paths.get("szork-saves")

  /** How many of a game's steps are kept, the latest included. */
  private val KeptSteps: Int = 5

  /** Saves games under `dir` from now on. */
  private[szork] def useSaveDirectory(dir: Path): Unit = saveRoot = dir

  /** Ensure the save directory exists. */
  private def ensureSaveDir(): Path = {
    val dir = saveRoot
    if (!Files.exists(dir)) {
      Files.createDirectories(dir)
      logger.info(s"Created save directory: $dir")
    }
    dir
  }

  /** Get the game directory path. */
  private def getGameDir(gameId: String): Path = {
    ensureSaveDir()
    GameDirs.resolve(saveRoot, gameId)
  }

  /** Get the step directory path. */
  private def getStepDir(gameId: String, stepNumber: Int): Path =
    getGameDir(gameId).resolve(stepDirName(stepNumber))

  private def stepDirName(stepNumber: Int): String = f"step-$stepNumber%04d"

  /** Ensure game directory exists. */
  private def ensureGameDir(gameId: String): Path = {
    val dir = getGameDir(gameId)
    if (!Files.exists(dir)) {
      Files.createDirectories(dir)
      logger.debug(s"Created game directory: ${dir.toAbsolutePath}")
    }
    dir
  }

  /** Writes a step directory whole: `write` fills a new directory, which then takes the place of `stepDir` and of
    * anything an earlier save of that step left there. The new directory's name starts with a dot, so it is never
    * listed as a step.
    */
  private def replaceStepDir(stepDir: Path)(write: Path => Unit): Unit = {
    val gameDir = stepDir.getParent
    val name = stepDir.getFileName.toString
    val fresh = Files.createTempDirectory(gameDir, s".$name.new-")
    try {
      write(fresh)
      if (Files.exists(stepDir)) {
        val old = gameDir.resolve(s".$name.old-${java.util.UUID.randomUUID()}")
        Files.move(stepDir, old, StandardCopyOption.ATOMIC_MOVE)
        Files.move(fresh, stepDir, StandardCopyOption.ATOMIC_MOVE)
        deleteRecursively(old)
      } else Files.move(fresh, stepDir, StandardCopyOption.ATOMIC_MOVE)
    } finally if (Files.exists(fresh)) deleteRecursively(fresh)
  }

  /** Save JSON with pretty printing. Like every save, it is atomic: a crash leaves the old file or the new one. */
  private def saveJson(path: Path, data: Value): Unit =
    saveText(path, ujson.write(data, indent = 2))

  /** Save text content, atomically. */
  private def saveText(path: Path, content: String): Unit =
    AtomicFiles.write(path, content.getBytes(StandardCharsets.UTF_8))

  /** Load JSON from file. */
  private def loadJson(path: Path): Value = {
    val jsonString = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
    ujson.read(jsonString)
  }

  /** Save game metadata (game.json). */
  def saveGameMetadata(metadata: GameMetadata): SzorkResult[Unit] =
    try {
      val gameDir = ensureGameDir(metadata.gameId)
      val metadataPath = gameDir.resolve("game.json")

      val json = GameMetadataCodec.toJson(metadata)
      logger.debug(s"Saving game metadata to $metadataPath: ${json.toString.take(500)}")
      saveJson(metadataPath, json)
      Right(())
    } catch {
      case e: Exception =>
        logger.error(s"Failed to save game metadata: ${metadata.gameId}", e)
        Left(PersistenceError(s"Failed to save game metadata: ${e.getMessage}", Some(e), operation = "save"))
    }

  /** Load game metadata (game.json). */
  def loadGameMetadata(gameId: String): SzorkResult[GameMetadata] =
    try {
      val metadataPath = getGameDir(gameId).resolve("game.json")

      if (!Files.exists(metadataPath)) {
        logger.debug(s"Game metadata not found: $gameId at $metadataPath")
        return Left(NotFoundError(s"Game not found: $gameId"))
      }

      val json = loadJson(metadataPath)
      logger.debug(s"Loaded game metadata from $metadataPath: ${json.toString.take(500)}")
      Right(GameMetadataCodec.fromJson(json))
    } catch {
      case e: Exception =>
        logger.error(s"Failed to load game metadata: $gameId", e)
        Left(PersistenceError(s"Failed to load game metadata: ${e.getMessage}", Some(e), operation = "load"))
    }

  /** Save the game's state as `step`. Callers write the game's game.json after it, so game.json never names a missing
    * step. The step's directory is written whole, so a step saved again (a turn played again after a load) keeps
    * nothing of the earlier save.
    */
  def saveStep(step: Int, state: GameState): SzorkResult[Unit] =
    try {
      ensureGameDir(state.gameId)
      replaceStepDir(getStepDir(state.gameId, step)) { stepDir =>
        saveJson(stepDir.resolve("state.json"), GameStateCodec.toJson(state))
      }
      logger.debug(s"Saved step $step for game ${state.gameId}")
      Right(())
    } catch {
      case e: Exception =>
        logger.error(s"Failed to save step $step for game ${state.gameId}", e)
        Left(PersistenceError(s"Failed to save step: ${e.getMessage}", Some(e), operation = "save"))
    }

  /** Saves a new game's first step to be saved, then its game.json: a game is listed only once that step is complete.
    */
  def saveNewGame(step: Int, state: GameState, metadata: GameMetadata): SzorkResult[Unit] =
    saveStep(step, state).flatMap(_ => saveGameMetadata(metadata))

  /** Saves a later step, records it in the game's game.json, then removes old steps. A game whose game.json is gone (it
    * was deleted) is not saved: nothing of it is written again.
    */
  def saveNextStep(step: Int, state: GameState): SzorkResult[Unit] =
    for {
      metadata <- loadGameMetadata(state.gameId).left.map(e =>
        PersistenceError(s"Failed to save step: ${e.message}", e.cause, operation = "save"))
      _ <- saveStep(step, state)
      _ <- saveGameMetadata(GameMetadataHelper.afterStep(metadata, step, state))
    } yield removeOldSteps(state.gameId, step)

  /** Removes the steps before the last [[KeptSteps]] up to `latest`, which has just been saved - unless none of the
    * others to keep can be read, as an older one may then be the only fallback. Steps numbered after `latest` are left
    * alone. A step that cannot be removed is logged, and tried again at the next save.
    */
  private def removeOldSteps(gameId: String, latest: Int): Unit = {
    val (kept, old) = listSteps(gameId).filter(_ <= latest).reverse.splitAt(KeptSteps)
    if (old.nonEmpty && kept.exists(step => step != latest && loadStep(gameId, step).isRight))
      old.foreach { step =>
        try deleteRecursively(getStepDir(gameId, step))
        catch { case e: Exception => logger.warn(s"Could not remove old step $step of game $gameId", e) }
      }
  }

  /** Load the game's state as of a step. */
  def loadStep(gameId: String, stepNumber: Int): SzorkResult[GameState] =
    try {
      val stepDir = getStepDir(gameId, stepNumber)

      if (!Files.exists(stepDir)) {
        return Left(NotFoundError(s"Step $stepNumber not found for game $gameId"))
      }

      val state = GameStateCodec.fromJson(loadJson(stepDir.resolve("state.json")))
      logger.debug(s"Loaded step $stepNumber for game $gameId")
      Right(state)
    } catch {
      case e: Exception =>
        logger.error(s"Failed to load step $stepNumber for game $gameId", e)
        Left(PersistenceError(s"Failed to load step: ${e.getMessage}", Some(e), operation = "load"))
    }

  /** Load the game's state as of its latest step: the step its game.json names, or, if that step cannot be read, the
    * highest step that can (the game then carries on from there).
    */
  def loadLatestStep(gameId: String): SzorkResult[GameState] =
    loadGameMetadata(gameId).flatMap { metadata =>
      loadStep(gameId, metadata.currentStep).left.flatMap { error =>
        val earlier = listSteps(gameId).filter(_ < metadata.currentStep).reverse
        earlier.iterator.map(step => step -> loadStep(gameId, step)).collectFirst { case (step, Right(state)) =>
          logger.warn(s"Step ${metadata.currentStep} of game $gameId cannot be read; loading step $step instead")
          state
        } match {
          case Some(state) => Right(state)
          case None => Left(error)
        }
      }
    }

  /** The numbers of a game's steps, in order: its directories (not links to any) with a step's name. */
  def listSteps(gameId: String): List[Int] =
    try {
      val gameDir = getGameDir(gameId)
      if (!Files.exists(gameDir)) {
        return Nil
      }

      Using.resource(Files.newDirectoryStream(gameDir, "step-*")) { stream =>
        stream
          .iterator()
          .asScala
          .filter(Files.isDirectory(_, LinkOption.NOFOLLOW_LINKS))
          .flatMap { dir =>
            val name = dir.getFileName.toString
            Try(name.substring(5).toInt).toOption.filter(stepDirName(_) == name)
          }
          .toList
          .sorted
      }
    } catch {
      case e: Exception =>
        logger.error(s"Failed to list steps for game $gameId", e)
        Nil
    }

  /** Check if a game exists. */
  def gameExists(gameId: String): Boolean =
    IdGenerator.isValidGameId(gameId) && Files.exists(getGameDir(gameId).resolve("game.json"))

  /** Delete a game and all its steps. */
  def deleteGame(gameId: String): SzorkResult[Unit] =
    try {
      val gameDir = getGameDir(gameId)
      if (!Files.exists(gameDir)) {
        return Left(NotFoundError(s"Game not found: $gameId"))
      }

      // Delete recursively
      deleteRecursively(gameDir)
      logger.info(s"Deleted game: $gameId")
      Right(())
    } catch {
      case e: Exception =>
        logger.error(s"Failed to delete game $gameId", e)
        Left(PersistenceError(s"Failed to delete game: ${e.getMessage}", Some(e), operation = "delete"))
    }

  /** Delete a directory recursively. A link in it is deleted, not what it leads to. */
  private def deleteRecursively(path: Path): Unit = {
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
      Using.resource(Files.newDirectoryStream(path)) { stream =>
        stream.forEach(deleteRecursively)
      }
    }
    Files.delete(path)
  }

  /** List all games. Anything else in the save directory (a folder that is not a game, or a game whose first step is
    * still being saved) is skipped.
    */
  def listGames(): List[GameMetadata] =
    try {
      val saveDir = ensureSaveDir()
      Using.resource(Files.newDirectoryStream(saveDir)) { stream =>
        stream
          .iterator()
          .asScala
          .map(_.getFileName.toString)
          .filter(gameExists)
          .flatMap(gameId => loadGameMetadata(gameId).toOption)
          .toList
          .sortBy(-_.lastPlayed) // Most recently played first
      }
    } catch {
      case e: Exception =>
        logger.error("Failed to list games", e)
        Nil
    }
}
