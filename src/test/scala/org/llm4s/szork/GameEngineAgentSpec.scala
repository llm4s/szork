package org.llm4s.szork

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.llm4s.llmconnect.model._
import org.llm4s.szork.stubs.{DmAnswers, ScriptedDm}
import org.llm4s.testkit.Reply
import org.llm4s.szork.game.{GameConstants, GameEngine}
import org.llm4s.szork.spi.Clock

/** Covers the GameEngine's use of the llm4s Agent: conversation threads, streaming turns, and restoring a saved
  * conversation onto a new thread.
  */
class GameEngineAgentSpec extends AnyFunSuite with Matchers {

  private def newEngine(sessionId: String): GameEngine =
    GameEngine.create(llmClient = ScriptedDm(), sessionId = sessionId, theme = Some("underground realm"))

  test("each turn continues the same conversation, without the system prompt in its history") {
    val engine = newEngine("thread-test")
    engine.initialize().isRight shouldBe true
    engine.getMessages.collect { case u: UserMessage => u.content } shouldBe Vector(
      GameConstants.Prompts.INIT_ADVENTURE)

    engine.processCommand("look", generateAudio = false).isRight shouldBe true
    engine.processCommand("go north", generateAudio = false).isRight shouldBe true

    val messages = engine.getMessages
    messages.collect { case u: UserMessage => u.content } shouldBe Vector(
      GameConstants.Prompts.INIT_ADVENTURE,
      "look",
      "go north")
    messages.count(_.isInstanceOf[AssistantMessage]) shouldBe 3
    messages.exists(_.isInstanceOf[SystemMessage]) shouldBe false
    engine.getMessageCount shouldBe messages.length
  }

  test("a streaming turn streams narration and continues the thread a non-streaming turn opened") {
    val engine = newEngine("stream-test")
    engine.initialize().isRight shouldBe true

    val streamed = new StringBuilder()
    val result =
      engine.processCommand("go north", generateAudio = false, onTextChunk = Some(chunk => streamed.append(chunk)))

    result.isRight shouldBe true
    result.toOption.get.text should include("small hall")
    streamed.toString should include("small hall")
    streamed.toString should not include "{" // only the narration is streamed, not the JSON
    engine.getCurrentScene.map(_.locationId) shouldBe Some("hall")
    engine.getMessages.collect { case u: UserMessage => u.content }.last shouldBe "go north"
  }

  test("a restored game continues its saved conversation on a new thread") {
    val original = newEngine("save-test")
    original.initialize().isRight shouldBe true
    original.processCommand("go north", generateAudio = false).isRight shouldBe true
    val saved = original.getGameState("game-1", None, None)

    val restored = newEngine("restore-test")
    restored.restoreGameState(saved)
    restored.getMessages shouldBe original.getMessages

    val next = restored.processCommand("examine wall", generateAudio = false)
    next.isRight shouldBe true
    restored.getMessages.collect { case u: UserMessage => u.content } shouldBe Vector(
      GameConstants.Prompts.INIT_ADVENTURE,
      "go north",
      "examine wall")
  }

  test("the agent runs the game's inventory tools and feeds their results back to the model") {
    // Asks for add_inventory_item while the "take" command is the last message, then (seeing the tool's result) narrates
    val llm = ScriptedDm { case ScriptedDm.Command("take lantern") =>
      Reply.toolCall("add_inventory_item", """{"item": "brass lantern"}""", id = Some("call-1"))
    }
    val engine = GameEngine.create(llmClient = llm, sessionId = "tool-test")
    engine.initialize().isRight shouldBe true

    engine.processCommand("take lantern", generateAudio = false).isRight shouldBe true

    engine.getInventory should contain("brass lantern")
    val toolResults = engine.getMessages.collect { case t: ToolMessage => t }
    toolResults.map(_.toolCallId) shouldBe Vector("call-1")
    toolResults.head.content should include("brass lantern")
    // the model's next call was sent the tool's result
    val fedBack = llm.lastCall.get.messages.last
    fedBack shouldBe a[ToolMessage]
    fedBack.content should include("brass lantern")
  }

  test("play time carries on from the save when a game is restored, and each session is counted once") {
    final class At(var time: Long) extends Clock { def now(): Long = time }
    def played(engine: GameEngine) = engine.getGameState("game-1", None, None)

    val firstClock = new At(1000L)
    val original = GameEngine.create(ScriptedDm(), "first", clock = firstClock)
    firstClock.time += 500
    played(original).totalPlayTime shouldBe 500L
    firstClock.time += 200
    val saved = played(original)
    saved.totalPlayTime shouldBe 700L

    val laterClock = new At(90000L)
    val restored = GameEngine.create(ScriptedDm(), "later", clock = laterClock)
    laterClock.time += 50 // before the save is restored: not play time
    restored.restoreGameState(saved)
    laterClock.time += 30
    played(restored).totalPlayTime shouldBe 730L
    laterClock.time += 10
    played(restored).totalPlayTime shouldBe 740L
  }

  test("a save that ends mid-turn (a tool call without its result) is cut back and still plays") {
    val original = newEngine("midturn-save")
    original.initialize().isRight shouldBe true
    val saved = original.getGameState("game-1", None, None)
    val dangling =
      AssistantMessage(None, Seq(ToolCall(ToolCallId("call-x"), "list_inventory", ujson.Obj())))
    val broken = saved.copy(agentMessages = saved.agentMessages :+ UserMessage("look") :+ dangling)

    val restored = newEngine("midturn-restore")
    restored.restoreGameState(broken)
    restored.getMessages shouldBe original.getMessages.toVector :+ UserMessage("look")

    restored.processCommand("examine wall", generateAudio = false).isRight shouldBe true
  }

  test("an item the player carries is not also listed in the scene") {
    def withItems(answer: String, items: String*) = {
      val json = ujson.read(answer)
      json("items") = items
      ujson.write(json)
    }
    val entrance =
      withItems(
        DmAnswers.scene("A lamp hangs here.", "entrance", "Entrance", Seq("north" -> "hall")),
        "Brass Lamp",
        "rope")
    val llm = ScriptedDm {
      case ScriptedDm.Command("take lamp") => Reply.toolCall("add_inventory_item", """{"item": "brass lamp"}""")
      case c if ScriptedDm.lastUserText(c) == "take lamp" =>
        Reply.text(DmAnswers.simple("You take the lamp.", "entrance", "take"))
      case _ => Reply.text(entrance)
    }
    val engine = GameEngine.create(llm, "carried")
    engine.initialize().isRight shouldBe true
    engine.getCurrentScene.get.items shouldBe List("Brass Lamp", "rope")

    // taken with an answer that does not say what is left, then seen again in a scene that still lists it
    engine.processCommand("take lamp", generateAudio = false).toOption.get.scene.get.items shouldBe List("rope")
    engine.processCommand("look", generateAudio = false).toOption.get.scene.get.items shouldBe List("rope")
    engine.getCurrentScene.get.items shouldBe List("rope")
  }

  /** On "take lamp": takes the lamp, records a fact here, then replies `then` (given the tool results so far). */
  private def takesTheLampThen(`then`: Int => Reply) = ScriptedDm {
    case c if ScriptedDm.lastUserText(c) == "take lamp" =>
      c.messages.reverseIterator.takeWhile(!_.isInstanceOf[UserMessage]).count(_.isInstanceOf[ToolMessage]) match {
        case 0 => Reply.toolCall("add_inventory_item", """{"item": "lamp"}""")
        case 1 => Reply.toolCall("set_location_flag", """{"flag": "lamp_hook", "value": "empty"}""")
        case n => `then`(n)
      }
  }

  private def leavesTheGameAsItWas(engine: GameEngine, outcome: Either[?, ?], messagesBefore: Vector[Message]): Unit = {
    outcome.isLeft shouldBe true
    engine.getInventory shouldBe Nil
    engine.getWorldState.location(None).get.flags shouldBe Map.empty
    engine.getMessages shouldBe messagesBefore
    // the next turn continues from the conversation as it was
    engine.processCommand("look", generateAudio = false).isRight shouldBe true
    engine.getMessages.collect { case u: UserMessage => u.content } shouldBe Vector(
      GameConstants.Prompts.INIT_ADVENTURE,
      "look")
  }

  test("a turn that fails after its tools ran leaves the inventory, the world and the conversation as they were") {
    val failing = takesTheLampThen(_ => Reply.failure(org.llm4s.error.ValidationError("model", "the provider failed")))
    val engine = GameEngine.create(failing, "failing-turn")
    engine.initialize().isRight shouldBe true
    val before = engine.getMessages

    leavesTheGameAsItWas(engine, engine.processCommand("take lamp", generateAudio = false), before)
  }

  test("a turn stopped at the step limit is a failed turn: nothing of it is kept") {
    // after the lamp and the fact, it keeps calling tools until the turn runs out of steps
    val looping = takesTheLampThen(n => Reply.toolCall("get_location_state", s"""{"location_id": "room_$n"}"""))
    val engine = GameEngine.create(looping, "step-limited-turn")
    engine.initialize().isRight shouldBe true
    val before = engine.getMessages

    val stopped = engine.processCommand("take lamp", generateAudio = false)
    stopped.left.toOption.get.message should include("StepLimitReached")
    leavesTheGameAsItWas(engine, stopped, before)
  }

  test("a restored game keeps its creation time, and has no last turn") {
    final class At(var time: Long) extends Clock { def now(): Long = time }
    val tookTheLantern = ScriptedDm { case ScriptedDm.Command("take lantern") =>
      Reply.toolCall("add_inventory_item", """{"item": "lantern"}""")
    }
    val original = GameEngine.create(tookTheLantern, "created", clock = new At(1000L))
    original.initialize().isRight shouldBe true
    original.processCommand("take lantern", generateAudio = false).isRight shouldBe true
    val saved = original.getGameState("game-1", None, None)
    saved.createdAt shouldBe 1000L

    val restored = GameEngine.create(tookTheLantern, "restored", clock = new At(9000L))
    restored.initialize().isRight shouldBe true
    restored.processCommand("go north", generateAudio = false).isRight shouldBe true
    restored.locationChangedLastTurn shouldBe true
    restored.restoreGameState(saved)

    restored.getGameState("game-1", None, None).createdAt shouldBe 1000L
    restored.locationChangedLastTurn shouldBe false
    restored.imageUpdateLastTurn shouldBe None
    restored.popValidationIssues() shouldBe None
    restored.lastTurnUsage shouldBe None
    // the saved turn with its tool call was played by another engine: this one has no last turn to record
    restored.createStepData("game-1", None, None, None, "", None, 0L).toolCalls shouldBe Nil
  }
}
