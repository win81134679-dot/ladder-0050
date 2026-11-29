package app.ladder.data

import app.ladder.Bar
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 本機快取的內容。[bars] 的 open／close 是 ADJ、rawClose 是真實收盤；配額是最後一次簽名網址回報的 MB。 */
@Serializable
data class MarketSnapshot(
  val symbol: String,
  val bars: List<Bar>,
  val updatedAt: String,
  val quotaUsedMb: Double?,
  val limitMb: Double?,
  val bytesRead: Long,
)

class MarketRepo(
  private val api: FinLabApi,
  private val file: File,
  private val symbol: String = "0050",
  private val now: () -> Instant = Instant::now,
) {
  /** 抓三張表的 [symbol] 欄、組成 Bar、寫入快取。寫到暫存檔再換名，中途失敗不會留下半份快取。 */
  fun refresh(): MarketSnapshot {
    val adj = api.fetchColumn(FinLabTable.ADJ_CLOSE, symbol)
    val rawClose = api.fetchColumn(FinLabTable.RAW_CLOSE, symbol)
    val rawOpen = api.fetchColumn(FinLabTable.RAW_OPEN, symbol)
    val last = listOf(adj, rawClose, rawOpen).last().signed
    val snapshot = MarketSnapshot(
      symbol = symbol,
      bars = joinBars(adj.column, rawClose.column, rawOpen.column),
      updatedAt = now().toString(),
      quotaUsedMb = last.quotaUsedMb,
      limitMb = last.limitMb,
      bytesRead = adj.bytesRead + rawClose.bytesRead + rawOpen.bytesRead,
    )
    write(snapshot)
    return snapshot
  }

  /** 沒有快取回 null；快取壞掉會丟 [kotlinx.serialization.SerializationException]，由呼叫端決定要不要重抓。 */
  fun load(): MarketSnapshot? =
    if (file.isFile) Json.decodeFromString<MarketSnapshot>(file.readText(Charsets.UTF_8)) else null

  private fun write(snapshot: MarketSnapshot) {
    val tmp = File(file.parentFile, file.name + ".tmp")
    tmp.writeText(Json.encodeToString(MarketSnapshot.serializer(), snapshot), Charsets.UTF_8)
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
  }

  internal companion object {
    /**
     * 日期取三欄交集且三個值都有效；open ＝ 真實開盤 × adj收／真實收，把開盤換到 ADJ 座標。
     * 結果依日期由舊到新。
     */
    fun joinBars(adj: Column, rawClose: Column, rawOpen: Column): List<Bar> {
      val close = byDate(rawClose)
      val open = byDate(rawOpen)
      val bars = (0 until adj.size).mapNotNull { i ->
        if (!adj.valid[i]) return@mapNotNull null
        val date = isoDate(adj.dates[i])
        val rc = close[date] ?: return@mapNotNull null
        val ro = open[date] ?: return@mapNotNull null
        if (rc <= 0.0) return@mapNotNull null
        Bar(date = date, open = ro * adj.values[i] / rc, close = adj.values[i], rawClose = rc)
      }.sortedBy { it.date }
      if (bars.isEmpty()) throw IllegalStateException("三張表沒有共同且完整的交易日")
      return bars
    }

    private fun byDate(c: Column): Map<String, Double> =
      buildMap { for (i in 0 until c.size) if (c.valid[i]) put(isoDate(c.dates[i]), c.values[i]) }

    fun isoDate(epochNanos: Long): String =
      LocalDate.ofEpochDay(Math.floorDiv(epochNanos, 86_400_000_000_000L)).toString()
  }
}
