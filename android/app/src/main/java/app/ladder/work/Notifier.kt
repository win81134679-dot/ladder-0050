package app.ladder.work

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.ladder.MainActivity
import app.ladder.NextStep
import app.ladder.R
import app.ladder.quote.Quote

/** 排程邏輯只認這個介面，測試換成記錄文字的假的。 */
interface NotificationSink {
  fun due(step: NextStep)
  fun preClose(side: PreCloseSide, quote: Quote, step: NextStep, repeat: Boolean)
  fun daily(step: NextStep, previousClose: Double?)
  fun fetchFailed(reason: String)
}

/**
 * 四個頻道：到價、尾盤預警、每日摘要、入金提醒。「抓不到資料」放到價頻道：使用者關掉每日摘要時，仍要知道今天沒檢查到價。
 * 每種通知一個固定 id，同一件事重跑只會更新那一則，不會疊兩則。點了都開 App。
 */
class Notifier(private val context: Context) : NotificationSink {
  private val manager = NotificationManagerCompat.from(context)

  fun createChannels() {
    val nm = context.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannels(
      listOf(
        NotificationChannel(CH_DUE, "到價通知", NotificationManager.IMPORTANCE_HIGH).apply {
          description = "今天收盤到加碼價或減碼價時，寫明下個交易日開盤買賣幾股"
        },
        NotificationChannel(CH_PRECLOSE, "尾盤預警", NotificationManager.IMPORTANCE_HIGH).apply {
          description = "13:15 與 13:20 盤中現價已經過加碼或減碼價"
        },
        NotificationChannel(CH_DAILY, "每日摘要", NotificationManager.IMPORTANCE_DEFAULT).apply {
          description = "每天更新後的收盤、加碼價、減碼價"
        },
        NotificationChannel(CH_REMINDER, "入金提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
          description = "每月入金日提醒（只提醒，不自動入帳）"
        },
      ),
    )
  }

  override fun due(step: NextStep) {
    val c = NotificationText.due(step) ?: return
    post(ID_DUE, CH_DUE, c)
  }

  override fun preClose(side: PreCloseSide, quote: Quote, step: NextStep, repeat: Boolean) =
    post(ID_PRECLOSE, CH_PRECLOSE, NotificationText.preClose(side, quote, step, repeat))

  override fun daily(step: NextStep, previousClose: Double?) = post(ID_DAILY, CH_DAILY, NotificationText.daily(step, previousClose))

  override fun fetchFailed(reason: String) = post(ID_FAILED, CH_DUE, NotificationText.fetchFailed(reason))

  fun depositReminder(amount: Double) = post(ID_REMINDER, CH_REMINDER, NotificationText.depositReminder(amount))

  // Android 13 以上沒授權時系統本來就會丟掉；先檢查只是避免 SecurityException。
  @SuppressLint("MissingPermission")
  private fun post(id: Int, channel: String, c: NotificationContent) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
      return
    }
    val n = NotificationCompat.Builder(context, channel)
      .setSmallIcon(R.drawable.ic_stat_ladder)
      .setContentTitle(c.title)
      .setContentText(c.body)
      .setStyle(NotificationCompat.BigTextStyle().bigText(c.body))
      .setContentIntent(openApp())
      .setAutoCancel(true)
      .build()
    manager.notify(id, n)
  }

  private fun openApp(): PendingIntent =
    PendingIntent.getActivity(
      context,
      0,
      Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
      PendingIntent.FLAG_IMMUTABLE,
    )

  companion object {
    const val CH_DUE = "due"
    const val CH_PRECLOSE = "preclose"
    const val CH_DAILY = "daily"
    const val CH_REMINDER = "reminder"
    private const val ID_DUE = 1
    private const val ID_PRECLOSE = 2
    private const val ID_DAILY = 3
    private const val ID_FAILED = 4
    private const val ID_REMINDER = 5
  }
}
