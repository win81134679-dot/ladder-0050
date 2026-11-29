package app.ladder.backup

import app.ladder.AppSettings
import app.ladder.BackupPayload
import app.ladder.CashMove
import app.ladder.ContribPolicy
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
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCodecTest {
  /** 規格文件裡的範例：docs/同步與更新.md 的第一個 ```json 區塊（Rust 端也用同一份）。 */
  private val docExample: String by lazy {
    // 測試資源只掛了 docs/vectors，規格 md 不在 classpath 上：從工作目錄往上找專案的 docs/。
    val md = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
      .map { File(it, "docs/同步與更新.md") }
      .firstOrNull { it.isFile } ?: error("找不到 docs/同步與更新.md（user.dir=${System.getProperty("user.dir")}）")
    md.readText(Charsets.UTF_8).substringAfter("```json").substringBefore("```").trim()
  }

  @Test fun `讀得懂規格文件的範例`() {
    val p = BackupCodec.decode(docExample)
    assertEquals(1, p.version)
    assertEquals("2026-11-29T23:00:00+08:00", p.exportedAt)
    assertEquals(17, p.settings.updateHour)
    assertEquals(true, p.settings.includeTokenInBackup)
    assertEquals(Rules(), p.rules)
    assertEquals(SizeMode.POS, p.rules.sizeMode)
    assertEquals(Guard.BEAR_STOP, p.rules.guard)
    assertEquals(RefMode.SIGNAL_CLOSE, p.rules.refMode)
    assertEquals(ContribPolicy.KEEP_WEIGHT, p.sim.contribution.policy)
    assertEquals(Opening("2026-11-01", 400.0, 88.12, 40_000.0, 0.0), p.opening)
    val t = p.trades.single()
    assertEquals(Trade("t1", "2026-11-21", Side.BUY, 321.0, 84.30, 11.0, null, TradeKind.ADD, "2026-11-20", 84.45, "零股盤中"), t)
    assertNull(t.tax)
    assertEquals(listOf(CashMove("2026-11-25", 10_000.0, "11 月入金")), p.cashMoves)
  }

  @Test fun `寫出來的檔含範例的每一個欄位，另一個平台讀得到`() {
    val ours = Json.parseToJsonElement(BackupCodec.encode(BackupCodec.decode(docExample)))
    val missing = keyPaths(Json.parseToJsonElement(docExample)) - keyPaths(ours)
    assertTrue("我們的輸出少了：$missing", missing.isEmpty())
  }

  @Test fun `來回一次完全相同`() {
    val p = BackupPayload(
      exportedAt = "2026-11-30T08:00:00Z",
      settings = AppSettings(finlabToken = "x", preCloseTimes = listOf("13:10")),
      rules = Rules(guard = Guard.WEEKLY_DERISK, minFee = 20.0),
      sim = SimSetup(capital = 1e6),
      opening = Opening("2026-01-02", 1000.0, 90.0, 5000.0),
      trades = listOf(Trade("a", "2026-02-03", Side.SELL, 10.5, 99.0, null, 3.0, TradeKind.MANUAL)),
      cashMoves = listOf(CashMove("2026-03-01", -2000.0)),
    )
    assertEquals(p, BackupCodec.decode(BackupCodec.encode(p)))
  }

  @Test fun `缺的欄位用預設值`() {
    assertEquals(BackupPayload(), BackupCodec.decode("""{"version":1}"""))
    val p = BackupCodec.decode("""{"settings":{"finlabToken":"abc"},"rules":{"dropPct":0.12}}""")
    assertEquals(AppSettings(finlabToken = "abc"), p.settings)
    assertEquals(Rules(dropPct = 0.12), p.rules)
    assertEquals(SimSetup(), p.sim)
  }

  @Test fun `入金待買進備份：來回一次相同，舊檔沒有這欄就是空的`() {
    val p = BackupPayload(cashMoves = listOf(CashMove("2026-11-27", 20_000.0)), pendingBuys = listOf(PendingBuy("p1", "2026-11-27", 140.0, 12_936.0)))
    val text = BackupCodec.encode(p)
    assertTrue("寫出 pendingBuys 欄位", "\"pendingBuys\"" in text)
    assertEquals(p, BackupCodec.decode(text))
    val oldFile = """{"version":1,"exportedAt":"2026-11-01T00:00:00+08:00","cashMoves":[{"date":"2026-10-27","amount":5000.0,"note":""}]}"""
    assertEquals(emptyList<PendingBuy>(), BackupCodec.decode(oldFile).pendingBuys)
    assertEquals(listOf(PendingBuy("p1", "2026-11-25", 108.0, 9979.2)), BackupCodec.decode(docExample).pendingBuys)
  }

  @Test fun `多的欄位忽略，認不得的 enum 值退回預設`() {
    val p = BackupCodec.decode("""{"version":1,"future":{"x":1},"rules":{"guard":"MOON_GUARD","sizeMode":"EQ","extra":true}}""")
    assertEquals(Guard.BEAR_STOP, p.rules.guard)
    assertEquals(SizeMode.EQ, p.rules.sizeMode)
  }

  @Test fun `version 比這版新就拒絕`() {
    val e = assertThrows(BackupFormatException::class.java) { BackupCodec.decode("""{"version":2,"rules":{}}""") }
    assertEquals(BackupFormatException.Reason.TOO_NEW, e.reason)
  }

  @Test fun `不是 JSON 物件、或形狀不對，分得出原因`() {
    assertEquals(BackupFormatException.Reason.NOT_JSON, assertThrows(BackupFormatException::class.java) { BackupCodec.decode("hello") }.reason)
    assertEquals(BackupFormatException.Reason.NOT_JSON, assertThrows(BackupFormatException::class.java) { BackupCodec.decode("[1,2]") }.reason)
    val bad = assertThrows(BackupFormatException::class.java) { BackupCodec.decode("""{"settings":{"finlabToken":"tok-in-file"},"rules":"oops"}""") }
    assertEquals(BackupFormatException.Reason.INVALID, bad.reason)
    assertTrue("錯誤訊息不能帶出檔案內容", !bad.message!!.contains("tok-in-file"))
  }

  private fun keyPaths(e: JsonElement, prefix: String = ""): Set<String> = when (e) {
    is JsonObject -> e.flatMap { (k, v) -> setOf("$prefix$k") + keyPaths(v, "$prefix$k.") }.toSet()
    is kotlinx.serialization.json.JsonArray -> e.flatMap { keyPaths(it, "$prefix[].") }.toSet()
    else -> emptySet()
  }
}
