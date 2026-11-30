package app.ladder.store

import app.ladder.CashMove
import app.ladder.Opening
import app.ladder.Rules
import app.ladder.Side
import app.ladder.Trade
import app.ladder.TradeKind
import app.ladder.testing.FakeBox
import app.ladder.testing.LockedBox
import app.ladder.testing.MutableClock
import app.ladder.testing.newStore
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StoreTest {
  @get:Rule val tmp = TemporaryFolder()

  private val trade = Trade(id = "t1", date = "2026-11-21", side = Side.BUY, shares = 321.0, price = 84.30, fee = 11.0, kind = TradeKind.ADD)

  @Test fun `每種改動都通知一次 LOCAL，重開讀得回來`() {
    val dir = tmp.newFolder()
    val s = newStore(dir)
    val seen = mutableListOf<ChangeOrigin>()
    s.addOnChanged { seen += it }

    s.updateSettings { it.copy(finlabToken = "tok", updateHour = 18) }
    s.setRules(Rules(dropPct = 0.15))
    s.setOpening(Opening(date = "2026-11-01", shares = 400.0, avgCost = 88.12, cash = 40_000.0))
    s.upsertTrade(trade)
    s.addCashMove(CashMove("2026-11-25", 10_000.0, "入金"))

    assertEquals(List(5) { ChangeOrigin.LOCAL }, seen)
    val again = newStore(dir)
    assertEquals("tok", again.settings.value.finlabToken)
    assertEquals(18, again.settings.value.updateHour)
    assertEquals(0.15, again.rules.value.dropPct, 0.0)
    assertEquals(400.0, again.opening.value.shares, 0.0)
    assertEquals(listOf(trade), again.trades.value)
    assertEquals(listOf(CashMove("2026-11-25", 10_000.0, "入金")), again.cashMoves.value)
  }

  @Test fun `設成同一個值不通知、不改時間`() {
    val clock = MutableClock()
    val s = newStore(tmp.newFolder(), clock)
    s.updateSettings { it.copy(notifyDaily = true) }
    val stamp = s.contentUpdatedAt.value
    var calls = 0
    s.addOnChanged { calls++ }
    clock.advance(60)

    s.updateSettings { it.copy(notifyDaily = true) }
    s.setRules(s.rules.value)
    s.deleteTrade("沒有這筆")
    assertFalse(s.removeCashMove(CashMove("2000-01-01", 1.0)))

    assertEquals(0, calls)
    assertEquals(stamp, s.contentUpdatedAt.value)
  }

  @Test fun `成交照 id 取代或刪除，刪除回傳那筆供復原`() {
    val s = newStore(tmp.newFolder())
    s.upsertTrade(trade)
    s.upsertTrade(trade.copy(id = "t0", date = "2026-11-02"))
    s.upsertTrade(trade.copy(price = 84.10))

    assertEquals(listOf("t0", "t1"), s.trades.value.map { it.id })
    assertEquals(84.10, s.trades.value.single { it.id == "t1" }.price, 0.0)
    assertEquals("t0", s.deleteTrade("t0")?.id)
    assertEquals(listOf("t1"), s.trades.value.map { it.id })
  }

  @Test fun `備份不含 token 時清掉 FinLab 與富果金鑰；匯入這種備份保留本機的`() {
    val s = newStore(tmp.newFolder())
    s.updateSettings { it.copy(finlabToken = "finlab-secret", fugleApiKey = "fugle-secret", includeTokenInBackup = false) }
    val out = s.toBackup()
    assertEquals("", out.settings.finlabToken)
    assertEquals("", out.settings.fugleApiKey)

    s.applyBackup(out.copy(rules = Rules(risePct = 0.3)), ChangeOrigin.IMPORT)
    assertEquals("finlab-secret", s.settings.value.finlabToken)
    assertEquals("fugle-secret", s.settings.value.fugleApiKey)
    assertEquals(0.3, s.rules.value.risePct, 0.0)

    s.updateSettings { it.copy(includeTokenInBackup = true) }
    assertEquals("finlab-secret", s.toBackup().settings.finlabToken)
  }

  @Test fun `套用雲端那份帶 SYNC 來源，改動時間跟雲端一致`() {
    val dir = tmp.newFolder()
    val s = newStore(dir)
    val seen = mutableListOf<ChangeOrigin>()
    s.addOnChanged { seen += it }
    val remoteAt = Instant.parse("2026-11-29T15:10:00Z")
    s.applyBackup(s.toBackup().copy(opening = Opening(shares = 5.0)), ChangeOrigin.SYNC, remoteAt)
    assertEquals(listOf(ChangeOrigin.SYNC), seen)
    assertEquals(remoteAt, s.contentUpdatedAt.value)
    assertEquals(remoteAt, newStore(dir).contentUpdatedAt.value)
  }

  @Test fun `雲端那份不能關掉同步或換帳號；匯入時空白的 Firebase 欄位保留這台的`() {
    val s = newStore(tmp.newFolder())
    s.updateSettings { it.copy(firebaseEmail = "me@example.com", firebaseProjectId = "p1", firebaseSync = true) }
    val remote = s.toBackup().let { it.copy(settings = it.settings.copy(firebaseEmail = "other@example.com", firebaseSync = false, notifyDaily = true)) }

    s.applyBackup(remote, ChangeOrigin.SYNC)
    assertEquals("me@example.com", s.settings.value.firebaseEmail)
    assertTrue(s.settings.value.firebaseSync)
    assertTrue("其他設定照雲端", s.settings.value.notifyDaily)

    s.applyBackup(remote.copy(settings = remote.settings.copy(firebaseEmail = "", firebaseProjectId = "")), ChangeOrigin.IMPORT)
    assertEquals("me@example.com", s.settings.value.firebaseEmail)
    assertEquals("p1", s.settings.value.firebaseProjectId)
  }

  @Test fun `refresh token 加密落地，不在 state json，重開讀得回；登入不通知監聽者也不推進改動時間`() {
    val dir = tmp.newFolder()
    val s = newStore(dir)
    val stamp = s.contentUpdatedAt.value
    val seen = mutableListOf<ChangeOrigin>()
    s.addOnChanged { seen += it }
    s.setSession("me@example.com", "uid-1", "refresh-very-secret")
    assertEquals(emptyList<ChangeOrigin>(), seen)
    assertEquals(stamp, s.contentUpdatedAt.value)

    val onDisk = dir.walk().filter { it.isFile }.joinToString("\n") { it.readBytes().toString(Charsets.ISO_8859_1) }
    assertFalse(onDisk.contains("refresh-very-secret"))
    val again = newStore(dir)
    assertEquals("refresh-very-secret", again.refreshToken())
    assertTrue(again.signedIn.value)
    assertEquals("uid-1", again.sync.value.uid)
    assertEquals("me@example.com", again.sync.value.email)
    assertEquals("me@example.com", again.settings.value.firebaseEmail)
  }

  @Test fun `登出清掉 token、uid、email，重開也是登出`() {
    val dir = tmp.newFolder()
    val s = newStore(dir)
    s.setSession("me@example.com", "uid-1", "rt")
    s.clearSession()
    assertFalse(s.signedIn.value)
    assertEquals("", s.refreshToken())
    assertEquals("", s.sync.value.email)
    assertEquals("", s.settings.value.firebaseEmail)
    val again = newStore(dir)
    assertFalse(again.signedIn.value)
    assertEquals("", again.sync.value.uid)
  }

  @Test fun `舊版 Email 密碼登入留下的祕密整個清掉，舊登入作廢，其他設定照常`() {
    val dir = tmp.newFolder()
    val old = newStore(dir)
    old.updateSettings { it.copy(finlabToken = "tok") }
    old.setSession("me@example.com", "uid-1", "old-refresh")
    val legacy = """{"refreshToken":"old-refresh","firebasePassword":"old-secret-pw"}"""
    File(dir, "secrets.bin").writeBytes(FakeBox().seal(legacy.toByteArray(Charsets.UTF_8)))

    val s = newStore(dir)
    assertFalse(s.signedIn.value)
    assertEquals("", s.refreshToken())
    assertEquals("", s.sync.value.email)
    assertEquals("", s.settings.value.firebaseEmail)
    assertEquals("tok", s.settings.value.finlabToken)
    val plain = FakeBox().open(File(dir, "secrets.bin").readBytes()).toString(Charsets.UTF_8)
    assertFalse("檔案裡不再有舊的鍵", plain.contains("old-secret-pw") || plain.contains("old-refresh") || plain.contains("firebasePassword"))
    assertFalse(File(dir, "state.json").readText(Charsets.UTF_8).contains("me@example.com"))
    assertFalse(newStore(dir).signedIn.value)
  }

  @Test fun `祕密打不開（換機還原）就當沒有，其他設定照常`() {
    val dir = tmp.newFolder()
    newStore(dir, box = FakeBox()).apply {
      updateSettings { it.copy(finlabToken = "tok") }
      setSession("me@example.com", "uid-1", "rt")
    }
    val restored = newStore(dir, box = LockedBox())
    assertEquals("", restored.refreshToken())
    assertFalse(restored.signedIn.value)
    assertEquals("tok", restored.settings.value.finlabToken)
  }

  @Test fun `壞掉的 state json 另存一份並改用預設`() {
    val dir = tmp.newFolder()
    File(dir, "state.json").writeText("{ not json", Charsets.UTF_8)
    val s = newStore(dir)
    assertNotNull(s.loadProblem)
    assertEquals(Rules(), s.rules.value)
    assertEquals("{ not json", File(dir, "state.corrupt.json").readText())
    assertNull(newStore(tmp.newFolder()).loadProblem)
  }

  @Test fun `取消監聽後不再收到`() {
    val s = newStore(tmp.newFolder())
    var calls = 0
    val remove = s.addOnChanged { calls++ }
    s.updateSettings { it.copy(updateMinute = 5) }
    remove()
    s.updateSettings { it.copy(updateMinute = 6) }
    assertEquals(1, calls)
  }

  @Test fun `dirty：使用者改任何內容就設，匯入也算，套用雲端與登入不算，同樣的值不算`() {
    val s = newStore(tmp.newFolder())
    assertFalse(s.sync.value.dirty)
    s.updateSettings { it.copy(updateMinute = s.settings.value.updateMinute) }
    assertFalse("設成同一個值不算改", s.sync.value.dirty)
    s.setSession("me@example.com", "uid-1", "rt")
    assertFalse("登入不算改", s.sync.value.dirty)
    s.applyBackup(s.toBackup().copy(opening = Opening(shares = 5.0)), ChangeOrigin.SYNC)
    assertFalse("套用雲端不算改", s.sync.value.dirty)

    for ((name, change) in listOf<Pair<String, (app.ladder.store.Store) -> Unit>>(
      "設定" to { it.updateSettings { st -> st.copy(updateMinute = 7) } },
      "規則" to { it.setRules(Rules(dropPct = 0.15)) },
      "期初" to { it.setOpening(Opening(shares = 1.0)) },
      "成交" to { it.upsertTrade(trade) },
      "入金" to { it.addCashMove(CashMove("2026-11-25", 1.0, "")) },
    )) {
      val t = newStore(tmp.newFolder())
      change(t)
      assertTrue(name, t.sync.value.dirty)
    }
    val imp = newStore(tmp.newFolder())
    imp.applyBackup(imp.toBackup().copy(opening = Opening(shares = 2.0)), ChangeOrigin.IMPORT)
    assertTrue("匯入算使用者改的", imp.sync.value.dirty)
  }

  @Test fun `markSynced：記下 base 與 uid，清 dirty；期間又改過就維持 dirty；重開讀得回`() {
    val dir = tmp.newFolder()
    val s = newStore(dir)
    val seq = s.changeCount()
    s.setOpening(Opening(shares = 1.0))
    s.markSynced("uid-1", "2026-11-30T09:00:01.123456Z", s.changeCount(), SyncDirection.UP)
    assertFalse(s.sync.value.dirty)

    val early = s.changeCount()
    s.setOpening(Opening(shares = 2.0))
    s.markSynced("uid-1", "2026-11-30T09:00:02Z", early, SyncDirection.UP)
    assertTrue("同步開始之後使用者又改了", s.sync.value.dirty)
    assertTrue(seq < s.changeCount())

    val again = newStore(dir)
    assertEquals("2026-11-30T09:00:02Z", again.sync.value.syncBase)
    assertEquals("uid-1", again.sync.value.baseUid)
    assertTrue(again.sync.value.dirty)
  }

  @Test fun `hasUserContent：只有期初、成交、入金出金算，改設定不算`() {
    val s = newStore(tmp.newFolder())
    s.updateSettings { it.copy(finlabToken = "fake") }
    assertFalse(s.hasUserContent())
    s.addCashMove(CashMove("2026-11-25", 1.0, ""))
    assertTrue(s.hasUserContent())
  }

  @Test fun `雲端那份帶空金鑰時保留這台的；雲端有金鑰就換成雲端的`() {
    val s = newStore(tmp.newFolder())
    s.updateSettings { it.copy(finlabToken = "fake-local", fugleApiKey = "fake-local-fugle") }
    val blank = s.toBackup().let { it.copy(settings = it.settings.copy(finlabToken = "", fugleApiKey = "")) }
    s.applyBackup(blank, ChangeOrigin.SYNC)
    assertEquals("fake-local", s.settings.value.finlabToken)
    assertEquals("fake-local-fugle", s.settings.value.fugleApiKey)
    s.applyBackup(blank.copy(settings = blank.settings.copy(finlabToken = "fake-cloud")), ChangeOrigin.SYNC)
    assertEquals("fake-cloud", s.settings.value.finlabToken)
  }

  @Test fun `toBackup：匯出檔看 includeTokenInBackup，雲端那份一律帶金鑰`() {
    val s = newStore(tmp.newFolder())
    s.updateSettings { it.copy(includeTokenInBackup = false, finlabToken = "fake-t", fugleApiKey = "fake-f") }
    assertEquals("", s.toBackup().settings.finlabToken)
    assertEquals("fake-t", s.toBackup(forCloud = true).settings.finlabToken)
    assertEquals("fake-f", s.toBackup(forCloud = true).settings.fugleApiKey)
  }
}
