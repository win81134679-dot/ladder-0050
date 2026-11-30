package app.ladder.work

import app.ladder.Action
import app.ladder.AppSettings
import app.ladder.Bar
import app.ladder.NextStep
import app.ladder.data.FinLabException
import app.ladder.data.MarketSnapshot
import app.ladder.quote.Quote
import app.ladder.testing.dueFill
import app.ladder.testing.step
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingSink : NotificationSink {
  val sent = mutableListOf<String>()
  override fun due(step: NextStep) {
    sent += "due:${step.due?.action}"
  }
  override fun preClose(side: PreCloseSide, quote: Quote, step: NextStep, repeat: Boolean) {
    sent += "preclose:$side:$repeat"
  }
  override fun daily(step: NextStep, previousClose: Double?) {
    sent += "daily:$previousClose"
  }
  override fun fetchFailed(reason: String) {
    sent += "failed:$reason"
  }
}

class DailyUpdateTest {
  /** 2026-11-30（週一）台北 17:00。 */
  private val now = Instant.parse("2026-11-30T09:00:00Z")

  private fun snap(vararg dates: String) = MarketSnapshot("0050", dates.mapIndexed { i, d -> Bar(d, 90.0, 90.0 + i, 90.0 + i) }, now.toString(), null, null, 0)

  private fun run(
    attempt: Int,
    settings: AppSettings = AppSettings(finlabToken = "t"),
    refresh: () -> MarketSnapshot = { snap("2026-11-27", "2026-11-30") },
    plan: (List<Bar>) -> NextStep = { step() },
    tradeDate: LocalDate? = LocalDate.parse("2026-11-30"),
    syncFirst: () -> Unit = {},
  ): Pair<DailyOutcome, List<String>> {
    val sink = RecordingSink()
    val out = DailyUpdate({ settings }, refresh, plan, sink, { tradeDate }, { now }, syncFirst).run(attempt)
    return out to sink.sent
  }

  @Test fun `有今天的資料且到價：發到價通知`() {
    val (out, sent) = run(1, plan = { step(due = dueFill(Action.ADD, 55_000.0, 721.0)) })
    assertTrue(out is DailyOutcome.Updated)
    assertEquals(listOf("due:ADD"), sent)
  }

  @Test fun `沒到價不發；開了每日摘要就發摘要，帶前一天收盤`() {
    val (_, none) = run(1)
    assertEquals(emptyList<String>(), none)
    val (_, daily) = run(1, settings = AppSettings(finlabToken = "t", notifyDaily = true))
    assertEquals(listOf("daily:90.0"), daily)
  }

  @Test fun `關掉到價通知就不發`() {
    val (_, sent) = run(1, settings = AppSettings(finlabToken = "t", notifyDue = false), plan = { step(due = dueFill(Action.CUT, -1.0, -1.0)) })
    assertEquals(emptyList<String>(), sent)
  }

  @Test fun `還沒有今天的資料：前兩次排重試，第三次才發抓不到資料`() {
    val stale = { snap("2026-11-26", "2026-11-27") }
    assertEquals(DailyOutcome.RetryLater(2, "今天的收盤還沒出來（資料到 2026-11-27）"), run(1, refresh = stale).first)
    assertEquals(3, (run(2, refresh = stale).first as DailyOutcome.RetryLater).nextAttempt)
    val (out, sent) = run(3, refresh = stale)
    assertTrue(out is DailyOutcome.Failed)
    assertEquals(listOf("failed:今天的收盤還沒出來（資料到 2026-11-27）"), sent)
  }

  @Test fun `證交所說今天沒開盤（國定假日）就不等也不通知`() {
    val (out, sent) = run(3, refresh = { snap("2026-11-26", "2026-11-27") }, tradeDate = LocalDate.parse("2026-11-27"))
    assertEquals(DailyOutcome.Holiday, out)
    assertEquals(emptyList<String>(), sent)
  }

  @Test fun `問不到證交所時照常重試`() {
    assertTrue(run(1, refresh = { snap("2026-11-27") }, tradeDate = null).first is DailyOutcome.RetryLater)
  }

  @Test fun `FinLab 出錯也重試，最後一次通知帶原因`() {
    val boom = { throw FinLabException("FinLab 簽名網址要求失敗，HTTP 401", 401) }
    assertTrue(run(1, refresh = boom).first is DailyOutcome.RetryLater)
    assertEquals(listOf("failed:FinLab 簽名網址要求失敗，HTTP 401"), run(3, refresh = boom).second)
  }

  @Test fun `算到價之前先同步一輪：別台記的成交進來之後才算到價`() {
    val events = mutableListOf<String>()
    var tradeFromOtherDevice = false
    val (_, sent) = run(
      1,
      syncFirst = {
        events += "sync"
        tradeFromOtherDevice = true
      },
      plan = {
        events += "plan"
        step(due = if (tradeFromOtherDevice) dueFill(Action.ADD, 55_000.0, 721.0) else null)
      },
    )
    assertEquals(listOf("sync", "plan"), events)
    assertEquals(listOf("due:ADD"), sent)
  }

  @Test fun `同步丟例外也照常抓資料、發通知`() {
    val (out, sent) = run(1, syncFirst = { throw IllegalStateException("沒網路") }, plan = { step(due = dueFill(Action.CUT, 1.0, 1.0)) })
    assertTrue(out is DailyOutcome.Updated)
    assertEquals(listOf("due:CUT"), sent)
  }

  @Test fun `沒填 token 或關掉每天更新就跳過，不抓資料`() {
    var fetched = false
    assertEquals(DailyOutcome.Skipped, run(1, settings = AppSettings(), refresh = { fetched = true; snap("2026-11-30") }).first)
    assertEquals(DailyOutcome.Skipped, run(1, settings = AppSettings(finlabToken = "t", dailyUpdate = false), refresh = { fetched = true; snap("2026-11-30") }).first)
    assertEquals(false, fetched)
  }
}
