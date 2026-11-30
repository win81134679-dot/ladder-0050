package app.ladder.sync

import android.app.Application
import android.content.Context
import app.ladder.BackupPayload
import app.ladder.Opening
import app.ladder.backup.DirectoryFolder
import app.ladder.backup.LocalFileBackup
import app.ladder.net.Http
import app.ladder.store.Store
import app.ladder.testing.FakeFirebase
import app.ladder.testing.FakeServer
import app.ladder.testing.MutableClock
import app.ladder.testing.newStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 觸發時機：每個時機各自證明有跑、不該跑的時候沒跑。用真的 [FirebaseSync] 對假後端，數 GET 與 commit。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AutoSyncTest {
  @get:Rule val tmp = TemporaryFolder()

  private val servers = mutableListOf<FakeServer>()
  private val scopes = mutableListOf<CoroutineScope>()

  @After fun stop() {
    scopes.forEach { it.cancel() }
    servers.forEach { it.close() }
  }

  private class FakeGoogle : GoogleSignIn {
    override suspend fun idToken(context: Context, serverClientId: String) = "google-id-me@example.com"
    override suspend fun clear(context: Context) {}
  }

  private class Env(val store: Store, val sync: FirebaseSync, val fb: FakeFirebase, val server: FakeServer, val clock: MutableClock, val auto: AutoSync) {
    val uid: String get() = store.sync.value.uid
    fun gets() = server.requests.count { it.method == "GET" }
    fun commits() = server.requests.count { it.path.endsWith("documents:commit") }
  }

  private fun env(
    fb: FakeFirebase = FakeFirebase(),
    signedIn: Boolean = true,
    syncOn: Boolean = true,
    intervalMs: Long = 600_000,
    delayMs: Long = 100,
  ): Env {
    val server = FakeServer(fb::handle).also { servers += it }
    val clock = MutableClock()
    val store = newStore(tmp.newFolder(), clock)
    store.updateSettings { it.copy(firebaseSync = syncOn) }
    val files = LocalFileBackup(DirectoryFolder(tmp.newFolder()))
    val ep = FirebaseEndpoints(server.origin, server.origin, server.origin)
    val sync = FirebaseSync(
      store, files, Http(setOf(server.origin)), ep,
      defaultProjectId = "proj-x", defaultApiKey = "key-x", google = FakeGoogle(), googleWebClientId = "web.apps.googleusercontent.com", clock = clock,
    )
    if (signedIn) sync.signInWithGoogleIdToken("google-id-me@example.com")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
    return Env(store, sync, fb, server, clock, AutoSync(store, sync, scope, delayMs = delayMs, intervalMs = intervalMs, clock = clock))
  }

  private fun eventually(what: String, cond: () -> Boolean) {
    val end = System.nanoTime() + 5_000_000_000L
    while (!cond()) {
      if (System.nanoTime() > end) fail("等不到：$what")
      Thread.sleep(20)
    }
  }

  @Test fun `內容改動後停一下才同步，連續改只跑一次`() {
    val e = env()
    e.auto.start()
    repeat(3) {
      e.store.setOpening(Opening(shares = it + 1.0))
      Thread.sleep(20)
    }
    eventually("上傳") { e.commits() == 1 }
    Thread.sleep(400)
    assertEquals(1, e.commits())
    assertEquals(3.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
  }

  @Test fun `套用雲端那份不算改動，不會觸發上傳`() {
    val e = env()
    e.auto.start()
    e.fb.remote(e.uid, BackupPayload(opening = Opening(shares = 50.0)))
    e.auto.onForeground()
    assertEquals(50.0, e.store.opening.value.shares, 0.0)
    Thread.sleep(500)
    assertEquals(0, e.commits())
  }

  @Test fun `回到前景：第一次一定查；距上次不到 1 分鐘不查，滿 1 分鐘才查`() {
    val e = env()
    e.auto.onForeground()
    assertEquals(1, e.gets())
    e.clock.advance(59)
    e.auto.onForeground()
    assertEquals(1, e.gets())
    e.clock.advance(2)
    e.auto.onForeground()
    assertEquals(2, e.gets())
  }

  @Test fun `前景時定時查，退到背景就停`() {
    val e = env(intervalMs = 80)
    e.auto.start()
    e.auto.onForeground()
    eventually("前景定時至少再查兩次") { e.gets() >= 3 }
    e.auto.onBackground()
    Thread.sleep(250)
    val n = e.gets()
    Thread.sleep(400)
    assertEquals(n, e.gets())
  }

  @Test fun `同步沒開、或沒登入，哪個時機都不打網路`() {
    val off = env(syncOn = false)
    val afterSignIn = off.server.requests.size
    off.auto.onForeground()
    assertNull(off.auto.syncIfEnabled())
    assertEquals(afterSignIn, off.server.requests.size)

    val out = env(signedIn = false)
    out.auto.onForeground()
    assertEquals(0, out.server.requests.size)
  }

  @Test fun `失敗不丟例外、不留對話框，狀態是 Failed，下個時機自動再試成功`() {
    val e = env()
    e.fb.firestoreStatus = 403
    e.auto.onForeground()
    assertTrue(e.sync.status.value is SyncStatus.Failed)
    assertNull(e.auto.pendingConflict.value)

    e.fb.firestoreStatus = null
    e.clock.advance(61)
    e.auto.onForeground()
    assertTrue(e.sync.status.value is SyncStatus.Done)
  }

  @Test fun `兩邊都改過：衝突留在待選，不自動動資料；選一份後清掉`() {
    val e = env()
    e.store.setOpening(Opening(shares = 10.0))
    assertTrue(e.auto.syncNow() is SyncOutcome.Pushed)
    e.store.setOpening(Opening(shares = 1.0))
    e.fb.remote(e.uid, BackupPayload(opening = Opening(shares = 50.0)))
    e.clock.advance(61)

    e.auto.onForeground()
    val c = e.auto.pendingConflict.value
    assertNotNull(c)
    assertEquals(1.0, e.store.opening.value.shares, 0.0)
    assertEquals(1, e.commits())

    e.auto.resolve(c!!, keepRemote = true)
    assertNull(e.auto.pendingConflict.value)
    assertEquals(50.0, e.store.opening.value.shares, 0.0)
  }

  @Test fun `登入成功後馬上同步一輪，並把同步開關打開`() = runBlocking {
    val e = env(signedIn = false, syncOn = false)
    e.store.setOpening(Opening(shares = 7.0))
    e.auto.signIn(RuntimeEnvironment.getApplication())

    assertTrue(e.store.signedIn.value)
    assertTrue(e.store.settings.value.firebaseSync)
    assertEquals(1, e.commits())
    assertEquals(7.0, e.fb.remotePayload(e.uid).opening.shares, 0.0)
    assertFalse(e.store.sync.value.dirty)
  }
}
