package org.llm4s.szork

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.llm4s.llmconnect.model.SystemMessage
import org.llm4s.testkit.{Reply, ScriptedLLMClient}
import org.llm4s.szork.stubs.{DmAnswers, FakeTTSClient, ScriptedDm}
import org.llm4s.szork.game._

/** Regression tests for game-state correctness (issue #23). */
class GameStateCorrectnessSpec extends AnyFunSuite with Matchers {

  /** Adds an item on "take" commands, as the real Dungeon Master would through its tools. */
  private def takingLLM(): ScriptedLLMClient = ScriptedDm(ScriptedDm.takesItems)

  /** Answers the command "test" with `answer`. */
  private def fixedAnswerLLM(answer: String): ScriptedLLMClient =
    ScriptedDm { case ScriptedDm.Command("test") => Reply.text(answer) }

  private val outline = AdventureOutline(
    title = "The Sunken Vault",
    mainQuest = "Recover the drowned crown",
    subQuests = Nil,
    keyLocations = List(LocationOutline("vault_door", "Vault Door", "A barnacled door", "The way in")),
    importantItems = List(ItemOutline("crown", "A drowned crown", "The goal")),
    keyCharacters = Nil,
    adventureArc = "Descend, find the crown, escape"
  )

  test("each game has its own inventory") {
    val a = new GameEngine(takingLLM(), sessionId = "a")
    val b = new GameEngine(takingLLM(), sessionId = "b")
    a.initialize().isRight shouldBe true
    a.processCommand("take lamp").isRight shouldBe true

    b.initialize().isRight shouldBe true // starting another game must not clear a's inventory
    b.processCommand("take rope").isRight shouldBe true

    a.getInventory shouldBe List("lamp")
    b.getInventory shouldBe List("rope")
    a.getGameState("game-a", None, None).inventory shouldBe List("lamp")
  }

  test("a restored game keeps its adventure outline in the Dungeon Master's prompt") {
    val original = new GameEngine(ScriptedDm(), sessionId = "orig", adventureOutline = Some(outline))
    original.initialize().isRight shouldBe true
    val saved = original.getGameState("game-1", None, None)

    // Loaded without an outline passed in: the save's outline must still be used, and saved again
    val llm = ScriptedDm()
    val restored = new GameEngine(llm, sessionId = "restored")
    restored.restoreGameState(saved)
    restored.processCommand("look").isRight shouldBe true

    val systemPrompts = llm.lastCall.get.messages.collect { case s: SystemMessage => s.content }
    systemPrompts.last should include("The Sunken Vault")
    restored.getGameState("game-1", None, None).adventureOutline.map(_.title) shouldBe Some("The Sunken Vault")
  }

  test("a response over the narration length guideline is used, with a warning") {
    val longNarration = "You wade deeper. " * 40 // > 500 characters
    val answer = DmAnswers.simple(longNarration, "cavern_entrance", "wade")
    val engine = new GameEngine(fixedAnswerLLM(answer), sessionId = "long")
    engine.initialize().isRight shouldBe true

    val response = engine.processCommand("test")
    response.toOption.get.text shouldBe longNarration
    engine.popValidationIssues().get.mkString should include("narrationText too long")
    engine.popValidationIssues() shouldBe None // reported once
  }

  test("a save records the places the world state has visited, and a restored game shows the same scene") {
    val engine = new GameEngine(ScriptedDm(), sessionId = "visits")
    engine.initialize().isRight shouldBe true
    engine.processCommand("go north").isRight shouldBe true
    val saved = engine.getGameState("game-1", None, None)
    val visited = saved.worldState.locations.filter(_.visited).map(_.id).toSet
    visited shouldBe Set("cavern_entrance", "hall")

    val restored = new GameEngine(ScriptedDm(), sessionId = "visits-restored")
    restored.restoreGameState(saved)
    restored.getCurrentScene shouldBe engine.getCurrentScene
    restored.getGameState("game-1", None, None).worldState.locations.filter(_.visited).map(_.id).toSet shouldBe visited
  }

  test("scene media is requested only when the player moves to a new location") {
    val engine = new GameEngine(ScriptedDm(), sessionId = "media")
    engine.initialize().isRight shouldBe true
    engine.locationChangedLastTurn shouldBe true // first scene

    engine.processCommand("go north").isRight shouldBe true
    engine.locationChangedLastTurn shouldBe true
    engine.locationChangedLastTurn shouldBe true

    engine.processCommand("examine wall").isRight shouldBe true
    engine.locationChangedLastTurn shouldBe false
    engine.locationChangedLastTurn shouldBe false

    engine.processCommand("go north").isRight shouldBe true // same hall again
    engine.locationChangedLastTurn shouldBe false
  }

  test("each narration is recorded once in the transcript") {
    val engine = new GameEngine(ScriptedDm(), sessionId = "transcript")
    engine.initialize().isRight shouldBe true
    engine.processCommand("go north").isRight shouldBe true

    val transcript = engine.getTranscript.map(e => e.role -> e.content)
    transcript.map(_._1) shouldBe List("assistant", "user", "assistant")
    transcript.last._2 should include("small hall")
  }

  test("narration audio comes only from the configured TTS client, and playing a turn makes none") {
    var calls = 0
    val tts = new FakeTTSClient {
      override def synthesizeToBase64(text: String, voice: String) = {
        calls += 1; super.synthesizeToBase64(text, voice)
      }
    }
    val engine = new GameEngine(ScriptedDm(), sessionId = "tts", ttsClient = Some(tts))
    engine.initialize().isRight shouldBe true

    engine.processCommand("look", onTextChunk = Some(_ => ())).isRight shouldBe true
    calls shouldBe 0
    engine.narrate("You look around.") shouldBe Some("FAKE_AUDIO_BASE64")
    calls shouldBe 1

    new GameEngine(ScriptedDm(), sessionId = "no-tts").narrate("Hello") shouldBe None
  }

  test("narration is spoken in the voice the engine is given") {
    var voices = List.empty[String]
    val tts = new FakeTTSClient {
      override def synthesizeToBase64(text: String, voice: String) = {
        voices :+= voice; super.synthesizeToBase64(text, voice)
      }
    }
    val engine = new GameEngine(ScriptedDm(), sessionId = "voice", ttsClient = Some(tts), narrationVoice = "onyx")
    engine.narrate("Hello")
    voices shouldBe List("onyx")
  }
}
