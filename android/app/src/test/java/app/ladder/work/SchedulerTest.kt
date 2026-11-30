package app.ladder.work

import android.app.Application
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import app.ladder.AppSettings
import app.ladder.testing.MutableClock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SchedulerTest {
  private lateinit var wm: WorkManager

  /** 2026-11-30 週一台北 10:00。 */
  private val clock = MutableClock(Instant.parse("2026-11-30T02:00:00Z"))

  @Before fun init() {
    val ctx = RuntimeEnvironment.getApplication()
    WorkManagerTestInitHelper.initializeTestWorkManager(ctx, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
    wm = WorkManager.getInstance(ctx)
  }

  private fun pending(name: String): List<WorkInfo> =
    wm.getWorkInfosForUniqueWork(name).get().filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }

  private fun allPending(): List<WorkInfo> =
    wm.getWorkInfosByTag(Scheduler.TAG_ALL).get().filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }

  private fun targetOf(w: WorkInfo): Instant = Instant.ofEpochMilli(w.tags.single { it.startsWith("at:") }.removePrefix("at:").toLong())

  @Test fun `重排兩次只有一組：每日更新一個、尾盤預警兩個`() {
    val s = Scheduler(wm, clock)
    s.apply(AppSettings())
    val first = allPending().map { it.id }.toSet()
    s.apply(AppSettings())

    assertEquals(3, allPending().size)
    assertEquals("同樣的設定不換掉已排好的", first, allPending().map { it.id }.toSet())
    assertEquals(1, pending(Scheduler.DAILY).size)
    assertEquals(1, pending(Scheduler.preCloseName(0)).size)
    assertEquals(1, pending(Scheduler.preCloseName(1)).size)
  }

  @Test fun `排的時間是台北今天的 13 15、13 20 與 19 30`() {
    Scheduler(wm, clock).apply(AppSettings())
    assertEquals(Instant.parse("2026-11-30T11:30:00Z"), targetOf(pending(Scheduler.DAILY).single()))
    assertEquals(Instant.parse("2026-11-30T05:15:00Z"), targetOf(pending(Scheduler.preCloseName(0)).single()))
    assertEquals(Instant.parse("2026-11-30T05:20:00Z"), targetOf(pending(Scheduler.preCloseName(1)).single()))
  }

  @Test fun `改時間就換掉舊的，關掉就取消`() {
    val s = Scheduler(wm, clock)
    s.apply(AppSettings())
    s.apply(AppSettings(updateHour = 18, updateMinute = 0, preCloseTimes = listOf("13:10")))
    assertEquals(Instant.parse("2026-11-30T10:00:00Z"), targetOf(pending(Scheduler.DAILY).single()))
    assertEquals(Instant.parse("2026-11-30T05:10:00Z"), targetOf(pending(Scheduler.preCloseName(0)).single()))
    assertEquals(0, pending(Scheduler.preCloseName(1)).size)

    s.apply(AppSettings(dailyUpdate = false, notifyPreClose = false))
    assertEquals(0, allPending().size)
  }

  @Test fun `重試只會有一個`() {
    val s = Scheduler(wm, clock)
    s.scheduleRetry(2)
    clock.advance(10)
    s.scheduleRetry(2)
    assertEquals(1, pending(Scheduler.DAILY_RETRY).size)
    assertEquals(clock().plusSeconds(3600), targetOf(pending(Scheduler.DAILY_RETRY).single()))
    s.cancelRetry()
    assertEquals(0, pending(Scheduler.DAILY_RETRY).size)
  }

  @Test fun `下一個工作日：時間過了排明天，週五過了排週一`() {
    val fri1800 = Instant.parse("2026-12-04T10:00:00Z")
    val t = Scheduler.nextWeekdayAt(fri1800, LocalTime.of(17, 0))
    assertEquals(DayOfWeek.MONDAY, t.dayOfWeek)
    assertEquals("2026-12-07T17:00+08:00[Asia/Taipei]", t.toString())
    assertEquals("2026-11-30T17:00+08:00[Asia/Taipei]", Scheduler.nextWeekdayAt(clock(), LocalTime.of(17, 0)).toString())
    assertTrue(Scheduler.nextWeekdayAt(Instant.parse("2026-11-28T02:00:00Z"), LocalTime.of(13, 15)).dayOfWeek == DayOfWeek.MONDAY)
  }

  @Test fun `手錶的格點：09 15 到 13 30 每 15 分鐘，13 40 推今天收盤，之後與週末排到下個工作日`() {
    fun slot(taipei: String) = Scheduler.nextWatchSlot(java.time.LocalDateTime.parse(taipei).atZone(java.time.ZoneId.of("Asia/Taipei")).toInstant()).toString()
    assertEquals("2026-11-30T09:15+08:00[Asia/Taipei]", slot("2026-11-30T08:00"))
    assertEquals("2026-11-30T09:30+08:00[Asia/Taipei]", slot("2026-11-30T09:15"))
    assertEquals("2026-11-30T13:30+08:00[Asia/Taipei]", slot("2026-11-30T13:29"))
    assertEquals("2026-11-30T13:40+08:00[Asia/Taipei]", slot("2026-11-30T13:30"))
    assertEquals("2026-12-01T09:15+08:00[Asia/Taipei]", slot("2026-11-30T13:40"))
    assertEquals("2026-12-07T09:15+08:00[Asia/Taipei]", slot("2026-12-04T14:00"))
    assertEquals("2026-11-30T09:15+08:00[Asia/Taipei]", slot("2026-11-29T12:00"))
    assertEquals(19, Scheduler.WATCH_SLOTS.size)
  }

  @Test fun `有手錶才排盤中推送、重排不往後推、要網路；沒有手錶就取消`() {
    val s = Scheduler(wm, clock)
    s.applyWatch(hasWatch = true)
    val first = pending(Scheduler.WATCH_QUOTE).single()
    // 週一 10:00 → 10:15。
    assertEquals(Instant.parse("2026-11-30T02:15:00Z"), targetOf(first))
    assertEquals(androidx.work.NetworkType.CONNECTED, first.constraints.requiredNetworkType)
    clock.advance(300)
    s.applyWatch(hasWatch = true)
    assertEquals(first.id, pending(Scheduler.WATCH_QUOTE).single().id)
    s.applyWatch(hasWatch = false)
    assertEquals(0, pending(Scheduler.WATCH_QUOTE).size)
  }

  @Test fun `尾盤時間格式不對的略過`() {
    assertEquals(listOf(LocalTime.of(13, 15)), Scheduler.parseTimes(listOf("25:99", "13:15", "abc", "13:15")))
  }
}
