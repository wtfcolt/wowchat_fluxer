package wowchat.accounts

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}

import com.fasterxml.jackson.databind.node.{ArrayNode, ObjectNode}
import wowchat.fluxer.Json
import wowchat.fluxer.Json._

// Remembers which accounts each Fluxer user created, as {"<user id>": ["NAME", ...]}.
// The file is read on every call, so staff can edit it while the bot runs. Not thread safe.
class AccountRegistry(file: Path) {

  // Throws if the file exists but is not valid, rather than forgetting who already has an account.
  private def load(): ObjectNode = {
    if (Files.exists(file)) {
      Json.mapper.readTree(Files.readAllBytes(file)) match {
        case node: ObjectNode => node
        case _ => throw new IllegalStateException(s"$file is not a JSON object")
      }
    } else {
      Json.obj()
    }
  }

  def accountsOf(userId: String): Seq[String] = load().arr(userId).map(_.asText)

  def add(userId: String, accountName: String): Unit = {
    val root = load()
    (root.get(userId) match {
      case accounts: ArrayNode => accounts
      case _ => root.putArray(userId)
    }).add(accountName)

    // Replace the file in one step, so a crash cannot leave half of it behind.
    val target = file.toAbsolutePath
    val temp = target.resolveSibling(target.getFileName + ".tmp")
    Files.write(temp, Json.write(root).getBytes(StandardCharsets.UTF_8))
    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
  }
}
