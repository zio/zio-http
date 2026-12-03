//> using scala 2.13.18
//> using dep "dev.zio::zio-http:3.12.0"

package example.largefiles

import java.nio.file.{Path, Paths}

/**
 * Upload and Download Large Files with Streaming — Stream Each File Part to
 * Disk
 *
 * The upload directory and the file name check shared by the examples of this
 * guide. It has no `main`.
 */
object Uploads {
  val uploadDir: Path = Paths.get("uploads")

  private val SafeName = "[A-Za-z0-9][A-Za-z0-9._-]*".r

  def safeName(name: String): Option[String] =
    name match {
      case SafeName() => Some(name)
      case _          => None
    }
}
