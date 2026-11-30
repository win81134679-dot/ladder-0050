package app.ladder.sync

import android.content.Context
import app.ladder.BackupPayload
import app.ladder.BuildConfig
import app.ladder.backup.BackupCodec
import app.ladder.backup.BackupFormatException
import app.ladder.backup.BackupSlot
import app.ladder.backup.BackupStore
import app.ladder.net.HostNotAllowedException
import app.ladder.net.Http
import app.ladder.net.HttpResponse
import app.ladder.store.ChangeOrigin
import app.ladder.store.Store
import app.ladder.store.SyncDirection
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 畫面要分支的失敗。訊息只放錯誤代碼，不放 token、密碼。 */
sealed interface SyncError {
  /** 缺專案 ID／Web API 金鑰，或這版沒有 Google 用戶端 ID。 */
  data class NotConfigured(val missing: String) : SyncError
  /** 還沒用 Google 登入，或 refresh token 已經失效被清掉。 */
  data object SignInRequired : SyncError
  /** 使用者在 Google 帳號選擇畫面按了取消。 */
  data object GoogleCancelled : SyncError
  /** 這支手機沒有可選的 Google 帳號。 */
  data object NoGoogleAccount : SyncError
  /** Credential Manager 或 Google Play 服務用不了；[code] 是例外型別，給回報問題用。 */
  data class GoogleUnavailable(val code: String) : SyncError
  /** 金鑰不對（"API key not valid"）。 */
  data object BadApiKey : SyncError
  /** 帳號問題：INVALID_IDP_RESPONSE、USER_DISABLED、OPERATION_NOT_ALLOWED… */
  data class AccountRefused(val code: String) : SyncError
  /** Firestore 規則沒貼、或專案沒開 Firestore。 */
  data class PermissionDenied(val detail: String) : SyncError
  /** 換過 token 還是 401。 */
  data object Unauthenticated : SyncError
  data class Network(val message: String) : SyncError
  data class Server(val status: Int, val code: String) : SyncError
  /** 雲端那份不是看得懂的備份（例如新版 App 寫的）。 */
  data class BadRemote(val message: String) : SyncError
  /** 「從雲端還原」但雲端還沒有資料。 */
  data object NoRemote : SyncError
  /** 前提條件連續失敗：別台一直在改同一份文件。 */
  data object Contended : SyncError
}

class SyncException(val error: SyncError) : Exception(error.toString())

/** [updatedAt] 是寫的那台的內容改動時間（我們自己的欄位）；[updateTime] 是 Firestore 伺服器記的文件時間，同步比的是它。 */
data class RemoteState(val payload: BackupPayload, val updatedAt: Instant, val updateTime: Instant)

sealed interface SyncOutcome {
  data class Pushed(val updatedAt: Instant) : SyncOutcome
  data class Pulled(val updatedAt: Instant) : SyncOutcome
  data object UpToDate : SyncOutcome
  /** 兩邊都改過：不自動決定，畫面問要哪一份，再呼叫 [FirebaseSync.resolve]。 */
  data class Conflict(
    val remote: BackupPayload,
    val remoteUpdatedAt: Instant,
    val remoteUpdateTime: Instant,
    val local: BackupPayload,
    val localUpdatedAt: Instant,
  ) : SyncOutcome
}

sealed interface SyncStatus {
  data object Idle : SyncStatus
  data object Running : SyncStatus
  data class Done(val outcome: SyncOutcome, val at: Instant) : SyncStatus
  data class Failed(val error: SyncError, val at: Instant) : SyncStatus
}

class FirebaseEndpoints(
  val identity: String = "https://identitytoolkit.googleapis.com",
  val secureToken: String = "https://securetoken.googleapis.com",
  val firestore: String = "https://firestore.googleapis.com",
) {
  val origins: Set<String> get() = setOf(identity, secureToken, firestore)
}

/**
 * Firebase Auth＋Firestore 的 REST，規格在 docs/同步與更新.md〈Firebase 同步〉。整份備份當一個字串存在
 * `users/<uid>/ladder/state` 的 payload 欄位（文件路徑必須是偶數段）。誰比較新不看時間戳，看 Firestore 文件的 updateTime
 * 跟這台記的 syncBase、再加 dirty 旗標（決策表在 docs/同步與更新.md〈多裝置自動同步〉）；上傳一律帶前提條件。
 *
 * 官方文件（2026-11-30 查）：
 * - Auth REST：https://firebase.google.com/docs/reference/rest/auth （signInWithIdp 回 idToken、refreshToken、localId、email、expiresIn；
 *   securetoken 回 id_token、refresh_token、user_id、expires_in；錯誤是 `{"error":{"code","message"}}`）
 * - Google 的 ID token 來自 Credential Manager（[GoogleSignIn]）：
 *   https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation
 * - 寫入用 `documents:commit`（POST）＋updateMask，不用規格寫的 PATCH：HttpURLConnection 不支援 PATCH 方法，文件與欄位結果相同。
 *   https://firebase.google.com/docs/firestore/reference/rest/v1/projects.databases.documents/commit
 *
 * 除了 [signInWithGoogle]、[signOut]（要跳系統畫面，是 suspend），每個公開函式都是同步網路呼叫，不能在主執行緒；同一時間只跑一個。
 * 只有 Google 登入：本機只留 refresh token，沒有密碼。
 */
class FirebaseSync(
  private val store: Store,
  private val backup: BackupStore,
  private val http: Http = Http(FirebaseEndpoints().origins),
  private val endpoints: FirebaseEndpoints = FirebaseEndpoints(),
  private val defaultProjectId: String = BuildConfig.FIREBASE_PROJECT_ID,
  private val defaultApiKey: String = BuildConfig.FIREBASE_API_KEY,
  private val google: GoogleSignIn = CredentialManagerGoogleSignIn(),
  private val googleWebClientId: String = BuildConfig.GOOGLE_WEB_CLIENT_ID,
  private val clock: () -> Instant = Instant::now,
) {
  private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
  val status: StateFlow<SyncStatus> = _status.asStateFlow()

  private var session: Session? = null

  private class Session(val uid: String, val idToken: String, val expiresAt: Instant)

  private class Config(val projectId: String, val apiKey: String)

  /** 這版有沒有 Google 用戶端 ID；沒有就不能登入（設定頁把按鈕停用）。 */
  val googleConfigured: Boolean get() = googleWebClientId.isNotBlank()

  /** 專案 ID、金鑰（或建置內建）都有，而且已經用 Google 登入。 */
  fun isConfigured(): Boolean = runCatching { config(); store.signedIn.value }.getOrDefault(false)

  /** 跳出 Google 帳號選擇，再換成 Firebase 的登入；回傳 uid。取消、沒帳號、網路錯誤都丟分好類的 [SyncException]。 */
  suspend fun signInWithGoogle(context: Context): String {
    if (!googleConfigured) failed(SyncError.NotConfigured("Google 用戶端 ID"))
    _status.value = SyncStatus.Running
    val idToken = try {
      google.idToken(context, googleWebClientId)
    } catch (e: SyncException) {
      failed(e.error)
    }
    return withContext(Dispatchers.IO) { signInWithGoogleIdToken(idToken) }
  }

  /** 拿 Google 的 ID token 換 Firebase 的登入（accounts:signInWithIdp），記下 refresh token 與 email。 */
  @Synchronized
  fun signInWithGoogleIdToken(googleIdToken: String): String = op { idpSignIn(config(), googleIdToken).uid }

  @Synchronized
  fun pull(): RemoteState? = op { fetchRemote() }

  /** 一輪同步：先 GET，再照決策表上傳、套用、什麼都不做，或回 [SyncOutcome.Conflict]。 */
  @Synchronized
  fun syncNow(): SyncOutcome = op { round() }

  /** 衝突後的選擇。用雲端：先把這台寫成 backup.before-sync.json 再套用；用這台：帶「雲端還是你看到的那份」的前提條件上傳，雲端又變了就重跑一輪。 */
  @Synchronized
  fun resolve(conflict: SyncOutcome.Conflict, keepRemote: Boolean): SyncOutcome = op {
    val seq = store.changeCount()
    if (keepRemote) {
      applyRemote(RemoteState(conflict.remote, conflict.remoteUpdatedAt, conflict.remoteUpdateTime), seq)
    } else {
      upload(seq, Precondition.At(conflict.remoteUpdateTime)) ?: round()
    }
  }

  /** 「從雲端還原」：不管 dirty，直接用雲端那份。 */
  @Synchronized
  fun restoreFromCloud(): SyncOutcome.Pulled = op {
    val seq = store.changeCount()
    val remote = fetchRemote() ?: throw SyncException(SyncError.NoRemote)
    applyRemote(remote, seq)
  }

  /** 登出：丟掉 refresh token 與 email，並請系統忘掉這次選的帳號。 */
  suspend fun signOut(context: Context) {
    withContext(Dispatchers.IO) { signOutLocal() }
    google.clear(context)
  }

  @Synchronized
  private fun signOutLocal() {
    session = null
    store.clearSession()
  }

  private fun failed(error: SyncError): Nothing {
    _status.value = SyncStatus.Failed(error, clock())
    throw SyncException(error)
  }

  private inline fun <T> op(block: () -> T): T {
    _status.value = SyncStatus.Running
    try {
      val out = block()
      _status.value = SyncStatus.Done(out as? SyncOutcome ?: SyncOutcome.UpToDate, clock())
      return out
    } catch (e: SyncException) {
      _status.value = SyncStatus.Failed(e.error, clock())
      throw e
    } catch (e: HostNotAllowedException) {
      val err = SyncError.Network(e.message ?: "")
      _status.value = SyncStatus.Failed(err, clock())
      throw SyncException(err)
    } catch (e: IOException) {
      val err = SyncError.Network(e.message ?: e::class.java.simpleName)
      _status.value = SyncStatus.Failed(err, clock())
      throw SyncException(err)
    }
  }

  private fun round(): SyncOutcome {
    repeat(MAX_ROUNDS) {
      val uid = uid()
      val seq = store.changeCount()
      val remote = fetchRemote()
      val st = store.sync.value
      val base = st.syncBase.takeIf { st.baseUid == uid }?.let { runCatching { Instant.parse(it) }.getOrNull() }
      // 沒有 base（沒同步過、或換了帳號）：空機器視為沒改過，用過的機器視為改過，不然會用雲端蓋掉登入前記的資料。
      val dirty = if (base == null) store.hasUserContent() else st.dirty
      when {
        remote == null -> upload(seq, Precondition.NotExists)?.let { return it }
        base != null && remote.updateTime == base ->
          if (!dirty) return SyncOutcome.UpToDate else upload(seq, Precondition.At(remote.updateTime))?.let { return it }
        !dirty -> {
          // 這台有、雲端沒有的金鑰套用時會留下來，這台就跟雲端不一樣了：標成要上傳，下一圈帶著金鑰傳上去
          // （先貼金鑰才登入的新機器第一輪是套用雲端，不這樣做金鑰永遠傳不上去；2026-11-30 使用者實機：「API還不是不會同步」）
          val keepsSecrets = store.keepsLocalSecrets(remote.payload)
          val pulled = applyRemote(remote, seq)
          if (!keepsSecrets) return pulled
          store.markSecretsUnsynced()
        }
        else -> return SyncOutcome.Conflict(remote.payload, remote.updatedAt, remote.updateTime, store.toBackup(forCloud = true), store.contentUpdatedAt.value)
      }
    }
    throw SyncException(SyncError.Contended)
  }

  private fun applyRemote(remote: RemoteState, seqAtStart: Long): SyncOutcome.Pulled {
    backup.write(store.toBackup(), BackupSlot.BEFORE_SYNC)
    store.applyBackup(remote.payload, ChangeOrigin.SYNC, remote.updatedAt)
    store.markSynced(uid(), remote.updateTime.toString(), seqAtStart, SyncDirection.DOWN, clock())
    return SyncOutcome.Pulled(remote.updatedAt)
  }

  private sealed interface Precondition {
    data object NotExists : Precondition
    data class At(val updateTime: Instant) : Precondition
  }

  /** 前提條件不符（別台剛寫過）回 null，呼叫端重跑一輪。 */
  private fun upload(seqAtStart: Long, pre: Precondition): SyncOutcome.Pushed? {
    val cfg = config()
    val updatedAt = store.contentUpdatedAt.value
    val body = buildJsonObject {
      putJsonArray("writes") {
        add(
          buildJsonObject {
            putJsonObject("update") {
              put("name", docName(cfg))
              putJsonObject("fields") {
                putJsonObject("payload") { put("stringValue", BackupCodec.encode(store.toBackup(forCloud = true))) }
                putJsonObject("updatedAt") { put("timestampValue", updatedAt.toString()) }
              }
            }
            putJsonObject("updateMask") {
              putJsonArray("fieldPaths") {
                add("payload")
                add("updatedAt")
              }
            }
            putJsonObject("currentDocument") {
              when (pre) {
                Precondition.NotExists -> put("exists", false)
                is Precondition.At -> put("updateTime", pre.updateTime.toString())
              }
            }
          },
        )
      }
    }
    val url = "${endpoints.firestore}/v1/projects/${cfg.projectId}/databases/(default)/documents:commit"
    val r = firestore("POST", url, body.toString().toByteArray(Charsets.UTF_8))
    if (!r.ok) {
      if (isPreconditionFailure(r)) return null
      throw firestoreError(r)
    }
    val wrote = parse(r)["writeResults"]?.jsonArray?.firstOrNull()?.jsonObject?.str("updateTime")?.let { runCatching { Instant.parse(it) }.getOrNull() }
      ?: throw SyncException(SyncError.Server(r.status, "回應缺 updateTime"))
    store.markSynced(uid(), wrote.toString(), seqAtStart, SyncDirection.UP, clock())
    return SyncOutcome.Pushed(updatedAt)
  }

  private fun isPreconditionFailure(r: HttpResponse): Boolean {
    val st = runCatching { parse(r)["error"]?.jsonObject?.get("status")?.jsonPrimitive?.contentOrNull }.getOrNull()
    return r.status == 409 || st == "FAILED_PRECONDITION" || st == "ALREADY_EXISTS" || st == "ABORTED"
  }

  private fun fetchRemote(): RemoteState? {
    val cfg = config()
    val r = firestore("GET", "${endpoints.firestore}/v1/${docName(cfg)}", null)
    if (r.status == 404) return null
    if (!r.ok) throw firestoreError(r)
    val doc = parse(r)
    val updateTime = doc.str("updateTime").let { runCatching { Instant.parse(it) }.getOrNull() }
      ?: throw SyncException(SyncError.BadRemote("回應不是一份文件"))
    val fields = doc["fields"]?.jsonObject
    val payloadText = fields?.get("payload")?.jsonObject?.get("stringValue")?.jsonPrimitive?.contentOrNull
      ?: throw SyncException(SyncError.BadRemote("沒有 payload"))
    val at = fields["updatedAt"]?.jsonObject?.get("timestampValue")?.jsonPrimitive?.contentOrNull
      ?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: Instant.EPOCH
    val payload = try {
      BackupCodec.decode(payloadText)
    } catch (e: BackupFormatException) {
      throw SyncException(SyncError.BadRemote(e.message ?: ""))
    }
    return RemoteState(payload, at, updateTime)
  }

  /** 401 時換一次 token 再試；還是 401 才算失敗。 */
  private fun firestore(method: String, url: String, body: ByteArray?): HttpResponse {
    repeat(2) { attempt ->
      val token = idToken(refresh = attempt > 0)
      val headers = buildMap {
        put("Authorization", "Bearer $token")
        if (body != null) put("Content-Type", "application/json; charset=utf-8")
      }
      val r = http.send(method, url, headers, body)
      if (r.status != 401) return r
      session = null
    }
    throw SyncException(SyncError.Unauthenticated)
  }

  private fun idToken(refresh: Boolean = false): String {
    val cfg = config()
    session?.takeIf { !refresh && it.expiresAt.isAfter(clock().plusSeconds(60)) }?.let { return it.idToken }
    val rt = store.refreshToken()
    if (rt.isEmpty()) throw SyncException(SyncError.SignInRequired)
    return exchangeRefreshToken(cfg, rt).idToken
  }

  /** refresh token 失效（撤銷、帳號被刪或停用）就清掉並要求重新登入；其他失敗（伺服器暫時錯）不清。 */
  private fun exchangeRefreshToken(cfg: Config, refreshToken: String): Session {
    val form = "grant_type=refresh_token&refresh_token=${URLEncoder.encode(refreshToken, "UTF-8")}"
    val r = http.send(
      "POST",
      "${endpoints.secureToken}/v1/token?key=${enc(cfg.apiKey)}",
      mapOf("Content-Type" to "application/x-www-form-urlencoded"),
      form.toByteArray(Charsets.UTF_8),
    )
    if (!r.ok) {
      val code = errorCode(r)
      if (code.startsWith("API key not valid")) throw SyncException(SyncError.BadApiKey)
      if (code in DEAD_REFRESH_TOKEN) {
        signOutLocal()
        throw SyncException(SyncError.SignInRequired)
      }
      throw SyncException(SyncError.Server(r.status, code))
    }
    val o = parse(r)
    val s = Session(
      uid = o.str("user_id"),
      idToken = o.str("id_token"),
      expiresAt = clock().plusSeconds(o.str("expires_in").toLongOrNull() ?: 3600),
    )
    store.setSession(store.sync.value.email, s.uid, o.str("refresh_token").ifEmpty { refreshToken })
    session = s
    return s
  }

  private fun idpSignIn(cfg: Config, googleIdToken: String): Session {
    val body = buildJsonObject {
      put("postBody", "id_token=${enc(googleIdToken)}&providerId=google.com")
      put("requestUri", "http://localhost")
      put("returnIdpCredential", true)
      put("returnSecureToken", true)
    }.toString().toByteArray(Charsets.UTF_8)
    val r = http.send(
      "POST",
      "${endpoints.identity}/v1/accounts:signInWithIdp?key=${enc(cfg.apiKey)}",
      mapOf("Content-Type" to "application/json; charset=utf-8"),
      body,
    )
    if (!r.ok) throw SyncException(authError(r.status, errorCode(r)))
    val o = parse(r)
    val idToken = o.str("idToken")
    val refreshToken = o.str("refreshToken")
    val uid = o.str("localId")
    if (idToken.isEmpty() || refreshToken.isEmpty() || uid.isEmpty()) throw SyncException(SyncError.Server(r.status, "回應缺 token"))
    val s = Session(uid, idToken, clock().plusSeconds(o.str("expiresIn").toLongOrNull() ?: 3600))
    store.setSession(o.str("email"), uid, refreshToken)
    session = s
    return s
  }

  private fun authError(status: Int, code: String): SyncError = when {
    code.startsWith("API key not valid") -> SyncError.BadApiKey
    code.isNotEmpty() && status == 400 -> SyncError.AccountRefused(code)
    else -> SyncError.Server(status, code)
  }

  private fun firestoreError(r: HttpResponse): SyncException {
    val err = runCatching { parse(r)["error"]?.jsonObject }.getOrNull()
    val st = err?.get("status")?.jsonPrimitive?.contentOrNull ?: ""
    val msg = err?.get("message")?.jsonPrimitive?.contentOrNull ?: ""
    return SyncException(
      when {
        r.status == 403 || st == "PERMISSION_DENIED" -> SyncError.PermissionDenied(msg)
        else -> SyncError.Server(r.status, st.ifEmpty { msg })
      },
    )
  }

  private fun config(): Config {
    val s = store.settings.value
    val projectId = s.firebaseProjectId.ifBlank { defaultProjectId }.trim()
    val apiKey = s.firebaseApiKey.ifBlank { defaultApiKey }.trim()
    if (projectId.isEmpty()) throw SyncException(SyncError.NotConfigured("專案 ID"))
    if (apiKey.isEmpty()) throw SyncException(SyncError.NotConfigured("Web API 金鑰"))
    return Config(projectId, apiKey)
  }

  private fun uid(): String = session?.uid ?: run {
    idToken()
    session!!.uid
  }

  private fun docName(cfg: Config): String = "projects/${cfg.projectId}/databases/(default)/documents/users/${uid()}/ladder/state"

  private fun parse(r: HttpResponse): JsonObject =
    runCatching { JSON.parseToJsonElement(r.text).jsonObject }.getOrElse { throw SyncException(SyncError.Server(r.status, "回應不是 JSON")) }

  /** Identity Toolkit 的 message 可能是 "INVALID_IDP_RESPONSE : Invalid Idp Response…"，只取代碼。 */
  private fun errorCode(r: HttpResponse): String {
    val msg = runCatching { JSON.parseToJsonElement(r.text).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull }
      .getOrNull() ?: return ""
    return if (msg.startsWith("API key not valid")) msg else msg.substringBefore(" ").trim()
  }

  private fun JsonObject.str(key: String): String = this[key]?.jsonPrimitive?.contentOrNull ?: ""

  private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

  private companion object {
    const val MAX_ROUNDS = 3
    val JSON = Json { ignoreUnknownKeys = true }

    /** securetoken 說這個 refresh token 再也換不到 token 的代碼；其餘代碼（INVALID_GRANT_TYPE 之類）是程式或伺服器的問題。 */
    val DEAD_REFRESH_TOKEN = setOf("TOKEN_EXPIRED", "USER_DISABLED", "USER_NOT_FOUND", "INVALID_REFRESH_TOKEN")
  }
}
