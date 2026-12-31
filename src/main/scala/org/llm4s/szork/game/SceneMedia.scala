package org.llm4s.szork.game

import org.llm4s.szork.adventures.AdventureLibrary
import org.llm4s.szork.error.*
import org.llm4s.szork.error.ErrorHandling.*
import org.llm4s.szork.media.{InProgress, MediaCache, MediaPlanner, MediaRef}
import org.llm4s.szork.spi.{ImageClient, MusicClient, TTSClient}
import org.slf4j.LoggerFactory

/** A game's narration audio, scene images and background music, from whichever clients the server has.
  *
  * A place is drawn once and keeps its picture ([[image]]); music is one track per mood, shared by every game
  * ([[music]]). A missing client or a failed generation yields `None`: the game plays on without that medium. Nothing
  * here reads the game's mutable state (the adventure and outline are looked up when a picture is asked for), so all of
  * it can be generated while the next turn is in progress.
  *
  * The `library` keeps the pictures of a library adventure's locations and the mood tracks (None: pictures are made for
  * this game alone, and a mood's track each time it is asked for); `adventure` is the id of the library adventure this
  * game plays, if any.
  */
private[game] final class SceneMedia(
  sessionId: String,
  artStyle: Option[String],
  ttsClient: Option[TTSClient],
  narrationVoice: String,
  imageClient: Option[ImageClient],
  musicClient: Option[MusicClient],
  library: Option[AdventureLibrary] = None,
  adventure: () => Option[String] = () => None,
  outlineLocation: String => Option[LocationOutline] = _ => None) {
  private val logger = LoggerFactory.getLogger(getClass.getSimpleName)
  private val style = AdventureLibrary.styleOf(artStyle)

  /** `text` spoken in the narration voice, Base64-encoded. */
  def narrate(text: String): Option[String] =
    ttsClient.filter(_ => text.nonEmpty).flatMap { client =>
      val start = System.currentTimeMillis()
      client.synthesizeToBase64(text, narrationVoice) match {
        case Right(audio) =>
          logger.info(s"[$sessionId] Audio generated in ${System.currentTimeMillis() - start}ms (${text.length} chars)")
          Some(audio)
        case Left(error) =>
          logger.error(s"[$sessionId] Failed to generate audio: ${error.message}")
          None
      }
    }

  // The library adventure's location a scene is at: the library keeps its picture
  private def libraryPlace(locationId: String): Option[(AdventureLibrary, String, LocationOutline)] =
    for {
      lib <- library
      adventureId <- adventure()
      place <- outlineLocation(locationId)
    } yield (lib, adventureId, place)

  private def draw(description: String, gameId: Option[String], locationId: Option[String]): SzorkResult[String] =
    imageClient match {
      case None => Left(ConfigurationError("No image provider is configured"))
      case Some(client) =>
        val prompt = SceneMedia.imagePrompt(artStyle, description)
        logger.info(s"[$sessionId] Generating image for ${locationId.getOrElse("a location")}: ${prompt.take(100)}...")
        client.generateScene(prompt, style, gameId, locationId)
    }

  /** The picture `locationId` already has - this game's latest, else the adventure library's - without drawing one. */
  def pictureOf(locationId: String, gameId: Option[String]): Option[MediaRef] =
    gameId
      .flatMap(MediaCache.latestImage(_, locationId, style))
      .map(MediaRef.Inline(_))
      .orElse(for {
        lib <- library
        adventureId <- adventure()
        picture <- lib.image(adventureId, locationId, style)
      } yield picture)

  /** The picture of `scene`'s location.
    *
    * A place is drawn once: the first picture made of it is the one shown on every later visit. For a location of a
    * library adventure that picture is the library's, drawn from the outline and shared by every game of the adventure;
    * for any other it is drawn from the scene's own description and kept for this game. With `update` - the Dungeon
    * Master saying the place now looks different, and how - a new picture is drawn for this game, and is the one this
    * game shows from then on.
    *
    * A player who comes back while the place is still being drawn waits for that picture, or for its update's if that
    * is being drawn too.
    */
  def image(scene: GameScene, gameId: Option[String], update: Option[String] = None): Option[MediaRef] = {
    val location = scene.locationId
    val place = (gameId.getOrElse(sessionId), location, style)
    def latest = gameId.flatMap(MediaCache.latestImage(_, location, style)).map(MediaRef.Inline(_))
    def drawn(description: String) = draw(description, gameId, Some(location)).map(MediaRef.Inline(_))
    val picture: SzorkResult[MediaRef] = update match {
      case Some(look) => SceneMedia.drawings.supersede(place)(drawn(look))
      case None =>
        latest match {
          case Some(current) => Right(current)
          case None =>
            libraryPlace(location) match {
              case Some((lib, adventureId, outlined)) =>
                lib.imageOr(adventureId, location, style)(draw(SceneMedia.outlineImage(outlined), None, None))
              case None =>
                SceneMedia.drawings
                  .share(place)(latest.map(Right(_)).getOrElse(drawn(scene.imageDescription)))
                  // If it was an update that failed, the place may have been drawn before it
                  .left
                  .flatMap(error => latest.toRight(error))
            }
        }
    }
    picture.left.foreach(error => logger.error(s"[$sessionId] No image for $location: ${error.message}"))
    picture.toOption
  }

  /** Whether [[image]] can be expected to produce a picture: there is an image client, or the library has one. */
  def canPicture(scene: GameScene, update: Option[String]): Boolean =
    imageClient.isDefined || (update.isEmpty && libraryPlace(scene.locationId).exists { case (lib, adventureId, _) =>
      lib.image(adventureId, scene.locationId, style).isDefined
    })

  private def moodOf(scene: GameScene): String =
    DungeonMasterOutput.MusicMoods
      .find(_.equalsIgnoreCase(scene.musicMood.trim))
      .getOrElse(DungeonMasterOutput.DefaultMusicMood)

  /** Background music for `scene` and its mood: one track per mood, shared by every game.
    *
    * With a library, a mood's track is made the first time any game needs it, then the library's. Without one (a server
    * always has one; this is an engine built in a test or a tool) it is made, and sent inline, each time.
    */
  def music(scene: GameScene): Option[(MediaRef, String)] = {
    val client = musicClient.filter(_.isAvailable)
    val mood = moodOf(scene)
    val track: Option[SzorkResult[MediaRef]] = library match {
      case Some(lib) =>
        client match {
          case Some(c) =>
            Some(lib.musicOr(mood) {
              logger.info(s"[$sessionId] Generating the $mood track")
              c.generate(mood)
            })
          case None => lib.music(mood).map(Right(_))
        }
      case None =>
        client.map { c =>
          logger.info(s"[$sessionId] Generating the $mood track")
          c.generate(mood).map(MediaRef.Inline(_))
        }
    }
    track.flatMap {
      case Right(music) => Some(music -> mood)
      case Left(error) =>
        logger.warn(s"[$sessionId] Music generation failed: ${error.message}")
        None
    }
  }

  /** Whether [[music]] can be expected to produce a track: there is a music client, or the library has the mood's. */
  def canPlay(scene: GameScene): Boolean =
    musicClient.exists(_.isAvailable) || library.exists(_.music(moodOf(scene)).isDefined)
}

object SceneMedia {

  // The pictures being drawn for one game alone, by game, location and art style (the library shares its own)
  private val drawings = new InProgress[(String, String, String), MediaRef]

  /** The prompt a picture is drawn from: `description` in `artStyle`. Playing and baking both draw through it, so a
    * picture looks the same whichever made it.
    */
  def imagePrompt(artStyle: Option[String], description: String): String =
    MediaPlanner.styledImagePrompt(artStyle, description, PromptBuilder.artStyleDescription(artStyle))

  /** The prompt for the picture of an outline's location in `artStyle`. */
  def outlinePrompt(place: LocationOutline, artStyle: Option[String]): String =
    imagePrompt(artStyle, outlineImage(place))

  /** What a picture of an outline's location is drawn from: the [[ArtDirector]]'s brief, or for a location that has
    * none the description the designer wrote for the player (which draws worse: it is not written to be drawn). The art
    * style is added by [[MediaPlanner.styledImagePrompt]].
    */
  def outlineImage(place: LocationOutline): String =
    place.image.map(_.trim).filter(_.nonEmpty).getOrElse(s"${place.name}. ${place.description}")
}
