package app.ladder.data

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class FinLabLiveTest {
  @Test fun `真的從 FinLab 用 Range 讀 0050 收盤價`() {
    val token = System.getenv("finlab_token")
    assumeTrue("沒設 finlab_token，略過 live 測試", !token.isNullOrBlank())

    val fetched = FinLabClient(token!!).fetchColumn(FinLabTable.RAW_CLOSE, "0050")
    val col = fetched.column
    val lastIdx = (col.size - 1 downTo 0).first { col.valid[it] }
    val lastValue = col.values[lastIdx]
    println("LIVE 最後有值日期=${MarketRepo.isoDate(col.dates[lastIdx])} 收盤=$lastValue 列數=${col.size} 讀取bytes=${fetched.bytesRead} 簽名=${fetched.signed}")

    assertTrue("最後一天收盤 $lastValue 不在 10～2000", lastValue in 10.0..2000.0)
    assertTrue("讀取量 ${fetched.bytesRead} bytes 超過 2 MB", fetched.bytesRead < 2 * 1024 * 1024)
  }
}
