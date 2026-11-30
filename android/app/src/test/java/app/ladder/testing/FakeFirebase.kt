package app.ladder.testing

import app.ladder.BackupPayload
import app.ladder.backup.BackupCodec
import java.net.URLDecoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 夠像 Firebase 的假後端：Google 登入換帳號（ID token 假裝是 `google-id-<email>`）、refresh token、Firestore 文件。
 * Firestore 照真的規則：文件路徑必須是偶數段，奇數段是集合（GET 回 200 `{}`、寫入回 400 INVALID_ARGUMENT）；
 * 文件有 createTime／updateTime；`:commit` 的 currentDocument 前提條件不符回 400 FAILED_PRECONDITION，成功回 writeResults[0].updateTime。
 */
class FakeFirebase {
  class Doc(val fields: JsonObject, val createTime: Instant, val updateTime: Instant)

  val users = ConcurrentHashMap<String, String>()
  val docs = ConcurrentHashMap<String, Doc>()
  var firestoreStatus: Int? = null
  var unauthorizedOnce = false
  var idpError: String? = null
  var refreshReply: Reply? = null

  /** 每次 commit 一律回前提條件失敗（模擬別台一直在寫）。 */
  var rejectCommits = false

  /** exists=false 但文件已存在時用 409 ALREADY_EXISTS，不是 400 FAILED_PRECONDITION。 */
  var existsConflictIs409 = false

  /** 下一次 commit 處理前執行一次（模擬別台剛好在這之前寫了文件）。 */
  var beforeNextCommit: (() -> Unit)? = null

  private var n = 0
  private var tick = 0L

  private fun nextTime(): Instant = Instant.parse("2026-11-30T09:00:00Z").plusSeconds(++tick).plusNanos(123_456_000)

  fun docName(uid: String, project: String = "proj-x") = "projects/$project/databases/(default)/documents/users/$uid/ladder/state"

  fun updateTimeOf(uid: String): Instant = docs.getValue(docName(uid)).updateTime

  fun handle(r: Recorded): Reply {
    val path = r.path.substringBefore('?')
    return when {
      path.endsWith("accounts:signInWithIdp") -> {
        idpError?.let { return authError(it) }
        val b = Json.parseToJsonElement(r.body).jsonObject
        val post = b.str("postBody")
        val token = URLDecoder.decode(post.substringAfter("id_token=").substringBefore('&'), "UTF-8")
        if (!post.endsWith("providerId=google.com") || !token.startsWith("google-id-")) return authError("INVALID_IDP_RESPONSE : bad token")
        val email = token.removePrefix("google-id-")
        val uid = users.getOrPut(email) { "uid-${++n}" }
        Reply(200, """{"localId":"$uid","email":"$email","idToken":"id-$uid-${++n}","refreshToken":"refresh-$uid","expiresIn":"3600","isNewUser":false}""")
      }
      path == "/v1/token" -> refreshReply ?: run {
        val rt = URLDecoder.decode(r.body.substringAfter("refresh_token="), "UTF-8")
        val uid = rt.removePrefix("refresh-")
        if (!rt.startsWith("refresh-")) authError("INVALID_REFRESH_TOKEN")
        else Reply(200, """{"user_id":"$uid","id_token":"id-$uid-${++n}","refresh_token":"refresh-$uid","expires_in":"3600"}""")
      }
      else -> firestore(r, path)
    }
  }

  private fun segmentsAfterDocuments(name: String): List<String> = name.substringAfter("/documents/", "").split('/').filter { it.isNotEmpty() }

  private fun firestore(r: Recorded, path: String): Reply {
    firestoreStatus?.let { return Reply(it, """{"error":{"code":$it,"message":"Missing or insufficient permissions.","status":"PERMISSION_DENIED"}}""") }
    if (unauthorizedOnce) {
      unauthorizedOnce = false
      return Reply(401, """{"error":{"code":401,"status":"UNAUTHENTICATED"}}""")
    }
    if (r.headers["authorization"]?.startsWith("Bearer id-") != true) return Reply(401, """{"error":{"code":401}}""")
    return when {
      r.method == "POST" && path.endsWith("documents:commit") -> commit(r)
      r.method == "GET" -> {
        val name = path.removePrefix("/v1/")
        if (segmentsAfterDocuments(name).size % 2 == 1) return Reply(200, "{}")
        docs[name]?.let { d ->
          Reply(200, buildJsonObject {
            put("name", name)
            put("fields", d.fields)
            put("createTime", d.createTime.toString())
            put("updateTime", d.updateTime.toString())
          }.toString())
        } ?: Reply(404, """{"error":{"code":404,"message":"Document not found","status":"NOT_FOUND"}}""")
      }
      else -> Reply(400, "{}")
    }
  }

  private fun commit(r: Recorded): Reply {
    beforeNextCommit?.let {
      beforeNextCommit = null
      it()
    }
    val w = Json.parseToJsonElement(r.body).jsonObject["writes"]!!.jsonArray.single().jsonObject
    val update = w["update"]!!.jsonObject
    val name = update.str("name")
    if (segmentsAfterDocuments(name).size % 2 == 1) {
      return Reply(400, """{"error":{"code":400,"message":"Invalid document reference. Document references must have an even number of segments, but $name has ${segmentsAfterDocuments(name).size}.","status":"INVALID_ARGUMENT"}}""")
    }
    val existing = docs[name]
    if (rejectCommits) return failedPrecondition()
    w["currentDocument"]?.jsonObject?.let { pre ->
      pre["exists"]?.jsonPrimitive?.content?.let { exists ->
        if ((exists == "true") != (existing != null)) {
          return if (existsConflictIs409 && existing != null) {
            Reply(409, """{"error":{"code":409,"message":"Document already exists","status":"ALREADY_EXISTS"}}""")
          } else {
            failedPrecondition()
          }
        }
      }
      pre["updateTime"]?.jsonPrimitive?.content?.let { want ->
        if (existing == null || Instant.parse(want) != existing.updateTime) return failedPrecondition()
      }
    }
    val now = nextTime()
    val merged = buildJsonObject {
      existing?.fields?.forEach { (k, v) -> put(k, v) }
      update["fields"]!!.jsonObject.forEach { (k, v) -> put(k, v) }
    }
    docs[name] = Doc(merged, existing?.createTime ?: now, now)
    return Reply(200, """{"writeResults":[{"updateTime":"$now"}],"commitTime":"$now"}""")
  }

  private fun failedPrecondition() = Reply(400, """{"error":{"code":400,"message":"the stored version does not match the required base version","status":"FAILED_PRECONDITION"}}""")

  fun authError(code: String) = Reply(400, """{"error":{"code":400,"message":"$code","errors":[{"message":"$code"}]}}""")

  /** 直接把一份備份放進該 uid 的文件（像別台剛上傳），回傳新的 updateTime。 */
  fun remote(uid: String, payload: BackupPayload, at: Instant = Instant.parse("2026-11-30T08:00:00Z")): Instant {
    val name = docName(uid)
    val now = nextTime()
    val fields = buildJsonObject {
      putJsonObject("payload") { put("stringValue", BackupCodec.encode(payload)) }
      putJsonObject("updatedAt") { put("timestampValue", at.toString()) }
    }
    docs[name] = Doc(fields, docs[name]?.createTime ?: now, now)
    return now
  }

  fun remotePayload(uid: String): BackupPayload =
    BackupCodec.decode(docs.getValue(docName(uid)).fields["payload"]!!.jsonObject.str("stringValue"))
}

private fun JsonObject.str(k: String): String = this[k]!!.jsonPrimitive.content
