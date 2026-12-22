package org.llm4s.szork

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}
import java.nio.file.{Files, Path}
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters._
import org.llm4s.llmconnect.model.{UserMessage, AssistantMessage}
import org.llm4s.szork.api.{ArtStyle, GameTheme}
import org.llm4s.szork.game.{Exit, GameScene, IdGenerator}
import org.llm4s.szork.persistence.{GameMetadata, GameState, StepPersistence}

class StepPersistenceSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll with BeforeAndAfterEach {

  // Saves go to a fresh temporary directory, never the developer's real szork-saves
  private val saveRoot: Path = Files.createTempDirectory("szork-saves-test")
  var testGameDir: Path = uninitialized
  var testGameId: String = uninitialized

  override def beforeAll(): Unit = {
    super.beforeAll()
    StepPersistence.useSaveDirectory(saveRoot)
  }

  override def afterAll(): Unit = {
    deleteRecursively(saveRoot)
    super.afterAll()
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
    testGameId = IdGenerator.gameId()
    testGameDir = saveRoot.resolve(testGameId)
  }

  override def afterEach(): Unit = {
    if (Files.exists(testGameDir)) deleteRecursively(testGameDir)
    super.afterEach()
  }

  private def deleteRecursively(path: Path): Unit = {
    if (Files.isDirectory(path)) {
      Files.list(path).iterator().asScala.foreach(deleteRecursively)
    }
    Files.delete(path)
  }

  test("saveGameMetadata and loadGameMetadata roundtrip") {
    val metadata = GameMetadata(
      gameId = testGameId,
      theme = "fantasy",
      artStyle = "illustration",
      adventureTitle = "Test Adventure",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      currentStep = 1,
      totalSteps = 1
    )

    // Save metadata
    val saveResult = StepPersistence.saveGameMetadata(metadata)
    saveResult shouldBe a[Right[?, ?]]

    // Load metadata
    val loadResult = StepPersistence.loadGameMetadata(testGameId)
    loadResult shouldBe a[Right[?, ?]]

    val loaded = loadResult.getOrElse(fail("Failed to load metadata"))
    loaded.gameId shouldBe testGameId
    loaded.theme shouldBe "fantasy"
    loaded.artStyle shouldBe "illustration"
    loaded.adventureTitle shouldBe "Test Adventure"
    loaded.currentStep shouldBe 1
    loaded.totalSteps shouldBe 1
  }

  test("saveStep and loadStep roundtrip") {
    // First save metadata
    val metadata = GameMetadata(
      gameId = testGameId,
      theme = "fantasy",
      artStyle = "illustration",
      adventureTitle = "Test Adventure",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      currentStep = 1,
      totalSteps = 1
    )
    StepPersistence.saveGameMetadata(metadata)

    // Create test step data
    val gameState = GameState(
      gameId = testGameId,
      theme = Some(GameTheme("fantasy", "Fantasy", "A fantasy world")),
      artStyle = Some(ArtStyle("illustration", "Illustration")),
      adventureOutline = None,
      currentScene = Some(
        GameScene(
          locationId = "start",
          locationName = "Starting Location",
          narrationText = "You find yourself at the beginning.",
          imageDescription = "A starting area",
          musicMood = "calm",
          exits = List(Exit("north", "next-room", Some("A door to the north"))),
          items = List("torch"),
          npcs = List()
        )),
      visitedLocations = Set("start"),
      inventory = List("torch"),
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      adventureTitle = Some("Test Adventure"),
      agentMessages = List(
        UserMessage("Start adventure"),
        AssistantMessage(Some("You find yourself at the beginning."), List())
      )
    )

    // Save step
    val saveResult = StepPersistence.saveStep(1, gameState)
    saveResult shouldBe a[Right[?, ?]]

    // Load step
    val loadResult = StepPersistence.loadStep(testGameId, 1)
    loadResult shouldBe a[Right[?, ?]]

    val loaded = loadResult.getOrElse(fail("Failed to load step"))
    loaded shouldBe gameState
  }

  test("loadLatestStep loads most recent step") {
    // Save metadata
    val metadata = GameMetadata(
      gameId = testGameId,
      theme = "fantasy",
      artStyle = "illustration",
      adventureTitle = "Test Adventure",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      currentStep = 3,
      totalSteps = 3
    )
    StepPersistence.saveGameMetadata(metadata)

    // Create and save step 3
    val gameState = GameState(
      gameId = testGameId,
      theme = Some(GameTheme("fantasy", "Fantasy", "A fantasy world")),
      artStyle = Some(ArtStyle("illustration", "Illustration")),
      adventureOutline = None,
      currentScene = None,
      visitedLocations = Set(),
      inventory = List("lamp"),
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      adventureTitle = Some("Test Adventure"),
      agentMessages = List()
    )

    StepPersistence.saveStep(3, gameState)

    // Load latest step
    val loadResult = StepPersistence.loadLatestStep(testGameId)
    loadResult shouldBe a[Right[?, ?]]

    val loaded = loadResult.getOrElse(fail("Failed to load latest step"))
    loaded.inventory shouldBe List("lamp")
  }

  test("listSteps returns sorted step numbers") {
    // Save metadata
    val metadata = GameMetadata(
      gameId = testGameId,
      theme = "fantasy",
      artStyle = "illustration",
      adventureTitle = "Test Adventure",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      currentStep = 3,
      totalSteps = 3
    )
    StepPersistence.saveGameMetadata(metadata)

    // Create minimal game state
    val gameState = GameState(
      gameId = testGameId,
      theme = None,
      artStyle = None,
      adventureOutline = None,
      currentScene = None,
      visitedLocations = Set(),
      inventory = List(),
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      adventureTitle = Some("Test Adventure"),
      agentMessages = List()
    )

    // Save steps 1, 2, and 3
    for (stepNum <- List(1, 3, 2)) // Save out of order
      StepPersistence.saveStep(stepNum, gameState)

    // List steps
    val steps = StepPersistence.listSteps(testGameId)
    steps shouldBe List(1, 2, 3) // Should be sorted
  }

  test("gameExists returns true for existing game") {
    val metadata = GameMetadata(
      gameId = testGameId,
      theme = "fantasy",
      artStyle = "illustration",
      adventureTitle = "Test Adventure",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      currentStep = 1,
      totalSteps = 1
    )
    StepPersistence.saveGameMetadata(metadata)

    StepPersistence.gameExists(testGameId) shouldBe true
    StepPersistence.gameExists("nonexistent-game") shouldBe false
  }

  test("deleteGame removes all game data") {
    // Create game with metadata and steps
    val metadata = GameMetadata(
      gameId = testGameId,
      theme = "fantasy",
      artStyle = "illustration",
      adventureTitle = "Test Adventure",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      currentStep = 1,
      totalSteps = 1
    )
    StepPersistence.saveGameMetadata(metadata)

    val gameState = GameState(
      gameId = testGameId,
      theme = None,
      artStyle = None,
      adventureOutline = None,
      currentScene = None,
      visitedLocations = Set(),
      inventory = List(),
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      adventureTitle = Some("Test Adventure"),
      agentMessages = List()
    )

    StepPersistence.saveStep(1, gameState)

    // Verify game exists
    StepPersistence.gameExists(testGameId) shouldBe true

    // Delete game
    val deleteResult = StepPersistence.deleteGame(testGameId)
    deleteResult shouldBe a[Right[?, ?]]

    // Verify game no longer exists
    StepPersistence.gameExists(testGameId) shouldBe false
    Files.exists(testGameDir) shouldBe false
  }

  test("listGames returns all saved games") {
    // Create two test games
    val gameId1 = IdGenerator.gameId()
    val gameId2 = IdGenerator.gameId()

    val metadata1 = GameMetadata(
      gameId = gameId1,
      theme = "fantasy",
      artStyle = "illustration",
      adventureTitle = "Adventure 1",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis() - 1000,
      totalPlayTime = 0L,
      currentStep = 1,
      totalSteps = 1
    )

    val metadata2 = GameMetadata(
      gameId = gameId2,
      theme = "sci-fi",
      artStyle = "pixel",
      adventureTitle = "Adventure 2",
      createdAt = System.currentTimeMillis(),
      lastSaved = System.currentTimeMillis(),
      lastPlayed = System.currentTimeMillis(),
      totalPlayTime = 0L,
      currentStep = 1,
      totalSteps = 1
    )

    StepPersistence.saveGameMetadata(metadata1)
    StepPersistence.saveGameMetadata(metadata2)

    // List games
    val games = StepPersistence.listGames()
    games should have size 2
    games.map(_.gameId) should contain allOf (gameId1, gameId2)

    // Games should be sorted by lastPlayed (most recent first)
    games.head.gameId shouldBe gameId2

    // Cleanup
    StepPersistence.deleteGame(gameId1)
    StepPersistence.deleteGame(gameId2)
  }

  /** A state of the test game, told from others by what the player carries. */
  private def carrying(item: String) =
    GameState(testGameId, None, None, None, None, Set(), List(item), 1L, 1L, 1L, 0L)

  private def gameMetadata(step: Int) =
    GameMetadata(testGameId, "fantasy", "pixel", "Test", 1L, 1L, 1L, 0L, currentStep = step, totalSteps = step)

  test("a later step of a game that was deleted is not saved, and writes nothing") {
    StepPersistence.saveNewGame(1, carrying("nothing"), gameMetadata(1)) shouldBe Right(())
    StepPersistence.deleteGame(testGameId) shouldBe Right(())

    StepPersistence.saveNextStep(2, carrying("lamp")).isLeft shouldBe true
    Files.exists(testGameDir) shouldBe false
  }

  test("a step saved again keeps nothing of the earlier save") {
    StepPersistence.saveStep(2, carrying("lamp")) shouldBe Right(())
    Files.writeString(testGameDir.resolve("step-0002").resolve("leftover.txt"), "")
    StepPersistence.saveStep(2, carrying("rope")) shouldBe Right(())

    val stepDir = testGameDir.resolve("step-0002")
    Files.list(stepDir).iterator().asScala.map(_.getFileName.toString).toList shouldBe List("state.json")
    StepPersistence.loadStep(testGameId, 2) shouldBe Right(carrying("rope"))
    // nothing but the step is left in the game's directory
    Files.list(testGameDir).iterator().asScala.map(_.getFileName.toString).toList shouldBe List("step-0002")
  }

  test("a game whose latest step cannot be read loads from the highest step that can") {
    StepPersistence.saveNewGame(1, carrying("nothing"), gameMetadata(1)) shouldBe Right(())
    StepPersistence.saveNextStep(2, carrying("lamp")) shouldBe Right(())
    StepPersistence.saveNextStep(3, carrying("rope")) shouldBe Right(())
    Files.writeString(testGameDir.resolve("step-0003").resolve("state.json"), "{ truncated")

    StepPersistence.loadLatestStep(testGameId) shouldBe Right(carrying("lamp"))

    Files.writeString(testGameDir.resolve("step-0002").resolve("state.json"), "")
    Files.writeString(testGameDir.resolve("step-0001").resolve("state.json"), "")
    StepPersistence.loadLatestStep(testGameId).isLeft shouldBe true
  }

  test("saves replace files by an atomic rename, leaving no temporary files") {
    def metadata(title: String) = GameMetadata(
      gameId = testGameId,
      theme = "fantasy",
      artStyle = "pixel",
      adventureTitle = title,
      createdAt = 1L,
      lastSaved = 1L,
      lastPlayed = 1L,
      totalPlayTime = 0L)
    def fileKey(path: Path) =
      Files.readAttributes(path, classOf[java.nio.file.attribute.BasicFileAttributes]).fileKey()
    val gameJson = testGameDir.resolve("game.json")

    StepPersistence.saveGameMetadata(metadata("First")) shouldBe Right(())
    val before = fileKey(gameJson)
    StepPersistence.saveGameMetadata(metadata("Second")) shouldBe Right(())

    // A new file was renamed into place, rather than the old one truncated and rewritten
    fileKey(gameJson) should not be before
    StepPersistence.loadGameMetadata(testGameId).map(_.adventureTitle) shouldBe Right("Second")
    Files.list(testGameDir).iterator().asScala.map(_.getFileName.toString).toList shouldBe List("game.json")
  }
}
