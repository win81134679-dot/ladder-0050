package app.ladder.watch

import app.ladder.watchlink.Decoded
import app.ladder.watchlink.GuardLine
import app.ladder.watchlink.Holdings
import app.ladder.watchlink.Level
import app.ladder.watchlink.Live
import app.ladder.watchlink.WatchCodec
import app.ladder.watchlink.WatchSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 手機這邊讀 docs/vectors/watch_summary.json；手錶的 WatchVectorTest 讀同一份。 */
class WatchCodecTest {
  private val cases: List<JsonObject> = run {
    val text = javaClass.getResourceAsStream("/watch_summary.json")!!.readBytes().toString(Charsets.UTF_8)
    Json.parseToJsonElement(text).jsonObject["cases"]!!.jsonArray.map { it.jsonObject["summary"]!!.jsonObject }
  }

  @Test fun `每份向量解開再編回去逐欄一樣，沒有多也沒有少`() {
    assertEquals(3, cases.size)
    for (raw in cases) {
      val decoded = WatchCodec.decode(raw.toString().toByteArray()) as Decoded.Ok
      val again = Json.parseToJsonElement(WatchCodec.encode(decoded.summary).toString(Charsets.UTF_8))
      assertEquals(raw, again)
    }
  }

  @Test fun `第一份的欄位名稱對到 Kotlin 欄位`() {
    val nb = ' '
    val expected = WatchSummary(
      generatedAt = "2026-11-27T05:12:30Z",
      asOf = "2026-11-26",
      close = 92.40,
      closeText = "92.40",
      asOfText = "11-26${nb}收盤",
      live = Live(91.80, "富果", "2026-11-27T05:12:00Z", "盤中${nb}91.80（富果${nb}13:12）"),
      holdings = Holdings(0.69, 117_990.0, 53_010.0, 171_000.0, "69%", "約${nb}17.1${nb}萬", "依盤中${nb}91.80（富果${nb}13:12）", "依盤中${nb}91.80", false, 7_629.0, "未實現損益${nb}+7,629${nb}元", "+6.9%"),
      add = Level("下次加碼", 76.00, "76.00", "76.00${nb}以下", -0.1775, "−17.7%", -0.1721, "−17.2%", 721, "買 721${nb}股", 0.82, "持股${nb}69%${nb}→${nb}82%", false),
      cut = Level("下次減碼", 101.35, "101.35", "101.35${nb}以上", 0.0969, "+9.7%", 0.104, "+10.4%", 519, "賣 519${nb}股", 0.56, "持股${nb}69%${nb}→${nb}56%", false),
      due = null,
      guard = GuardLine("空頭停止加碼：沒有觸發", false),
      entry = null,
    )
    assertEquals(expected, (WatchCodec.decode(cases[0].toString().toByteArray()) as Decoded.Ok).summary)
  }

  @Test fun `版本比手錶新的認得出來，壞掉的不會丟例外`() {
    val newer = cases[0].toString().replaceFirst("\"v\":1", "\"v\":2")
    assertEquals(Decoded.TooNew(2), WatchCodec.decode(newer.toByteArray()))
    assertTrue(WatchCodec.decode("not json".toByteArray()) is Decoded.Corrupt)
    assertTrue(WatchCodec.decode("{\"v\":1}".toByteArray()) is Decoded.Corrupt)
  }
}
