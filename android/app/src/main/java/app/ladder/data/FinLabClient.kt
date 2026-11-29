package app.ladder.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** App 用到的 FinLab 表；[blob] 是 GCS 物件名。 */
enum class FinLabTable(val blob: String) {
  ADJ_CLOSE("etl#adj_close.feather"),
  RAW_CLOSE("price#收盤價.feather"),
  RAW_OPEN("price#開盤價.feather"),
}

/** 簽名網址本身是限時憑證，所以 [toString] 不印它。配額單位是 MB（每表計整檔）；回應沒帶就是 null。 */
class SignedUrl(
  val url: String,
  val quotaUsedMb: Double?,
  val limitMb: Double?,
  val role: String,
  val timeCreated: String,
) {
  override fun toString(): String = "SignedUrl(quotaUsedMb=$quotaUsedMb, limitMb=$limitMb, role=$role, timeCreated=$timeCreated)"
}

class FetchedColumn(val column: Column, val signed: SignedUrl, val bytesRead: Long)

/** 沒有 [status] 時表示回應格式不對（例如配額用完時 FinLab 不給 url）。 */
class FinLabException(message: String, val status: Int? = null) : IOException(message)

interface FinLabApi {
  fun fetchColumn(table: FinLabTable, column: String): FetchedColumn
}

/** token 只在建構時裁成前 64 字元，之後只放進 POST body；不進例外訊息、不進 [toString]。 */
class FinLabClient(token: String) : FinLabApi {
  private val apiToken: String = token.trim().take(TOKEN_LENGTH).also {
    require(it.isNotEmpty()) { "FinLab token 是空的" }
  }

  fun signedUrl(table: FinLabTable): SignedUrl {
    val body = listOf("bucket_name" to BUCKET, "blob_name" to table.blob, "api_token" to apiToken)
      .joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
      .toByteArray(Charsets.UTF_8)
    val conn = (URL(SIGN_ENDPOINT).openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      doOutput = true
      connectTimeout = 30_000
      readTimeout = 30_000
      setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
      setRequestProperty("User-Agent", "Mozilla/5.0")
    }
    try {
      conn.outputStream.use { it.write(body) }
      val status = conn.responseCode
      if (status !in 200..299) throw FinLabException("FinLab 簽名網址要求失敗，HTTP $status", status)
      val text = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
      return parseSignedUrl(text)
    } finally {
      conn.disconnect()
    }
  }

  override fun fetchColumn(table: FinLabTable, column: String): FetchedColumn {
    val signed = signedUrl(table)
    val counting = CountingByteSource(HttpRangeSource(signed.url))
    val col = FeatherColumnReader.readColumn(counting, column)
    return FetchedColumn(col, signed, counting.bytesRead)
  }

  override fun toString(): String = "FinLabClient()"

  internal companion object {
    const val TOKEN_LENGTH = 64
    const val BUCKET = "finlab_tw_stock_item"
    const val SIGN_ENDPOINT = "https://asia-east2-fdata-299302.cloudfunctions.net/auth_generate_data_url"

    fun parseSignedUrl(json: String): SignedUrl {
      val obj: JsonObject = try {
        Json.parseToJsonElement(json).jsonObject
      } catch (e: IllegalArgumentException) {
        throw FinLabException("FinLab 回應不是 JSON 物件")
      }
      // 只在訊息裡列欄位名稱，不列值：回應可能夾帶憑證。
      val url = obj["url"]?.jsonPrimitive?.contentOrNull
        ?: throw FinLabException("FinLab 回應沒有 url，欄位：${obj.keys.sorted()}")
      return SignedUrl(
        url = url,
        quotaUsedMb = obj["quota"]?.jsonPrimitive?.doubleOrNull,
        limitMb = obj["limit_size"]?.jsonPrimitive?.doubleOrNull,
        role = obj["role"]?.jsonPrimitive?.contentOrNull ?: "",
        timeCreated = obj["time_created"]?.jsonPrimitive?.contentOrNull ?: "",
      )
    }
  }
}
