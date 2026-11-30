package app.ladder.watch

import app.ladder.Bar
import app.ladder.quote.Quote
import app.ladder.quote.QuoteKind
import app.ladder.quote.QuoteSource
import app.ladder.watchlink.Decoded
import app.ladder.watchlink.WatchCodec
import app.ladder.watchlink.WatchSummary
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 假的 Data Layer：記下每次寫了什麼路徑、什麼內容。 */
class FakeWatchData(var watch: Boolean = true) : WatchData {
  val items = mutableMapOf<String, ByteArray>()
  val writes = mutableListOf<Pair<String, ByteArray>>()

  override suspend fun read(path: String): ByteArray? = items[path]

  override suspend fun write(path: String, bytes: ByteArray) {
    items[path] = bytes
    writes += path to bytes
  }

  override suspend fun hasWatch(): Boolean = watch
}

class WatchPublisherTest {
  private val sample: WatchSummary = run {
    val text = javaClass.getResourceAsStream("/watch_summary.json")!!.readBytes().toString(Charsets.UTF_8)
    val raw = Json.parseToJsonElement(text).jsonObject["cases"]!!.jsonArray[0].jsonObject["summary"]!!.toString()
    (WatchCodec.decode(raw.toByteArray()) as Decoded.Ok).summary
  }

  @Test fun `第一次寫到 ladder summary，內容只差產生時間就不再寫`() = runTest {
    val data = FakeWatchData()
    val pub = WatchPublisher(data)
    assertEquals(PushOutcome.SENT, pub.publish(sample))
    assertEquals(PushOutcome.UNCHANGED, pub.publish(sample.copy(generatedAt = "2026-11-27T05:27:30Z")))
    assertEquals(1, data.writes.size)
    assertEquals("/ladder/summary", data.writes.single().first)
    assertEquals(sample, (WatchCodec.decode(data.writes.single().second) as Decoded.Ok).summary)
  }

  @Test fun `內容變了才寫，手機 App 重開之後也跟 Data Layer 上那份比`() = runTest {
    val data = FakeWatchData()
    WatchPublisher(data).publish(sample)
    val restarted = WatchPublisher(data)
    assertEquals(PushOutcome.UNCHANGED, restarted.publish(sample.copy(generatedAt = "2026-11-27T06:00:00Z")))
    val moved = sample.copy(generatedAt = "2026-11-27T06:00:00Z", live = sample.live!!.copy(price = 91.75, text = "盤中 91.75（富果 13:27）"))
    assertEquals(PushOutcome.SENT, restarted.publish(moved))
    assertEquals(2, data.writes.size)
  }

  @Test fun `Data Layer 上那份讀不懂時直接覆寫`() = runTest {
    val data = FakeWatchData()
    data.items["/ladder/summary"] = "garbage".toByteArray()
    assertEquals(PushOutcome.SENT, WatchPublisher(data).publish(sample))
  }

  @Test fun `盤中價取最新的一筆，舊的不會蓋掉新的；沒有行情就不推`() = runTest {
    val data = FakeWatchData()
    var bars: List<Bar>? = null
    val seen = mutableListOf<Quote?>()
    val sync = WatchSync(WatchPublisher(data), { bars }, { _, q, _ -> seen += q; sample }, { Instant.parse("2026-11-27T05:30:00Z") })
    assertEquals(PushOutcome.NO_DATA, sync.push())
    assertEquals(0, data.writes.size)

    val day = LocalDate.parse("2026-11-27")
    val newer = Quote(91.80, Instant.parse("2026-11-27T05:15:00Z"), QuoteSource.FUGLE, QuoteKind.TRADE, day)
    val older = Quote(91.50, Instant.parse("2026-11-27T05:00:00Z"), QuoteSource.TWSE_MIS, QuoteKind.TRADE, day)
    sync.offerQuote(newer)
    sync.offerQuote(older)
    sync.offerQuote(null)
    assertEquals(newer, sync.quote.value)
    bars = listOf(Bar("2026-11-26", 1.0, 1.0, 92.40))
    assertEquals(PushOutcome.SENT, sync.push())
    assertEquals(newer, seen.single())
  }

  @Test fun `算不出來的那份不推`() = runTest {
    val data = FakeWatchData()
    val sync = WatchSync(WatchPublisher(data), { listOf(Bar("2026-11-26", 1.0, 1.0)) }, { _, _, _ -> null })
    assertEquals(PushOutcome.NO_DATA, sync.push())
    assertNull(data.items["/ladder/summary"])
  }
}
