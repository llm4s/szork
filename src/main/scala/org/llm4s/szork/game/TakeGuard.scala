package org.llm4s.szork.game

import org.llm4s.agent.graph.middleware.{
  AgentMiddleware,
  BoundaryResult,
  MiddlewareId,
  ModelContext,
  ModelRequest,
  ModelResponse
}
import org.llm4s.llmconnect.model.{AssistantMessage, UserMessage}
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

/** Catches an answer that says the player took something the turn never added to the inventory (llm4s `wrapModelCall`).
  *
  * A model sometimes tells the player that they pick an item up without calling `add_inventory_item`, and the item is
  * lost. A simple answer whose action is a take and which gives the `items` now here (a take that fails changes nothing
  * here, and leaves them null), in a turn that has added nothing to the inventory, is sent back to the model once with
  * [[TakeGuardMiddleware.Correction]], as [[ExitGuardMiddleware]] does with a refused move; neither is stored in the
  * thread. Whatever it answers then is used: only the model knows whether the player has the item.
  *
  * One instance belongs to one game, whose turns run one at a time.
  */
final class TakeGuardMiddleware(inventory: PlayerInventory) extends AgentMiddleware {
  private val logger = LoggerFactory.getLogger(getClass.getSimpleName)
  // What the player carried when the turn started
  @volatile private var carriedBefore: Set[String] = Set.empty

  val id: MiddlewareId = MiddlewareId(TakeGuardMiddleware.Id)

  override def beforeAgent(input: String, context: ModelContext): Result[BoundaryResult] = {
    carriedBefore = inventory.list.toSet
    Right(BoundaryResult(input))
  }

  override def wrapModelCall(request: ModelRequest, context: ModelContext)(
    next: ModelRequest => Result[ModelResponse]
  ): Result[ModelResponse] =
    next(request).flatMap { first =>
      val canAdd = request.tools.get(TakeGuardMiddleware.AddingTool).isDefined
      if (!canAdd || !unrecorded(first)) Right(first)
      else {
        logger.warn("Answer says the player took something, but nothing was added to the inventory: asking again")
        next(
          request.withMessages(request.messages :+ AssistantMessage(first.completion.message.content) :+
            UserMessage(TakeGuardMiddleware.Correction)))
      }
    }

  /** Whether `response` is an answer in which the player takes something this turn has not added. */
  private def unrecorded(response: ModelResponse): Boolean = {
    val message = response.completion.message
    message.toolCalls.isEmpty && inventory.list.forall(carriedBefore) &&
    DungeonMasterOutput.answerIn(message.content).exists { answer =>
      answer.responseType == DungeonMasterOutput.ResponseType.simple && answer.items.isDefined &&
      answer.actionTaken.exists(TakeGuardMiddleware.Take.matches)
    }
  }
}

object TakeGuardMiddleware {

  /** The middleware's id in the Dungeon Master's stack. */
  val Id: String = "take-guard"

  /** The tool that records what the player takes. */
  val AddingTool: String = "add_inventory_item"

  /** An `actionTaken` that is a take: "take", "take lantern", "pick up". */
  private val Take = """(?is)\s*(take|pick|get|grab|collect)\b.*""".r

  /** What the model is told. */
  val Correction: String =
    s"""${ExitGuard.CorrectionLead}: it says the player took something, but nothing was added to the inventory this turn, so the player does not have it.
      |If the player now has the item, call $AddingTool for it (each item, if there are several), and only then answer. If the player did not get anything, answer the player's command again without saying that they did.""".stripMargin
}
