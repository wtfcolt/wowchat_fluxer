package wowchat.accounts

import java.io.IOException
import java.net.{ConnectException, HttpRetryException, InetSocketAddress}

import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}
import org.junit.Assert._
import org.junit.Test
import wowchat.fluxer.FluxerTestSupport.response
import wowchat.fluxer.{FakeHttp, HttpResponse, UrlConnectionHttpTransport}

class SoapAccountServerTest {

  private val config = AccountsConfig("http://127.0.0.1:7878/", "soapuser", "soappass")

  private def fault(text: String): HttpResponse = response(500,
    s"""<?xml version="1.0" encoding="UTF-8"?><SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/"><SOAP-ENV:Body>
       |<SOAP-ENV:Fault><faultcode>SOAP-ENV:Client</faultcode><faultstring>$text</faultstring></SOAP-ENV:Fault>
       |</SOAP-ENV:Body></SOAP-ENV:Envelope>""".stripMargin)

  private def create(http: FakeHttp) = new SoapAccountServer(config, http).createAccount("BOB", "SECRET")

  @Test
  def sendsTheCommandWithBasicAuth(): Unit = {
    val http = FakeHttp.sequence(response(200))
    assertEquals(CreateAccountResult.Created, create(http))
    val request = http.requests.head
    assertEquals("http://127.0.0.1:7878/", request.url)
    assertEquals(Some("Basic c29hcHVzZXI6c29hcHBhc3M="), request.header("Authorization"))
    assertTrue(request.body.get.contains("xmlns:ns1=\"urn:AC\""))
    assertTrue(request.body.get.contains("<command>account create BOB SECRET</command>"))
  }

  @Test
  def faultsAreInterpreted(): Unit = {
    assertEquals(CreateAccountResult.NameTaken, create(FakeHttp.sequence(fault("Account with this name already exist!&#xD;"))))
    assertEquals(CreateAccountResult.Failed("the server answered: No [REDACTED]"), create(FakeHttp.sequence(fault("No SECRET"))))
    assertEquals(CreateAccountResult.Failed("the server answered HTTP 502"), create(FakeHttp.sequence(response(502, "oops"))))
  }

  @Test
  def connectionProblems(): Unit = {
    def failing(e: IOException) = new FakeHttp(_ => throw e)
    assertTrue(create(failing(new ConnectException("refused"))).isInstanceOf[CreateAccountResult.Failed])
    assertTrue(create(failing(new HttpRetryException("streaming", 401))).toString.contains("401"))
    val broken = failing(new IOException("reset"))
    assertTrue(create(broken).isInstanceOf[CreateAccountResult.Unknown])
    assertEquals(1, broken.requests.size) // never retried
  }

  @Test(expected = classOf[IllegalArgumentException])
  def commandInjectionIsRefused(): Unit = {
    new SoapAccountServer(config, FakeHttp.sequence(response(200))).createAccount("BOB", "x y")
  }

  // The real HTTP client against a real 401, which it reports as an exception.
  @Test
  def rejectedLoginOverHttp(): Unit = {
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", new HttpHandler {
      override def handle(exchange: HttpExchange): Unit = {
        exchange.sendResponseHeaders(401, -1)
        exchange.close()
      }
    })
    server.start()
    try {
      val url = s"http://127.0.0.1:${server.getAddress.getPort}/"
      val result = new SoapAccountServer(config.copy(soapUrl = url), new UrlConnectionHttpTransport).createAccount("BOB", "SECRET")
      assertTrue(result.toString, result.isInstanceOf[CreateAccountResult.Failed] && result.toString.contains("401"))
    } finally {
      server.stop(0)
    }
  }
}
