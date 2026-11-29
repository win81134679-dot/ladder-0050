package app.ladder.engine

import app.ladder.Bar
import java.time.DayOfWeek
import java.time.LocalDate

/** 引擎用的指標，跟 Python `money_lab.market()`／`opt_gpu.weekly_ma52()` 同一組定義；不足的前段是 NaN／false。 */
class Market(
  val dates: List<LocalDate>,
  val open: DoubleArray,
  val close: DoubleArray,
  val sma200: DoubleArray,
  val bear: BooleanArray,
  val crash: BooleanArray,
  val weeklyMa52: DoubleArray,
)

object Indicators {
  fun market(bars: List<Bar>): Market {
    val dates = bars.map { LocalDate.parse(it.date) }
    val close = DoubleArray(bars.size) { bars[it].close }
    return Market(
      dates = dates,
      open = DoubleArray(bars.size) { bars[it].open },
      close = close,
      sma200 = sma(close, 200),
      bear = bear(close),
      crash = crash(close),
      weeklyMa52 = weeklyMa52(dates, close),
    )
  }

  /** 每個視窗各自重加：滾動加減會累積浮點誤差，跟 pandas 的比較會在邊界翻面。 */
  fun sma(x: DoubleArray, n: Int): DoubleArray {
    val out = DoubleArray(x.size) { Double.NaN }
    for (i in n - 1 until x.size) {
      var sum = 0.0
      for (j in i - n + 1..i) sum += x[j]
      out[i] = sum / n
    }
    return out
  }

  /** 收盤在 SMA200 下，且 SMA200 比 20 天前低。 */
  fun bear(close: DoubleArray): BooleanArray {
    val s200 = sma(close, 200)
    return BooleanArray(close.size) { i ->
      i >= 20 && !s200[i].isNaN() && !s200[i - 20].isNaN() && close[i] < s200[i] && s200[i] < s200[i - 20]
    }
  }

  /** 收盤相對 20 日高（不足 20 天用現有的）跌 15% 以上。 */
  fun crash(close: DoubleArray): BooleanArray = BooleanArray(close.size) { i ->
    var hi = close[i]
    for (j in maxOf(0, i - 19)..i) if (close[j] > hi) hi = close[j]
    close[i] / hi - 1 <= -0.15
  }

  /**
   * 每週五為界、取該週最後一個收盤，52 週均線，往後移一週再對回日線；不足 52 週是 NaN。
   * 沒有交易日的週不在週序列裡，跟 pandas `resample("W-FRI").last().dropna()` 相同。
   */
  fun weeklyMa52(dates: List<LocalDate>, close: DoubleArray): DoubleArray {
    val weekOf = IntArray(dates.size)
    val weekClose = ArrayList<Double>()
    var lastKey: LocalDate? = null
    for (i in dates.indices) {
      val d = dates[i]
      val key = d.plusDays(((DayOfWeek.FRIDAY.value - d.dayOfWeek.value + 7) % 7).toLong())
      if (key != lastKey) {
        weekClose.add(close[i])
        lastKey = key
      } else {
        weekClose[weekClose.lastIndex] = close[i]
      }
      weekOf[i] = weekClose.lastIndex
    }
    val prevMean = DoubleArray(weekClose.size) { w ->
      if (w < 52) {
        Double.NaN
      } else {
        var sum = 0.0
        for (j in w - 52 until w) sum += weekClose[j]
        sum / 52
      }
    }
    return DoubleArray(dates.size) { prevMean[weekOf[it]] }
  }
}
