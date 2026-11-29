package app.ladder.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import app.ladder.BuildConfig
import app.ladder.net.HostNotAllowedException
import app.ladder.net.Http
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 發行者公鑰（64 位元組 x‖y 的 hex），跟 Rust `update::PUBLIC_KEY` 同一把；私鑰在專案根的 `keys\update-signing.key`。
 * 空字串的公鑰一律回 NotConfigured。
 */
object UpdateKeys {
  const val PUBLIC_KEY_HEX = "a7cf12178430d3043209b9a16264103bc0d9f1520ece2d2d87913010b6fd8daef99fe0f3c386adce915a3982585df3a6ec0a8c02731b932fb9b1b50838fc2369"
}

sealed interface UpdateError {
  data object NotConfigured : UpdateError
  data class Network(val message: String) : UpdateError
  data class HostNotAllowed(val origin: String) : UpdateError
  data class Malformed(val what: String) : UpdateError
  data object BadSignature : UpdateError
  data class TagMismatch(val tag: String, val version: String) : UpdateError
  data object NoAndroidAsset : UpdateError
  data class SizeMismatch(val expected: Long, val actual: Long) : UpdateError
  data object HashMismatch : UpdateError
}

class UpdateException(val error: UpdateError) : IOException(error.toString())

sealed interface UpdateResult {
  data class Available(val version: String, val notes: String, val apkUrl: String, val size: Long, val sha256: String) : UpdateResult
  data class UpToDate(val current: String, val latest: String) : UpdateResult
  data class Failed(val error: UpdateError) : UpdateResult
}

/**
 * GitHub Releases 的自動更新，規格在 docs/同步與更新.md〈自動更新〉：
 * releases/latest → 下載 update.json＋update.sig → 驗簽 → version 跟 tag 一致 → 比現在新才回 [UpdateResult.Available]。
 * 只連 [ORIGINS]（含轉址）；GitHub 2025 起把 release 檔從 objects.githubusercontent.com 改轉到 release-assets.githubusercontent.com，兩個都放行。
 * 同步網路呼叫，不能在主執行緒。
 */
class UpdateChecker(
  private val cacheDir: File,
  private val lastChecked: () -> Instant?,
  private val markChecked: (Instant) -> Unit,
  private val http: Http = Http(ORIGINS),
  private val repo: String = BuildConfig.UPDATE_REPO,
  private val currentVersion: String = BuildConfig.VERSION_NAME,
  private val publicKeyHex: String = UpdateKeys.PUBLIC_KEY_HEX,
  private val apiBase: String = API_BASE,
  private val clock: () -> Instant = Instant::now,
) {
  /** 24 小時內查過（成功的那次）就回 null，不打網路。 */
  fun checkIfDue(): UpdateResult? {
    val last = lastChecked()
    if (last != null && Duration.between(last, clock()) < Duration.ofHours(24)) return null
    return check()
  }

  fun check(): UpdateResult {
    if (publicKeyHex.isBlank()) return UpdateResult.Failed(UpdateError.NotConfigured)
    return try {
      val out = checkOrThrow()
      markChecked(clock())
      out
    } catch (e: UpdateException) {
      UpdateResult.Failed(e.error)
    } catch (e: HostNotAllowedException) {
      UpdateResult.Failed(UpdateError.HostNotAllowed(e.origin))
    } catch (e: IOException) {
      UpdateResult.Failed(UpdateError.Network(e.message ?: e::class.java.simpleName))
    }
  }

  /**
   * 下載到 cache/updates/，大小與 SHA-256 都對才換上正式檔名並回傳；已經有對的檔就直接用。
   * 不對丟 [UpdateException]（SizeMismatch／HashMismatch），暫存檔會刪掉。
   */
  fun download(a: UpdateResult.Available, onProgress: (Long) -> Unit = {}): File {
    val dir = File(cacheDir, "updates").apply { mkdirs() }
    val target = File(dir, "ladder-0050-${a.version}.apk")
    if (target.isFile && target.length() == a.size && sha256(target) == a.sha256.lowercase()) return target
    val part = File(dir, target.name + ".part")
    try {
      http.download(a.apkUrl, part, mapOf("Accept" to "application/octet-stream"), onProgress = onProgress)
      if (part.length() != a.size) throw UpdateException(UpdateError.SizeMismatch(a.size, part.length()))
      if (sha256(part) != a.sha256.lowercase()) throw UpdateException(UpdateError.HashMismatch)
      target.delete()
      if (!part.renameTo(target)) throw IOException("無法換上 ${target.name}")
      return target
    } finally {
      part.delete()
    }
  }

  private fun checkOrThrow(): UpdateResult {
    val rel = http.send("GET", "$apiBase/repos/$repo/releases/latest", mapOf("Accept" to "application/vnd.github+json"))
    if (rel.status == 404) return UpdateResult.UpToDate(currentVersion, currentVersion)
    if (!rel.ok) throw UpdateException(UpdateError.Network("GitHub HTTP ${rel.status}"))
    val release = obj(rel.text, "release")
    val tag = release.str("tag_name") ?: throw UpdateException(UpdateError.Malformed("tag_name"))
    val assets = (release["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    fun asset(name: String): JsonObject? = assets.firstOrNull { it.str("name") == name }
    fun fetch(name: String): ByteArray {
      val url = asset(name)?.str("browser_download_url") ?: throw UpdateException(UpdateError.Malformed(name))
      val r = http.send("GET", url, mapOf("Accept" to "application/octet-stream"), maxRedirects = 5, maxBytes = 256 * 1024)
      if (!r.ok) throw UpdateException(UpdateError.Network("$name HTTP ${r.status}"))
      return r.body
    }
    val manifestBytes = fetch(MANIFEST)
    val sig = fetch(SIGNATURE).toString(Charsets.US_ASCII)
    if (!UpdateVerifier.verify(publicKeyHex, manifestBytes, sig)) throw UpdateException(UpdateError.BadSignature)
    val manifest = obj(manifestBytes.toString(Charsets.UTF_8), MANIFEST)
    if (manifest.str("product") != PRODUCT) throw UpdateException(UpdateError.Malformed("product"))
    val version = manifest.str("version") ?: throw UpdateException(UpdateError.Malformed("version"))
    if (tag.removePrefix("v") != version) throw UpdateException(UpdateError.TagMismatch(tag, version))
    if (SemVer.compare(version, currentVersion) <= 0) return UpdateResult.UpToDate(currentVersion, version)
    val android = manifest["android"] as? JsonObject ?: throw UpdateException(UpdateError.NoAndroidAsset)
    val file = android.str("file") ?: throw UpdateException(UpdateError.NoAndroidAsset)
    val size = android["size"]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() } ?: throw UpdateException(UpdateError.Malformed("android.size"))
    val sha = android.str("sha256")?.takeIf { it.length == 64 } ?: throw UpdateException(UpdateError.Malformed("android.sha256"))
    val apkUrl = asset(file)?.str("browser_download_url") ?: throw UpdateException(UpdateError.NoAndroidAsset)
    val notes = (manifest["notes"] as? JsonObject)?.let { it.str("zh-TW") ?: it.values.firstOrNull()?.let { v -> runCatching { v.jsonPrimitive.contentOrNull }.getOrNull() } } ?: ""
    return UpdateResult.Available(version, notes, apkUrl, size, sha.lowercase())
  }

  private fun sha256(f: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
      val buf = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buf)
        if (n < 0) break
        md.update(buf, 0, n)
      }
    }
    return UpdateVerifier.hex(md.digest())
  }

  private fun obj(text: String, what: String): JsonObject =
    runCatching { JSON.parseToJsonElement(text).jsonObject }.getOrElse { throw UpdateException(UpdateError.Malformed(what)) }

  private fun JsonObject.str(k: String): String? = this[k]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }

  companion object {
    const val API_BASE = "https://api.github.com"
    const val PRODUCT = "ladder-0050"
    const val MANIFEST = "update.json"
    const val SIGNATURE = "update.sig"
    val ORIGINS = setOf(
      API_BASE,
      "https://github.com",
      "https://objects.githubusercontent.com",
      "https://release-assets.githubusercontent.com",
    )
    private val JSON = Json { ignoreUnknownKeys = true }
  }
}

/** "x.y.z"，可帶 "-rc1" 之類的後綴（有後綴的比同號正式版舊）。認不得的段當 0。 */
object SemVer {
  fun compare(a: String, b: String): Int {
    val (na, pa) = split(a)
    val (nb, pb) = split(b)
    for (i in 0 until maxOf(na.size, nb.size)) {
      val c = na.getOrElse(i) { 0 }.compareTo(nb.getOrElse(i) { 0 })
      if (c != 0) return c
    }
    return when {
      pa == pb -> 0
      pa.isEmpty() -> 1
      pb.isEmpty() -> -1
      else -> pa.compareTo(pb)
    }
  }

  private fun split(v: String): Pair<List<Int>, String> {
    val core = v.trim().removePrefix("v")
    val main = core.substringBefore('-')
    val pre = if ('-' in core) core.substringAfter('-') else ""
    return main.split('.').map { it.toIntOrNull() ?: 0 } to pre
  }
}

/** 畫面開安裝程式用。authority 要跟 AndroidManifest 的 provider 一致。 */
object UpdateInstaller {
  fun uri(context: Context, apk: File): Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)

  fun installIntent(context: Context, apk: File): Intent =
    Intent(Intent.ACTION_VIEW)
      .setDataAndType(uri(context, apk), "application/vnd.android.package-archive")
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
}
