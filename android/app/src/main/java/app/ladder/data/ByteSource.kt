package app.ladder.data

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** 可隨機讀取的位元組來源：本機檔或支援 Range 的 HTTP 網址。 */
interface ByteSource {
  fun size(): Long

  /** 一定回傳剛好 [length] 個位元組；來源不夠長就丟 [IOException]。 */
  fun read(offset: Long, length: Int): ByteArray
}

class FileByteSource(private val file: File) : ByteSource {
  override fun size(): Long = file.length()

  override fun read(offset: Long, length: Int): ByteArray {
    require(offset >= 0 && length >= 0) { "offset=$offset length=$length" }
    RandomAccessFile(file, "r").use { f ->
      f.seek(offset)
      val out = ByteArray(length)
      f.readFully(out)
      return out
    }
  }
}

class HttpRangeSource(private val url: String) : ByteSource {
  private val size: Long by lazy { headContentLength() }

  override fun size(): Long = size

  override fun read(offset: Long, length: Int): ByteArray {
    require(offset >= 0 && length > 0) { "offset=$offset length=$length" }
    val conn = open("GET")
    try {
      conn.setRequestProperty("Range", "bytes=$offset-${offset + length - 1}")
      val status = conn.responseCode
      // 200 代表伺服器忽略 Range、正在送整檔；那會默默抓下 18 MB 以上，所以直接拒絕。
      if (status != 206) throw IOException("Range 請求應回 206，實際 $status")
      val out = ByteArray(length)
      conn.inputStream.use { input ->
        var got = 0
        while (got < length) {
          val n = input.read(out, got, length - got)
          if (n < 0) throw IOException("Range 回應提早結束：$got / $length")
          got += n
        }
      }
      return out
    } finally {
      conn.disconnect()
    }
  }

  private fun headContentLength(): Long {
    val conn = open("HEAD")
    try {
      val status = conn.responseCode
      if (status != 200) throw IOException("HEAD 應回 200，實際 $status")
      val n = conn.contentLengthLong
      if (n <= 0) throw IOException("HEAD 沒有 Content-Length")
      return n
    } finally {
      conn.disconnect()
    }
  }

  private fun open(method: String): HttpURLConnection =
    (URL(url).openConnection() as HttpURLConnection).apply {
      requestMethod = method
      connectTimeout = 30_000
      readTimeout = 60_000
      setRequestProperty("User-Agent", USER_AGENT)
    }

  private companion object {
    const val USER_AGENT = "Mozilla/5.0"
  }
}

/** 記下每次讀取的範圍，用來證明只抓了需要的部分。 */
class CountingByteSource(private val inner: ByteSource) : ByteSource {
  private val _reads = mutableListOf<LongRange>()
  val reads: List<LongRange> get() = _reads
  val bytesRead: Long get() = _reads.sumOf { it.last - it.first + 1 }

  override fun size(): Long = inner.size()

  override fun read(offset: Long, length: Int): ByteArray {
    val out = inner.read(offset, length)
    if (length > 0) _reads += offset until offset + length
    return out
  }
}
