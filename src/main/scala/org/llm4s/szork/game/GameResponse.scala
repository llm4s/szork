package org.llm4s.szork.game

/** What a player's command produced.
  *
  * Its speech, scene image and music are not part of it: they are generated afterwards, off the turn (image and music
  * for a turn that moved the player, see `GameEngine.locationChangedLastTurn`).
  *
  * `refused` means an input guardrail refused the command: the text is the Dungeon Master's in-character refusal, the
  * model never saw the command, and the game is unchanged (so there is nothing to save).
  */
final case class GameResponse(text: String, scene: Option[GameScene], refused: Boolean)
