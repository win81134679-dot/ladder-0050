package app.ladder.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.ladder.LadderApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 薄殼：決定在 [DailyUpdate]，這裡只負責排下一次與重試。一律回 success，重試由 [Scheduler] 另排，不靠 WorkManager 的退避。 */
class DailyUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
    val app = applicationContext as LadderApp
    val attempt = inputData.getInt(Scheduler.KEY_ATTEMPT, 1)
    val out = runCatching { app.dailyUpdate().run(attempt) }.getOrElse { DailyOutcome.Failed(it.message ?: "") }
    if (out is DailyOutcome.RetryLater) {
      app.scheduler.scheduleRetry(out.nextAttempt)
    } else if (attempt == 1) {
      // 重試的那個 worker 自己就在 retry 這個名字底下跑，不能取消自己；只有正規那次要清掉昨天殘留的重試。
      app.scheduler.cancelRetry()
    }
    app.scheduler.apply(app.store.settings.value)
    val hasWatch = runCatching { app.watchData.hasWatch() }.getOrDefault(false)
    // FinLab 還沒出今天那根時，手錶的持股要用今天的收盤價（App 被系統收掉後記憶體裡的價就沒了），所以這裡補問一次。
    if (hasWatch) app.watch.offerQuote(runCatching { app.quote.fetch() }.getOrNull())
    runCatching { app.watch.push() }
    runCatching { app.scheduler.applyWatch(hasWatch) }
    Result.success()
  }
}

/** 盤中背景推手錶：抓一次盤中價、推一次、排下一格。手錶沒連著就不抓，也不再排。 */
class WatchQuoteWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
    val app = applicationContext as LadderApp
    val hasWatch = app.watchData.hasWatch()
    if (hasWatch) {
      app.watch.offerQuote(runCatching { app.quote.fetch() }.getOrNull())
      runCatching { app.watch.push() }
    }
    app.scheduler.applyWatch(hasWatch)
    Result.success()
  }
}

class PreCloseWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
    val app = applicationContext as LadderApp
    runCatching { app.preCloseCheck().run(inputData.getInt(Scheduler.KEY_SLOT, 0)) }
    app.scheduler.apply(app.store.settings.value)
    Result.success()
  }
}
