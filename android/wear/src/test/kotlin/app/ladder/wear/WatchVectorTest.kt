package app.ladder.wear

import app.ladder.watchlink.Tone
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 手錶這邊讀 docs/vectors/watch_summary.json（手機的 WatchCodecTest 讀同一份），每份的 Tile 與小格文字照向量裡寫的期望值。 */
class WatchVectorTest {
  private val cases: List<JsonObject> = run {
    val text = javaClass.getResourceAsStream("/watch_summary.json")!!.readBytes().toString(Charsets.UTF_8)
    Json.parseToJsonElement(text).jsonObject["cases"]!!.jsonArray.map { it.jsonObject }
  }

  private fun ready(c: JsonObject): WatchView.Ready {
    val now = Instant.parse(c["now"]!!.jsonPrimitive.content)
    return viewOf(listOf(c["summary"].toString().toByteArray()), now) as WatchView.Ready
  }

  @Test fun `每份向量的 Tile 文字`() {
    assertEquals(3, cases.size)
    for (c in cases) {
      val want = c["tile"]!!.jsonObject
      val m = tileModel(ready(c))
      val name = c["name"]!!.jsonPrimitive.content
      assertEquals(name, want["header"]!!.jsonPrimitive.content, m.header)
      val tone = want["headerTone"]!!.let { if (it is JsonNull) null else Tone.valueOf(it.jsonPrimitive.content) }
      assertEquals(name, tone, m.headerTone)
      assertEquals(name, want["addLine"]!!.jsonPrimitive.content, m.addLine)
      assertEquals(name, want["cutLine"]!!.jsonPrimitive.content, m.cutLine)
    }
  }

  @Test fun `每份向量的錶面小格文字`() {
    for (c in cases) {
      val want = c["complication"]!!.jsonObject
      val t = complicationTexts(ready(c))
      assertTrue(t.ready)
      assertEquals("0050", t.title)
      assertEquals(want["short"]!!.jsonPrimitive.content, t.short)
      assertEquals(want["long"]!!.jsonPrimitive.content, t.long)
      assertEquals(want["percent"]!!.jsonPrimitive.double, t.percent.toDouble(), 0.01)
    }
  }

  @Test fun `進場試算的 Tile 環用虛線，真實帳戶用實線`() {
    assertFalse(tileModel(ready(cases[0])).dashed)
    assertTrue(tileModel(ready(cases[2])).dashed)
  }

  @Test fun `沒收到、版本太新、讀不懂`() {
    val now = Instant.parse("2026-11-27T05:20:00Z")
    assertEquals(WatchView.Empty, viewOf(emptyList(), now))
    assertEquals(WatchView.Empty, viewOf(listOf("壞掉".toByteArray()), now))
    val newer = cases[0]["summary"].toString().replaceFirst("\"v\":1", "\"v\":2")
    assertEquals(WatchView.NeedsUpdate, viewOf(listOf(newer.toByteArray()), now))
    val empty = complicationTexts(WatchView.Empty)
    assertFalse(empty.ready)
    assertEquals("--", empty.short)
  }
}
