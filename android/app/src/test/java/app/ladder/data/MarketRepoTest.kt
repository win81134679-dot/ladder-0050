package app.ladder.data

import app.ladder.Bar
import java.io.File
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MarketRepoTest {
  @get:Rule val tmp = TemporaryFolder()

  private fun ns(date: String): Long = LocalDate.parse(date).toEpochDay() * 86_400_000_000_000L

  private fun column(vararg rows: Pair<String, Double?>) = Column(
    dates = LongArray(rows.size) { ns(rows[it].first) },
    values = DoubleArray(rows.size) { rows[it].second ?: 0.0 },
    valid = BooleanArray(rows.size) { rows[it].second != null },
  )

  private val signed = SignedUrl("https://example.invalid/never-printed", 161.5, 5000.0, "vip_m", "20261127075352")

  private class FakeApi(private val tables: Map<FinLabTable, Column>, private val signed: SignedUrl) : FinLabApi {
    val asked = mutableListOf<Pair<FinLabTable, String>>()
    override fun fetchColumn(table: FinLabTable, column: String): FetchedColumn {
      asked += table to column
      return FetchedColumn(tables.getValue(table), signed, 1000)
    }
  }

  // 01-04 的真實收盤是 null、01-08 的 adj 是 null：這兩天只有兩張表有值，必須被排除。
  private val adj = column("2024-01-02" to 50.0, "2024-01-03" to 55.0, "2024-01-04" to 44.0, "2024-01-05" to 60.0, "2024-01-08" to null)
  private val rawClose = column("2024-01-02" to 100.0, "2024-01-03" to 110.0, "2024-01-04" to null, "2024-01-05" to 120.0, "2024-01-08" to 130.0)
  private val rawOpen = column("2024-01-02" to 98.0, "2024-01-03" to 111.0, "2024-01-04" to 88.0, "2024-01-05" to 119.0, "2024-01-08" to 129.0)

  private fun api() = FakeApi(
    mapOf(FinLabTable.ADJ_CLOSE to adj, FinLabTable.RAW_CLOSE to rawClose, FinLabTable.RAW_OPEN to rawOpen),
    signed,
  )

  private fun repo(file: File = File(tmp.root, "market.json"), api: FinLabApi = api()) =
    MarketRepo(api, file, now = { Instant.parse("2026-11-29T09:00:00Z") })

  @Test fun `只留三個值都有的日期，開盤換成 ADJ 座標`() {
    val snap = repo().refresh()
    assertEquals(
      listOf(
        Bar("2024-01-02", open = 98.0 * 50.0 / 100.0, close = 50.0, rawClose = 100.0),
        Bar("2024-01-03", open = 111.0 * 55.0 / 110.0, close = 55.0, rawClose = 110.0),
        Bar("2024-01-05", open = 119.0 * 60.0 / 120.0, close = 60.0, rawClose = 120.0),
      ),
      snap.bars,
    )
  }

  @Test fun `存了再讀回完全相同，並記下更新時間與配額`() {
    val r = repo()
    assertNull(r.load())
    val saved = r.refresh()
    val loaded = r.load()
    assertEquals(saved, loaded)
    assertEquals("2026-11-29T09:00:00Z", loaded!!.updatedAt)
    assertEquals(161.5, loaded.quotaUsedMb!!, 0.0)
    assertEquals(5000.0, loaded.limitMb!!, 0.0)
    assertEquals(3000L, loaded.bytesRead)
  }

  @Test fun `三張表都用同一個代號去要`() {
    val api = api()
    repo(api = api).refresh()
    assertEquals(FinLabTable.entries.toSet(), api.asked.map { it.first }.toSet())
    assertEquals(setOf("0050"), api.asked.map { it.second }.toSet())
  }

  @Test fun `沒有共同交易日就丟錯，也不留下快取`() {
    val disjoint = column("2023-01-02" to 1.0)
    val r = repo(
      api = FakeApi(
        mapOf(FinLabTable.ADJ_CLOSE to adj, FinLabTable.RAW_CLOSE to disjoint, FinLabTable.RAW_OPEN to disjoint),
        signed,
      ),
    )
    assertThrows(IllegalStateException::class.java) { r.refresh() }
    assertNull(r.load())
  }
}
