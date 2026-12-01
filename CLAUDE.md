# 0050 加減碼（Android App）

把 `TadeingView 指標研究\加減碼網格\` 那支 TradingView 策略搬進手機：每天從 FinLab 抓 0050 的價，照你真實的股數、預備金、上次成交價算出
**下一個加碼價／減碼價、到價要買賣幾股、持股會變幾 %**，附崩盤保護狀態、歷史模擬與到價通知。設定會自動備份成檔案，換手機匯入即可。
2026-11-29 使用者：「我要做android APP 請幫我做完整的APP 0050 加減碼工具 需要完整的選項…FinLab API 取得資料，主題樣式可參考 VPN快傳、淨機 Sweep 專案 完整閉還」
「我希望可以自動備份設定可移機 Firebase晚點接」。

一律用繁體中文回覆使用者。接手先讀 `PROGRESS.md`；規則改了先改 Python 正本再改這裡（見〈引擎正本〉）。

## 完成的定義（可否證）

1. 填入 FinLab token 後按「更新」，App 顯示 0050 最新交易日的收盤（跟 FinLab `price:收盤價` 同一天同一值），每張表只抓約 0.6 MB、不抓整檔。
2. 填入期初持倉（或成交簿）後，首頁的加碼價、減碼價、買賣股數、持股前後 %，跟 TradingView 版面板在同一天、同一組輸入下一致（價差 ≤ 0.01、股數差 ≤ 1 股、% 差 ≤ 0.1 點）。
3. 歷史模擬（2008 起、預設參數）的 33 筆成交日期與動作跟 `docs/vectors/ladder_default.json` 逐筆相同，期末資產差 < 0.01 元；五份向量全過。
4. 每個設定項改動後，`下載/0050加減碼/backup.json` 在 5 秒內更新；在乾淨安裝的 App 匯入那份檔，首頁數字跟原機相同。
5. 到價（今天收盤 ≤ 加碼價或 ≥ 減碼價）當天，手機在設定的時間收到通知寫明「明天開盤買／賣幾股」。
6. `gradlew :app:testDebugUnitTest assembleRelease` 全過，APK 在 `dist\<版本>\Android\`，裝到手機能開。

## 範圍與取捨

- **資料直接從 FinLab 原始 API 進手機，不經伺服器。** `auth_generate_data_url` 換到 GCS 簽名網址後，用 HTTP Range 只讀 Arrow 檔的 footer、record batch 的 metadata、
  `date` 欄與 `0050` 欄（實測每表 0.6 MB、2.4 秒；整檔 18～34 MB）。配額每表計整檔（vip_m 每日 5,000 MB），一天三表約 70 MB，夠用。
  檔是 ZSTD 壓縮的 Arrow IPC（不是 feather 預設的 LZ4），Kotlin 端用 `zstd-jni` 的 Android aar 解。
- **三張表**：`etl:adj_close`（訊號與指標用，含息還原）、`price:收盤價`／`price:開盤價`（換成今天的真實價位：`adj × 今收／今 adj`，開盤只給歷史模擬的成交價）。
  日期取三表交集。FinLab 約台北時間 19:00 後才更新當天資料（使用者 2026-11-30 實測），每日排程預設 19:30 抓、沒新資料就 1 小時後再試，最多 3 次。收盤後到 FinLab 出今天那根之前，持倉與首頁用富果（或證交所）的今天收盤價，不跳回上個交易日（0.2.6 起）。
- **盤中現價**另接富果 `GET https://api.fugle.tw/marketdata/v1.0/stock/intraday/quote/0050`（header `X-API-KEY`，免費方案；429 就退到證交所 `https://mis.twse.com.tw/stock/api/getStockInfo.jsp?ex_ch=tse_0050.tw&json=1`，不用金鑰）。
  只用來顯示「現在價、距加碼／減碼價」與 13:15、13:20 兩次尾盤預警；正式訊號一律用 FinLab 的收盤（跟 TV 版一致，盤中假跌破不算）。FinMind 的即時只限贊助會員，不接。
- **引擎跟 Python／TradingView 同一份規則**（〈引擎正本〉），用 `docs/vectors/` 逐筆對齊；不在 App 裡最佳化參數（研究結論：不要重調參數）。
- **備份是檔案，不是雲。** `BackupStore` 介面；v1 只有 `LocalFileBackup`（MediaStore 寫 `下載/0050加減碼/backup.json`，每次改設定自動寫、可手動匯出／匯入）。
  Firebase 之後另加一個實作，畫面不改。備份檔含 FinLab token（為了移機），匯出時提醒。
- **真實帳戶＝期初＋成交簿＋入金出金**，持倉由 `engine\Ledger.kt` 推導（移動平均成本含買費、賣出依均價沖銷、預估費稅無條件捨去、預備金不計息）；正本 `tools\gen_ledger_vectors.py`、向量 `docs\vectors\ledger_cases.json`，Rust 也要對。
- **不做**：下單、其他標的、多帳戶、小工具（widget）、平板版面。
- 外觀照 `VPN快傳`／`淨機 Sweep` 的設計系統：Material 3、單一色相、膠囊與 24dp 大圓角、持股比例用「環」當簽名；Android 12 以上跟桌布動態配色，所以畫面只能用 `MaterialTheme.colorScheme` 的角色，不寫死 hex。
  台股配色：加碼＝紅、減碼＝綠（跟 TV 版一致）。

## 引擎正本

規則正本是 `TadeingView 指標研究\其他指標研究\年線抄底\guard_lab.py` 的 `reference()`（`sz` 參數 cap／eq／pos、`gd` 0～6），
衍生指標在 `money_lab.market()`（bear、crash、weekly MA52）。Kotlin 版 `engine/` 必須跟它逐筆一致。
改規則：先改 Python → `tools\gen_vectors.py` 重產 `docs\vectors\ladder_*.json` → Kotlin 測試過 → 再改 TV 版（`加減碼網格.pine`）。
三份實作共用：收盤判斷、隔天開盤成交；參考價＝上次成交的訊號收盤（起始日用開盤）；保護中不加碼、減碼照常；預備金年息 1% 逐日；買賣手續費分開；股數連續值（顯示時才四捨五入到 1 股）。

## 目錄

```
android\                 Kotlin／Compose App（AGP 9、Gradle 9.6，設定沿用 VPN快傳）；build 目錄在 %USERPROFILE%\.ladder-build\
  app\src\main\java\app\ladder\
    Model.kt             資料形狀（兩平台的正本；Rust model.rs 照它，JSON 互通）
    engine\              純函式：Indicators、Engine（simulate／nextStep／performance，含每月入金、afterDue）、Ledger（期初＋成交簿→持倉）、Tick（ETF 檔位）
    data\                FinLab 簽名網址、Feather 欄讀取器（HTTP Range）、MarketRepo 快取
    store\ backup\ sync\ 設定唯一擁有者、備份檔（下載/0050加減碼）、Firebase REST 同步
    quote\ work\ update\ 盤中現價（富果→證交所）、WorkManager（19:30 更新、13:15／13:20 尾盤、入金提醒）與通知、GitHub 更新
    net\                 白名單 HTTP（每一跳轉址重對白名單）
    ui\                  四頁（Home／Account／History／Settings）、Components、Theme、AppModel（plan()、depositSplit()）
    watch\               首頁→WatchSummary、Data Layer 推送（WatchPublisher、WatchSync），盤中有手錶時 WatchQuoteWorker 每 15 分鐘
  watchlink\             手機與手錶共用的 WatchSummary 型別與 JSON（純 JVM，唯一一份定義）
  wear\                  Wear OS 手錶 App（同 applicationId app.ladder、同一把簽章）：App、Tile、錶面小格；只顯示、不連網；規格 docs\手錶.md
desktop\                 Rust workspace：crates\ladder-core（同一套引擎、Ledger、feather、finlab、backup、sync、oauth（Google 登入）、update、quote）、
                         ladder-cli（ladder.exe：fetch／next／sim／backup／sync／update，測試與腳本用；sync 不能登入，沿用 GUI 存的 refreshToken）、ladder-gui（eframe，四頁）、
                         ladder-admin（發行者工具：發行金鑰、產生並簽 update.json，不進安裝檔）
docs\畫面.md             四頁的元件、文字、設定項目、通知文字（兩平台共用的正本）
docs\同步與更新.md       備份 JSON、Firebase REST、GitHub Releases 更新規格
docs\vectors\            ladder_*.json（引擎，含入金兩份）、ledger_cases.json、bars_0050_adj.json、arrow_small.*、update_sample.json／.sig
docs\安裝程式.md         Windows 安裝檔做了什麼、沒做什麼、AppId、升級怎麼運作
tools\                   gen_vectors.py、gen_ledger_vectors.py（office venv）；gen_arrow_fixture.py、arrow_range.py、finlab_probe.py（zhixin venv）；
                         run_live.py（載金鑰跑 live 測試）、make_keystore.py、log.py；build-installer.ps1、publish-release.ps1（發佈）
.impeccable\review\      兩平台截圖（phone-*.png、windows-*.png）
decisions.tsv            決策紀錄（pstack show-me-your-work 格式，只附加；tools\log.py 寫）
signing\                 Android 簽章金鑰 ladder-release.jks＋keystore.properties（不進版本庫，靠每週備份；遺失就不能升級安裝）
keys\                    發行私鑰 update-signing.key（簽 update.json；不進版本庫，靠每週備份）
installer\               Inno Setup 腳本 ladder.iss＋繁中語言檔
release-notes\           每一版的更新說明 <版本>.json、發佈紀錄 released.tsv
dist\                    每版一個資料夾 <版本>\Android、Windows、更新簽章；發版工具只留最新 3 版，GitHub Releases 也只留最新 3 版（-Publish 時自動刪舊的連 tag）（不進版本庫）
google-services.json     Firebase 專案設定（不進版本庫；Android 建置時讀成 BuildConfig 預設）
oauth.json               Google OAuth 用戶端 ID 與桌面密鑰（不進版本庫；build-installer.ps1 把 projectId、apiKey、desktopClientId、desktopClientSecret 寫成安裝檔裡 exe 旁的 firebase.json）
PROGRESS.md              經過與接續交接
```

## 建置

```powershell
# Android（測試＋release APK；release 用 signing\ 的金鑰，沒有就退到 debug 金鑰）
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"; $env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
cd android; .\gradlew.bat :app:testDebugUnitTest :app:assembleRelease; .\gradlew.bat --stop
.\gradlew.bat recordRoborazziDebug            # 截圖輸出到 .impeccable\review\（手機 phone-*、手錶 watch-*）
.\gradlew.bat :wear:testDebugUnitTest :wear:assembleRelease   # 手錶；Tile 版面在 Robolectric 截不到，要實機看
# Windows
cd desktop; cargo test --workspace; cargo build --release   # target\release\ladder-gui.exe、ladder.exe
.\target\release\ladder-gui.exe --screenshot <png> --demo home|home-due|account|history|settings --theme light|dark --data-dir <暫存>
# 真資料（FinLab／富果金鑰由 tools\run_live.py 從 .env 載入成環境變數，不印值）
python -I -X utf8 tools\run_live.py gradle    # 或 cargo
```

### 發佈（自動更新）

```powershell
# 先把 desktop\Cargo.toml 的 [workspace.package] version 與 build.gradle.kts 的 versionName 改成同一個版本、versionCode +1，
# 寫 release-notes\<版本>.json（{"zh-TW": "…"}），兩邊測試跑綠，再：
powershell -ExecutionPolicy Bypass -File tools\publish-release.ps1 -Version 0.2.0 -Notes release-notes\0.2.0.json            # dry-run：只產 dist\0.2.0\ 四個檔並自驗，清掉第 4 舊以後的版本
powershell -ExecutionPolicy Bypass -File tools\publish-release.ps1 -Version 0.2.0 -Notes release-notes\0.2.0.json -Publish   # 真的發：要使用者同意
powershell -ExecutionPolicy Bypass -File tools\build-installer.ps1 [-Release]   # 只編 Windows 安裝檔（Inno Setup 6，只編譯不執行）
powershell -ExecutionPolicy Bypass -File tools\build-installer.ps1 -DryRun      # 只產 desktop\target\installer-stage\firebase.json、印鍵名
```

- `-Rehearse`：用已發佈的版本號也能跑整套建置與自驗，產出放 `dist\<版本>-rehearse\`、不清舊版、不能跟 `-Publish` 一起用；跑完自己刪掉那個資料夾。
- 手錶 APK `dist\<版本>\Wear\ladder-0050-wear-<版本>.apk` 跟著 Release 上傳（不進 `update.json`，手錶不會自動更新，用無線偵錯 `adb install` 裝）。發完新版就自己連手錶 `adb install -r` 換上，不先問（使用者 2026-11-30「下次你直接連手錶直接替換」）；`adb mdns services` 找埠，OpenVPN 搶路由時用 `tools/lan_relay.py`。連不上（手錶無線偵錯關著）才請使用者開無線偵錯、給 IP:連線埠。
- 四個檔：`Ladder0050-Setup-<版本>.exe`、`ladder-0050-<版本>.apk`、`update.json`、`update.sig`（規格在 `docs\同步與更新.md`〈自動更新〉，安裝檔在 `docs\安裝程式.md`）。
- 發行私鑰 `keys\update-signing.key`（不進版本庫，遺失＝已安裝的程式再也收不到更新、外流＝誰都能推程式，見 `keys\README.txt`）。
  公鑰內建在 `update.rs` 的 `PUBLIC_KEY` 與 `UpdateChecker.kt` 的 `UpdateKeys.PUBLIC_KEY_HEX`，Rust 測試會檢查兩邊一致。不要重跑 `ladder-admin keygen`（已存在會拒絕）。
- `ladder-admin`（`desktop\crates\ladder-admin`）只給發行者用，不進安裝檔：`keygen`／`pubkey`／`manifest`／`sign`／`verify`。
- **做完就自動發，不必問**（使用者 2026-11-30：「以後自動發佈 不用我講」）：一批改動測試全綠、dry-run 自驗過，就 commit、`git push`、`-Publish`，再 commit＋push `released.tsv`，回報時講發了哪一版。
  測試沒全綠、dry-run 自驗失敗、或改動做到一半，不發。腳本自動清到只剩最新 3 版照舊；其他刪 release、改 repo 設定、換簽章鑰匙仍要先問。
  腳本不加 `-Publish` 不碰 GitHub。發佈成功才寫 `release-notes\released.tsv`，之後的 versionCode 必須比它大。
- `-Release` 會用 `--remap-path-prefix` 拿掉 exe 裡的本機路徑並檢查（舊的 `target\release\ladder-gui.exe` 裡有 548 處 `%USERPROFILE%`），編到 `target\x86_64-pc-windows-msvc\release`。
- `docs\vectors\update_sample.json`／`.sig` 是 0.1.0 dry-run 的產物，兩個平台的測試用它確認「ladder-admin 簽的用內建公鑰驗得過」。換鑰匙時要一起重產。

## 坑

- 中文路徑下 JVM 測試會全掛（argfile 被當 MS950 讀），build 目錄一律導到 `~\.ladder-build\`（`build.gradle.kts` 已做）；測試資源用 classpath 掛 `docs\vectors`，不用 `user.dir`。
- FinLab token 是 64 字元＋方案後綴（`#vip_m`），送出只取前 64 字元。token 只能用、不能看：不印值、不寫進對話。
- `etl:adj_close` 的數值不是今天的價（含息往前還原，0050 2026-11-27 是 731 而非 92.4），顯示給人看之前一定要換成真實價位。
- Kotlin 字串 `$變數` 後面接中文要寫 `${變數}`；AGP 9 的 `hostTests[UNIT_TEST_TYPE]` 才會建 release 單元測試。
- Kotlin `object` 裡的函式跟 `kotlin.math` 同名（`floor`、`ceil`）時，裡面呼叫會解析成自己、無限遞迴（`Tick.kt` 2026-11-30 踩過）；用別名匯入。
- 手動拿 `ladder.exe` 的輸出當期望值前先 `cargo build -p ladder-cli`：`cargo test` 不會重編 `target\debug\ladder.exe`，舊 exe 給過時的數字（NextParityTest 2026-11-30 踩過）。
- 加碼價／減碼價顯示時對齊 ETF 檔位（`Tick`／`tick_floor`／`tick_ceil`），到價判斷用原始門檻；兩者等價是因為收盤價必在檔位上。
- 到價那天 `NextStep.afterDue` 是「照建議成交後」的下一步；首頁卡片、盤中距離、尾盤預警都用 `afterDue ?: step`。
- 會進安裝檔的 Rust 程式（ladder-gui、ladder-cli、ladder-core 的非測試碼）不要用 `env!("CARGO_MANIFEST_DIR")` 組路徑：字串原樣編進 exe，`--remap-path-prefix` 換不掉，`build-installer.ps1 -Release` 會擋下（`demo.rs` 2026-11-30 踩過，改成從 exe 往上找）。
- Windows 安裝版以一般權限執行（`[Run]` 的 `runasoriginaluser`），寫不進 `C:\Program Files\Ladder0050\`：程式要寫的檔一律放使用者的資料夾。自動更新原本照淨機 Sweep（它以系統管理員執行）下載到 `{app}\updates`，實機回「存取被拒」（0.2.13 改到 `下載\0050加減碼`）；從 Sweep 搬做法先對這一點。
- release 開 R8：serializer 類別會被改名，查 APK 時找序列化名稱字串（`app.ladder.BackupPayload`、`exportedAt`），不要找 `$$serializer`。
- 參考價預設是策略的（從模擬起始日回放的 `simulate().refPrice`），帳戶只決定股數；帳戶沒填時首頁是「今天進場」試算，不是 2008 起的模擬帳戶。理由在 `docs\畫面.md`〈訊號從 2008 起算，資金從今天起算〉。

## LOGO

唯一的原始檔是 `tools\make_logo.py`（持股環 69%＋環內三階，底色＝主色 #2F5FC9 漸層）。改了就跑它，再到 `desktop\` 跑 `cargo run -p ladder-gui --example make_icon` 產 Windows 的 `icon.ico`／`icon.png`。
Windows 側欄的小 LOGO（`ladder-gui\src\ui\mod.rs` 的 `logo()`）是手畫的同一造型，要跟著改。2026-11-30 起取代從 VPN快傳 沿用的圖示（使用者：「LOGO怎麼用VPN快傳的換一個吧」）。
