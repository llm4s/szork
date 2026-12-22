package org.llm4s.szork

import java.nio.file.{Files, LinkOption}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.llm4s.szork.media.Directories.deleteRecursively

class DirectoriesSpec extends AnyFunSuite with Matchers {

  test("a directory is deleted with all that is in it, but not what links in it, or a link itself, lead to") {
    val outside = Files.createTempDirectory("szork-outside")
    val kept = Files.writeString(outside.resolve("precious.txt"), "keep me")
    val dir = Files.createTempDirectory("szork-delete")
    Files.writeString(Files.createDirectories(dir.resolve("a/b")).resolve("file.txt"), "")
    Files.createSymbolicLink(dir.resolve("a/linked"), outside)
    val link = Files.createSymbolicLink(dir.resolveSibling(s"${dir.getFileName}-link"), outside)

    Seq(dir, link).foreach(deleteRecursively)
    Files.exists(dir) shouldBe false
    Files.exists(link, LinkOption.NOFOLLOW_LINKS) shouldBe false
    Files.readString(kept) shouldBe "keep me"

    deleteRecursively(outside)
    Files.exists(outside) shouldBe false
    deleteRecursively(outside) // already gone: nothing to do
  }
}
