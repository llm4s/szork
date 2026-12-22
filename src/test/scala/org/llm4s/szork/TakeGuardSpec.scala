package org.llm4s.szork

import org.llm4s.llmconnect.model.*
import org.llm4s.szork.game.*
import org.llm4s.szork.stubs.{DmAnswers, ScriptedDm}
import org.llm4s.testkit.{Reply, ScriptedLLMClient}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** Covers an answer that says the player took something the turn never added to the inventory: the Dungeon Master is
  * asked once to record it.
  */
class TakeGuardSpec extends AnyFunSuite with Matchers {

  private def answer(narration: String, action: String, items: Option[Seq[String]]): String = {
    val json = ujson.read(DmAnswers.simple(narration, "cavern_entrance", action))
    items.foreach(here => json("items") = ujson.Arr.from(here))
    ujson.write(json)
  }

  private val Taken = answer("You lift the lantern.", "take lantern", Some(Seq("ledger")))
  private val AddLantern = Reply.toolCall("add_inventory_item", """{"item": "lantern"}""")

  private def corrected(c: Conversation): Boolean =
    ScriptedDm.lastUserText(c).startsWith(ExitGuard.CorrectionLead)

  private def endsWithToolResult(c: Conversation): Boolean = c.messages.lastOption.exists(_.isInstanceOf[ToolMessage])

  /** A started game, and the model calls and narration of `command` in it. */
  private def play(llm: ScriptedLLMClient, command: String, streaming: Boolean = false): (GameEngine, Int, String) = {
    val engine = new GameEngine(llmClient = llm, sessionId = "take-guard")
    engine.initialize().isRight shouldBe true
    val before = llm.callCount
    val response = engine.processCommand(command, Option.when(streaming)((_: String) => ()))
    withClue(response)(response.isRight shouldBe true)
    (engine, llm.callCount - before, response.toOption.get.text)
  }

  for (streaming <- Seq(false, true))
    test(s"an item taken without the tool is sent back and recorded (streaming: $streaming)") {
      val llm = ScriptedDm {
        case ScriptedDm.Command("take lantern") => Reply.text(Taken)
        case c if corrected(c) => AddLantern
        case c if endsWithToolResult(c) => Reply.text(Taken)
      }
      val (engine, calls, text) = play(llm, "take lantern", streaming)
      engine.getInventory shouldBe List("lantern")
      calls shouldBe 3
      text shouldBe "You lift the lantern."
      engine.getMessages.exists(_.content.contains(ExitGuard.CorrectionLead)) shouldBe false
    }

  test("a model that does not record it is asked only once, and the turn completes") {
    val llm = ScriptedDm {
      case ScriptedDm.Command("take lantern") => Reply.text(Taken)
      case c if corrected(c) => Reply.text(answer("It will not budge.", "take", None))
    }
    val (engine, calls, text) = play(llm, "take lantern")
    calls shouldBe 2
    text shouldBe "It will not budge."
    engine.getInventory shouldBe Nil
  }

  test("a take the turn recorded, a take that failed and any other action are left alone") {
    val recorded = ScriptedDm {
      case ScriptedDm.Command("take lantern") => AddLantern
      case c if endsWithToolResult(c) => Reply.text(Taken)
    }
    play(recorded, "take lantern")._2 shouldBe 2

    for (reply <- Seq(
        answer("The portcullis is far too heavy.", "take", None),
        answer("The chest swings open.", "open chest", Some(Seq("chest (open)")))))
      play(ScriptedDm { case ScriptedDm.Command("act") => Reply.text(reply) }, "act")._2 shouldBe 1
  }
}
