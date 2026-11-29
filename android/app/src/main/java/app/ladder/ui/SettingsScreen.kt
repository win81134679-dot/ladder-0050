package app.ladder.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ladder.ContribPolicy
import app.ladder.Guard
import app.ladder.RefMode
import app.ladder.Rules
import app.ladder.SizeMode
import app.ladder.backup.BackupFormatException
import app.ladder.backup.BackupStatus
import app.ladder.backup.ImportPreview
import app.ladder.store.SyncDirection
import app.ladder.sync.SyncException
import app.ladder.sync.SyncOutcome
import app.ladder.sync.SyncStatus
import app.ladder.update.UpdateException
import app.ladder.update.UpdateInstaller
import app.ladder.update.UpdateResult
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(model: AppModel) {
  val snackbar = remember { SnackbarHostState() }
  Scaffold(topBar = { TopAppBar(title = { Text("設定") }) }, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
    Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()), contentAlignment = Alignment.TopCenter) {
      LazyColumn(
        Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("settings-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = padding.calculateBottomPadding() + 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        item { RulesGroup(model) }
        item { SimGroup(model) }
        item { DataGroup(model) }
        item { NotifyGroup(model) }
        item { BackupGroup(model, snackbar) }
        item { SyncGroup(model) }
        item { UpdateGroup(model) }
        item { AboutGroup(model) }
      }
    }
  }
}

@Composable
private fun RulesGroup(model: AppModel) {
  val r by model.store.rules.collectAsStateWithLifecycle()
  fun set(change: (Rules) -> Rules) = model.store.setRules(change(model.store.rules.value))
  Group("規則") {
    Text("研究結論：固定用這組，不要重調參數。", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    NumberRow("跌幾 % 加碼", "收盤在參考價 ×（1−這個 %）以下，隔天開盤加碼", r.dropPct, { v -> set { it.copy(dropPct = v) } }, min = 1.0, max = 90.0, scale = 100.0, suffix = "%", tag = "rule-drop")
    NumberRow("每次加碼多少", Texts.ADD_FRAC_NOTE, r.addFrac, { v -> set { it.copy(addFrac = v) } }, step = 5.0, min = 1.0, max = 100.0, scale = 100.0, suffix = "%")
    NumberRow("漲幾 % 減碼", "收盤在參考價 ×（1＋這個 %）以上，隔天開盤減碼", r.risePct, { v -> set { it.copy(risePct = v) } }, min = 1.0, max = 500.0, scale = 100.0, suffix = "%")
    NumberRow("每次減碼多少", Texts.CUT_FRAC_NOTE, r.cutFrac, { v -> set { it.copy(cutFrac = v) } }, step = 5.0, min = 1.0, max = 100.0, scale = 100.0, suffix = "%")
    ChoiceGroup("每次買賣多少", null, SizeMode.entries, r.sizeMode, Texts::sizeMode, Texts::sizeModeNote) { v -> set { it.copy(sizeMode = v) } }
    ChoiceGroup("崩盤保護", null, Guard.entries, r.guard, Texts::guard, Texts::guardNote) { v -> set { it.copy(guard = v) } }
    if (r.guard.derisk) {
      NumberRow("降持股時降到", "保護觸發那天把股票賣到總資產的這個比例", r.floorWeight, { v -> set { it.copy(floorWeight = v) } }, step = 5.0, max = 100.0, scale = 100.0, suffix = "%")
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Text("費用", style = MaterialTheme.typography.titleSmall)
    NumberRow("買進手續費", "券商牌告 0.1425%", r.feeBuy, { v -> set { it.copy(feeBuy = v) } }, step = 0.01, max = 5.0, decimals = 4, scale = 100.0, suffix = "%")
    NumberRow("賣出手續費＋稅", "ETF；個股改 0.4425", r.feeSell, { v -> set { it.copy(feeSell = v) } }, step = 0.01, max = 5.0, decimals = 4, scale = 100.0, suffix = "%")
    NumberRow("預備金年利率", "預備金每天照這個年利率計息（只用在模擬）", r.cashRateYear, { v -> set { it.copy(cashRateYear = v) } }, step = 0.1, max = 20.0, decimals = 2, scale = 100.0, suffix = "%")
    NumberRow("券商手續費折扣", "1＝不打折；例：0.28＝2.8 折。只用來預估，實付以每筆成交為準", r.feeDiscount, { v -> set { it.copy(feeDiscount = v) } }, step = 0.01, min = 0.01, max = 1.0, decimals = 2)
    NumberRow("單筆手續費下限", "預設 1 元，整股常見 20 元；只用來預估", r.minFee, { v -> set { it.copy(minFee = v) } }, max = 1000.0, suffix = "元")
    ChoiceGroup(
      "參考價用",
      "下一個加碼價、減碼價從哪個價算",
      RefMode.entries,
      r.refMode,
      { if (it == RefMode.SIGNAL_CLOSE) "策略的訊號收盤" else "我的成交價" },
      { if (it == RefMode.SIGNAL_CLOSE) "預設；從起始日回放規則，最後一次訊號那天的收盤，跟 TradingView 版一致" else "從你的期初與每筆加碼、減碼成交價算" },
    ) { v -> set { it.copy(refMode = v) } }
    OutlinedButton(onClick = { model.store.resetRules() }, enabled = r != Rules()) { Text("恢復預設") }
  }
}

@Composable
private fun SimGroup(model: AppModel) {
  val s by model.store.sim.collectAsStateWithLifecycle()
  var start by remember { mutableStateOf(s.startDate) }
  Group("模擬帳戶") {
    TextRow(
      "訊號從哪天開始算",
      "預設 2008-01-01；加碼價、減碼價是規則從這天一路算下來的，改了參考價會變",
      start,
      {
        start = it
        if (parseDate(it) != null) model.store.setSim(model.store.sim.value.copy(startDate = it.trim()))
      },
      isError = parseDate(start) == null,
      keyboard = KeyboardType.Ascii,
    )
    NumberRow("投入資金", "預設 50,000；帳戶還沒填時，首頁照這個金額算今天進場；歷史頁的回測也從這個金額起算，年化、回撤跟金額無關", s.capital, { v -> model.store.setSim(model.store.sim.value.copy(capital = v)) }, step = 10_000.0, min = 1_000.0, max = 1e10, suffix = "元")
    NumberRow("一開始先買", "投入資金的幾 %", s.initialWeight, { v -> model.store.setSim(model.store.sim.value.copy(initialWeight = v)) }, step = 5.0, max = 100.0, scale = 100.0, suffix = "%")
    NumberRow("模擬的每月入金", "0＝沒有；填了歷史模擬就每月入一筆", s.contribution.amount, { v -> model.store.setSim(model.store.sim.value.let { it.copy(contribution = it.contribution.copy(amount = v)) }) }, step = 1_000.0, max = 1e9, suffix = "元")
    if (s.contribution.amount > 0) {
      NumberRow("每月幾號", "非交易日順延", s.contribution.dayOfMonth.toDouble(), { v -> model.store.setSim(model.store.sim.value.let { it.copy(contribution = it.contribution.copy(dayOfMonth = v.toInt())) }) }, min = 1.0, max = 31.0)
    }
    ChoiceGroup("新錢怎麼分", "這個政策也用在真實帳戶的每一筆入金", ContribPolicy.entries, s.contribution.policy, Texts::policy, Texts::policyNote) { v ->
      model.store.setSim(model.store.sim.value.let { it.copy(contribution = it.contribution.copy(policy = v)) })
    }
  }
}

@Composable
private fun TimeField(title: String, desc: String?, initial: String, onCommit: (Int, Int) -> Unit, modifier: Modifier = Modifier) {
  var text by remember { mutableStateOf(initial) }
  TextRow(title, desc, text, {
    text = it
    parseTime(it)?.let { (h, m) -> onCommit(h, m) }
  }, modifier, isError = parseTime(text) == null, keyboard = KeyboardType.Ascii, placeholder = "17:00")
}

@Composable
private fun DataGroup(model: AppModel) {
  val st by model.store.settings.collectAsStateWithLifecycle()
  val refresh by model.refreshState.collectAsStateWithLifecycle()
  val scope = rememberCoroutineScope()
  var probe by remember { mutableStateOf<String?>(null) }
  var probing by remember { mutableStateOf(false) }
  Group("資料") {
    TextRow("FinLab API token", "token 在 ai.finlab.tw/api_token，貼完整串即可", st.finlabToken, { v -> model.store.updateSettings { it.copy(finlabToken = v.trim()) } }, masked = true, tag = "finlab-token")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      FilledTonalButton(onClick = {
        probing = true
        scope.launch {
          probe = withContext(Dispatchers.IO) { model.probeFinLab() }
          probing = false
        }
      }, enabled = st.finlabToken.isNotBlank() && !probing) { Text(if (probing) "測試中…" else "測試連線") }
      probe?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)) }
    }
    TextRow("富果 API 金鑰", "盤中現價用；空白就只用證交所 MIS", st.fugleApiKey, { v -> model.store.updateSettings { it.copy(fugleApiKey = v.trim()) } }, masked = true)
    SwitchRow("每天自動更新", "沒出資料時每小時重試（最多 3 次）", st.dailyUpdate, { v -> model.store.updateSettings { it.copy(dailyUpdate = v) } })
    if (st.dailyUpdate) {
      TimeField("更新時間", "FinLab 約 16:00 出當天資料", "%02d:%02d".format(st.updateHour, st.updateMinute), { h, m -> model.store.updateSettings { it.copy(updateHour = h, updateMinute = m) } })
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(onClick = { model.refresh() }, enabled = refresh != RefreshState.Running && st.finlabToken.isNotBlank()) { Text(if (refresh == RefreshState.Running) "FinLab 更新中…" else "立即更新") }
      OutlinedButton(onClick = { model.refresh(clearCache = true) }, enabled = refresh != RefreshState.Running && st.finlabToken.isNotBlank()) { Text("清除快取重抓") }
    }
    when (val r = refresh) {
      is RefreshState.Failed -> Text(r.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
      is RefreshState.Stale -> Note(r.message)
      else -> {}
    }
  }
}

@Composable
private fun NotifyGroup(model: AppModel) {
  val st by model.store.settings.collectAsStateWithLifecycle()
  val context = LocalContext.current
  Group("通知") {
    SwitchRow("到價通知", "今天收盤到加碼價／減碼價時通知，寫明下個交易日開盤買賣幾股", st.notifyDue, { v -> model.store.updateSettings { it.copy(notifyDue = v) } })
    SwitchRow("尾盤預警", "13:15 與 13:20 用盤中現價檢查，已經過加碼／減碼價就通知", st.notifyPreClose, { v -> model.store.updateSettings { it.copy(notifyPreClose = v) } })
    if (st.notifyPreClose) {
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val times = st.preCloseTimes
        TimeField("第一次", null, times.getOrElse(0) { "13:15" }, { h, m -> setPreClose(model, 0, h, m) }, Modifier.weight(1f))
        TimeField("再提醒", null, times.getOrElse(1) { "13:20" }, { h, m -> setPreClose(model, 1, h, m) }, Modifier.weight(1f))
      }
    }
    SwitchRow("每日摘要", "每天更新後通知現價、距加碼價、距減碼價", st.notifyDaily, { v -> model.store.updateSettings { it.copy(notifyDaily = v) } })
    TextButton(onClick = { openNotificationSettings(context) }) { Text("系統的通知權限…") }
  }
}

private fun setPreClose(model: AppModel, slot: Int, h: Int, m: Int) {
  model.store.updateSettings {
    val list = it.preCloseTimes.toMutableList()
    while (list.size <= slot) list += if (list.isEmpty()) "13:15" else "13:20"
    list[slot] = "%02d:%02d".format(h, m)
    it.copy(preCloseTimes = list)
  }
}

private fun openNotificationSettings(context: Context) {
  runCatching {
    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  }
}

private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private fun stamp(i: Instant): String = i.atZone(app.ladder.quote.IntradayQuote.TAIPEI).format(STAMP)

@Composable
private fun BackupGroup(model: AppModel, snackbar: SnackbarHostState) {
  val st by model.store.settings.collectAsStateWithLifecycle()
  val status by model.backupStatus.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var preview by remember { mutableStateOf<ImportPreview?>(null) }
  val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    scope.launch {
      val ok = withContext(Dispatchers.IO) { runCatching { writeUri(context, uri, model.backup.exportJson()) }.isSuccess }
      val withToken = model.store.settings.value.includeTokenInBackup && model.store.settings.value.finlabToken.isNotBlank()
      snackbar.showSnackbar(if (!ok) "匯出失敗" else if (withToken) "已匯出。這份檔含 FinLab token，別傳給別人" else "已匯出")
    }
  }
  val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    scope.launch {
      val r = withContext(Dispatchers.IO) { runCatching { model.backup.previewImport(readUri(context, uri)) } }
      r.onSuccess { preview = it }.onFailure { snackbar.showSnackbar((it as? BackupFormatException)?.message ?: "讀不到這個檔") }
    }
  }
  Group("備份與同步") {
    SwitchRow("自動備份到檔案", "每次改設定就寫到 ${model.backupLocation}", st.autoBackup, { v -> model.store.updateSettings { it.copy(autoBackup = v) } })
    when (val s = status) {
      is BackupStatus.Written -> Note("上次寫入 ${stamp(s.at)}")
      is BackupStatus.Failed -> Text("備份寫不進去：${s.message}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
      BackupStatus.Idle -> {}
    }
    SwitchRow("備份含 FinLab token", "關掉的話換手機要重貼 token", st.includeTokenInBackup, { v -> model.store.updateSettings { it.copy(includeTokenInBackup = v) } })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      FilledTonalButton(onClick = { export.launch("0050加減碼-backup-${ZonedDateTime.now(app.ladder.quote.IntradayQuote.TAIPEI).format(DateTimeFormatter.BASIC_ISO_DATE)}.json") }) { Text("立即匯出…") }
      OutlinedButton(onClick = { import.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }) { Text("從檔案匯入…") }
    }
  }
  preview?.let { p ->
    AlertDialog(
      onDismissRequest = { preview = null },
      title = { Text("匯入這份備份？") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          StatRow("匯出時間", p.exportedAt.ifEmpty { "沒寫" }.replace('T', ' ').take(16))
          StatRow("股數", p.shares?.let { Fmt.qty(it) } ?: "期初 ${Fmt.qty(p.openingShares)}")
          StatRow("預備金", Fmt.money(p.cash ?: p.openingCash))
          StatRow("成交／入出金", "${p.tradeCount}／${p.cashMoveCount} 筆")
          StatRow("規則", if (p.rulesAreDefault) "預設" else "有改過")
          StatRow("FinLab token", if (p.hasFinlabToken) "有" else "沒有（保留這台的）")
          Note("套用前先把現狀寫成 backup.before-import.json。")
        }
      },
      confirmButton = {
        Button(onClick = {
          preview = null
          scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { model.backup.applyImport(p) }.isSuccess }
            snackbar.showSnackbar(if (ok) "已匯入" else "匯入失敗：現狀備份寫不出去，沒有套用")
          }
        }) { Text("套用") }
      },
      dismissButton = { TextButton(onClick = { preview = null }) { Text("取消") } },
    )
  }
}

private fun writeUri(context: Context, uri: Uri, text: String) {
  context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
}

private fun readUri(context: Context, uri: Uri): String =
  context.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }

@Composable
private fun SyncGroup(model: AppModel) {
  val st by model.store.settings.collectAsStateWithLifecycle()
  val syncState by model.store.sync.collectAsStateWithLifecycle()
  val signedIn by model.store.signedIn.collectAsStateWithLifecycle()
  val status by model.sync.status.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var confirmRestore by remember { mutableStateOf(false) }
  val running = status == SyncStatus.Running
  Group("雲端同步") {
    SwitchRow("Firebase 同步", "改了設定或成交就上傳；開 App 時下載一次", st.firebaseSync, { v -> model.store.updateSettings { it.copy(firebaseSync = v) } })
    // 內建時欄位是空的：提示字不寫成像已填的值，下面一行說明就夠；內建的金鑰不在欄位裡，所以沒有「顯示」可按。
    TextRow(
      "專案 ID",
      null,
      st.firebaseProjectId,
      { v -> model.store.updateSettings { it.copy(firebaseProjectId = v.trim()) } },
      supporting = if (model.builtInFirebase && st.firebaseProjectId.isBlank()) "已內建，留空就用內建的" else null,
    )
    TextRow(
      "Web API 金鑰",
      null,
      st.firebaseApiKey,
      { v -> model.store.updateSettings { it.copy(firebaseApiKey = v.trim()) } },
      masked = true,
      allowReveal = !(model.builtInFirebase && st.firebaseApiKey.isBlank()),
      supporting = if (model.builtInFirebase && st.firebaseApiKey.isBlank()) "已內建，留空就用內建的" else null,
    )
    if (!signedIn) {
      if (!model.sync.googleConfigured) Text("這版沒有設定 Google 登入", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
      else Note("用 Google 帳號登入，手機與電腦就共用同一份帳戶紀錄。")
      Button(onClick = {
        scope.launch {
          runCatching {
            model.sync.signInWithGoogle(context.findActivity())
            withContext(Dispatchers.IO) {
              val out = model.sync.syncNow()
              if (out is SyncOutcome.Conflict) model.setManualConflict(out)
            }
            if (!st.firebaseSync) model.store.updateSettings { it.copy(firebaseSync = true) }
          }
        }
      }, enabled = !running && model.sync.googleConfigured) { Text(if (running) "登入中…" else "用 Google 登入") }
    } else {
      Text("已登入 ${syncState.email.ifEmpty { st.firebaseEmail }}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
          scope.launch {
            withContext(Dispatchers.IO) {
              runCatching {
                val out = model.sync.syncNow()
                if (out is SyncOutcome.Conflict) model.setManualConflict(out)
              }
            }
          }
        }, enabled = !running) { Text(if (running) "同步中…" else "立即同步") }
        OutlinedButton(onClick = { confirmRestore = true }, enabled = !running) { Text("從雲端還原") }
        TextButton(onClick = { scope.launch { model.sync.signOut(context.findActivity()) } }, enabled = !running) { Text("登出") }
      }
    }
    val last = syncState.lastSyncAt.takeIf { it.isNotEmpty() }?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val dir = when (syncState.lastDirection) {
      SyncDirection.UP -> "（這台→雲端）"
      SyncDirection.DOWN -> "（雲端→這台）"
      null -> ""
    }
    Note(if (last != null) "上次同步 ${stamp(last)}$dir" else "還沒同步過")
    (status as? SyncStatus.Failed)?.let { Text(Texts.syncError(it.error), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    Note("同步的是同一份備份檔。兩邊都改過時以較新的為準，會先問你。")
  }
  if (confirmRestore) {
    AlertDialog(
      onDismissRequest = { confirmRestore = false },
      title = { Text("從雲端還原？") },
      text = { Text("用雲端那份換掉這台的設定與成交簿；這台現在的會先另存成 backup.before-sync.json。") },
      confirmButton = {
        Button(onClick = {
          confirmRestore = false
          scope.launch { withContext(Dispatchers.IO) { runCatching { model.sync.restoreFromCloud() } } }
        }) { Text("還原") }
      },
      dismissButton = { TextButton(onClick = { confirmRestore = false }) { Text("取消") } },
    )
  }
}

@Composable
private fun UpdateGroup(model: AppModel) {
  val st by model.store.settings.collectAsStateWithLifecycle()
  val auto by model.latestUpdate.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var checked by remember { mutableStateOf<UpdateResult?>(null) }
  var checking by remember { mutableStateOf(false) }
  var downloaded by remember { mutableLongStateOf(-1L) }
  var message by remember { mutableStateOf<String?>(null) }
  val result = checked ?: auto
  Group("更新") {
    StatRow("目前版本", model.versionName)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      FilledTonalButton(onClick = {
        checking = true
        message = null
        scope.launch {
          checked = withContext(Dispatchers.IO) { model.updates.check() }
          checking = false
        }
      }, enabled = !checking) { Text(if (checking) "檢查中…" else "檢查更新") }
      TextButton(onClick = { openUrl(context, "https://github.com/${model.updateRepo}/releases") }) { Text("到下載頁") }
    }
    when (val r = result) {
      is UpdateResult.Available -> {
        Text("有新版 ${r.version}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        if (r.notes.isNotBlank()) Note(r.notes)
        Button(onClick = {
          message = null
          downloaded = 0
          scope.launch {
            val f = withContext(Dispatchers.IO) { runCatching { model.updates.download(r) { downloaded = it } } }
            downloaded = -1
            f.onSuccess { apk -> message = installApk(context, apk) }
              .onFailure { e -> message = (e as? UpdateException)?.error?.let(Texts::updateError) ?: "下載失敗，再試一次" }
          }
        }, enabled = downloaded < 0) {
          Text(if (downloaded >= 0) "下載中 ${if (r.size > 0) downloaded * 100 / r.size else 0}%" else "下載並安裝")
        }
      }
      is UpdateResult.UpToDate -> Note("已經是最新版")
      is UpdateResult.Failed -> Text(Texts.updateError(r.error), color = if (r.error == app.ladder.update.UpdateError.NotConfigured) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
      null -> {}
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    SwitchRow("啟動時自動檢查", "24 小時內不重查", st.autoCheckUpdate, { v -> model.store.updateSettings { it.copy(autoCheckUpdate = v) } })
  }
}

/** 回傳要顯示的訊息；可以裝就直接開系統安裝畫面（回 null）。 */
private fun installApk(context: Context, apk: java.io.File): String? {
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
    runCatching {
      context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    return "先允許這個 App 安裝更新，回來再按一次「下載並安裝」"
  }
  return runCatching { context.startActivity(UpdateInstaller.installIntent(context, apk)) }.fold({ null }, { "開不了安裝畫面" })
}

/** Credential Manager 要用 Activity 的 context 才會把系統畫面疊在 App 上；Compose 的 LocalContext 可能包了好幾層。 */
private fun Context.findActivity(): Context {
  var c = this
  while (c is ContextWrapper) {
    if (c is Activity) return c
    c = c.baseContext
  }
  return this
}

private fun openUrl(context: Context, url: String) {
  runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
private fun AboutGroup(model: AppModel) {
  val context = LocalContext.current
  Group("關於") {
    Text("規則", style = MaterialTheme.typography.titleSmall)
    Text(Fmt.keep(Texts.RULES_ABOUT), style = MaterialTheme.typography.bodyMedium)
    Text("實測", style = MaterialTheme.typography.titleSmall)
    Text(Fmt.keep(Texts.EVIDENCE), style = MaterialTheme.typography.bodyMedium)
    Note("資料來源：FinLab（收盤）、富果與證交所 MIS（盤中現價，只用來顯示與尾盤預警）。")
    TextButton(onClick = { openUrl(context, "https://github.com/${model.updateRepo}") }) { Text("開放原始碼：github.com/${model.updateRepo}") }
    Note("版本 ${model.versionName}。使用 AndroidX、Jetpack Compose、Kotlin、kotlinx.serialization（Apache 2.0）與 zstd-jni（BSD）。")
  }
}
