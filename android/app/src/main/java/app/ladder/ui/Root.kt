package app.ladder.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ladder.R
import app.ladder.Opening
import app.ladder.Side
import app.ladder.TradeKind
import app.ladder.sync.SyncOutcome
import java.time.Instant
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

enum class Screen(val label: String, @DrawableRes val icon: Int) {
  HOME("下一步", R.drawable.ic_home),
  ACCOUNT("帳戶", R.drawable.ic_wallet),
  HISTORY("歷史", R.drawable.ic_history),
  SETTINGS("設定", R.drawable.ic_tune),
}

/**
 * 從首頁「我買了」帶到帳戶頁記成交表單的預填；[pendingId] 是入金待買那筆，記完要清掉。
 * [openingOnSave]＝進場卡帶來的期初，送出成交時才跟成交一起存；取消表單就什麼都不改。
 */
data class TradeDraft(val kind: TradeKind, val side: Side, val shares: Long, val pendingId: String? = null, val openingOnSave: Opening? = null)

@Composable
fun LadderRoot(model: AppModel, initial: Screen = Screen.HOME) {
  var screen by rememberSaveable { mutableStateOf(initial) }
  var draft by remember { mutableStateOf<TradeDraft?>(null) }
  BackHandler(enabled = screen != Screen.HOME) { screen = Screen.HOME }
  AppShell(screen, onSelect = { screen = it }) {
    when (screen) {
      Screen.HOME -> HomeScreen(
        model,
        onRecord = {
          draft = it
          screen = Screen.ACCOUNT
        },
        onOpenSettings = { screen = Screen.SETTINGS },
        onOpenAccount = { screen = Screen.ACCOUNT },
      )
      Screen.ACCOUNT -> AccountScreen(model, draft, onDraftConsumed = { draft = null })
      Screen.HISTORY -> HistoryScreen(model)
      Screen.SETTINGS -> SettingsScreen(model)
    }
  }
  val pending by model.autoSync.pendingConflict.collectAsStateWithLifecycle()
  val open by model.conflictOpen.collectAsStateWithLifecycle()
  pending?.takeIf { open }?.let { c ->
    ConflictDialog(c, onClose = { model.openConflict(false) }) { keepRemote ->
      model.openConflict(false)
      model.scope.launch { model.autoSync.resolve(c, keepRemote) }
    }
  }
}

@Composable
fun AppShell(screen: Screen, onSelect: (Screen) -> Unit, content: @Composable () -> Unit) {
  Scaffold(
    contentWindowInsets = WindowInsets(0),
    bottomBar = {
      NavigationBar {
        Screen.entries.forEach { s ->
          NavigationBarItem(
            selected = s == screen,
            onClick = { onSelect(s) },
            icon = { Icon(painterResource(s.icon), contentDescription = null) },
            label = { Text(s.label) },
          )
        }
      }
    },
  ) { padding ->
    Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) { content() }
  }
}

private val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun local(i: Instant): String = i.atZone(app.ladder.quote.IntradayQuote.TAIPEI).format(WHEN)

/** 這台跟雲端都改過：問要哪一份。兩邊各列改動時間，選了才寫；點外面或返回只是先關掉，狀態列還會留著「選一份」。 */
@Composable
fun ConflictDialog(c: SyncOutcome.Conflict, onClose: () -> Unit = {}, onChoose: (keepRemote: Boolean) -> Unit) {
  AlertDialog(
    onDismissRequest = onClose,
    title = { Text("這台跟雲端都改過") },
    text = {
      Column {
        Text("雲端那份最後改動在 ${local(c.remoteUpdatedAt)}，這台最後一次改是 ${local(c.localUpdatedAt)}。")
        Text("用雲端的：這台先另存一份 backup.before-sync.json 再換成雲端那份。用這台的：蓋過雲端。")
      }
    },
    confirmButton = { Button(onClick = { onChoose(true) }) { Text("用雲端的") } },
    dismissButton = { TextButton(onClick = { onChoose(false) }) { Text("用這台的") } },
  )
}
