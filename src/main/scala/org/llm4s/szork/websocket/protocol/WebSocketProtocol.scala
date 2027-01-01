package org.llm4s.szork.websocket.protocol

import upickle.default._

// Base trait for all WebSocket messages
sealed trait WebSocketMessage

// Client to Server messages
sealed trait ClientMessage extends WebSocketMessage
object ClientMessage {
  implicit val rw: ReadWriter[ClientMessage] = ReadWriter.merge(
    NewGameRequest.rw,
    LoadGameRequest.rw,
    ResumeSessionRequest.rw,
    StreamCommandRequest.rw,
    AudioCommandRequest.rw,
    PingMessage.rw
  )
}

// Server to Client messages.
//
// upickle's macroRW omits a field whose value equals its default, so fields the client relies on (flags, lists)
// have no defaults here: they are always sent. Optional fields default to None and are omitted when absent.
sealed trait ServerMessage extends WebSocketMessage
object ServerMessage {
  implicit val rw: ReadWriter[ServerMessage] = ReadWriter.merge(
    ConnectedMessage.rw,
    GameStartedMessage.rw,
    GameLoadedMessage.rw,
    SessionResumedMessage.rw,
    SessionTakenOverMessage.rw,
    GameDeletedMessage.rw,
    GameEndedMessage.rw,
    TextChunkMessage.rw,
    StreamCompleteMessage.rw,
    TranscriptionMessage.rw,
    ImageReadyMessage.rw,
    MusicReadyMessage.rw,
    NarrationReadyMessage.rw,
    MediaFailedMessage.rw,
    SaveFailedMessage.rw,
    ErrorMessage.rw,
    PongMessage.rw
  )
}

// ============= Client Messages =============

/** Starts a game. `theme` is the theme's prompt, what the Dungeon Master is told the adventure is about (a custom
  * theme's is the player's description); `themeName` is what the game is listed and saved as (a custom theme's is
  * "Custom Adventure"), the prompt when it is absent.
  */
case class NewGameRequest(
  theme: Option[String] = None,
  themeName: Option[String] = None,
  artStyle: Option[String] = None,
  adventureOutline: Option[ujson.Value] = None, // Adventure outline as JSON
  adventureId: Option[String] = None, // A library adventure to play (its outline, theme and art style are used)
  tts: Option[Boolean] = None,
  stt: Option[Boolean] = None,
  music: Option[Boolean] = None,
  image: Option[Boolean] = None
) extends ClientMessage
object NewGameRequest {
  implicit val rw: ReadWriter[NewGameRequest] = macroRW
}

case class LoadGameRequest(
  gameId: String,
  tts: Option[Boolean] = None,
  stt: Option[Boolean] = None,
  music: Option[Boolean] = None,
  image: Option[Boolean] = None
) extends ClientMessage
object LoadGameRequest {
  implicit val rw: ReadWriter[LoadGameRequest] = macroRW
}

/** Re-attaches a reconnected client to its session. Answered with [[SessionResumedMessage]], or an [[ErrorMessage]]
  * with details `SESSION_EXPIRED`, in which case the client should load its game again.
  */
case class ResumeSessionRequest(
  sessionId: String
) extends ClientMessage
object ResumeSessionRequest {
  implicit val rw: ReadWriter[ResumeSessionRequest] = macroRW
}

/** A typed command. `turnId` is any number the client tells its commands apart by: every message about the turn (its
  * chunks, transcription, answer or error) has it, as an answer may come after the client has given up on it and sent
  * another command.
  */
case class StreamCommandRequest(
  command: String,
  imageGeneration: Option[Boolean] = None,
  turnId: Option[Int] = None
) extends ClientMessage
object StreamCommandRequest {
  implicit val rw: ReadWriter[StreamCommandRequest] = macroRW
}

/** A spoken command. `imageGeneration` false asks for no scene image for its response, as for typed commands.
  * `mimeType` is the recorder's format (`MediaRecorder.mimeType`, e.g. "audio/mp4" in Safari), which tells the
  * transcriber how to read the recording; without it the recording is taken to be WebM. `turnId` is as for a typed
  * command.
  */
case class AudioCommandRequest(
  audio: String, // Base64 encoded audio
  imageGeneration: Option[Boolean] = None,
  mimeType: Option[String] = None,
  turnId: Option[Int] = None
) extends ClientMessage
object AudioCommandRequest {
  implicit val rw: ReadWriter[AudioCommandRequest] = macroRW
}

case class PingMessage(
  timestamp: Long = System.currentTimeMillis()
) extends ClientMessage
object PingMessage {
  implicit val rw: ReadWriter[PingMessage] = macroRW
}

// ============= Server Messages =============

case class ConnectedMessage(
  message: String,
  version: String,
  serverInstanceId: String
) extends ServerMessage
object ConnectedMessage {
  implicit val rw: ReadWriter[ConnectedMessage] = macroRW
}

/** A new game's opening scene. `title` is the adventure's (see [[GameLoadedMessage]]). */
case class GameStartedMessage(
  sessionId: String,
  gameId: String,
  title: String,
  text: String,
  messageIndex: Int,
  scene: Option[SceneData] = None,
  hasImage: Boolean,
  hasMusic: Boolean,
  ttsEnabled: Boolean,
  sttEnabled: Boolean,
  imageEnabled: Boolean,
  musicEnabled: Boolean
) extends ServerMessage
object GameStartedMessage {
  implicit val rw: ReadWriter[GameStartedMessage] = macroRW
}

/** A loaded game. `messageIndex` is the session's message index (as in [[SessionResumedMessage]]), so a client can tell
  * on resuming whether it missed a response. The feature flags are the ones the session now uses: loading a game that
  * is already open applies the features this request asked for to its session. `title` is the adventure's title, or
  * [[GameLoadedMessage.Untitled]] for a game played without a designed adventure. `conversationImages` maps location
  * ids to their Base64 pictures, shared by all transcript lines that refer to them.
  */
case class GameLoadedMessage(
  sessionId: String,
  gameId: String,
  title: String,
  messageIndex: Int,
  conversation: Seq[ConversationEntry],
  conversationImages: Map[String, String],
  currentLocation: Option[String] = None,
  currentScene: Option[SceneData] = None,
  ttsEnabled: Boolean,
  sttEnabled: Boolean,
  imageEnabled: Boolean,
  musicEnabled: Boolean
) extends ServerMessage
object GameLoadedMessage {
  implicit val rw: ReadWriter[GameLoadedMessage] = macroRW

  /** The `title` of a game that has no designed adventure (its outline has the title otherwise). */
  val Untitled: String = "Untitled Adventure"
}

/** Answers a [[ResumeSessionRequest]]. `messageIndex` is the session's message index: one larger than the client's last
  * means it missed a response, which the client should check first. `turnInProgress` says whether the session has a
  * turn running or queued (a turn counts until the save after its answer is done): if it has, its answer is still to
  * come to this connection; if not, and no response was missed, a turn the client is waiting for never reached the
  * server and should be sent again.
  */
case class SessionResumedMessage(
  sessionId: String,
  gameId: String,
  messageIndex: Int,
  turnInProgress: Boolean
) extends ServerMessage
object SessionResumedMessage {
  implicit val rw: ReadWriter[SessionResumedMessage] = macroRW
}

/** Sent to a connection whose session was taken by another connection loading the same game. The client should stop
  * resuming `sessionId` and offer to load the game again (which takes the session back).
  */
case class SessionTakenOverMessage(
  sessionId: String,
  gameId: String
) extends ServerMessage
object SessionTakenOverMessage {
  implicit val rw: ReadWriter[SessionTakenOverMessage] = macroRW
}

/** Sent to the connection playing a game when the game is deleted (`DELETE /api/game/:id`): its session has ended, and
  * commands for it are refused. The client should leave the game.
  */
case class GameDeletedMessage(
  gameId: String
) extends ServerMessage
object GameDeletedMessage {
  implicit val rw: ReadWriter[GameDeletedMessage] = macroRW
}

/** The adventure is over: the main quest was completed or failed. Sent after the response of the turn that ended it
  * (`messageIndex` is that response's), and after `gameLoaded` or `sessionResumed` for a game that had already ended.
  * The player may keep exploring.
  */
case class GameEndedMessage(
  messageIndex: Int,
  outcome: String
) extends ServerMessage
object GameEndedMessage {
  implicit val rw: ReadWriter[GameEndedMessage] = macroRW

  /** `outcome` when the main quest was completed. */
  val Completed: String = "completed"

  /** `outcome` when the main quest was failed. */
  val Failed: String = "failed"
}

case class TextChunkMessage(
  text: String,
  chunkNumber: Int,
  turnId: Option[Int] = None
) extends ServerMessage
object TextChunkMessage {
  implicit val rw: ReadWriter[TextChunkMessage] = macroRW
}

/** Ends a streamed response. `text` is the final narration, which replaces the streamed text (the model may have been
  * asked to correct its answer after narration had started streaming).
  */
case class StreamCompleteMessage(
  text: String,
  messageIndex: Int,
  totalChunks: Int,
  duration: Long,
  scene: Option[SceneData] = None,
  hasImage: Boolean,
  hasMusic: Boolean,
  turnId: Option[Int] = None
) extends ServerMessage
object StreamCompleteMessage {
  implicit val rw: ReadWriter[StreamCompleteMessage] = macroRW
}

case class TranscriptionMessage(
  text: String,
  turnId: Option[Int] = None
) extends ServerMessage
object TranscriptionMessage {
  implicit val rw: ReadWriter[TranscriptionMessage] = macroRW
}

/** A message's picture: `image` (Base64 PNG, made for this game) or `url` (the adventure library's, to fetch). */
case class ImageReadyMessage(
  messageIndex: Int,
  image: Option[String] = None,
  url: Option[String] = None
) extends ServerMessage
object ImageReadyMessage {
  implicit val rw: ReadWriter[ImageReadyMessage] = macroRW
}

/** Background music: `music` (Base64 MP3, made for this game) or `url` (the adventure library's mood track). */
case class MusicReadyMessage(
  messageIndex: Int,
  mood: String,
  music: Option[String] = None,
  url: Option[String] = None
) extends ServerMessage
object MusicReadyMessage {
  implicit val rw: ReadWriter[MusicReadyMessage] = macroRW
}

/** An answer's narration as speech (Base64 MP3), when it is ready. It is not announced, and nothing is sent if it
  * cannot be made or a newer answer has overtaken it.
  */
case class NarrationReadyMessage(
  messageIndex: Int,
  audio: String
) extends ServerMessage
object NarrationReadyMessage {
  implicit val rw: ReadWriter[NarrationReadyMessage] = macroRW
}

/** The kind of media a [[MediaFailedMessage]] is about; sent as "image" or "music". */
enum MediaKind(val wireName: String) {
  case Image extends MediaKind("image")
  case Music extends MediaKind("music")
}
object MediaKind {
  implicit val rw: ReadWriter[MediaKind] = readwriter[String].bimap[MediaKind](
    _.wireName,
    name =>
      MediaKind.values
        .find(_.wireName == name)
        .getOrElse(throw new IllegalArgumentException(s"Unknown media kind: $name"))
  )
}

/** Media announced for a message (hasImage / hasMusic) could not be produced. */
case class MediaFailedMessage(
  messageIndex: Int,
  kind: MediaKind
) extends ServerMessage
object MediaFailedMessage {
  implicit val rw: ReadWriter[MediaFailedMessage] = macroRW
}

/** The game could not be saved, and is not until a later turn's save succeeds. Sent after the answer of the first turn
  * that was not saved, and after `gameLoaded` while saving still fails. Not an [[ErrorMessage]], which ends the turn
  * the player is waiting for: this may arrive when they have already sent the next command.
  */
case class SaveFailedMessage(
  reason: String
) extends ServerMessage
object SaveFailedMessage {
  implicit val rw: ReadWriter[SaveFailedMessage] = macroRW
}

/** `turnId` says which turn failed, when the error is about one whose command had an id. */
case class ErrorMessage(
  error: String,
  details: Option[String] = None,
  turnId: Option[Int] = None
) extends ServerMessage
object ErrorMessage {
  implicit val rw: ReadWriter[ErrorMessage] = macroRW

  /** `details` of the error answering a [[ResumeSessionRequest]] for a session that no longer exists. */
  val SessionExpired: String = "SESSION_EXPIRED"
}

case class PongMessage(
  timestamp: Long
) extends ServerMessage
object PongMessage {
  implicit val rw: ReadWriter[PongMessage] = macroRW
}

// ============= Data Types =============

case class SceneData(
  locationName: String,
  exits: Seq[ExitData],
  items: Seq[String],
  npcs: Seq[String]
)
object SceneData {
  implicit val rw: ReadWriter[SceneData] = macroRW
}

case class ExitData(
  direction: String,
  description: String
)
object ExitData {
  implicit val rw: ReadWriter[ExitData] = macroRW
}

/** A line of a loaded game's transcript, with a picture if it was shown with one: `imageLocation` (a key in
  * `conversationImages`) or `url` (the adventure library's, to fetch).
  */
case class ConversationEntry(
  role: String,
  content: String,
  imageLocation: Option[String] = None,
  url: Option[String] = None
)
object ConversationEntry {
  implicit val rw: ReadWriter[ConversationEntry] = macroRW
}

/** The wire format: every message is `{"type": "<name>", "data": {...fields}}`, where the name is the class name
  * without its `Request`/`Message` suffix, starting lower case (e.g. `StreamCommandRequest` is `streamCommand`).
  */
object ProtocolCodec {
  private def wireName(className: String): String = {
    val base = className.stripSuffix("Request").stripSuffix("Message")
    base.take(1).toLowerCase + base.drop(1)
  }

  private val clientClassByType: Map[String, String] = Seq(
    "NewGameRequest",
    "LoadGameRequest",
    "ResumeSessionRequest",
    "StreamCommandRequest",
    "AudioCommandRequest",
    "PingMessage"
  ).map(c => wireName(c) -> c).toMap

  /** The wire type name of a server message. */
  def typeOf(message: ServerMessage): String = wireName(message.getClass.getSimpleName)

  /** Decodes a client message; fields may be at the top level or inside `data`. */
  def decode(text: String): Either[String, ClientMessage] =
    try {
      val json = ujson.read(text)
      val obj = json.obj
      val msgType = obj.get("type").map(_.str).toRight("Missing 'type' field in client message")
      msgType.flatMap { t =>
        clientClassByType.get(t).toRight(s"Unknown client message type: $t").map { className =>
          val source = obj.get("data") match {
            case Some(data: ujson.Obj) => data.value
            case _ => obj
          }
          val fields = ujson.Obj()
          source.foreach { case (k, v) => if (k != "type") fields(k) = v }
          fields("$type") = className
          read[ClientMessage](fields)
        }
      }
    } catch {
      case e: Exception => Left(s"Invalid client message: ${e.getMessage}")
    }

  /** Encodes a server message as `{"type": ..., "data": {...}}`. */
  def encode(message: ServerMessage): String = {
    val fields = ujson.Obj()
    writeJs[ServerMessage](message).obj.foreach { case (k, v) => if (!k.startsWith("$")) fields(k) = v }
    val result = ujson.Obj("type" -> typeOf(message))
    if (fields.value.nonEmpty) result("data") = fields
    ujson.write(result)
  }
}
