package app.ladder.backup

import app.ladder.AppSettings
import app.ladder.BackupPayload
import app.ladder.CashMove
import app.ladder.ContribPolicy
import app.ladder.Contribution
import app.ladder.Guard
import app.ladder.Opening
import app.ladder.PendingBuy
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.Side
import app.ladder.SimSetup
import app.ladder.SizeMode
import app.ladder.Trade
import app.ladder.TradeKind
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 手機匯出的備份，經 Windows（Rust）匯入再匯出後，手機讀回要一模一樣。
 * backup_android.json＝[full] 用 BackupCodec.encode 印出（[printFixture] 的輸出）；
 * backup_via_windows.json＝`ladder.exe backup import backup_android.json` 再 `backup export` 的結果。
 * 每個欄位都故意不是預設值，少讀或少寫一個欄位就會不相等。
 */
class CrossPlatformBackupTest {
  private val full = BackupPayload(
    version = 1,
    exportedAt = "2026-11-30T09:00:00+08:00",
    settings = AppSettings(
      finlabToken = "your-token-here", fugleApiKey = "your-key-here",
      dailyUpdate = false, updateHour = 18, updateMinute = 30, notifyDue = false, notifyDaily = true,
      autoBackup = false, includeTokenInBackup = true,
      firebaseProjectId = "demo-project", firebaseApiKey = "demo-key", firebaseEmail = "me@example.com", firebaseSync = true,
      notifyPreClose = false, preCloseTimes = listOf("13:10", "13:22"), autoCheckUpdate = false,
      depositReminder = true, depositReminderDay = 5, depositReminderAmount = 12_000.0,
    ),
    rules = Rules(
      dropPct = 0.08, risePct = 0.25, addFrac = 0.4, cutFrac = 0.15, sizeMode = SizeMode.EQ, guard = Guard.FAST_DERISK,
      floorWeight = 0.2, feeBuy = 0.0012, feeSell = 0.0024, cashRateYear = 0.015, refMode = RefMode.MY_FILL_PRICE,
      feeDiscount = 0.28, minFee = 20.0,
    ),
    sim = SimSetup("2010-03-01", 80_000.0, 0.6, Contribution(9_000.0, 10, "2011-01-01", ContribPolicy.GUARD_AWARE)),
    opening = Opening("2026-11-01", 400.0, 88.12, 40_000.0, 87.5),
    trades = listOf(
      Trade("t1", "2026-11-21", Side.BUY, 321.0, 84.30, fee = 11.0, tax = null, kind = TradeKind.ADD, signalDate = "2026-11-20", signalClose = 84.45, note = "零股盤中"),
      Trade("t2", "2026-11-27", Side.SELL, 50.5, 92.40, fee = null, tax = 4.0, kind = TradeKind.MANUAL, note = ""),
    ),
    cashMoves = listOf(CashMove("2026-11-25", 10_000.0, "11 月入金"), CashMove("2026-11-28", -2_000.0, "出金")),
    pendingBuys = listOf(PendingBuy("p1", "2026-11-25", 108.0, 9_979.2)),
  )

  private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

  @Test
  fun androidFixtureIsWhatTheCodecWritesToday() {
    assertEquals(full, BackupCodec.decode(resource("backup_android.json")))
  }

  @Test
  fun survivesARoundTripThroughWindows() {
    assertEquals(full.copy(exportedAt = ""), BackupCodec.decode(resource("backup_via_windows.json")).copy(exportedAt = ""))
  }

  /** 重產 backup_android.json：設環境變數 LADDER_PRINT_FIXTURE=1 跑這支，從測試報告的 system-out 取 JSON。 */
  @Test
  fun printFixture() {
    if (System.getenv("LADDER_PRINT_FIXTURE") == "1") println("FIXTURE-BEGIN" + BackupCodec.encode(full) + "FIXTURE-END")
  }
}
