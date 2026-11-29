package app.ladder.update

import app.ladder.net.Http
import app.ladder.testing.FakeServer
import app.ladder.testing.MutableClock
import app.ladder.testing.Reply
import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import kotlinx.serialization.json.Json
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

class UpdateCheckerTest {
  @get:Rule val tmp = TemporaryFolder()

  private val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
  private val pubHex: String = (keys.public as ECPublicKey).w.let { UpdateVerifier.hex(fixed32(it.affineX) + fixed32(it.affineY)) }
  private val apk = ByteArray(300_000) { (it * 31 % 251).toByte() }

  private fun fixed32(v: BigInteger): ByteArray = v.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }

  private fun sign(message: ByteArray): String {
    val der = Signature.getInstance("SHA256withECDSA").run {
      initSign(keys.private)
      update(UpdateVerifier.DOMAIN)
      update(message)
      sign()
    }
    return UpdateVerifier.hex(UpdateVerifier.derToRaw(der))
  }

  private fun manifest(version: String = "0.2.0", sha: String = UpdateVerifier.sha256Hex(apk), size: Int = apk.size) =
    """{"product":"ladder-0050","version":"$version","published":"2026-12-01T00:00:00Z",
       "windows":{"file":"Ladder0050-Setup-$version.exe","size":1,"sha256":"${"0".repeat(64)}"},
       "android":{"file":"ladder-0050-$version.apk","size":$size,"sha256":"$sha"},
       "notes":{"zh-TW":"修正尾盤預警"}}""".toByteArray(Charsets.UTF_8)

  /** 一個假 GitHub：release、轉址到 /cdn 的 update.json、簽章、APK。 */
  private inner class Gh(
    val tag: String = "v0.2.0",
    val manifestBytes: ByteArray = manifest(),
    val sigText: String = sign(manifestBytes),
    val apkBytes: ByteArray = apk,
    val manifestUrl: ((String) -> String)? = null,
    val redirectTo: ((String) -> String)? = null,
  ) {
    val server: FakeServer = FakeServer { r ->
      when (r.path) {
        "/repos/o/r/releases/latest" -> Reply(200, release())
        "/dl/update.json" -> Reply(302, ByteArray(0), mapOf("Location" to (redirectTo?.invoke(origin) ?: "/cdn/update.json")))
        "/cdn/update.json" -> Reply(200, manifestBytes)
        "/dl/update.sig" -> Reply(200, sigText)
        "/dl/apk" -> Reply(200, apkBytes, mapOf("Content-Type" to "application/octet-stream"))
        else -> Reply(404, "{}")
      }
    }.also { servers += it }
    val origin: String get() = server.origin

    private fun release() = """{"tag_name":"$tag","assets":[
        {"name":"update.json","size":${manifestBytes.size},"browser_download_url":"${manifestUrl?.invoke(origin) ?: "$origin/dl/update.json"}"},
        {"name":"update.sig","size":128,"browser_download_url":"$origin/dl/update.sig"},
        {"name":"ladder-0050-0.2.0.apk","size":${apk.size},"browser_download_url":"$origin/dl/apk"}]}"""

    fun checker(current: String = "0.1.0", key: String = pubHex, checkedAt: Instant? = null, clock: MutableClock = MutableClock()): Pair<UpdateChecker, MutableList<Instant>> {
      val marks = mutableListOf<Instant>()
      return UpdateChecker(
        cacheDir = tmp.root,
        lastChecked = { checkedAt },
        markChecked = { marks += it },
        http = Http(setOf(origin)),
        repo = "o/r",
        currentVersion = current,
        publicKeyHex = key,
        apiBase = origin,
        clock = clock,
      ) to marks
    }
  }

  private val servers = mutableListOf<FakeServer>()

  @After fun stop() = servers.forEach { it.close() }

  @Test fun `有新版：驗過簽章、跟過轉址，回版本、說明、APK 網址與雜湊`() {
    val gh = Gh()
    val (c, marks) = gh.checker()
    val a = c.check() as UpdateResult.Available
    assertEquals("0.2.0", a.version)
    assertEquals("修正尾盤預警", a.notes)
    assertEquals("${gh.origin}/dl/apk", a.apkUrl)
    assertEquals(apk.size.toLong(), a.size)
    assertEquals(UpdateVerifier.sha256Hex(apk), a.sha256)
    assertEquals(1, marks.size)
    assertEquals(1, gh.server.count("/cdn/update.json"))
  }

  @Test fun `簽章不對就拒絕`() {
    val gh = Gh(sigText = sign("別的內容".toByteArray()))
    assertEquals(UpdateResult.Failed(UpdateError.BadSignature), gh.checker().first.check())
    val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val otherHex = (other.public as ECPublicKey).w.let { UpdateVerifier.hex(fixed32(it.affineX) + fixed32(it.affineY)) }
    assertEquals(UpdateResult.Failed(UpdateError.BadSignature), Gh().checker(key = otherHex).first.check())
  }

  @Test fun `update json 的版本跟 tag 不一致就拒絕`() {
    val gh = Gh(tag = "v0.3.0")
    assertEquals(UpdateResult.Failed(UpdateError.TagMismatch("v0.3.0", "0.2.0")), gh.checker().first.check())
  }

  @Test fun `不比現在新就回已是最新（不降級）`() {
    assertEquals(UpdateResult.UpToDate("0.2.0", "0.2.0"), Gh().checker(current = "0.2.0").first.check())
    assertEquals(UpdateResult.UpToDate("0.10.0", "0.2.0"), Gh().checker(current = "0.10.0").first.check())
  }

  @Test fun `下載：大小與 SHA-256 都對才給檔，已下載的直接重用`() {
    val gh = Gh()
    val (c, _) = gh.checker()
    val a = c.check() as UpdateResult.Available
    val f = c.download(a)
    assertTrue(f.readBytes().contentEquals(apk))
    assertEquals("ladder-0050-0.2.0.apk", f.name)
    c.download(a)
    assertEquals(1, gh.server.count("/dl/apk"))
  }

  @Test fun `下載的 SHA-256 不符就丟錯、不留檔`() {
    val gh = Gh(apkBytes = apk.copyOf().also { it[10] = (it[10] + 1).toByte() })
    val (c, _) = gh.checker()
    val a = c.check() as UpdateResult.Available
    assertEquals(UpdateError.HashMismatch, assertThrows(UpdateException::class.java) { c.download(a) }.error)
    assertFalse(File(tmp.root, "updates/ladder-0050-0.2.0.apk").exists())
    assertFalse(File(tmp.root, "updates/ladder-0050-0.2.0.apk.part").exists())
  }

  @Test fun `下載的大小不符就丟錯`() {
    val gh = Gh(apkBytes = apk.copyOf(apk.size - 1))
    val (c, _) = gh.checker()
    val a = c.check() as UpdateResult.Available
    assertEquals(UpdateError.SizeMismatch(apk.size.toLong(), apk.size - 1L), assertThrows(UpdateException::class.java) { c.download(a) }.error)
  }

  @Test fun `白名單以外的下載網址或轉址目標都不連`() {
    val bad = Gh(manifestUrl = { "https://evil.example.com/update.json" })
    assertEquals(UpdateResult.Failed(UpdateError.HostNotAllowed("https://evil.example.com")), bad.checker().first.check())
    val hop = Gh(redirectTo = { "https://evil.example.com/cdn/update.json" })
    assertEquals(UpdateResult.Failed(UpdateError.HostNotAllowed("https://evil.example.com")), hop.checker().first.check())
  }

  @Test fun `24 小時內查過就不打網路；失敗不算查過`() {
    val clock = MutableClock(Instant.parse("2026-11-30T12:00:00Z"))
    val gh = Gh()
    assertNull(gh.checker(checkedAt = Instant.parse("2026-11-30T00:00:01Z"), clock = clock).first.checkIfDue())
    assertEquals(0, gh.server.requests.size)
    assertTrue(gh.checker(checkedAt = Instant.parse("2026-11-29T11:59:59Z"), clock = clock).first.checkIfDue() is UpdateResult.Available)

    val (failing, marks) = Gh(tag = "v9.9.9").checker()
    assertTrue(failing.check() is UpdateResult.Failed)
    assertEquals(0, marks.size)
  }

  @Test fun `公鑰還沒設定就不檢查`() {
    val gh = Gh()
    assertEquals(UpdateResult.Failed(UpdateError.NotConfigured), gh.checker(key = "").first.check())
    assertEquals(0, gh.server.requests.size)
  }

  /** docs/vectors/update_sample.*：0.1.0 發佈 dry-run 的產物，ladder-admin（Windows CNG）用真的發行私鑰簽的。 */
  @Test fun `ladder-admin 簽的 update json 用內建公鑰驗得過，整個檢查流程也接受`() {
    val json = javaClass.getResourceAsStream("/update_sample.json")!!.readBytes()
    val sig = javaClass.getResourceAsStream("/update_sample.sig")!!.readBytes().toString(Charsets.US_ASCII)
    assertTrue(UpdateVerifier.verify(UpdateKeys.PUBLIC_KEY_HEX, json, sig))
    val tampered = json.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
    assertFalse("改一個位元組就不能過", UpdateVerifier.verify(UpdateKeys.PUBLIC_KEY_HEX, tampered, sig))

    val m = Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject
    val version = m.getValue("version").jsonPrimitive.content
    val android = m.getValue("android").jsonObject
    var origin = ""
    val server = FakeServer { r ->
      when (r.path) {
        "/repos/o/r/releases/latest" -> Reply(200, """{"tag_name":"v$version","assets":[
            {"name":"update.json","size":${json.size},"browser_download_url":"$origin/dl/update.json"},
            {"name":"update.sig","size":${sig.length},"browser_download_url":"$origin/dl/update.sig"},
            {"name":"${android.getValue("file").jsonPrimitive.content}","size":${android.getValue("size")},"browser_download_url":"$origin/dl/apk"}]}""")
        "/dl/update.json" -> Reply(200, json)
        "/dl/update.sig" -> Reply(200, sig)
        else -> Reply(404, "{}")
      }
    }.also { servers += it }
    origin = server.origin
    val checker = UpdateChecker(
      cacheDir = tmp.root,
      lastChecked = { null },
      markChecked = {},
      http = Http(setOf(server.origin)),
      repo = "o/r",
      currentVersion = "0.0.9",
      apiBase = server.origin,
    )
    val a = checker.check() as UpdateResult.Available
    assertEquals(version, a.version)
    assertEquals(android.getValue("sha256").jsonPrimitive.content, a.sha256)
    assertEquals("$origin/dl/apk", a.apkUrl)
  }

  @Test fun `版本比較`() {
    assertTrue(SemVer.compare("0.10.0", "0.9.9") > 0)
    assertTrue(SemVer.compare("1.0.0", "1.0.0-rc1") > 0)
    assertEquals(0, SemVer.compare("v1.2.3", "1.2.3"))
  }
}
