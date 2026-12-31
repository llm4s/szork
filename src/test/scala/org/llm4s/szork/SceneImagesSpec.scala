package org.llm4s.szork

import java.nio.file.{Files, Path}
import java.util.Base64
import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import org.llm4s.szork.config.ConfigReader
import org.llm4s.error.LLMError
import org.llm4s.imagegeneration.{
  GeneratedImage,
  HuggingFaceConfig,
  ImageGenerationClient,
  ImageGenerationOptions,
  ImageRateLimitError,
  InstrumentedImageGenerationClient,
  InvalidPromptError,
  OpenAIConfig,
  StableDiffusionConfig
}
import org.llm4s.media.MediaType
import org.llm4s.szork.api.{Capabilities, ImageProvider, SzorkConfig}
import org.llm4s.szork.error.ImageGenerationError
import org.llm4s.szork.game.{GameEngine, IdGenerator}
import org.llm4s.szork.media.{MediaCache, MediaRef, SceneImageClient, SceneImages}
import org.llm4s.trace.TraceEvent
import org.llm4s.szork.media.Directories.deleteRecursively
import org.llm4s.szork.stubs.{RecordingTracing, ScriptedDm}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually.*
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}
import scala.collection.mutable.ListBuffer
import scala.util.Try

class SceneImagesSpec extends AnyFunSuite with Matchers with BeforeAndAfterAll {

  private final case class FakeReader(values: Map[String, String]) extends ConfigReader {
    override def get(key: String): Option[String] = values.get(key)
  }

  /** An llm4s image client that answers with `answer` and records the prompts and options it was sent. */
  private final class FakeLlm4sImageClient(answer: String => Either[LLMError, GeneratedImage])
      extends ImageGenerationClient {
    val calls = new AtomicInteger()
    val sent = ListBuffer.empty[(String, ImageGenerationOptions)]
    override def generateImage(prompt: String, options: ImageGenerationOptions): Either[LLMError, GeneratedImage] = {
      calls.incrementAndGet()
      sent += ((prompt, options))
      answer(prompt)
    }
    override def generateImages(
      prompt: String,
      count: Int,
      options: ImageGenerationOptions): Either[LLMError, Seq[GeneratedImage]] =
      generateImage(prompt, options).map(Seq(_))
  }

  private def b64(s: String) = Base64.getEncoder.encodeToString(s.getBytes)
  private def image(prompt: String) =
    Right(
      GeneratedImage(
        data = b64(s"png:$prompt"),
        format = MediaType.Png,
        size = SceneImages.Options.size,
        prompt = prompt))

  private val root: Path = Files.createTempDirectory("szork-scene-images-test")
  override def beforeAll(): Unit = MediaCache.useCacheDirectory(root)
  override def afterAll(): Unit = deleteRecursively(root)

  private def providerConfig(provider: ImageProvider, env: (String, String)*) =
    SceneImages.providerConfig(provider, FakeReader(env.toMap))

  // --- configuration and capability ---

  test("DALL-E providers use OPENAI_API_KEY and their model") {
    providerConfig(ImageProvider.OpenAIDalle3, "OPENAI_API_KEY" -> "sk") match {
      case Right(c: OpenAIConfig) => (c.apiKey.reveal, c.model) shouldBe ("sk", "dall-e-3")
      case other => fail(s"unexpected $other")
    }
    providerConfig(ImageProvider.OpenAIDalle2, "OPENAI_API_KEY" -> "sk").map(_.model) shouldBe Right("dall-e-2")
  }

  test("DALL-E without an OpenAI key (absent or empty) is unavailable, with the reason") {
    providerConfig(ImageProvider.OpenAIDalle3).left.map(_.contains("OPENAI_API_KEY")) shouldBe Left(true)
    // GPT Image, OpenAI's current image models, and a model chosen with SZORK_IMAGE_MODEL
    providerConfig(ImageProvider.OpenAIGptImage, "OPENAI_API_KEY" -> "sk").map(_.model) shouldBe Right(
      SceneImages.DefaultGptImageModel)
    SceneImages
      .providerConfig(ImageProvider.OpenAIGptImage, FakeReader(Map("OPENAI_API_KEY" -> "sk")), Some("gpt-image-2"))
      .map(_.model) shouldBe Right("gpt-image-2")
    ImageProvider.fromString("openai") shouldBe ImageProvider.OpenAIGptImage
    // GPT Image draws at the configured quality; other providers are not sent one
    SceneImages.options(SzorkConfig(imageProvider = ImageProvider.OpenAIGptImage)).quality shouldBe Some("low")
    SceneImages
      .options(SzorkConfig(imageProvider = ImageProvider.OpenAIGptImage, imageQuality = "medium"))
      .quality shouldBe Some("medium")
    SceneImages.options(SzorkConfig(imageProvider = ImageProvider.OpenAIDalle3)).quality shouldBe None
    providerConfig(ImageProvider.OpenAIDalle2, "OPENAI_API_KEY" -> " ").isLeft shouldBe true
  }

  test("HuggingFace takes the first non-empty of its key variables, and the model for the provider") {
    providerConfig(
      ImageProvider.HuggingFace,
      "HUGGINGFACE_API_KEY" -> "",
      "HF_API_KEY" -> "second",
      "HUGGINGFACE_TOKEN" -> "third") match {
      case Right(c: HuggingFaceConfig) =>
        (c.apiKey.reveal, c.model) shouldBe ("second", "runwayml/stable-diffusion-v1-5")
      case other => fail(s"unexpected $other")
    }
    providerConfig(ImageProvider.HuggingFaceSDXL, "HUGGINGFACE_TOKEN" -> "t").map(_.model) shouldBe
      Right("stabilityai/stable-diffusion-xl-base-1.0")
    providerConfig(ImageProvider.HuggingFace, "HUGGINGFACE_API_KEY" -> "", "HF_API_KEY" -> "").isLeft shouldBe true
  }

  test("local Stable Diffusion needs no key and reads its URL and optional key") {
    providerConfig(ImageProvider.LocalStableDiffusion) shouldBe Right(StableDiffusionConfig())
    providerConfig(ImageProvider.LocalStableDiffusion, "SD_URL" -> "http://gpu:7860", "SD_API_KEY" -> "k") match {
      case Right(c: StableDiffusionConfig) =>
        (c.baseUrl, c.apiKey.map(_.reveal)) shouldBe ("http://gpu:7860", Some("k"))
      case other => fail(s"unexpected $other")
    }
  }

  test("no provider, or images switched off, means no image configuration and no image capability") {
    val env = FakeReader(Map("OPENAI_API_KEY" -> "sk"))
    val none = SzorkConfig(imageProvider = ImageProvider.None)
    val off = SzorkConfig(imageGenerationEnabled = false, imageProvider = ImageProvider.OpenAIDalle3)
    val on = SzorkConfig(imageProvider = ImageProvider.OpenAIDalle3)
    SceneImages.config(none, env).isLeft shouldBe true
    SceneImages.config(off, env).isLeft shouldBe true
    Capabilities.from(none, env).image shouldBe false
    Capabilities.from(off, env).image shouldBe false
    Capabilities.from(on, env).image shouldBe true
    Capabilities.from(on, FakeReader(Map.empty)).image shouldBe false
    SceneImages.fromConfig(off, tracing = None, env) shouldBe None
    SceneImages.fromConfig(on, tracing = None, env) should not be empty
  }

  // --- the llm4s client and its tracing ---

  test("the llm4s client reports each image call to the Dungeon Master's tracing") {
    val tracing = new RecordingTracing
    // Nothing listens on port 1, so the call fails at once, and is still traced
    val config = StableDiffusionConfig(baseUrl = "http://127.0.0.1:1")
    val client = SceneImages.llm4sClient(config, Some(tracing)).fold(fail(_), identity)
    client shouldBe a[InstrumentedImageGenerationClient]
    client.generateImage("a cave", SceneImages.Options).isLeft shouldBe true
    tracing.events.collect { case e: TraceEvent.ImageGenerationCompleted => (e.provider, e.success) }.toList shouldBe
      List((Some("stable-diffusion"), false))
  }

  // --- the adapter, with the media cache in front ---

  test("generates through the llm4s client with Szork's options and returns the image data") {
    val llm4s = new FakeLlm4sImageClient(image)
    val client = new SceneImageClient(llm4s, "test/model")
    client.generateScene("a cave, pixel art", "pixel", None, None) shouldBe Right(b64("png:a cave, pixel art"))
    llm4s.sent.toList shouldBe List(("a cave, pixel art", SceneImages.Options))
  }

  test("a game's scene is generated once, then served from the media cache") {
    val llm4s = new FakeLlm4sImageClient(image)
    val client = new SceneImageClient(llm4s, "test/model")
    val game = IdGenerator.gameId()
    val first = client.generateScene("a hall", "pixel", Some(game), Some("hall"))
    val second = client.generateScene("a hall", "pixel", Some(game), Some("hall"))
    first shouldBe Right(b64("png:a hall"))
    second shouldBe first
    llm4s.calls.get shouldBe 1
    MediaCache.getCachedImage(game, "hall", "a hall", "pixel", "test/model") shouldBe Some(b64("png:a hall"))
  }

  test("a slow first picture that finishes after its update does not replace the new look") {
    val game = IdGenerator.gameId()
    val update = new SceneImageClient(new FakeLlm4sImageClient(image), "test/model")
    // The update is asked for, drawn and cached while the first picture is still being drawn
    val slow = new FakeLlm4sImageClient(prompt => {
      Thread.sleep(5)
      update.generateScene("a burnt hall", "pixel", Some(game), Some("hall"))
      Thread.sleep(5)
      image(prompt)
    })
    new SceneImageClient(slow, "test/model").generateScene("a hall", "pixel", Some(game), Some("hall"))
    MediaCache.latestImage(game, "hall", "pixel") shouldBe Some(b64("png:a burnt hall"))
  }

  test("a place that returns to an earlier look keeps it on the next visit, without drawing it again") {
    val game = IdGenerator.gameId()
    val llm4s = new FakeLlm4sImageClient(image)
    val client = new SceneImageClient(llm4s, "test/model")
    List("a hall", "a burnt hall", "a hall").foreach { look =>
      client.generateScene(look, "pixel", Some(game), Some("hall"))
      Thread.sleep(5)
    }
    MediaCache.latestImage(game, "hall", "pixel") shouldBe Some(b64("png:a hall"))
    llm4s.calls.get shouldBe 2
  }

  // --- a place asked for again while it is being drawn ---

  private val NewLook = "The cave mouth glows with firelight"

  /** An image client whose first picture of a place, and whose picture of its [[NewLook]], are held until let go. */
  private final class Easel(
    first: String => Either[LLMError, GeneratedImage] = image,
    newLook: String => Either[LLMError, GeneratedImage] = image) {
    val letFirstGo, letNewLookGo = new CountDownLatch(1)
    val llm4s = new FakeLlm4sImageClient(prompt =>
      if (prompt.contains(NewLook)) { letNewLookGo.await(); newLook(prompt) }
      else { letFirstGo.await(); first(prompt) })
  }

  /** A game at the cavern's entrance, whose pictures are drawn at `easel`. */
  private final class Visitor(easel: Easel) {
    private val gameId = IdGenerator.gameId()
    private val engine = new GameEngine(
      ScriptedDm(),
      sessionId = IdGenerator.sessionId(),
      artStyle = Some("pixel"),
      imageClient = Some(new SceneImageClient(easel.llm4s, "test/model")))
    engine.initialize().isRight shouldBe true
    private val entrance = engine.getCurrentScene.get

    /** The entrance's picture: the text the fake client "drew". */
    def picture(update: Option[String] = None): Option[String] =
      engine.generateSceneImage(entrance, Some(gameId), update).map {
        case MediaRef.Inline(data) => new String(Base64.getDecoder.decode(data))
        case stored => fail(s"not this game's own picture: $stored")
      }

    /** Asks for the picture on a thread of its own, and returns when that thread is waiting. */
    def ask(update: Option[String] = None): FutureTask[Option[String]] = {
      val asked = new FutureTask[Option[String]](() => picture(update))
      val thread = new Thread(asked)
      thread.setDaemon(true)
      thread.start()
      eventually(timeout(Span(20, Seconds)))(thread.getState shouldBe Thread.State.WAITING)
      asked
    }
  }

  private def got(asked: FutureTask[Option[String]]): Option[String] = asked.get(20, TimeUnit.SECONDS)

  test("a player who comes back while a place is being drawn waits for that picture") {
    val easel = new Easel()
    val visitor = new Visitor(easel)
    val arrived = visitor.ask()
    val cameBack = visitor.ask()
    easel.letFirstGo.countDown()

    got(arrived).get should include("Cavern Entrance")
    got(cameBack) shouldBe got(arrived)
    easel.llm4s.calls.get shouldBe 1
  }

  test("a new look asked for while a place is being drawn is drawn too, and is what a player who comes back sees") {
    val easel = new Easel()
    val visitor = new Visitor(easel)
    val arrived = visitor.ask()
    val changed = visitor.ask(Some(NewLook))
    val cameBack = visitor.ask()
    easel.letNewLookGo.countDown()

    got(changed).get should include(NewLook)
    got(cameBack) shouldBe got(changed)
    easel.letFirstGo.countDown()
    got(arrived).get should not include NewLook
    easel.llm4s.calls.get shouldBe 2
    visitor.picture() shouldBe got(changed)
  }

  test("a player who waited for a new look that could not be drawn sees the picture made before it") {
    val easel = new Easel(newLook = _ => Left(InvalidPromptError("no")))
    val visitor = new Visitor(easel)
    val arrived = visitor.ask()
    val changed = visitor.ask(Some(NewLook))
    val cameBack = visitor.ask()
    easel.letFirstGo.countDown()
    got(arrived).get should include("Cavern Entrance")
    easel.letNewLookGo.countDown()

    got(changed) shouldBe None
    got(cameBack) shouldBe got(arrived)
    easel.llm4s.calls.get shouldBe 2
  }

  test("a first picture that could not be drawn leaves the new look to wait for") {
    val easel = new Easel(first = _ => Left(InvalidPromptError("no")))
    val visitor = new Visitor(easel)
    val arrived = visitor.ask()
    val changed = visitor.ask(Some(NewLook))
    easel.letFirstGo.countDown()
    got(arrived) shouldBe None
    val cameBack = visitor.ask()
    easel.letNewLookGo.countDown()

    got(changed).get should include(NewLook)
    got(cameBack) shouldBe got(changed)
    easel.llm4s.calls.get shouldBe 2
  }

  test("a picture that could not be drawn is drawn again on the next visit, not for the player who was waiting") {
    val failures = List[() => Either[LLMError, GeneratedImage]](
      () => Left(ImageRateLimitError("slow down")),
      () => throw new IllegalStateException("broken"))
    failures.foreach { failure =>
      val asked = new AtomicInteger()
      val easel = new Easel(first = prompt => if (asked.incrementAndGet() == 1) failure() else image(prompt))
      val visitor = new Visitor(easel)
      val arrived = visitor.ask()
      val cameBack = visitor.ask()
      easel.letFirstGo.countDown()

      Try(got(arrived)).toOption.flatten shouldBe None
      got(cameBack) shouldBe None
      easel.llm4s.calls.get shouldBe 1
      visitor.picture().get should include("Cavern Entrance")
      easel.llm4s.calls.get shouldBe 2
    }
  }

  test("another provider or model does not reuse a cached image") {
    val game = IdGenerator.gameId()
    val first = new FakeLlm4sImageClient(image)
    val second = new FakeLlm4sImageClient(image)
    new SceneImageClient(first, "a/one").generateScene("a hall", "pixel", Some(game), Some("hall"))
    new SceneImageClient(second, "b/two").generateScene("a hall", "pixel", Some(game), Some("hall"))
    second.calls.get shouldBe 1
  }

  test("without a game and location nothing is cached") {
    val llm4s = new FakeLlm4sImageClient(image)
    val client = new SceneImageClient(llm4s, "test/model")
    client.generateScene("a hall", "pixel", None, Some("hall"))
    client.generateScene("a hall", "pixel", None, Some("hall"))
    llm4s.calls.get shouldBe 2
  }

  test("llm4s errors become image errors, retryable only when llm4s says so, and are not cached") {
    val game = IdGenerator.gameId()
    val rateLimited = new SceneImageClient(new FakeLlm4sImageClient(_ => Left(ImageRateLimitError("slow down"))), "t/m")
    val refused = new SceneImageClient(new FakeLlm4sImageClient(_ => Left(InvalidPromptError("no"))), "t/m")
    rateLimited.generateScene("a hall", "pixel", Some(game), Some("hall")) match {
      case Left(e: ImageGenerationError) =>
        e.retryable shouldBe true
        e.message should include("slow down")
      case other => fail(s"unexpected $other")
    }
    refused.generateScene("a hall", "pixel", Some(game), Some("hall")) match {
      case Left(e: ImageGenerationError) => e.retryable shouldBe false
      case other => fail(s"unexpected $other")
    }
    MediaCache.getCachedImage(game, "hall", "a hall", "pixel", "t/m") shouldBe None
  }
}
