package app.ladder.work

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class DepositReminderTest {
  private fun at(iso: String) = DepositReminderScheduler.nextAt(Instant.parse(iso), DAY).toLocalDateTime().toString()

  @Test fun `這個月還沒到就排這個月 9 點`() = assertEquals("2026-12-05T09:00", at("2026-12-01T00:00:00Z"))

  @Test fun `已經過了就排下個月`() = assertEquals("2027-01-05T09:00", at("2026-12-05T01:30:00Z"))

  @Test fun `沒有那一天就用月底`() =
    assertEquals("2027-02-28T09:00", DepositReminderScheduler.nextAt(Instant.parse("2027-02-01T00:00:00Z"), 31).toLocalDateTime().toString())

  private companion object {
    const val DAY = 5
  }
}
