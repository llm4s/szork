package org.llm4s.szork

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.llm4s.testkit.Reply
import org.llm4s.szork.game.GameEngine
import org.llm4s.szork.stubs.{DmAnswers, ScriptedDm}

/** The Dungeon Master's tool-call middleware (`RepeatedToolCalls.scala`, llm4s `wrapToolCall` and `wrapModelCall`): a
  * call repeated with nothing changed is not run again, and a turn that keeps calling tools is offered none.
  */
class RepeatedToolCallsSpec extends AnyFunSuite with Matchers {

  test("a tool call repeated within a turn is not run again, and the model is told to answer") {
    import org.llm4s.szork.game.RepeatedToolCallMiddleware
    // Records the lamp again and again until it is told the call was a repeat
    val repeating = ScriptedDm {
      case c if c.messages.exists(_.content.contains(RepeatedToolCallMiddleware.Repeated)) =>
        Reply.text(DmAnswers.simple("You take the lamp.", "cavern_entrance", "take"))
      case c if ScriptedDm.lastUserText(c) == "take lamp" =>
        Reply.toolCall("add_inventory_item", """{"item": "lamp"}""")
    }
    val engine = GameEngine.create(repeating, "repeating")
    engine.initialize().isRight shouldBe true

    engine.processCommand("take lamp", generateAudio = false).toOption.get.text shouldBe "You take the lamp."
    engine.getInventory shouldBe List("lamp")
    // the call, its repeat, and the answer
    repeating.calls.count(_.lastUserText.contains("take lamp")) shouldBe 3

    // the next turn may make the same call again
    engine.processCommand("take lamp", generateAudio = false).isRight shouldBe true
  }

  test("a turn that keeps looking things up is given no more tools, and answers") {
    import org.llm4s.szork.game.ToolRoundsMiddleware
    // Takes the lamp, then looks up one location after another for as long as it is offered tools
    val dithering = ScriptedDm {
      case c if ScriptedDm.lastUserText(c) == "take lamp" =>
        val round = c.messages.reverseIterator.takeWhile(m => !m.content.contains("take lamp")).size
        if (round == 0) Reply.toolCall("add_inventory_item", """{"item": "lamp"}""")
        else if (round < ToolRoundsMiddleware.MaxRounds * 2)
          Reply.toolCall("get_location_state", s"""{"location_id": "room_$round"}""")
        else Reply.text(DmAnswers.simple("You take the lamp.", "cavern_entrance", "take"))
    }
    val engine = GameEngine.create(dithering, "dithering")
    engine.initialize().isRight shouldBe true

    engine.processCommand("take lamp", generateAudio = false).toOption.get.text shouldBe "You take the lamp."
    engine.getInventory shouldBe List("lamp")
    // the rounds that had tools, then the call that had none
    val turn = dithering.calls.filter(_.lastUserText.contains("take lamp"))
    turn.map(_.options.tools.nonEmpty) shouldBe List.fill(ToolRoundsMiddleware.MaxRounds)(true) :+ false
    engine.lastTurnUsage.map(_.modelCalls) shouldBe Some(ToolRoundsMiddleware.MaxRounds + 1L)

    // the next turn has its tools again
    engine.processCommand("take lamp", generateAudio = false).isRight shouldBe true
    val next = dithering.calls.takeRight(ToolRoundsMiddleware.MaxRounds + 1)
    next.map(_.options.tools.nonEmpty) shouldBe List.fill(ToolRoundsMiddleware.MaxRounds)(true) :+ false
  }

  test("a tool call made after the rounds are spent is not run, and is not said to follow changes that all worked") {
    import org.llm4s.llmconnect.model.{ToolMessage, UserMessage}
    import org.llm4s.szork.game.ToolRoundsMiddleware
    // Tries one exit after another (none is recorded, so each is refused), once more than it has rounds for
    val directions = Vector("up", "down", "in", "out").take(ToolRoundsMiddleware.MaxRounds + 1)
    val llm = ScriptedDm {
      case c if ScriptedDm.lastUserText(c) == "find a way out" =>
        val done = c.messages.reverseIterator.takeWhile(!_.isInstanceOf[UserMessage]).count(_.isInstanceOf[ToolMessage])
        directions.lift(done) match {
          case Some(way) => Reply.toolCall("set_exit_state", s"""{"direction": "$way", "state": "open"}""")
          case None => Reply.text(DmAnswers.simple("You find no way out.", "cavern_entrance", "search"))
        }
    }
    val engine = GameEngine.create(llm, "spent")
    engine.initialize().isRight shouldBe true
    engine.processCommand("find a way out", generateAudio = false).isRight shouldBe true

    val results = engine.getMessages.collect { case t: ToolMessage => t.content }
    results.init.foreach(_ should include("\"success\":false"))
    results.last should include("this call was not run")
    results.last should not include "took effect"
    results.last should include("give the player your answer now")
  }

  test("a call repeated after the game changed runs again; a read repeated with nothing changed is not run") {
    import org.llm4s.llmconnect.model.{ToolMessage, UserMessage}
    import org.llm4s.szork.game.RepeatedToolCallMiddleware
    val steps = Vector(
      "get_location_state" -> "{}",
      "set_location_flag" -> """{"flag": "door", "value": "open"}""",
      "get_location_state" -> "{}", // the location changed since the first read: it runs
      "get_location_state" -> "{}" // nothing changed since: not run
    )
    def done(c: org.llm4s.llmconnect.model.Conversation): Int =
      c.messages.reverseIterator.takeWhile(!_.isInstanceOf[UserMessage]).count(_.isInstanceOf[ToolMessage])
    val llm = ScriptedDm {
      case c if ScriptedDm.lastUserText(c) == "check the door" && done(c) < 2 =>
        val (tool, args) = steps(done(c))
        Reply.toolCall(tool, args)
      case c if ScriptedDm.lastUserText(c) == "check the door" && done(c) == 2 =>
        Reply.toolCalls(
          org.llm4s.llmconnect.model
            .ToolCall(org.llm4s.llmconnect.model.ToolCallId("read-2"), steps(2)._1, ujson.Obj()),
          org.llm4s.llmconnect.model.ToolCall(org.llm4s.llmconnect.model.ToolCallId("read-3"), steps(3)._1, ujson.Obj())
        )
      case c if ScriptedDm.lastUserText(c) == "check the door" =>
        Reply.text(DmAnswers.simple("The door stands open.", "cavern_entrance", "examine"))
    }
    val engine = GameEngine.create(llm, "rereading")
    engine.initialize().isRight shouldBe true

    engine.processCommand("check the door", generateAudio = false).isRight shouldBe true
    val results = engine.getMessages.collect { case t: ToolMessage => t.toolCallId.asString -> t.content }.toMap
    // read-2 and read-3 come in one response, whose tool calls llm4s runs concurrently: whichever reaches the
    // middleware first runs (the location changed since the first read), and the other is refused as a repeat
    val (refused, ran) =
      Seq(results("read-2"), results("read-3")).partition(_.contains(RepeatedToolCallMiddleware.Repeated))
    refused.size shouldBe 1
    ran.size shouldBe 1
    ran.head should include("door")
  }

  test("a refused change that is repeated is not said to have worked") {
    import org.llm4s.llmconnect.model.{ToolCall, ToolCallId, ToolMessage}
    // Not a recorded exit, and no target_id to record it with: refused, as a result with success = false
    val open = ujson.Obj("direction" -> "down", "state" -> "open")
    def call(id: String) = ToolCall(ToolCallId(id), "set_exit_state", open)
    val llm = ScriptedDm {
      case c if ScriptedDm.lastUserText(c) == "open the trapdoor" && !c.messages.exists(_.isInstanceOf[ToolMessage]) =>
        Reply.toolCalls(call("one"), call("beside it"))
      case c
          if ScriptedDm.lastUserText(c) == "open the trapdoor" && c.messages.count(_.isInstanceOf[ToolMessage]) == 2 =>
        Reply.toolCalls(call("after it"))
      case c if ScriptedDm.lastUserText(c) == "open the trapdoor" =>
        Reply.text(DmAnswers.simple("There is no trapdoor.", "cavern_entrance", "open"))
    }
    val engine = GameEngine.create(llm, "refused")
    engine.initialize().isRight shouldBe true
    engine.processCommand("open the trapdoor", generateAudio = false).isRight shouldBe true

    val results = engine.getMessages.collect { case t: ToolMessage => t.content }
    results should have size 3
    val (ran, repeats) = results.partition(_.contains("\"success\":false"))
    ran should not be empty
    repeats should contain(results.last)
    repeats.foreach { told =>
      told should not include "took effect"
      told should include("its result is in the conversation")
      told should include("give the player your answer now")
    }
  }

  test("a change is still known to have been made when another succeeded while it ran") {
    import org.llm4s.agent.graph.middleware.ToolCallRequest
    import org.llm4s.agent.graph.tool.{AgentToolSpec, ToolContent, ToolOutcome}
    import org.llm4s.llmconnect.model.{ToolCall, ToolCallId}
    import org.llm4s.szork.game.RepeatedToolCallMiddleware
    import org.llm4s.toolapi.Schema
    val middleware = new RepeatedToolCallMiddleware()
    val spec = AgentToolSpec[ujson.Value]("add_inventory_item", "Adds", Schema.`object`[ujson.Value]("An item"))
    var ran = List.empty[String]
    def add(item: String)(meanwhile: => Unit): Unit = {
      val request = ToolCallRequest(spec, ToolCall(ToolCallId(item), spec.name, ujson.Obj("item" -> item)))
      // the middleware does not use the context
      middleware.wrapToolCall(request, null) { () =>
        meanwhile
        ran = ran :+ item
        ToolOutcome.success(ToolContent.Json(ujson.Str("added")))
      }: Unit
    }

    add("lamp")(meanwhile = add("rope")(()))
    add("lamp")(())
    ran shouldBe List("rope", "lamp")
    // the rope was forgotten when the lamp was added, so it may be added again
    add("rope")(())
    ran shouldBe List("rope", "lamp", "rope")
  }

  test("setting something back to how it was earlier in the turn runs") {
    val flags = Vector("open", "shut", "open")
    val llm = ScriptedDm {
      case c if ScriptedDm.lastUserText(c) == "fiddle with the door" =>
        val done = c.messages.reverseIterator
          .takeWhile(!_.isInstanceOf[org.llm4s.llmconnect.model.UserMessage])
          .count(_.isInstanceOf[org.llm4s.llmconnect.model.ToolMessage])
        if (done < flags.size) Reply.toolCall("set_location_flag", s"""{"flag": "door", "value": "${flags(done)}"}""")
        else Reply.text(DmAnswers.simple("You leave the door open.", "cavern_entrance", "fiddle"))
    }
    val engine = GameEngine.create(llm, "setting-back")
    engine.initialize().isRight shouldBe true

    engine.processCommand("fiddle with the door", generateAudio = false).isRight shouldBe true
    engine.getWorldState.location(None).get.flags shouldBe Map("door" -> "open")
  }
}
