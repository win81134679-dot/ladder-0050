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
import app.ladder.testing.FakeFirebase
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

  private val servers = mutableListOf<FakeServer>()

  @After fun stop() = servers.forEach { it.close() }

  private class Env(val store: Store, val sync: FirebaseSync, val fb: FakeFirebase, val server: FakeServer, val files: LocalFileBackup, val clock: MutableClock) {
    val uid: String get() = store.sync.value.uid
  }

  private fun env(fb: FakeFirebase = FakeFirebase(), signedIn: Boolean = true, email: String = "me@example.com"): Env {
    val server = FakeServer(fb::handle).also { servers += it }
    val clock = MutableClock()
    val store = newStore(tmp.newFolder(), clock)
    store.updateSettings { it.copy(firebaseSync = true) }
    val files = LocalFileBackup(DirectoryFolder(tmp.newFolder()))
    val ep = FirebaseEndpoints(server.origin, server.origin, server.origin)
    val sync = FirebaseSync(store, files, Http(setOf(server.origin)), ep, defaultProjectId = "proj-x", defaultApiKey = "key-x", clock = clock)
    if (signedIn) sync.signInWithGoogleIdToken("google-id-$email")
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

  private fun Env.commits() = server.requests.filter { it.path.endsWith("documents:commit") }

  private fun Env.gets() = server.requests.count { it.method == "GET" }

  private fun write(r: Recorded) = Json.parseToJsonElement(r.body).jsonObject["writes"]!!.jsonArray.single().jsonObject

  private fun Env.precondition(i: Int) = write(commits()[i])["currentDocument"]!!.jsonObject

  private fun payloadWith(shares: Double) = BackupPayload(opening = Opening(shares = shares))

  /** 用過的機器：已經有期初。第一輪同步把 base 建起來（雲端沒有文件，上傳）。 */
  private fun usedAndSynced(fb: FakeFirebase = FakeFirebase(), shares: Double = 10.0): Env {
    val e = env(fb)
    e.store.setOpening(Opening(shares = shares))
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    return e
  }

  @Test fun `假伺服器照真的 Firestore：奇數段路徑是集合，GET 回空物件、寫入回 400`() {
    val e = env()
    val http = Http(setOf(e.server.origin))
    val auth = mapOf("Authorization" to "Bearer id-x", "Content-Type" to "application/json")
    val collection = "${e.server.origin}/v1/projects/proj-x/databases/(default)/documents/users/${e.uid}/state"
    assertEquals("{}", http.send("GET", collection, auth, null).text)
    val body = """{"writes":[{"update":{"name":"projects/proj-x/databases/(default)/documents/users/${e.uid}/state","fields":{}}}]}"""
    val r = http.send("POST", "${e.server.origin}/v1/projects/proj-x/databases/(default)/documents:commit", auth, body.toByteArray())
    assertEquals(400, r.status)
    assertTrue(r.text.contains("INVALID_ARGUMENT"))
  }

  @Test fun `決策表 1：雲端沒有文件就上傳，文件在 users uid ladder state，帶 exists=false 前提條件`() {
    val e = env()
    e.store.setOpening(Opening(shares = 123.0))
    val out = e.sync.syncNow() as SyncOutcome.Pushed

    val commit = e.commits().single()
    assertEquals("POST", commit.method)
    assertTrue(commit.headers["authorization"]!!.startsWith("Bearer id-"))
    val w = write(commit)
    assertEquals("projects/proj-x/databases/(default)/documents/users/${e.uid}/ladder/state", w["update"]!!.jsonObject.str("name"))
    assertEquals(listOf("payload", "updatedAt"), w["updateMask"]!!.jsonObject["fieldPaths"]!!.jsonArray.map { it.jsonPrimitive.content })
    assertEquals("false", w["currentDocument"]!!.jsonObject.str("exists"))
    val fields = w["update"]!!.jsonObject["fields"]!!.jsonObject
    assertEquals(123.0, BackupCodec.decode(fields["payload"]!!.jsonObject.str("stringValue")).opening.shares, 0.0)
    assertEquals(e.store.contentUpdatedAt.value.toString(), fields["updatedAt"]!!.jsonObject.str("timestampValue"))
    assertEquals(SyncOutcome.Pushed(e.store.contentUpdatedAt.value), out)

    val s = e.store.sync.value
    assertEquals("base 記的是 Firestore 回的 updateTime", e.fb.updateTimeOf(e.uid).toString(), s.syncBase)
    assertEquals(e.uid, s.baseUid)
    assertFalse(s.dirty)
    assertEquals(SyncDirection.UP, s.lastDirection)
  }

  @Test fun `決策表 1：新裝的空機器、雲端沒有文件，也是上傳`() {
    val e = env()
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    assertEquals(1, e.commits().size)
  }

  @Test fun `決策表 2：updateTime 跟 base 相同、這台沒改，什麼都不做`() {
    val e = usedAndSynced()
    assertEquals(SyncOutcome.UpToDate, e.sync.syncNow())
    assertEquals("只有第一輪上傳", 1, e.commits().size)
    assertEquals(2, e.gets())
  }

  @Test fun `決策表 3：updateTime 相同、這台改過，上傳並帶剛讀到的 updateTime 當前提條件`() {
    val e = usedAndSynced()
    val t1 = e.fb.updateTimeOf(e.uid)
    e.clock.advance(60)
    e.store.setOpening(Opening(shares = 2.0))
    assertTrue(e.store.sync.value.dirty)

    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    assertEquals(t1.toString(), e.precondition(1).str("updateTime"))
    assertEquals(2.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
    assertEquals(e.fb.updateTimeOf(e.uid).toString(), e.store.sync.value.syncBase)
    assertFalse(e.store.sync.value.dirty)
    assertEquals(SyncOutcome.UpToDate, e.sync.syncNow())
  }

  @Test fun `決策表 4：updateTime 不同、這台沒改，套用雲端並先存 before-sync；套用不算改，之後不會又傳回去`() {
    val e = usedAndSynced(shares = 1.0)
    val t2 = e.fb.remote(e.uid, payloadWith(50.0))

    assertEquals(SyncOutcome.Pulled(Instant.parse("2026-11-30T08:00:00Z")), e.sync.syncNow())
    assertEquals(50.0, e.store.opening.value.shares, 0.0)
    assertEquals(1.0, e.files.read(BackupSlot.BEFORE_SYNC)!!.opening.shares, 0.0)
    assertEquals(t2.toString(), e.store.sync.value.syncBase)
    assertFalse("套用雲端那份不算改", e.store.sync.value.dirty)
    assertEquals(SyncDirection.DOWN, e.store.sync.value.lastDirection)
    assertEquals(SyncOutcome.UpToDate, e.sync.syncNow())
    assertEquals(1, e.commits().size)
  }

  @Test fun `決策表 4：從沒同步過的空機器（沒期初、沒成交、沒入金出金）第一輪直接套用雲端`() {
    val e = env()
    e.fb.remote(e.uid, payloadWith(50.0))
    assertTrue(e.sync.syncNow() is SyncOutcome.Pulled)
    assertEquals(50.0, e.store.opening.value.shares, 0.0)
    assertEquals(0, e.commits().size)
    assertFalse(e.store.sync.value.dirty)
  }

  @Test fun `決策表 5：兩邊都改過，不自動決定：不上傳、不套用，回待選`() {
    val e = usedAndSynced()
    e.store.setOpening(Opening(shares = 1.0))
    val t2 = e.fb.remote(e.uid, payloadWith(50.0))

    val c = e.sync.syncNow() as SyncOutcome.Conflict
    assertEquals(50.0, c.remote.opening.shares, 0.0)
    assertEquals(1.0, c.local.opening.shares, 0.0)
    assertEquals(t2, c.remoteUpdateTime)
    assertEquals("衝突時不上傳", 1, e.commits().size)
    assertEquals(1.0, e.store.opening.value.shares, 0.0)
    assertEquals(50.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
    assertTrue(e.store.sync.value.dirty)
  }

  @Test fun `決策表 5：用過才登入的機器（沒有 base、有期初），雲端也有資料，走兩邊都改過`() {
    val e = env(signedIn = false)
    e.store.setOpening(Opening(shares = 1.0))
    e.sync.signInWithGoogleIdToken(GOOGLE_TOKEN)
    e.fb.remote(e.uid, payloadWith(50.0))
    assertTrue(e.sync.syncNow() is SyncOutcome.Conflict)
    assertEquals(0, e.commits().size)
  }

  @Test fun `選雲端：先存 before-sync 再套用，base 換成雲端的 updateTime，dirty 清掉`() {
    val e = usedAndSynced()
    e.store.setOpening(Opening(shares = 1.0))
    val t2 = e.fb.remote(e.uid, payloadWith(50.0))
    val c = e.sync.syncNow() as SyncOutcome.Conflict

    assertTrue(e.sync.resolve(c, keepRemote = true) is SyncOutcome.Pulled)
    assertEquals(50.0, e.store.opening.value.shares, 0.0)
    assertEquals(1.0, e.files.read(BackupSlot.BEFORE_SYNC)!!.opening.shares, 0.0)
    assertEquals(t2.toString(), e.store.sync.value.syncBase)
    assertFalse(e.store.sync.value.dirty)
    assertEquals(SyncOutcome.UpToDate, e.sync.syncNow())
  }

  @Test fun `選這台：帶看到的雲端 updateTime 當前提條件上傳，雲端變成這台的`() {
    val e = usedAndSynced()
    e.store.setOpening(Opening(shares = 1.0))
    val t2 = e.fb.remote(e.uid, payloadWith(50.0))
    val c = e.sync.syncNow() as SyncOutcome.Conflict

    assertTrue(e.sync.resolve(c, keepRemote = false) is SyncOutcome.Pushed)
    assertEquals(t2.toString(), e.precondition(1).str("updateTime"))
    assertEquals(1.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
    assertFalse(e.store.sync.value.dirty)
    assertEquals(SyncOutcome.UpToDate, e.sync.syncNow())
  }

  @Test fun `選這台時雲端又被改了：前提條件失敗，不蓋掉，重跑一輪回新的待選`() {
    val e = usedAndSynced()
    e.store.setOpening(Opening(shares = 1.0))
    e.fb.remote(e.uid, payloadWith(50.0))
    val c = e.sync.syncNow() as SyncOutcome.Conflict
    val t3 = e.fb.remote(e.uid, payloadWith(77.0))

    val again = e.sync.resolve(c, keepRemote = false) as SyncOutcome.Conflict
    assertEquals(t3, again.remoteUpdateTime)
    assertEquals(77.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
  }

  @Test fun `前提條件衝突：上傳時別台剛寫過就重跑一輪，不互相蓋掉`() {
    val e = usedAndSynced()
    e.store.setOpening(Opening(shares = 2.0))
    e.fb.beforeNextCommit = { e.fb.remote(e.uid, payloadWith(50.0)) }

    assertTrue("重跑後兩邊都改過", e.sync.syncNow() is SyncOutcome.Conflict)
    assertEquals("第一輪上傳＋被拒的那次", 2, e.commits().size)
    assertEquals("第一輪 GET 一次、這一輪 GET 兩次（被拒後重跑）", 3, e.gets())
    assertEquals(50.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
    assertTrue(e.store.sync.value.dirty)
  }

  @Test fun `前提條件衝突：兩台同時第一次上傳（exists=false 被搶先），重跑後空機器改套用雲端；ALREADY_EXISTS 409 也一樣`() {
    for (is409 in listOf(false, true)) {
      val e = env()
      e.fb.existsConflictIs409 = is409
      e.fb.beforeNextCommit = { e.fb.remote(e.uid, payloadWith(50.0)) }
      assertTrue("409=$is409", e.sync.syncNow() is SyncOutcome.Pulled)
      assertEquals("409=$is409", 50.0, e.store.opening.value.shares, 0.0)
      assertEquals(1, e.commits().size)
    }
  }

  @Test fun `前提條件連續失敗最多重跑 3 次，之後回 Contended，dirty 留著下次再試`() {
    val e = usedAndSynced()
    e.store.setOpening(Opening(shares = 2.0))
    val getsBefore = e.gets()
    e.fb.rejectCommits = true

    assertEquals(SyncError.Contended, assertThrows(SyncException::class.java) { e.sync.syncNow() }.error)
    assertEquals(3, e.gets() - getsBefore)
    assertEquals(1 + 3, e.commits().size)
    assertEquals(SyncStatus.Failed(SyncError.Contended, e.clock()), e.sync.status.value)
    assertTrue(e.store.sync.value.dirty)
  }

  @Test fun `同步中使用者又改了：上傳成功也維持 dirty，下一輪再傳`() {
    val e = usedAndSynced()
    e.store.setOpening(Opening(shares = 2.0))
    e.fb.beforeNextCommit = { e.store.setOpening(Opening(shares = 3.0)) }
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    assertTrue(e.store.sync.value.dirty)
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    assertEquals(3.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
    assertFalse(e.store.sync.value.dirty)
  }

  @Test fun `換 Google 帳號後舊的 base 不能拿來比：新帳號的雲端有文件時走兩邊都改過`() {
    val e = usedAndSynced()
    e.sync.signInWithGoogleIdToken("google-id-other@example.com")
    e.fb.remote(e.uid, payloadWith(50.0))
    assertTrue(e.sync.syncNow() is SyncOutcome.Conflict)
  }

  @Test fun `金鑰跟著同步：雲端那份一律帶 FinLab token 與富果金鑰，不看 includeTokenInBackup；匯出檔照舊清空`() {
    val e = env()
    e.store.updateSettings { it.copy(includeTokenInBackup = false, finlabToken = "fake-finlab-token", fugleApiKey = "fake-fugle-key") }
    e.store.setOpening(Opening(shares = 1.0))
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)

    val cloud = e.fb.remotePayload(e.uid).settings
    assertEquals("fake-finlab-token", cloud.finlabToken)
    assertEquals("fake-fugle-key", cloud.fugleApiKey)
    assertEquals("", e.store.toBackup().settings.finlabToken)
    assertEquals("", e.store.toBackup().settings.fugleApiKey)
  }

  @Test fun `在一台改金鑰算改內容：下一輪上傳，另一台自動拿到`() {
    val fb = FakeFirebase()
    val a = usedAndSynced(fb)
    val b = env(fb)
    assertTrue(b.sync.syncNow() is SyncOutcome.Pulled)
    assertEquals("", b.store.settings.value.finlabToken)

    a.store.updateSettings { it.copy(finlabToken = "fake-token-1", fugleApiKey = "fake-fugle-1") }
    assertTrue(a.store.sync.value.dirty)
    assertTrue(a.sync.syncNow() is SyncOutcome.Pushed)
    assertTrue(b.sync.syncNow() is SyncOutcome.Pulled)
    assertEquals("fake-token-1", b.store.settings.value.finlabToken)
    assertEquals("fake-fugle-1", b.store.settings.value.fugleApiKey)

    b.store.updateSettings { it.copy(finlabToken = "fake-token-2") }
    assertTrue(b.sync.syncNow() is SyncOutcome.Pushed)
    assertTrue(a.sync.syncNow() is SyncOutcome.Pulled)
    assertEquals("fake-token-2", a.store.settings.value.finlabToken)
    assertEquals("fake-fugle-1", a.store.settings.value.fugleApiKey)
  }

  @Test fun `先貼金鑰才登入的新機器：套用雲端、保留這台的金鑰，同一輪接著把金鑰傳上去，另一台拿得到`() {
    val e = env()
    e.store.updateSettings { it.copy(finlabToken = "fake-local-token", fugleApiKey = "fake-local-fugle") }
    e.fb.remote(e.uid, payloadWith(5.0))
    assertTrue(e.sync.syncNow() is SyncOutcome.Pushed)
    assertEquals(5.0, e.store.opening.value.shares, 0.0)
    assertEquals("fake-local-token", e.store.settings.value.finlabToken)
    assertEquals("fake-local-fugle", e.store.settings.value.fugleApiKey)
    assertFalse(e.store.sync.value.dirty)
    val cloud = e.fb.remotePayload(e.uid)
    assertEquals("fake-local-token", cloud.settings.finlabToken)
    assertEquals("fake-local-fugle", cloud.settings.fugleApiKey)
    assertEquals(5.0, cloud.opening.shares, 0.0)
    assertTrue(e.sync.syncNow() is SyncOutcome.UpToDate)
  }

  @Test fun `雲端已經有金鑰：套用雲端的、不再上傳`() {
    val e = env()
    e.store.updateSettings { it.copy(finlabToken = "fake-local-token", fugleApiKey = "fake-local-fugle") }
    val p = payloadWith(5.0)
    e.fb.remote(e.uid, p.copy(settings = p.settings.copy(finlabToken = "fake-cloud-token", fugleApiKey = "fake-cloud-fugle")))
    assertTrue(e.sync.syncNow() is SyncOutcome.Pulled)
    assertEquals("fake-cloud-token", e.store.settings.value.finlabToken)
    assertEquals(0, e.commits().size)
  }

  @Test fun `文件有 updateTime 沒有 payload 欄位：說讀不懂，不當成沒有文件去覆蓋`() {
    val e = env()
    e.fb.docs[e.fb.docName(e.uid)] = FakeFirebase.Doc(buildJsonObject { }, Instant.EPOCH, Instant.EPOCH.plusSeconds(1))
    assertEquals(SyncError.BadRemote("沒有 payload"), assertThrows(SyncException::class.java) { e.sync.syncNow() }.error)
    assertEquals(0, e.commits().size)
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
