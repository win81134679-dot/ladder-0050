package app.ladder.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class TickTest {
  @Test
  fun matchesTheTradingViewPanelFor20261127() {
    // 上次成交 84.45：加碼門檻 76.005、減碼門檻 101.34；TV 面板顯示 76.00 與 101.35。
    assertEquals(76.00, Tick.floor(84.45 * 0.9), 0.0)
    assertEquals(101.35, Tick.ceil(84.45 * 1.2), 0.0)
  }

  @Test
  fun onTickValuesStayPutDespiteFloatNoise() {
    assertEquals(90.00, Tick.floor(100.0 * (1 - 0.1)), 0.0)
    assertEquals(120.00, Tick.ceil(100.0 * (1 + 0.2)), 0.0)
    assertEquals(89.95, Tick.floor(89.99), 0.0)
  }

  @Test
  fun belowFiftyUsesOneCent() {
    assertEquals(45.01, Tick.floor(45.019), 0.0)
    assertEquals(45.02, Tick.ceil(45.011), 0.0)
  }
}
