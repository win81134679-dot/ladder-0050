package app.ladder.engine

import kotlin.math.ceil as mathCeil
import kotlin.math.floor as mathFloor
import kotlin.math.round as mathRound

/** 台股 ETF 的升降單位：未滿 50 元 0.01、50 元以上 0.05（證交所 ETF 交易制度）。 */
object Tick {
  private const val EPS = 1e-9

  fun size(price: Double): Double = if (price < 50.0) 0.01 else 0.05

  /** 不高於 [price] 的最高一檔。 */
  fun floor(price: Double): Double {
    val t = size(price)
    val v = mathFloor((price + EPS) / t) * t
    return mathRound(v * 100) / 100
  }

  /** 不低於 [price] 的最低一檔。 */
  fun ceil(price: Double): Double {
    val t = size(price)
    val v = mathCeil((price - EPS) / t) * t
    return mathRound(v * 100) / 100
  }
}
