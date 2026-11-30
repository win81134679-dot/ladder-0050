package app.ladder.wear

import app.ladder.watchlink.Decoded
import app.ladder.watchlink.WatchCodec
import app.ladder.watchlink.WatchSummary
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreshnessTest {
  private val base: WatchSummary = run {
    val text = javaClass.getResourceAsStream("/watch_summary.json")!!.readBytes().toString(Charsets.UTF_8)
    val raw = Json.parseToJsonElement(text).jsonObject["cases"]!!.jsonArray[0].jsonObject["summary"]!!.toString()
    (WatchCodec.decode(raw.toByteArray()) as Decoded.Ok).summary
  }

  private fun taipei(s: String): Instant = LocalDateTime.parse(s).atZone(TAIPEI).toInstant()

  private fun summary(generated: String, asOf: String) = base.copy(generatedAt = taipei(generated).toString(), asOf = asOf)

  @Test fun `盤中超過 30 分鐘沒推新的就提醒`() {
    val s = summary("2026-11-27T12:52:30", "2026-11-26")
    assertFalse(isStale(s, taipei("2026-11-27T13:22:00")))
    assertTrue(isStale(s, taipei("2026-11-27T13:23:00")))
    assertFalse("13:30 收盤後不看推送間隔", isStale(s, taipei("2026-11-27T13:31:00")))
  }

  @Test fun `開盤後 30 分鐘內還沒推不算沒更新`() {
    val friday = summary("2026-11-27T17:05:00", "2026-11-27")
    assertFalse(isStale(friday, taipei("2026-11-30T09:20:00")))
    assertFalse(isStale(friday, taipei("2026-11-30T09:30:00")))
    assertTrue(isStale(friday, taipei("2026-11-30T09:31:00")))
  }

  @Test fun `收盤後只看資料是不是最新交易日：21 00 起要有今天的`() {
    val yesterday = summary("2026-11-26T19:35:00", "2026-11-26")
    assertFalse("FinLab 19:00 後才出資料，傍晚還是昨天的不算沒更新", isStale(yesterday, taipei("2026-11-27T20:59:00")))
    assertTrue(isStale(yesterday, taipei("2026-11-27T21:00:00")))
    val friday = summary("2026-11-27T17:05:00", "2026-11-27")
    assertFalse("週末看到週五的資料是對的", isStale(friday, taipei("2026-11-29T10:00:00")))
    val thursday = summary("2026-11-26T17:05:00", "2026-11-26")
    assertTrue("週一盤中還是週四的資料", isStale(thursday, taipei("2026-11-30T08:00:00")))
  }

  @Test fun `應該要有的收盤日`() {
    assertEquals(LocalDate.parse("2026-11-27"), latestExpectedClose(LocalDate.parse("2026-11-30"), LocalTime.of(10, 0)))
    assertEquals(LocalDate.parse("2026-11-27"), latestExpectedClose(LocalDate.parse("2026-11-30"), LocalTime.of(20, 59)))
    assertEquals(LocalDate.parse("2026-11-30"), latestExpectedClose(LocalDate.parse("2026-11-30"), LocalTime.of(21, 0)))
    assertEquals(LocalDate.parse("2026-11-27"), latestExpectedClose(LocalDate.parse("2026-11-29"), LocalTime.of(20, 0)))
  }

  @Test fun `底部那行：新鮮時寫幾點，過期時改成提醒`() {
    val s = summary("2026-11-27T12:52:30", "2026-11-26")
    val fresh = viewOf(listOf(WatchCodec.encode(s)), taipei("2026-11-27T13:20:00")) as WatchView.Ready
    assertFalse(fresh.stale)
    assertEquals("手機${NB}12:52${NB}更新", fresh.footer)
    val stale = viewOf(listOf(WatchCodec.encode(s)), taipei("2026-11-27T13:29:00")) as WatchView.Ready
    assertTrue(stale.stale)
    assertEquals("手機沒有更新，打開手機 App", stale.footer)
    assertEquals("手機沒有更新，打開手機 App", tileModel(stale).header)
  }

  @Test fun `兩份都在時用比較新產生的那份`() {
    val old = summary("2026-11-27T13:00:00", "2026-11-26")
    val new = summary("2026-11-27T13:15:00", "2026-11-26").copy(closeText = "新")
    val v = viewOf(listOf(WatchCodec.encode(new), WatchCodec.encode(old)), taipei("2026-11-27T13:20:00")) as WatchView.Ready
    assertEquals("新", v.summary.closeText)
  }

  @Test fun `Tile 盤中每 15 分鐘重拉，其他時間睡到下一個可能變成沒更新的時點`() {
    assertEquals(java.time.Duration.ofMinutes(15), tileRefreshAfter(taipei("2026-12-01T10:00:00")))
    assertEquals(java.time.Duration.ofMinutes(15), tileRefreshAfter(taipei("2026-12-01T09:00:00")))
    assertEquals(java.time.Duration.ofMinutes(91), tileRefreshAfter(taipei("2026-12-01T08:00:00")))
    assertEquals(java.time.Duration.ofMinutes(421), tileRefreshAfter(taipei("2026-12-01T14:00:00")))
    assertEquals(java.time.Duration.ofMinutes(121), tileRefreshAfter(taipei("2026-12-04T19:00:00")))
    assertEquals(java.time.Duration.ofMinutes(60 * 60 + 31), tileRefreshAfter(taipei("2026-12-04T21:00:00")))
  }
}
