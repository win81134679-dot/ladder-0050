package app.ladder.quote

import app.ladder.net.Http
import app.ladder.testing.FakeServer
import app.ladder.testing.Reply
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IntradayQuoteTest {
  /** 富果官方文件的範例回應（2330），只留這裡會讀的欄位與幾個不讀的。 */
  private val fugleSample = """
    {"date":"2023-05-29","type":"EQUITY","exchange":"TWSE","market":"TSE","symbol":"2330","name":"台積電",
     "referencePrice":566,"previousClose":566,"openPrice":574,"openTime":1685322000049353,
     "closePrice":568,"closeTime":1685338200000000,"lastPrice":568,"lastSize":4778,
     "bids":[{"price":567,"size":87},{"price":566,"size":2454}],"asks":[{"price":568,"size":800}],
     "lastTrade":{"bid":567,"ask":568,"price":568,"size":4778,"time":1685338200000000,"serial":6652422},
     "isClose":true,"serial":6652422,"lastUpdated":1685338200000000}
  """.trimIndent()

  private fun mis(z: String, b: String = "92.3500_92.3000_92.2500_92.2000_92.1500_", y: String = "92.0000") =
    """{"msgArray":[{"c":"0050","n":"元大台灣50","z":"$z","b":"$b","y":"$y","tlong":"1764393120000","d":"20261129","t":"13:12:00"}],"rtcode":"0000"}"""

  @Test fun `富果：用最新成交價與成交時間（微秒）`() {
    val q = IntradayQuote.parseFugle(fugleSample)
    assertEquals(568.0, q.price, 0.0)
    assertEquals(Instant.parse("2023-05-29T05:30:00Z"), q.at)
    assertEquals(LocalDate.parse("2023-05-29"), q.date)
    assertEquals(QuoteKind.TRADE, q.kind)
    assertEquals(QuoteSource.FUGLE, q.source)
  }

  @Test fun `富果：還沒成交退到最佳買價，再退到昨收`() {
    val noTrade = """{"date":"2026-11-30","previousClose":92.4,"bids":[{"price":92.1,"size":3}],"lastUpdated":1764464400000000}"""
    assertEquals(QuoteKind.BEST_BID to 92.1, IntradayQuote.parseFugle(noTrade).let { it.kind to it.price })
    val nothing = """{"date":"2026-11-30","previousClose":92.4,"bids":[],"lastUpdated":1764464400000000}"""
    assertEquals(QuoteKind.PREVIOUS_CLOSE to 92.4, IntradayQuote.parseFugle(nothing).let { it.kind to it.price })
  }

  @Test fun `證交所：z 是成交價；z 是 - 用第一檔買價；都沒有用昨收`() {
    val t = IntradayQuote.parseMis(mis("91.8000"))
    assertEquals(91.8, t.price, 0.0)
    assertEquals(QuoteKind.TRADE, t.kind)
    assertEquals(Instant.ofEpochMilli(1764393120000), t.at)
    assertEquals(LocalDate.parse("2026-11-29"), t.date)
    assertEquals(QuoteKind.BEST_BID to 92.35, IntradayQuote.parseMis(mis("-")).let { it.kind to it.price })
    assertEquals(QuoteKind.PREVIOUS_CLOSE to 92.0, IntradayQuote.parseMis(mis("-", b = "-")).let { it.kind to it.price })
  }

  @Test fun `回應格式不對丟 QuoteException`() {
    assertThrows(QuoteException::class.java) { IntradayQuote.parseMis("""{"msgArray":[]}""") }
    assertThrows(QuoteException::class.java) { IntradayQuote.parseFugle("<html>") }
  }

  @Test fun `富果 429 就退到證交所，金鑰放在 X-API-KEY`() {
    FakeServer { r -> if (r.path.startsWith("/marketdata")) Reply(429, """{"message":"Rate limit exceeded"}""") else Reply(200, mis("91.8000")) }.use { s ->
      val q = quote(s, key = "k-123").fetchAnyTime()
      assertEquals(QuoteSource.TWSE_MIS, q.source)
      assertEquals("k-123", s.requests.first().headers["x-api-key"])
      assertEquals("/marketdata/v1.0/stock/intraday/quote/0050", s.requests.first().path)
      assertEquals("/stock/api/getStockInfo.jsp?ex_ch=tse_0050.tw&json=1", s.requests.last().path)
    }
  }

  @Test fun `有金鑰且富果正常就不問證交所；沒金鑰直接問證交所`() {
    FakeServer { r -> if (r.path.startsWith("/marketdata")) Reply(200, fugleSample) else Reply(200, mis("91.8000")) }.use { s ->
      assertEquals(QuoteSource.FUGLE, quote(s, key = "k").fetchAnyTime().source)
      assertEquals(0, s.count("/stock/api"))
      assertEquals(QuoteSource.TWSE_MIS, quote(s, key = " ").fetchAnyTime().source)
      assertEquals(1, s.count("/marketdata"))
    }
  }

  @Test fun `兩個來源都失敗丟 IOException`() {
    FakeServer { Reply(503, "{}") }.use { s ->
      assertThrows(IOException::class.java) { quote(s, key = "k").fetchAnyTime() }
    }
  }

  @Test fun `開盤前與週末不打 API，收盤後照樣問（拿今天的收盤價）`() {
    FakeServer { Reply(200, mis("91.8000")) }.use { s ->
      assertNull(quote(s, key = "", now = Instant.parse("2026-11-30T00:59:00Z")).fetch())
      assertNull(quote(s, key = "", now = Instant.parse("2026-11-28T06:00:00Z")).fetch())
      assertEquals(0, s.requests.size)
      assertEquals(91.8, quote(s, key = "", now = Instant.parse("2026-11-30T05:15:00Z")).fetch()!!.price, 0.0)
      assertEquals(91.8, quote(s, key = "", now = Instant.parse("2026-11-30T11:00:00Z")).fetch()!!.price, 0.0)
    }
  }

  @Test fun `盤中時段是台北工作日 09 00 到 13 35`() {
    fun at(s: String) = IntradayQuote.inMarketWindow(Instant.parse(s))
    assertFalse(at("2026-11-30T00:59:59Z"))
    assertTrue(at("2026-11-30T01:00:00Z"))
    assertTrue(at("2026-11-30T05:35:00Z"))
    assertFalse(at("2026-11-30T05:36:00Z"))
    assertFalse("週六", at("2026-11-28T03:00:00Z"))
    assertFalse("週日", at("2026-11-29T03:00:00Z"))
  }

  private fun quote(s: FakeServer, key: String, now: Instant = Instant.parse("2026-11-30T05:00:00Z")) =
    IntradayQuote(Http(setOf(s.origin)), { key }, { now }, fugleBase = s.origin, misBase = s.origin)
}
