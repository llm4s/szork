package org.llm4s.szork.media

import java.nio.file.{Files, LinkOption, Path}
import scala.util.Using

object Directories {

  /** Deletes a file, or a directory with all that is in it. A link is deleted, not what it leads to. */
  def deleteRecursively(path: Path): Unit = {
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
      Using.resource(Files.newDirectoryStream(path))(_.forEach(deleteRecursively))
    Files.deleteIfExists(path)
  }
}
