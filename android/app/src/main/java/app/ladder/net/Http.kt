package app.ladder.net

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class HttpResponse(val status: Int, val body: ByteArray, private val headers: Map<String?, List<String>>) {
  val text: String get() = body.toString(Charsets.UTF_8)
  val ok: Boolean get() = status in 200..299
  fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/** 網址不在白名單：程式碼或伺服器回應想把我們帶去別的主機。 */
class HostNotAllowedException(val origin: String) : IOException("不允許連線到 $origin")

class HttpStatusException(val status: Int) : IOException("HTTP $status")

/**
 * 同步的 HTTP，不能在主執行緒呼叫。只連 [allowed] 裡的來源（`scheme://host[:port]`），轉址也逐跳檢查，
 * 所以 [HttpURLConnection] 的自動轉址一律關掉（它不會檢查目標主機）。
 */
class Http(
  private val allowed: Set<String>,
  private val timeoutMs: Int = 20_000,
  private val userAgent: String = "ladder-0050",
) {
  fun send(
    method: String,
    url: String,
    headers: Map<String, String> = emptyMap(),
    body: ByteArray? = null,
    maxRedirects: Int = 0,
    maxBytes: Int = 4 * 1024 * 1024,
  ): HttpResponse {
    val conn = connect(url, method, headers, body, maxRedirects)
    try {
      val status = conn.responseCode
      val stream: InputStream? = if (status >= 400) conn.errorStream else conn.inputStream
      val bytes = stream?.use { readLimited(it, maxBytes) } ?: ByteArray(0)
      return HttpResponse(status, bytes, conn.headerFields)
    } finally {
      conn.disconnect()
    }
  }

  /** GET 串流寫進 [out]，回傳位元組數；狀態碼不是 2xx 丟 [HttpStatusException]。寫一半的檔由呼叫端清掉。 */
  fun download(url: String, out: File, headers: Map<String, String> = emptyMap(), maxRedirects: Int = 5, onProgress: (Long) -> Unit = {}): Long {
    val conn = connect(url, "GET", headers, null, maxRedirects)
    try {
      val status = conn.responseCode
      if (status !in 200..299) throw HttpStatusException(status)
      var total = 0L
      conn.inputStream.use { input ->
        out.outputStream().use { o ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val n = input.read(buf)
            if (n < 0) break
            o.write(buf, 0, n)
            total += n
            onProgress(total)
          }
        }
      }
      return total
    } finally {
      conn.disconnect()
    }
  }

  private fun connect(url: String, method: String, headers: Map<String, String>, body: ByteArray?, maxRedirects: Int): HttpURLConnection {
    var target = URL(url)
    repeat(maxRedirects + 1) {
      val origin = originOf(target)
      if (origin !in allowed) throw HostNotAllowedException(origin)
      val conn = open(target, method, headers, body)
      val status = conn.responseCode
      val loc = conn.getHeaderField("Location")
      if (status !in 300..399 || status == 304 || loc == null || maxRedirects == 0) return conn
      conn.disconnect()
      target = URL(target, loc)
    }
    throw IOException("轉址太多次")
  }

  private fun open(u: URL, method: String, headers: Map<String, String>, body: ByteArray?): HttpURLConnection =
    (u.openConnection() as HttpURLConnection).apply {
      requestMethod = method
      instanceFollowRedirects = false
      connectTimeout = timeoutMs
      readTimeout = timeoutMs
      setRequestProperty("User-Agent", userAgent)
      headers.forEach { (k, v) -> setRequestProperty(k, v) }
      if (body != null) {
        doOutput = true
        setFixedLengthStreamingMode(body.size)
        outputStream.use { it.write(body) }
      }
    }

  // InputStream.readNBytes 要 API 33，minSdk 是 29。
  private fun readLimited(input: InputStream, max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
      val n = input.read(buf)
      if (n < 0) break
      out.write(buf, 0, n)
      if (out.size() > max) throw IOException("回應超過 $max 位元組")
    }
    return out.toByteArray()
  }

  companion object {
    fun originOf(u: URL): String {
      val port = if (u.port == -1 || u.port == u.defaultPort) "" else ":${u.port}"
      return "${u.protocol.lowercase()}://${u.host.lowercase()}$port"
    }
  }
}
