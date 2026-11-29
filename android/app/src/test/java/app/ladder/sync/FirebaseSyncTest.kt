package app.ladder.sync

import app.ladder.BackupPayload
import app.ladder.Opening
import app.ladder.backup.BackupCodec
import app.ladder.backup.BackupSlot
import app.ladder.backup.DirectoryFolder
import app.ladder.backup.LocalFileBackup
import app.ladder.net.Http
import app.ladder.store.Store
import app.ladder.store.SyncDirection
import app.ladder.testing.FakeServer
import app.ladder.testing.MutableClock
import app.ladder.testing.Recorded
import app.ladder.testing.Reply
import app.ladder.testing.newStore
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FirebaseSyncTest {
  @get:Rule val tmp = TemporaryFolder()

  /** 夠像 Firebase 的假後端：Google 登入換帳號、refresh token、一份 Firestore 文件。Google 的 ID token 假裝是 `google-id-<email>`。 */
  private class FakeFirebase {
    val users = ConcurrentHashMap<String, String>()
    val docs = ConcurrentHashMap<String, JsonObject>()
    var firestoreStatus: Int? = null
    var unauthorizedOnce = false
    var idpError: String? = null
    var refreshReply: Reply? = null
    private var n = 0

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

    private fun firestore(r: Recorded, path: String): Reply {
      firestoreStatus?.let { return Reply(it, """{"error":{"code":$it,"message":"Missing or insufficient permissions.","status":"PERMISSION_DENIED"}}""") }
      if (unauthorizedOnce) {
        unauthorizedOnce = false
        return Reply(401, """{"error":{"code":401,"status":"UNAUTHENTICATED"}}""")
      }
      if (r.headers["authorization"]?.startsWith("Bearer id-") != true) return Reply(401, """{"error":{"code":401}}""")
      return if (r.method == "POST" && path.endsWith("documents:commit")) {
        val w = Json.parseToJsonElement(r.body).jsonObject["writes"]!!.jsonArray.single().jsonObject
        val doc = w["update"]!!.jsonObject
        docs[doc.str("name")] = doc
        Reply(200, """{"writeResults":[{}],"commitTime":"2026-11-30T09:00:00Z"}""")
      } else if (r.method == "GET") {
        val name = path.removePrefix("/v1/")
        docs[name]?.let { Reply(200, it.toString()) } ?: Reply(404, """{"error":{"code":404,"status":"NOT_FOUND"}}""")
      } else {
        Reply(400, "{}")
      }
    }

    fun authError(code: String) = Reply(400, """{"error":{"code":400,"message":"$code","errors":[{"message":"$code"}]}}""")

    fun remote(uid: String, payload: BackupPayload, at: Instant) {
      val name = "projects/proj-x/databases/(default)/documents/users/$uid/state"
      docs[name] = buildJsonObject {
        put("name", name)
        putJsonObject("fields") {
          putJsonObject("payload") { put("stringValue", BackupCodec.encode(payload)) }
          putJsonObject("updatedAt") { put("timestampValue", at.toString()) }
        }
      }
    }
  }

  private val servers = mutableListOf<FakeServer>()

  @After fun stop() = servers.forEach { it.close() }

  private class Env(val store: Store, val sync: FirebaseSync, val fb: FakeFirebase, val server: FakeServer, val files: LocalFileBackup, val clock: MutableClock) {
    val uid: String get() = store.sync.value.uid
  }

  private fun env(fb: FakeFirebase = FakeFirebase(), signedIn: Boolean = true): Env {
    val server = FakeServer(fb::handle).also { servers += it }
    val clock = MutableClock()
    val store = newStore(tmp.newFolder(), clock)
    store.updateSettings { it.copy(firebaseSync = true) }
    val files = LocalFileBackup(DirectoryFolder(tmp.newFolder()))
    val ep = FirebaseEndpoints(server.origin, server.origin, server.origin)
    val sync = FirebaseSync(store, files, Http(setOf(server.origin)), ep, defaultProjectId = "proj-x", defaultApiKey = "key-x", clock = clock)
    if (signedIn) sync.signInWithGoogleIdToken(GOOGLE_TOKEN)
    return Env(store, sync, fb, server, files, clock)
  }

  /** 沒有記憶體裡的 session 的新實例：等於 App 重開。 */
  private fun freshSync(e: Env): FirebaseSync {
    val o = e.server.origin
    return FirebaseSync(e.store, e.files, Http(setOf(o)), FirebaseEndpoints(o, o, o), defaultProjectId = "proj-x", defaultApiKey = "key-x", clock = e.clock)
  }

  @Test fun `signInWithIdp 的請求內容照規格，回應的 uid、email、refresh token 都記下來`() {
    val e = env(signedIn = false)
    val uid = e.sync.signInWithGoogleIdToken(GOOGLE_TOKEN)

    val req = e.server.requests.single()
    assertEquals("POST", req.method)
    assertTrue("金鑰從建置預設帶入", req.path.endsWith("/v1/accounts:signInWithIdp?key=key-x"))
    val body = Json.parseToJsonElement(req.body).jsonObject
    assertEquals("id_token=${URLEncoder.encode(GOOGLE_TOKEN, "UTF-8")}&providerId=google.com", body.str("postBody"))
    assertEquals("http://localhost", body.str("requestUri"))
    assertEquals("true", body.str("returnSecureToken"))
    assertEquals("true", body.str("returnIdpCredential"))

    assertEquals(uid, e.store.sync.value.uid)
    assertEquals("me@example.com", e.store.sync.value.email)
    assertEquals("me@example.com", e.store.settings.value.firebaseEmail)
    assertEquals("refresh-$uid", e.store.refreshToken())
    assertTrue(e.store.signedIn.value)
    assertTrue(e.sync.isConfigured())
  }

  @Test fun `登入不算內容改動：改動時間不動，空白新手機登入後不會比雲端新`() {
    val e = env(signedIn = false)
    val before = e.store.contentUpdatedAt.value
    e.sync.signInWithGoogleIdToken(GOOGLE_TOKEN)
    assertEquals(before, e.store.contentUpdatedAt.value)
  }

  @Test fun `Firebase 拒絕 Google 憑證或沒開 Google 供應商，回帶代碼的 AccountRefused，且沒有登入`() {
    val fb = FakeFirebase()
    val e = env(fb, signedIn = false)
    assertEquals(SyncError.AccountRefused("INVALID_IDP_RESPONSE"), assertThrows(SyncException::class.java) { e.sync.signInWithGoogleIdToken("not-a-google-token") }.error)
    fb.idpError = "OPERATION_NOT_ALLOWED"
    assertEquals(SyncError.AccountRefused("OPERATION_NOT_ALLOWED"), assertThrows(SyncException::class.java) { e.sync.signInWithGoogleIdToken(GOOGLE_TOKEN) }.error)
    assertFalse(e.store.signedIn.value)
    assertTrue(e.sync.status.value is SyncStatus.Failed)
  }

  @Test fun `同一個 Google 帳號登入兩次拿到同一個 uid，換帳號就是另一份文件`() {
    val e = env()
    val first = e.uid
    assertEquals(first, e.sync.signInWithGoogleIdToken(GOOGLE_TOKEN))
    assertTrue(first != e.sync.signInWithGoogleIdToken("google-id-other@example.com"))
    assertEquals("other@example.com", e.store.sync.value.email)
  }

  @Test fun `上傳的文件位置、欄位、updateMask、授權照規格`() {
    val e = env()
    e.store.setOpening(Opening(shares = 123.0))
    val out = e.sync.push()

    val commit = e.server.requests.single { it.path.endsWith("documents:commit") }
    assertEquals("POST", commit.method)
    assertTrue(commit.headers["authorization"]!!.startsWith("Bearer id-"))
    val w = Json.parseToJsonElement(commit.body).jsonObject["writes"]!!.jsonArray.single().jsonObject
    assertEquals("projects/proj-x/databases/(default)/documents/users/${e.uid}/state", w["update"]!!.jsonObject.str("name"))
    assertEquals(listOf("payload", "updatedAt"), w["updateMask"]!!.jsonObject["fieldPaths"]!!.jsonArray.map { it.jsonPrimitive.content })
    val fields = w["update"]!!.jsonObject["fields"]!!.jsonObject
    val sent = BackupCodec.decode(fields["payload"]!!.jsonObject.str("stringValue"))
    assertEquals(123.0, sent.opening.shares, 0.0)
    assertEquals(e.store.contentUpdatedAt.value.toString(), fields["updatedAt"]!!.jsonObject.str("timestampValue"))
    assertEquals(SyncOutcome.Pushed(e.store.contentUpdatedAt.value), out)
    assertEquals(SyncDirection.UP, e.store.sync.value.lastDirection)
  }

  @Test fun `立即同步：雲端沒有就上傳、一樣新就不動、這台較新就上傳`() {
    val e = env()
    e.store.setOpening(Opening(shares = 1.0))
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    assertEquals(SyncOutcome.UpToDate, e.sync.syncNow())
    e.clock.advance(60)
    e.store.setOpening(Opening(shares = 2.0))
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    assertEquals(2, e.server.count("/v1/projects/proj-x/databases/(default)/documents:commit"))
  }

  @Test fun `雲端較新回衝突；選雲端就先存 before-sync 再套用`() {
    val e = env()
    e.store.setOpening(Opening(shares = 1.0))
    val remoteAt = e.store.contentUpdatedAt.value.plusSeconds(3600)
    e.fb.remote(e.uid, BackupPayload(opening = Opening(shares = 50.0)), remoteAt)

    val c = e.sync.syncNow() as SyncOutcome.Conflict
    assertEquals(50.0, c.remote.opening.shares, 0.0)
    assertEquals(1.0, c.local.opening.shares, 0.0)
    assertEquals("衝突時不上傳", 0, e.server.count("/v1/projects/proj-x/databases/(default)/documents:commit"))

    assertEquals(SyncOutcome.Pulled(remoteAt), e.sync.resolve(c, keepRemote = true))
    assertEquals(50.0, e.store.opening.value.shares, 0.0)
    assertEquals(1.0, e.files.read(BackupSlot.BEFORE_SYNC)!!.opening.shares, 0.0)
    assertEquals(remoteAt, e.store.contentUpdatedAt.value)
    assertEquals(SyncOutcome.UpToDate, e.sync.syncNow())
  }

  @Test fun `衝突時選這台，上傳的時間比雲端新，另一台不會再蓋回來`() {
    val e = env()
    e.store.setOpening(Opening(shares = 1.0))
    val remoteAt = e.store.contentUpdatedAt.value.plusSeconds(3600)
    e.fb.remote(e.uid, BackupPayload(opening = Opening(shares = 50.0)), remoteAt)
    val c = e.sync.syncNow() as SyncOutcome.Conflict
    e.clock.advance(7200)

    val out = e.sync.resolve(c, keepRemote = false) as SyncOutcome.Pushed
    assertTrue(out.updatedAt > remoteAt)
    assertEquals(1.0, e.sync.pull()!!.payload.opening.shares, 0.0)
  }

  @Test fun `啟動時雲端較新自動套用，這台較新自動上傳`() {
    val e = env()
    val remoteAt = Instant.parse("2030-01-01T00:00:00Z")
    e.fb.remote(e.uid, BackupPayload(opening = Opening(shares = 8.0)), remoteAt)
    assertEquals(SyncOutcome.Pulled(remoteAt), e.sync.startupSync())
    assertEquals(8.0, e.store.opening.value.shares, 0.0)

    e.fb.remote(e.uid, BackupPayload(opening = Opening(shares = 9.0)), Instant.parse("2020-01-01T00:00:00Z"))
    e.store.setOpening(Opening(shares = 10.0))
    assertTrue(e.sync.startupSync() is SyncOutcome.Pushed)
  }

  @Test fun `Firestore 401 一次就換 token 重試`() {
    val e = env()
    e.fb.unauthorizedOnce = true
    assertNull(e.sync.pull())
    assertEquals(1, e.server.count("/v1/token"))
  }

  @Test fun `重開 App 後用存下來的 refresh token 換 token，不必再登入`() {
    val e = env()
    assertNull(freshSync(e).pull())
    assertEquals(1, e.server.count("/v1/token"))
    assertEquals(1, e.server.count("/v1/accounts:signInWithIdp"))
    assertTrue(e.store.signedIn.value)
  }

  @Test fun `refresh token 失效就清掉並要求重新登入，不再試別的登入方式`() {
    for (code in listOf("TOKEN_EXPIRED", "USER_DISABLED", "USER_NOT_FOUND", "INVALID_REFRESH_TOKEN")) {
      val e = env()
      e.fb.refreshReply = e.fb.authError(code)
      val fresh = freshSync(e)
      assertEquals(code, SyncError.SignInRequired, assertThrows(SyncException::class.java) { fresh.pull() }.error)
      assertFalse(code, e.store.signedIn.value)
      assertEquals(code, "", e.store.refreshToken())
      assertEquals(code, "", e.store.sync.value.email)
      assertEquals(code, "", e.store.settings.value.firebaseEmail)
      assertEquals(code, SyncStatus.Failed(SyncError.SignInRequired, e.clock()), fresh.status.value)
      assertEquals(code, 1, e.server.count("/v1/accounts:signInWithIdp"))
    }
  }

  @Test fun `存下來的 refresh token 是亂碼時也一樣要求重新登入`() {
    val e = env()
    e.store.setSession("me@example.com", e.uid, "garbage")
    assertEquals(SyncError.SignInRequired, assertThrows(SyncException::class.java) { freshSync(e).pull() }.error)
    assertFalse(e.store.signedIn.value)
  }

  @Test fun `伺服器暫時錯誤不會把登入清掉`() {
    val e = env()
    e.fb.refreshReply = Reply(503, """{"error":{"code":503,"message":"UNAVAILABLE"}}""")
    val err = assertThrows(SyncException::class.java) { freshSync(e).pull() }.error
    assertEquals(SyncError.Server(503, "UNAVAILABLE"), err)
    assertTrue(e.store.signedIn.value)
  }

  @Test fun `沒登入就同步回 SignInRequired，不會去打 Firestore`() {
    val e = env(signedIn = false)
    assertFalse(e.sync.isConfigured())
    assertEquals(SyncError.SignInRequired, assertThrows(SyncException::class.java) { e.sync.syncNow() }.error)
    assertEquals(0, e.server.requests.size)
  }

  @Test fun `權限被拒、未設定、網路不通各自分得出來`() {
    val e = env()
    e.fb.firestoreStatus = 403
    assertTrue(assertThrows(SyncException::class.java) { e.sync.pull() }.error is SyncError.PermissionDenied)

    val o = e.server.origin
    val noProject = FirebaseSync(e.store, e.files, Http(setOf(o)), FirebaseEndpoints(o, o, o), defaultProjectId = "", defaultApiKey = "key-x")
    assertEquals(SyncError.NotConfigured("專案 ID"), assertThrows(SyncException::class.java) { noProject.syncNow() }.error)

    val dead = FakeServer { Reply(200, "{}") }
    val origin = dead.origin
    dead.close()
    val offline = FirebaseSync(
      e.store, e.files, Http(setOf(origin), timeoutMs = 2_000), FirebaseEndpoints(origin, origin, origin),
      defaultProjectId = "proj-x", defaultApiKey = "key-x",
    )
    assertTrue(assertThrows(SyncException::class.java) { offline.syncNow() }.error is SyncError.Network)
    assertTrue("離線換 token 失敗不能把已存的登入清掉", e.store.signedIn.value)
    assertTrue(assertThrows(SyncException::class.java) { offline.signInWithGoogleIdToken(GOOGLE_TOKEN) }.error is SyncError.Network)
  }

  @Test fun `白名單以外的主機一律不連`() {
    val e = env(signedIn = false)
    val outside = FirebaseSync(
      e.store, e.files, Http(setOf("https://firestore.googleapis.com")), FirebaseEndpoints(e.server.origin, e.server.origin, e.server.origin),
      defaultProjectId = "proj-x", defaultApiKey = "key-x",
    )
    assertTrue(assertThrows(SyncException::class.java) { outside.signInWithGoogleIdToken(GOOGLE_TOKEN) }.error is SyncError.Network)
    assertEquals(0, e.server.requests.size)
  }
}

private const val GOOGLE_TOKEN = "google-id-me@example.com"

private fun JsonObject.str(k: String): String = this[k]!!.jsonPrimitive.content
