package app.ladder.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.OpenOnPhoneDialog
import androidx.wear.compose.material3.OpenOnPhoneDialogDefaults
import androidx.wear.compose.material3.openOnPhoneDialogCurvedText
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent { LadderWatchTheme { LadderWatch() } }
  }
}

@Composable
private fun LadderWatch() {
  val context = LocalContext.current
  val flow = remember(context) { WatchBoard.observe(context) }
  val view by flow.collectAsStateWithLifecycle(initialValue = null)
  val scope = rememberCoroutineScope()
  var opened by remember { mutableStateOf(false) }
  WatchApp(view, onOpenPhone = { scope.launch { opened = openOnPhone(context) } })
  val text = OpenOnPhoneDialogDefaults.text
  val style = OpenOnPhoneDialogDefaults.curvedTextStyle
  OpenOnPhoneDialog(visible = opened, onDismissRequest = { opened = false }, curvedText = { openOnPhoneDialogCurvedText(text = text, style = style) })
}
