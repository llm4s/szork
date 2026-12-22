package org.llm4s.szork.persistence

import ujson.*
import org.llm4s.llmconnect.model.*

/** JSON codecs for step-based persistence data structures. */

object GameMetadataCodec {
  def toJson(metadata: GameMetadata): Value = ujson.Obj(
    "gameId" -> ujson.Str(metadata.gameId),
    "theme" -> ujson.Str(metadata.theme),
    "artStyle" -> ujson.Str(metadata.artStyle),
    "adventureTitle" -> ujson.Str(metadata.adventureTitle),
    "createdAt" -> ujson.Num(metadata.createdAt.toDouble),
    "lastSaved" -> ujson.Num(metadata.lastSaved.toDouble),
    "lastPlayed" -> ujson.Num(metadata.lastPlayed.toDouble),
    "totalPlayTime" -> ujson.Num(metadata.totalPlayTime.toDouble),
    "currentStep" -> ujson.Num(metadata.currentStep),
    "totalSteps" -> ujson.Num(metadata.totalSteps)
  )

  def fromJson(json: Value): GameMetadata = GameMetadata(
    gameId = json("gameId").str,
    theme = json("theme").str,
    artStyle = json("artStyle").str,
    adventureTitle = json("adventureTitle").str,
    createdAt = json("createdAt").num.toLong,
    lastSaved = json("lastSaved").num.toLong,
    lastPlayed = json("lastPlayed").num.toLong,
    totalPlayTime = json("totalPlayTime").num.toLong,
    currentStep = json("currentStep").num.toInt,
    totalSteps = json("totalSteps").num.toInt
  )
}

object MessageCodec {
  def toJson(message: Message): Value = message match {
    case user: UserMessage =>
      ujson.Obj(
        "type" -> "user",
        "content" -> user.content
      )

    case assistant: AssistantMessage =>
      ujson.Obj(
        "type" -> "assistant",
        "content" -> assistant.text.map(ujson.Str(_)).getOrElse(ujson.Null),
        "toolCalls" -> ujson.Arr(assistant.toolCalls.map { tc =>
          ujson.Obj(
            "id" -> tc.id.asString,
            "name" -> tc.name,
            "arguments" -> tc.arguments
          )
        }*)
      )

    case system: SystemMessage =>
      ujson.Obj(
        "type" -> "system",
        "content" -> system.content
      )

    case tool: ToolMessage =>
      ujson.Obj(
        "type" -> "tool",
        "toolCallId" -> tool.toolCallId.asString,
        "content" -> tool.content
      )
  }

  def fromJson(json: Value): Message =
    json("type").str match {
      case "user" =>
        UserMessage(content = json("content").str)

      case "assistant" =>
        val contentOpt = json.obj.get("content").flatMap {
          case Null => None
          case s => Some(s.str)
        }
        val toolCalls = json.obj.get("toolCalls") match {
          case Some(arr) =>
            arr.arr.map { tc =>
              ToolCall(
                id = ToolCallId(tc("id").str),
                name = tc("name").str,
                arguments = tc("arguments")
              )
            }.toList
          case None => List.empty
        }
        AssistantMessage(contentOpt, toolCalls)

      case "system" =>
        SystemMessage(content = json("content").str)

      case "tool" =>
        ToolMessage(json("content").str, ToolCallId(json("toolCallId").str))

      case other =>
        throw new IllegalArgumentException(s"Unknown message type: $other")
    }
}
