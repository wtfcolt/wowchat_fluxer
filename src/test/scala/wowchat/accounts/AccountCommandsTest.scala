package wowchat.accounts

import java.nio.file.{Files, Path}
import java.util.Collections
import java.util.concurrent.{AbstractExecutorService, TimeUnit}

import org.junit.Assert._
import org.junit.rules.TemporaryFolder
import org.junit.{Before, Rule, Test}
import wowchat.chat.{ChatChannel, ChatUser}
import wowchat.fluxer.FluxerTestSupport.captureLogs

import scala.annotation.meta.getter
import scala.collection.mutable

class AccountCommandsTest {

  @(Rule @getter)
  val folder = new TemporaryFolder

  private val channel = ChatChannel("100", "general")
  private val bob = ChatUser("7", "Bob", Set("11"))

  private val created = mutable.ArrayBuffer.empty[(String, String)]
  private val direct = mutable.ArrayBuffer.empty[(String, String)]
  private val replies = mutable.ArrayBuffer.empty[String]
  private var result: CreateAccountResult = CreateAccountResult.Created
  // One entry per DM attempt; successful once used up.
  private val directResults = mutable.Queue.empty[Either[String, Unit]]
  private var file: Path = _

  // Runs tasks immediately.
  private val directExecutor = new AbstractExecutorService {
    override def execute(r: Runnable): Unit = r.run()
    override def shutdown(): Unit = ()
    override def shutdownNow(): java.util.List[Runnable] = Collections.emptyList()
    override def isShutdown: Boolean = false
    override def isTerminated: Boolean = false
    override def awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
  }

  @Before
  def setUp(): Unit = file = folder.getRoot.toPath.resolve("accounts.json")

  private def commands(config: AccountsConfig = AccountsConfig("http://soap.invalid/", "u", "p")) = {
    new AccountCommands(config, new AccountServer {
      override def createAccount(name: String, password: String): CreateAccountResult = {
        created += name -> password
        result
      }
    }, new AccountRegistry(file), (user, message) => {
      direct += user -> message
      if (directResults.isEmpty) Right(()) else directResults.dequeue()
    }, (_, message) => replies += message, directExecutor)
  }

  @Test
  def createsAnAccountAndSendsTheLoginOnlyByDirectMessage(): Unit = {
    val (_, logs) = captureLogs {
      assertTrue(commands(AccountsConfig("http://soap.invalid/", "u", "p", realmlist = Some("logon.invalid")))
        .handle(channel, bob, "!Register Bob01"))
    }
    val (name, password) = created.head
    assertEquals("BOB01", name)
    assertTrue(password.matches("[A-Z2-9]{14}"))
    assertEquals(Seq("7", "7"), direct.map(_._1))
    assertTrue(Seq("BOB01", password, "logon.invalid").forall(direct.last._2.contains(_)))
    assertEquals(Seq("Your account is ready. I sent you the login in a direct message."), replies)
    assertFalse((replies ++ logs :+ new String(Files.readAllBytes(file), "UTF-8")).exists(_.contains(password)))
  }

  @Test
  def otherMessagesAreNotHandled(): Unit = {
    Seq("", "hello", "!registers Bob", "!other", "register Bob").foreach(m => assertFalse(m, commands().handle(channel, bob, m)))
    assertTrue(replies.isEmpty)
  }

  @Test
  def badNamesGetTheUsage(): Unit = {
    val bad = Seq("!register", "!register ab", "!register abcdefghijklmnopq", "!register bob mypassword", "!register b;ob", "!register jos\u00e9")
    bad.foreach(m => assertTrue(commands().handle(channel, bob, m)))
    assertEquals(bad.map(_ => AccountCommands.Usage), replies)
    assertTrue(created.isEmpty)
  }

  @Test
  def rolesAreChecked(): Unit = {
    val restricted = commands(AccountsConfig("http://soap.invalid/", "u", "p", allowedRoles = Set("11", "12")))
    restricted.handle(channel, ChatUser("8", "Eve", Set("99")), "!register Eve")
    assertTrue(created.isEmpty && direct.isEmpty)
    restricted.handle(channel, bob, "!register Bob")
    assertEquals(1, created.size)
  }

  @Test
  def accountLimitSurvivesARestartAndIsPerUser(): Unit = {
    commands().handle(channel, bob, "!register Bob")
    commands().handle(channel, bob, "!register Bob2")
    assertEquals(Seq("BOB"), created.map(_._1))
    assertTrue(replies.last.startsWith("You have already created an account."))
    commands().handle(channel, ChatUser("8", "Eve"), "!register Eve")
    assertEquals(Seq("BOB", "EVE"), created.map(_._1))
  }

  @Test
  def noAccountIsCreatedWhenDirectMessagesDoNotArrive(): Unit = {
    directResults += Left("HTTP 400 CANNOT_SEND_MESSAGES_TO_USER")
    commands().handle(channel, bob, "!register Bob")
    assertTrue(created.isEmpty)
    assertTrue(replies.last.contains("no account was created"))
  }

  @Test
  def lostLoginIsReported(): Unit = {
    directResults += Right(()) += Left("HTTP 500")
    commands().handle(channel, bob, "!register Bob")
    assertTrue(replies.last.contains("could not send you the login"))
  }

  @Test
  def failuresDoNotCountTowardsTheLimit(): Unit = {
    Seq(CreateAccountResult.NameTaken, CreateAccountResult.Failed("x"), CreateAccountResult.Unknown("x")).foreach(r => {
      result = r
      commands().handle(channel, bob, "!register Bob")
    })
    assertEquals(3, created.size)
    assertEquals(3, direct.size) // only the "Creating..." messages
    result = CreateAccountResult.Created
    commands().handle(channel, bob, "!register Bob")
    assertEquals(4, created.size)
  }

  @Test
  def damagedRegistryStopsRegistration(): Unit = {
    Files.write(file, "not json".getBytes)
    commands().handle(channel, bob, "!register Bob")
    assertTrue(created.isEmpty)
    assertTrue(replies.last.startsWith("Something went wrong"))
  }
}
