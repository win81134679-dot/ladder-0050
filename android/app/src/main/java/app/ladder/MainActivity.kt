package app.ladder

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.ladder.ui.LadderAppTheme
import app.ladder.ui.LadderRoot
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    val model = (application as LadderApp).uiModel
    if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
      askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    setContent { LadderAppTheme { LadderRoot(model) } }
    lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.RESUMED) { model.pollQuote() } }
  }

  override fun onResume() {
    super.onResume()
    val app = application as LadderApp
    app.appScope.launch { app.autoSync.onForeground() }
  }

  override fun onPause() {
    (application as LadderApp).autoSync.onBackground()
    super.onPause()
  }
}
