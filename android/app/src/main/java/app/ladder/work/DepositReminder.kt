package app.ladder.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.ladder.AppSettings
import app.ladder.LadderApp
import app.ladder.quote.IntradayQuote
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * 每月入金提醒：只提醒、不入帳。跟 [Scheduler] 同一個做法：一個 unique work，目標時間寫在 tag，
 * 已經排在對的時間就不動、關掉就取消，所以設定改幾次都只有一個。
 */
class DepositReminderScheduler(private val wm: WorkManager, private val clock: () -> Instant = Instant::now) {
  fun apply(s: AppSettings) {
    if (!s.depositReminder) {
      wm.cancelUniqueWork(NAME)
      return
    }
    val target = nextAt(clock(), s.depositReminderDay).toInstant()
    val tag = "at:${target.toEpochMilli()}"
    val infos = wm.getWorkInfosForUniqueWork(NAME).get()
    val pending = infos.filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
    if (pending.size == 1 && tag in pending[0].tags) return
    val delay = Duration.between(clock(), target).let { if (it.isNegative) Duration.ZERO else it }
    val req = OneTimeWorkRequest.Builder(DepositReminderWorker::class.java)
      .setInitialDelay(delay.toMillis(), TimeUnit.MILLISECONDS)
      .addTag(tag)
      .addTag(Scheduler.TAG_ALL)
      .build()
    val running = infos.any { it.state == WorkInfo.State.RUNNING }
    if (running) {
      pending.forEach { wm.cancelWorkById(it.id) }
      wm.enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    } else {
      wm.enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, req)
    }
  }

  companion object {
    const val NAME = "deposit-reminder"
    private val AT: LocalTime = LocalTime.of(9, 0)

    /** 台北時間 [day] 號 09:00；這個月沒有那一天就用月底，已經過了就排下個月。 */
    fun nextAt(now: Instant, day: Int): ZonedDateTime {
      val local = now.atZone(IntradayQuote.TAIPEI)
      fun on(ym: YearMonth): ZonedDateTime = ym.atDay(day.coerceIn(1, ym.lengthOfMonth())).atTime(AT).atZone(IntradayQuote.TAIPEI)
      val ym = YearMonth.from(local)
      val thisMonth = on(ym)
      return if (thisMonth.isAfter(local)) thisMonth else on(ym.plusMonths(1))
    }
  }
}

class DepositReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    val app = applicationContext as LadderApp
    val s = app.store.settings.value
    if (s.depositReminder) app.notifier.depositReminder(s.depositReminderAmount)
    runCatching { app.depositReminder.apply(app.store.settings.value) }
    return Result.success()
  }
}
