package app.ladder.work

import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.ladder.AppSettings
import app.ladder.quote.IntradayQuote
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * 照設定排每日更新與尾盤預警。每個排程一個 unique work，目標時間寫在 tag（`at:<epoch 毫秒>`）：
 * 已經排在對的時間就不動，時間不對就換掉，關掉就取消——所以重排幾次都只有一組。
 * 只排週一到週五；國定假日由 worker 自己發現（證交所報價日不是今天）。
 * worker 跑完也呼叫 [apply] 排下一次：那時自己還在 RUNNING，用 APPEND_OR_REPLACE 接在自己後面，不會取消自己。
 */
class Scheduler(private val wm: WorkManager, private val clock: () -> Instant = Instant::now) {
  fun apply(s: AppSettings) {
    val dailyAt = if (s.dailyUpdate) runCatching { LocalTime.of(s.updateHour, s.updateMinute) }.getOrNull() else null
    ensure(DAILY, dailyAt?.let { nextWeekdayAt(clock(), it).toInstant() }) { delay, tag ->
      request<DailyUpdateWorker>(delay, tag, Data.Builder().putInt(KEY_ATTEMPT, 1).build())
    }
    if (!s.dailyUpdate) wm.cancelUniqueWork(DAILY_RETRY)
    val times = if (s.notifyPreClose) parseTimes(s.preCloseTimes) else emptyList()
    for (slot in 0 until MAX_PRECLOSE_SLOTS) {
      val at = times.getOrNull(slot)?.let { nextWeekdayAt(clock(), it).toInstant() }
      ensure(preCloseName(slot), at) { delay, tag -> request<PreCloseWorker>(delay, tag, Data.Builder().putInt(KEY_SLOT, slot).build()) }
    }
  }

  /** 沒有今天的資料時：1 小時後第 [attempt] 次。 */
  fun scheduleRetry(attempt: Int) {
    ensure(DAILY_RETRY, clock().plus(Duration.ofHours(1))) { delay, tag ->
      request<DailyUpdateWorker>(delay, tag, Data.Builder().putInt(KEY_ATTEMPT, attempt).build())
    }
  }

  fun cancelRetry() = wm.cancelUniqueWork(DAILY_RETRY)

  private fun ensure(name: String, target: Instant?, build: (Duration, String) -> OneTimeWorkRequest) {
    if (target == null) {
      wm.cancelUniqueWork(name)
      return
    }
    val tag = "at:${target.toEpochMilli()}"
    val infos = wm.getWorkInfosForUniqueWork(name).get()
    val pending = infos.filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    if (pending.size == 1 && tag in pending[0].tags) return
    val running = infos.any { it.state == WorkInfo.State.RUNNING }
    val delay = Duration.between(clock(), target).let { if (it.isNegative) Duration.ZERO else it }
    if (running) {
      pending.forEach { wm.cancelWorkById(it.id) }
      wm.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, build(delay, tag))
    } else {
      wm.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, build(delay, tag))
    }
  }

  private inline fun <reified W : ListenableWorker> request(delay: Duration, tag: String, input: Data): OneTimeWorkRequest =
    OneTimeWorkRequest.Builder(W::class.java)
      .setInitialDelay(delay.toMillis(), TimeUnit.MILLISECONDS)
      .addTag(tag)
      .addTag(TAG_ALL)
      .setInputData(input)
      .build()

  companion object {
    const val DAILY = "daily-update"
    const val DAILY_RETRY = "daily-update-retry"
    const val TAG_ALL = "ladder-schedule"
    const val KEY_ATTEMPT = "attempt"
    const val KEY_SLOT = "slot"
    const val MAX_PRECLOSE_SLOTS = 2

    fun preCloseName(slot: Int) = "preclose-$slot"

    /** [time] 在台北時間的下一個工作日；今天還沒到就是今天。 */
    fun nextWeekdayAt(now: Instant, time: LocalTime): ZonedDateTime {
      val local = now.atZone(IntradayQuote.TAIPEI)
      var t = local.with(time).withSecond(0).withNano(0)
      if (!t.isAfter(local)) t = t.plusDays(1)
      while (t.dayOfWeek == DayOfWeek.SATURDAY || t.dayOfWeek == DayOfWeek.SUNDAY) t = t.plusDays(1)
      return t
    }

    /** "HH:mm"；格式不對的略過，重複的只留一個，依時間排序。 */
    fun parseTimes(raw: List<String>): List<LocalTime> =
      raw.mapNotNull { runCatching { LocalTime.parse(it.trim()) }.getOrNull() }.distinct().sorted()
  }
}
