package app.ladder.backup

import app.ladder.BackupPayload
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

class BackupFormatException(val reason: Reason, message: String) : Exception(message) {
  enum class Reason { NOT_JSON, TOO_NEW, INVALID }
}

/**
 * backup.json 的編解碼，規格在 docs/同步與更新.md〈備份檔〉。讀：缺的欄位用預設值、多的欄位忽略、
 * 認不得的 enum 值退回預設；`version` 比 [VERSION] 新就拒絕（新版的欄位意思可能變了，硬讀會讀錯）。
 */
object BackupCodec {
  const val VERSION = 1

  private val json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    prettyPrint = true
  }

  fun encode(payload: BackupPayload): String = json.encodeToString(BackupPayload.serializer(), payload)

  fun decode(text: String): BackupPayload {
    val root = try {
      json.parseToJsonElement(text) as? JsonObject
    } catch (e: SerializationException) {
      null
    } ?: throw BackupFormatException(BackupFormatException.Reason.NOT_JSON, "不是備份檔（不是 JSON 物件）")
    val version = root["version"]?.let { runCatching { it.jsonPrimitive.intOrNull }.getOrNull() } ?: VERSION
    if (version > VERSION) {
      throw BackupFormatException(
        BackupFormatException.Reason.TOO_NEW,
        "這份備份是新版 App 匯出的（格式 $version，這版只認得 $VERSION），請先更新 App 再匯入",
      )
    }
    return try {
      json.decodeFromJsonElement(BackupPayload.serializer(), root)
    } catch (e: SerializationException) {
      throw BackupFormatException(BackupFormatException.Reason.INVALID, "備份檔內容不對：${brief(e)}")
    } catch (e: IllegalArgumentException) {
      throw BackupFormatException(BackupFormatException.Reason.INVALID, "備份檔內容不對：${brief(e)}")
    }
  }

  // kotlinx 的訊息尾巴會附一段原文（"JSON input: ..."），裡面可能有 token，不給畫面看。
  private fun brief(e: Exception): String = (e.message ?: e::class.simpleName ?: "").substringBefore("JSON input").trim()
}
