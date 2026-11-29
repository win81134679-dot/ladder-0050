package app.ladder.ui

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryAxisTest {
  /** 2008～2026 每月 1 日一筆；跨度 19 年，五年一格：2010、2015、2020、2025，位置是該年第一筆。 */
  @Test fun `年份軸跨十九年時五年一格，標在該年第一個交易日`() {
    val dates = (2008..2026).flatMap { y -> (1..12).map { m -> LocalDate.of(y, m, 1).toString() } }
    val ticks = yearTicks(dates)
    assertEquals(listOf("2010", "2015", "2020", "2025"), ticks.map { it.second })
    assertEquals(listOf("2010-01-01", "2015-01-01", "2020-01-01", "2025-01-01"), ticks.map { dates[it.first] })
  }

  @Test fun `跨度短時每年一格`() {
    val dates = (2024..2026).flatMap { y -> (1..12).map { m -> LocalDate.of(y, m, 1).toString() } }
    assertEquals(listOf("2024", "2025", "2026"), yearTicks(dates).map { it.second })
  }
}
