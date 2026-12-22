package wowchat.accounts

import java.security.SecureRandom
import java.util.concurrent.{ExecutorService, Executors, ThreadFactory}

import com.typesafe.scalalogging.StrictLogging
import wowchat.chat.{ChatChannel, ChatUser}

import scala.util.Try

object AccountCommands {

  val Usage = "Usage: `!register <account name>`. The name must be 3 to 16 letters or numbers. " +
    "I will make a password and send it to you in a direct message."

  private val ValidName = "[A-Za-z0-9]{3,16}"

  // The server ignores case and allows 16 characters. Look-alikes (0/O, 1/I/L) are left out.
  private val PasswordCharacters = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
  private val PasswordLength = 14
  private val random = new SecureRandom

  private[accounts] def newPassword(): String = {
    Seq.fill(PasswordLength)(PasswordCharacters(random.nextInt(PasswordCharacters.length))).mkString
  }

  private def newExecutor(): ExecutorService = Executors.newSingleThreadExecutor(new ThreadFactory {
    override def newThread(r: Runnable): Thread = {
      val thread = new Thread(r, "wowchat-accounts")
      thread.setDaemon(true)
      thread
    }
  })
}

// The !register command: creates a game account for the person who typed it and sends them the login by DM.
//  sendDirect: sends a DM and waits for the result. Left is a reason that is safe to log.
//  reply: posts in the channel the command came from. Never given a password.
// Requests run one at a time on their own thread, so a slow server does not hold up chat and nobody can get
// past the account limit by sending the command twice.
class AccountCommands(config: AccountsConfig,
                      server: AccountServer,
                      registry: AccountRegistry,
                      sendDirect: (String, String) => Either[String, Unit],
                      reply: (ChatChannel, String) => Unit,
                      executor: ExecutorService = AccountCommands.newExecutor()) extends StrictLogging {

  import AccountCommands._

  // Returns whether the message was a command, in which case it must not be sent to WoW.
  def handle(channel: ChatChannel, author: ChatUser, message: String): Boolean = {
    val words = message.trim.split("\\s+")
    if (!words.head.equalsIgnoreCase("!register")) {
      return false
    }

    if (config.allowedRoles.nonEmpty && config.allowedRoles.intersect(author.roleIds).isEmpty) {
      reply(channel, "You do not have a role that can create accounts.")
    } else if (words.length != 2 || !words(1).matches(ValidName)) {
      reply(channel, Usage)
    } else {
      executor.execute(new Runnable {
        override def run(): Unit = {
          Try(register(channel, author, words(1).toUpperCase)).failed.foreach(e => {
            logger.error(s"!register from Fluxer user ${author.id} failed", e)
            reply(channel, "Something went wrong while creating the account. Please tell the server staff.")
          })
        }
      })
    }
    true
  }

  def shutdown(): Unit = executor.shutdown()

  private def register(channel: ChatChannel, author: ChatUser, name: String): Unit = {
    if (registry.accountsOf(author.id).size >= config.maxPerUser) {
      reply(channel, s"You have already created ${if (config.maxPerUser == 1) "an account" else s"${config.maxPerUser} accounts"}. " +
        "Ask the server staff if you need help with it.")
      return
    }

    // Find out whether DMs reach this person before creating an account nobody could log in to.
    sendDirect(author.id, s"Creating your account $name...") match {
      case Left(reason) =>
        logger.warn(s"!register: cannot DM Fluxer user ${author.id}: $reason")
        reply(channel, "I could not send you a direct message, so no account was created. Allow direct messages from me and try again.")
        return
      case Right(_) =>
    }

    val password = newPassword()
    server.createAccount(name, password) match {
      case CreateAccountResult.Created =>
        logger.info(s"Created game account $name for Fluxer user ${author.id}")
        // Still send the login if the record cannot be written.
        Try(registry.add(author.id, name)).failed.foreach(e => logger.error(s"Could not record account $name of Fluxer user ${author.id}", e))
        val realmlist = config.realmlist.fold("")(r => s"\nRealmlist: `set realmlist $r`")
        sendDirect(author.id, s"Your account is ready.\nAccount name: `$name`\nPassword: `$password`$realmlist\n" +
          "Keep this message private.") match {
          case Right(_) => reply(channel, "Your account is ready. I sent you the login in a direct message.")
          case Left(reason) =>
            logger.error(s"Created account $name but could not DM its login to Fluxer user ${author.id}: $reason")
            reply(channel, s"The account $name was created, but I could not send you the login. Ask the server staff to set a new password.")
        }

      case CreateAccountResult.NameTaken =>
        reply(channel, s"The account name $name is already taken. Try another one.")

      case CreateAccountResult.Failed(reason) =>
        logger.error(s"Could not create account $name: $reason")
        reply(channel, "The game server could not create the account. Please try again later.")

      case CreateAccountResult.Unknown(reason) =>
        logger.error(s"No answer to creating account $name for Fluxer user ${author.id}, it may exist: $reason")
        reply(channel, s"The game server did not answer. Try again later, and tell the server staff if $name is then taken.")
    }
  }
}
