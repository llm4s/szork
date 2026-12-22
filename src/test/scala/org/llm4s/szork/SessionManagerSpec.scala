package org.llm4s.szork

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import scala.concurrent.ExecutionContext
import org.llm4s.szork.api.{GameSession, SessionFeatures, SessionManager}
import org.llm4s.szork.game.GameEngine
import org.llm4s.szork.stubs.ScriptedDm

class SessionManagerSpec extends AnyFunSuite with Matchers {

  private val features = SessionFeatures(tts = false, stt = false, image = false, music = false)

  private def session(id: String, gameId: String): GameSession =
    new GameSession(id, gameId, GameEngine.create(ScriptedDm(), id), None, None, features, ExecutionContext.parasitic)

  test("a game has one session: registering a second joins the first") {
    val manager = new SessionManager()
    val first = session("s1", "game-1")
    manager.registerOrJoin(first)(identity) shouldBe Some(first)
    manager.registerOrJoin(session("s2", "game-1"))(identity) shouldBe Some(first)
    manager.getSession("s2") shouldBe None
    manager.sessionForGame("game-1") shouldBe Some(first)
  }

  test("removing a game's session frees the game, and ends the session") {
    val manager = new SessionManager()
    val s = session("s1", "game-1")
    manager.createSession(s) shouldBe true
    s.ended shouldBe false
    manager.removeGame("game-1") shouldBe Some(s)
    s.ended shouldBe true
    manager.getSession("s1") shouldBe None
    manager.joinGame("game-1")(identity) shouldBe None
  }

  test("a game being deleted gets no session until every deletion of it is over") {
    val manager = new SessionManager()
    val s = session("s1", "game-1")
    manager.createSession(s)
    def load() = manager.registerOrJoin(session("s2", "game-1"))(_.id)

    manager.beginDeletion("game-1") shouldBe Some(s)
    s.ended shouldBe true
    manager.beginDeletion("game-1") shouldBe None
    load() shouldBe None
    manager.endDeletion("game-1")
    manager.isBeingDeleted("game-1") shouldBe true
    load() shouldBe None
    manager.count shouldBe 0
    manager.endDeletion("game-1")
    manager.isBeingDeleted("game-1") shouldBe false
    load() shouldBe Some("s2")
  }

  test("a new session whose session or game id is taken is refused, and the first is kept") {
    val manager = new SessionManager()
    val first = session("s1", "game-1")
    manager.createSession(first) shouldBe true
    manager.createSession(session("s2", "game-1")) shouldBe false
    manager.createSession(session("s1", "game-2")) shouldBe false
    manager.sessionForGame("game-1") shouldBe Some(first)
    manager.getSession("s1") shouldBe Some(first)
    manager.sessionForGame("game-2") shouldBe None
    manager.count shouldBe 1
  }

  test("expiry removes idle sessions not in use, and their games") {
    val manager = new SessionManager()
    val idle = session("idle", "game-1")
    val connected = session("connected", "game-2")
    manager.createSession(idle)
    manager.createSession(connected)
    val later = System.currentTimeMillis() + 60000
    manager.expireIdle(later, 1000, _ == "connected") shouldBe List("idle")
    idle.ended shouldBe true
    manager.getSession("idle") shouldBe None
    manager.sessionForGame("game-1") shouldBe None
    manager.getSession("connected") shouldBe Some(connected)
  }

  test("a session being attached cannot expire until the attachment is done") {
    val manager = new SessionManager()
    val s = session("s1", "game-1")
    manager.createSession(s)
    val later = System.currentTimeMillis() + 60000
    @volatile var expired: List[String] = Nil
    val expiry = new Thread(() => expired = manager.expireIdle(later, 1000, _ => false))
    manager.withSession("s1") { _ =>
      expiry.start()
      Thread.sleep(200)
      expiry.isAlive shouldBe true // waiting for the attachment
    }
    expiry.join(5000)
    expired shouldBe List("s1") // still idle by `later`: expiry ran after, not during
  }
}
