package app.ladder.sync

import android.app.Application
import android.content.Context
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.NoCredentialException
import app.ladder.backup.DirectoryFolder
import app.ladder.backup.LocalFileBackup
import app.ladder.net.Http
import app.ladder.testing.FakeServer
import app.ladder.testing.MutableClock
import app.ladder.testing.Reply
import app.ladder.testing.newStore
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Credential Manager 那層換成假的，驗證取消、沒帳號、網路錯誤都變成畫面看得懂的 [SyncError]，不閃退。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GoogleSignInFlowTest {
  @get:Rule val tmp = TemporaryFolder()

  private class FakeGoogle(var result: () -> String) : GoogleSignIn {
    var requestedClientId: String? = null
    var cleared = 0

    override suspend fun idToken(context: Context, serverClientId: String): String {
      requestedClientId = serverClientId
      return result()
    }

    override suspend fun clear(context: Context) {
      cleared++
    }
  }

  private val servers = mutableListOf<FakeServer>()

  @After fun stop() = servers.forEach { it.close() }

  private class Env(val sync: FirebaseSync, val store: app.ladder.store.Store, val google: FakeGoogle, val server: FakeServer)

  private fun env(webClientId: String = "web-client.apps.googleusercontent.com", google: FakeGoogle = FakeGoogle { "google-id-me@example.com" }): Env {
    val server = FakeServer { r ->
      if (r.path.contains("signInWithIdp")) {
        Reply(200, """{"localId":"uid-1","email":"me@example.com","idToken":"id-1","refreshToken":"refresh-uid-1","expiresIn":"3600"}""")
      } else {
        Reply(404, "{}")
      }
    }.also { servers += it }
    val clock = MutableClock()
    val store = newStore(tmp.newFolder(), clock)
    val files = LocalFileBackup(DirectoryFolder(tmp.newFolder()))
    val ep = FirebaseEndpoints(server.origin, server.origin, server.origin)
    val sync = FirebaseSync(store, files, Http(setOf(server.origin)), ep, "proj-x", "key-x", google, webClientId, clock)
    return Env(sync, store, google, server)
  }

  private val context: Context get() = RuntimeEnvironment.getApplication()

  @Test fun `登入成功：用建置的 Web 用戶端 ID 要 token，換成 Firebase 登入`() = runBlocking {
    val e = env()
    val uid = e.sync.signInWithGoogle(context)
    assertEquals("web-client.apps.googleusercontent.com", e.google.requestedClientId)
    assertEquals("uid-1", uid)
    assertTrue(e.store.signedIn.value)
    assertEquals("me@example.com", e.store.sync.value.email)
  }

  @Test fun `使用者取消：狀態是 Failed 的 GoogleCancelled，沒有登入也沒有打網路`() = runBlocking {
    val e = env(google = FakeGoogle { throw SyncException(SyncError.GoogleCancelled) })
    val err = runCatching { e.sync.signInWithGoogle(context) }.exceptionOrNull() as SyncException
    assertEquals(SyncError.GoogleCancelled, err.error)
    assertEquals(SyncError.GoogleCancelled, (e.sync.status.value as SyncStatus.Failed).error)
    assertFalse(e.store.signedIn.value)
    assertEquals(0, e.server.requests.size)
  }

  @Test fun `沒有 Google 帳號：狀態是 NoGoogleAccount`() = runBlocking {
    val e = env(google = FakeGoogle { throw SyncException(SyncError.NoGoogleAccount) })
    runCatching { e.sync.signInWithGoogle(context) }
    assertEquals(SyncError.NoGoogleAccount, (e.sync.status.value as SyncStatus.Failed).error)
  }

  @Test fun `這版沒有 Google 用戶端 ID：不開系統畫面，直接回未設定`() = runBlocking {
    val e = env(webClientId = "")
    assertFalse(e.sync.googleConfigured)
    val err = runCatching { e.sync.signInWithGoogle(context) }.exceptionOrNull() as SyncException
    assertEquals(SyncError.NotConfigured("Google 用戶端 ID"), err.error)
    assertEquals(null, e.google.requestedClientId)
  }

  @Test fun `登出：清掉本機登入並通知系統忘掉帳號`() = runBlocking {
    val e = env()
    e.sync.signInWithGoogle(context)
    e.sync.signOut(context)
    assertFalse(e.store.signedIn.value)
    assertEquals("", e.store.sync.value.email)
    assertEquals(1, e.google.cleared)
    assertFalse(e.sync.isConfigured())
  }

  @Test fun `Credential Manager 的例外對應成分好類的錯誤`() {
    assertEquals(SyncError.GoogleCancelled, googleErrorOf(GetCredentialCancellationException("Activity is cancelled by the user")))
    assertEquals(SyncError.NoGoogleAccount, googleErrorOf(NoCredentialException("No credentials available")))
    assertTrue(googleErrorOf(IOException("unreachable")) is SyncError.Network)
    assertTrue(googleErrorOf(GetCredentialProviderConfigurationException("no provider")) is SyncError.GoogleUnavailable)
    assertEquals(SyncError.GoogleUnavailable("IllegalStateException"), googleErrorOf(IllegalStateException("boom")))
  }

  @Test fun `每種錯誤都有中文說明，沒有英文代碼當全部內容`() {
    val errors = listOf(
      SyncError.SignInRequired, SyncError.GoogleCancelled, SyncError.NoGoogleAccount, SyncError.GoogleUnavailable("X"),
      SyncError.NotConfigured("Google 用戶端 ID"), SyncError.Network("x"), SyncError.AccountRefused("INVALID_IDP_RESPONSE"),
      SyncError.AccountRefused("OPERATION_NOT_ALLOWED"), SyncError.Unauthenticated,
    )
    for (e in errors) {
      val text = app.ladder.ui.Texts.syncError(e)
      assertTrue("$e → $text", text.any { it in '一'..'鿿' })
    }
    assertEquals("請重新用 Google 登入", app.ladder.ui.Texts.syncError(SyncError.SignInRequired))
    assertThrows(SyncException::class.java) { throw SyncException(SyncError.GoogleCancelled) }
  }
}
