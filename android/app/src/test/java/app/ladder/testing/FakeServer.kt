package app.ladder.testing

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** 一筆收到的請求：方法、路徑（含 query）、header（小寫鍵）、body。 */
class Recorded(val method: String, val path: String, val headers: Map<String, String>, val body: String)

class Reply(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap()) {
  constructor(status: Int, text: String, headers: Map<String, String> = mapOf("Content-Type" to "application/json")) :
    this(status, text.toByteArray(Charsets.UTF_8), headers)
}

/** 本機 HTTP 假伺服器；[handler] 看請求回應答。[origin] 給白名單用。 */
class FakeServer(private val handler: (Recorded) -> Reply) : AutoCloseable {
  val requests = CopyOnWriteArrayList<Recorded>()
  private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

  init {
    server.createContext("/") { ex ->
      val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }
      val rec = Recorded(ex.requestMethod, ex.requestURI.toString(), headers, ex.requestBody.readBytes().toString(Charsets.UTF_8))
      requests += rec
      val reply = try {
        handler(rec)
      } catch (e: Throwable) {
        Reply(599, "handler crashed: $e")
      }
      reply.headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
      ex.sendResponseHeaders(reply.status, if (reply.body.isEmpty()) -1 else reply.body.size.toLong())
      if (reply.body.isNotEmpty()) ex.responseBody.use { it.write(reply.body) }
      ex.close()
    }
    server.start()
  }

  val origin: String get() = "http://127.0.0.1:${server.address.port}"

  fun count(pathPrefix: String) = requests.count { it.path.startsWith(pathPrefix) }

  override fun close() = server.stop(0)
}
