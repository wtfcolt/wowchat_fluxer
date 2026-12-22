package wowchat.accounts

import java.io.{IOException, StringReader}
import java.net.{ConnectException, HttpRetryException, UnknownHostException}
import java.nio.charset.StandardCharsets
import java.util.Base64

import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource
import wowchat.fluxer.{HttpRequest, HttpTransport}

import scala.util.Try

sealed trait CreateAccountResult
object CreateAccountResult {
  case object Created extends CreateAccountResult
  case object NameTaken extends CreateAccountResult
  // The account was not created.
  case class Failed(reason: String) extends CreateAccountResult
  // The connection broke after the command was sent, so the account may or may not exist.
  case class Unknown(reason: String) extends CreateAccountResult
}

trait AccountServer {
  // Blocks until the server answers.
  def createAccount(name: String, password: String): CreateAccountResult
}

// Runs "account create" through AzerothCore's SOAP interface (worldserver.conf: SOAP.Enabled, SOAP.IP, SOAP.Port).
// The server requires an account with administrator security and answers 200 with the command output, or a
// SOAP fault (HTTP 500) whose faultstring is the command's error text.
class SoapAccountServer(config: AccountsConfig, http: HttpTransport) extends AccountServer {

  import CreateAccountResult._

  override def createAccount(name: String, password: String): CreateAccountResult = {
    // The command is split at spaces by the server, so nothing but plain letters and digits may get into it.
    require(name.matches("[A-Za-z0-9]+") && password.matches("[A-Za-z0-9]+"), "unsafe account name or password")

    val credentials = Base64.getEncoder.encodeToString(
      s"${config.soapUser}:${config.soapPassword}".getBytes(StandardCharsets.UTF_8))
    val request = HttpRequest("POST", config.soapUrl, Seq(
      "Authorization" -> s"Basic $credentials",
      "Content-Type" -> "text/xml; charset=utf-8",
      "SOAPAction" -> "\"\""
    ), Some(envelope(s"account create $name $password")))

    // Never retried: a second attempt could report the name as taken by our own first attempt.
    try {
      val response = http.execute(request)
      response.status match {
        case 200 => Created
        case 401 => badLogin
        case 403 => Failed("the SOAP account is not an administrator on the server (HTTP 403)")
        case status =>
          faultString(response.body) match {
            case Some(fault) if fault.toLowerCase.contains("already exist") => NameTaken
            case Some(fault) => Failed(s"the server answered: ${fault.replace(password, "[REDACTED]")}")
            case None => Failed(s"the server answered HTTP $status")
          }
      }
    } catch {
      // HttpURLConnection reports a 401 this way when the request had a body.
      case e: HttpRetryException if e.responseCode == 401 => badLogin
      case e@(_: ConnectException | _: UnknownHostException) => Failed(s"cannot connect to the SOAP interface (${e.getMessage})")
      case e: IOException => Unknown(s"${e.getClass.getSimpleName}: ${e.getMessage}")
    }
  }

  private def badLogin = Failed("the server rejected accounts.soap_user / accounts.soap_password (HTTP 401)")

  private def envelope(command: String): String = {
    s"""<?xml version="1.0" encoding="utf-8"?>
       |<SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/" xmlns:ns1="urn:AC">
       |<SOAP-ENV:Body><ns1:executeCommand><command>$command</command></ns1:executeCommand></SOAP-ENV:Body>
       |</SOAP-ENV:Envelope>""".stripMargin
  }

  private def faultString(body: String): Option[String] = Try {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    val nodes = factory.newDocumentBuilder().parse(new InputSource(new StringReader(body))).getElementsByTagName("faultstring")
    nodes.item(0).getTextContent.trim
  }.toOption.filter(_.nonEmpty)
}
