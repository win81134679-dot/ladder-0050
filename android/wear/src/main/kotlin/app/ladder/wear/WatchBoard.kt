package app.ladder.wear

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.concurrent.futures.await
import androidx.wear.remote.interactions.RemoteActivityHelper
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import app.ladder.watchlink.WatchCodec
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import java.time.Instant
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * App、Tile、小格唯一的讀取入口：Data Layer 本機快取 → [viewOf]。手錶不另存一份：Data Layer 已經把手機寫的 DataItem 存在手錶上，
 * 手錶自己從不寫這條路徑。
 */
object WatchBoard {
  private val uri: Uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).authority("*").path(WatchCodec.PATH).build()

  suspend fun read(context: Context, now: Instant = Instant.now()): WatchView {
    val items = try {
      val buffer = Wearable.getDataClient(context).getDataItems(uri, DataClient.FILTER_LITERAL).await()
      try {
        buffer.mapNotNull { it.data }
      } finally {
        buffer.release()
      }
    } catch (e: ApiException) {
      Log.w(TAG, "data layer unavailable", e)
      emptyList()
    }
    return viewOf(items, now)
  }

  /** App 開著時用：手機推新資料就重讀；每分鐘也重讀一次，「沒有更新」的提醒才會跟著時間出現。 */
  fun observe(context: Context): Flow<WatchView> = callbackFlow {
    val app = context.applicationContext
    val client = Wearable.getDataClient(app)
    val listener = DataClient.OnDataChangedListener { launch { send(read(app)) } }
    client.addListener(listener).await()
    launch {
      while (true) {
        send(read(app))
        delay(60_000)
      }
    }
    awaitClose { client.removeListener(listener) }
  }

  private const val TAG = "LadderWatch"
}

/** 手機推了新的一份：Tile 與小格都不定時重拉，只能靠這裡叫它們。這裡不解碼也不存檔。 */
class SummaryListenerService : WearableListenerService() {
  override fun onDataChanged(events: DataEventBuffer) {
    requestSurfaceUpdates(this)
  }
}

fun requestSurfaceUpdates(context: Context) {
  TileService.getUpdater(context).requestUpdate(LadderTileService::class.java)
  ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, LadderComplicationService::class.java)).requestUpdateAll()
}

/**
 * 「在手機上開啟」：RemoteActivityHelper 只接受 VIEW＋BROWSABLE，手機 App 的 `ladder0050://home` 開首頁。
 * 手機沒裝 App 或沒連上時回 false。
 */
suspend fun openOnPhone(context: Context): Boolean = try {
  val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PHONE_HOME)).addCategory(Intent.CATEGORY_BROWSABLE)
  RemoteActivityHelper(context).startRemoteActivity(intent).await()
  true
} catch (e: kotlinx.coroutines.CancellationException) {
  throw e
} catch (e: Exception) {
  Log.w("LadderWatch", "open on phone failed", e)
  false
}

const val PHONE_HOME = "ladder0050://home"
