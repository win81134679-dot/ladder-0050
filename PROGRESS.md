# PROGRESS

接續交接在最後一節。決策逐列在 `decisions.tsv`。

## 2026-11-29～30：定框、骨架、三層平行

- 使用者從 TradingView 的「加減碼」策略延伸：做 Android App（之後加 Windows Rust 版、Firebase 同步、GitHub 公開 repo 自動更新）。原話在 `CLAUDE.md` 開頭與 `decisions.tsv`。
- **FinLab 資料路徑定案**：`tools\finlab_probe.py` 量到三表 18～34 MB、ZSTD Arrow、1 個 batch；`tools\arrow_range.py` 證明 Range 只讀 0.6 MB 就取得 0050 欄且值跟 pyarrow 一致。這支 Python 是 Kotlin／Rust Feather 讀取器的對照組。
- 盤中現價另接富果（退路證交所 MIS），只做顯示與 13:15／13:20 尾盤預警。
- 引擎向量：`tools\gen_vectors.py` 從 `guard_lab.reference()` 產五份（預設 2008 起 33 次成交、期末 349,804、持股 68.7%）。
- Android：Gradle 骨架（沿用 VPN快傳）、`Model.kt`；`engine\`（5 向量＋6 行為測試綠）、`data\`（夾具測試綠；live 測試因 token 讀取被權限擋，等使用者用 `tools\run_live.py` 跑）。
- 進行中：Android 非畫面層（store／backup／sync／quote／work／update）、Rust `desktop\` 核心 crate、每月入金分配政策的 Python 實測（`年線抄底\contrib_lab.py`）。
- 使用者後來補的需求：入金不定期、金額不固定 → 真實帳戶逐筆手動記入金，App 當場算分配；`Contribution` 只用於模擬與提醒。

## 2026-11-30：兩平台功能完成、交叉驗證

- 使用者追加：入金不定期且金額會變、自己記每筆成交與均價、盤中提醒 13:15／13:20、Firebase 現在接、Windows 用 Rust、公開 GitHub repo 支援更新。
- 帳戶改成「期初＋成交簿＋入金出金」推導（`Ledger`，Python 對照 `tools\gen_ledger_vectors.py`）。
- 入金分配實測（`年線抄底\contrib_lab.py`）：四種分不出好壞，預設維持持股比例。
- Android：引擎、資料、store／backup／sync／quote／work／update、四頁畫面；146 個單元測試（1 個 FinLab live 略過）、release APK 已簽章 `dist\ladder-0050-0.1.0.apk`（5.3 MB）。
- Windows：ladder-core／cli／gui；106 個測試、release exe。
- 兩邊交叉：引擎向量 7 份、ledger 10 案逐筆一致；`NextParityTest` 用同一份行情比 Kotlin 與 Rust 的下一步一致；模擬帳戶 68.7%→82.2%／56.5% 跟 TV 面板 69%→82%／56% 一致。
- 抓到並修的：到價那天卡片用舊參考價（改成 `afterDue`）、價位沒對齊檔位（76.01→76.00）、深色模式持股環字看不見、復原刪除又被刪一次、套用雲端備份清掉這台 Firebase 設定。

## 2026-11-30 凌晨：跨平台驗證、審查、發佈工具

- 跨平台備份：`docs\vectors\backup_android.json`（Android 印出、所有欄位非預設）經 Windows import/export 成 `backup_via_windows.json`，只有 exportedAt 不同；兩邊各一個固定測試。
- 兩平台同一份行情同一帳戶的下一步一致（`NextParityTest`）。
- 績效年數改日曆天數÷365.25：模擬 2008 起年化 +10.8%、回撤 −32.1%；一直抱著 +13.5%、−52.4%，跟 TradingView 面板一字不差，兩邊各有測試釘住。
- 獨立審查（Opus，25 張截圖）後定了 `docs\畫面.md`〈正本文字與一致性規則〉：收付（含費）欄、下個交易日、入金其餘扣費、類型鎖買賣、成交價空白、週末提示、績效不像訊號、設定說明統一、外環方向色、折行。
- 發行工具：`desktop\crates\ladder-admin`、私鑰 `keys\update-signing.key`（不進版本庫）、公鑰內建兩平台（`a7cf1217…2369`）、`installer\ladder.iss`、`tools\build-installer.ps1`、`tools\publish-release.ps1`（預設 dry-run）、`tools\check_dist.py`（hash＋外洩檢查，結束碼 0＝過）。dry-run 產出的 dist 是**畫面修正之前**編的。

## 2026-11-30 清晨：畫面定稿、改 Google 登入、真資料、公開發佈

- 畫面照〈正本文字與一致性規則〉兩平台修完：下個交易日照日曆算（正本原寫「週一 12-01」是錯的，12-01 是週二）、還沒到價的卡片不寫日期、畫面用「收盤 76.00 以下／101.35 以上」、盤中拆兩行。
- 使用者「如果改成全Google登入呢？」選「全改 Google，發佈前做好」：Email／密碼整個拿掉。主控台（Chrome 代操作）：Google 供應商開、Email/密碼停用、Firestore asia-east1＋每人只讀寫自己的規則、release SHA-1、桌面 OAuth 用戶端。用戶端 ID 與桌面密鑰在 `oauth.json`（不進 git）。做法在 `docs\同步與更新.md`〈Firebase 同步〉。
  - Android：Credential Manager 拿 ID token → `accounts:signInWithIdp`；本機只存 refreshToken。
  - Windows：瀏覽器＋127.0.0.1 回傳＋PKCE → access_token → signInWithIdp；refreshToken 用 DPAPI 存 `%APPDATA%\ladder-0050\firebase-session.bin`，GUI 與 CLI 共用。
- FinLab 真資料（`tools\run_live.py cargo`）：0050 到 2026-11-27 收盤 92.40、三表各讀約 0.87 MB；模擬 68.7%、加碼 76.00／減碼 101.35、年化 +10.8%／回撤 −32.1%，跟 TradingView 一字不差。
- 公開前外洩審查：腳本裡寫死的 .env 路徑移到 `tools\env_files.local.txt`（不進 git）、`check_dist.py` 執行時才算本機字串；掃描剩下的 email 都是測試假值與 Inno Setup 翻譯檔作者。
- 公開 repo https://github.com/win81134679-dot/ladder-0050 （commit 身分用 GitHub noreply），發佈 v0.1.0。

## 2026-11-30 早上：今天進場、策略參考價、新 LOGO，發佈 0.2.0

- 使用者「我現在才要入場資金應該是要設在今天 訊號從2008開始就從2008開始但初始資金是今天」「預設要用策略算的點位還是我記錄的持倉點位幫我想好」。定案寫在 `docs\畫面.md`〈訊號從 2008 起算，資金從今天起算〉：
  - 參考價預設＝策略的（2008 起回放，今天到價時取今天訊號之前那個；Android `SimResult.refEntering`、Rust 回放到昨天），帳戶只決定股數；「我的成交價」留成選項。
  - 帳戶沒填時首頁是「今天進場」試算（`EntryPlan`）：投入資金 × 策略現在持股 %（68.66%），進場卡按「我照這個進場了」設期初並開入金買進表單。
  - 兩平台同一份向量逐項一致：92.40 價位下投入 5 萬＝371 股、費 48、預備金 15,671.60；加碼 76.00 買 103 股、減碼 101.35 賣 74 股。
- 新 LOGO（持股環 69%＋三階），原始檔 `tools\make_logo.py`，Android 啟動／通知圖示、Windows exe 圖示與側欄同一造型，取代 VPN快傳 的圖示。
- CLI `next` 的「明天不用動作」已改成下個交易日說法。
- 測試：Rust `cargo test --workspace` 全過；Android Debug 205／Release 153 個 0 失敗、assembleRelease 成功。已發佈 v0.2.0（versionCode 2，GitHub Release 四個附檔；舊 0.1.0 的 CLI 查得到新版、簽章驗過）。dist 改成每版一個資料夾，發版工具只留最新 3 版；本機 0.1.0 檔已清。手機上裝的還是 0.1.0。

## 2026-11-30 上午：同步從沒成功過的根因、多裝置自動同步、金鑰同步，發佈 0.2.1

- 使用者實機（Windows）：「Firebase 回的資料看不懂：沒有payload」。根因：文件路徑 `users/<uid>/state` 是奇數段＝集合，GET 回空清單、寫入被拒；兩平台從來沒同步成功，假伺服器沒照真規則才沒抓到。改成 `users/<uid>/ladder/state`，兩邊的假 Firestore 改照真規則（舊路徑時 Rust 10 個、Android 27 個測試紅）。
- 使用者「可不可以自動同步 我有多部手機跟電腦」「還有要支援TOKEN自動同步」：規格在 `docs\同步與更新.md`〈多裝置自動同步〉。每台記 syncBase（雲端文件 updateTime）與 dirty，決策表＋Firestore 前提條件（被搶先就重跑，最多 3 次）；兩邊都改過不自動決定、畫面顯示「選一份」。觸發：登入後、回到前景（滿 1 分鐘）、每 5 分鐘、改動後 5 秒、Android 每日背景更新前。上傳一律帶 FinLab token 與富果金鑰，雲端空的不清本機的。
- 測試：Rust `cargo test --workspace` 全過；Android Debug 240／Release 183 個 0 失敗、assembleRelease 成功。**還沒跟真的 Firestore 跑過**（只有使用者帳號登得進去），要發版後實機驗。

## 2026-11-30 上午：金鑰同步修正，發佈 0.2.2

- 使用者「API還不是不會同步」。實機證據（這台只看同步紀錄與金鑰長度）：同步本身通了（電腦 08:40 套用手機 08:38 那份、之後每 5 分鐘檢查），但雲端那份沒有金鑰。
- 根因：先貼金鑰才登入的裝置第一輪是「套用雲端」，雲端沒金鑰時保留本機的，卻沒標成要上傳，金鑰永遠傳不上去。修法：套用時保留了本機金鑰就標 dirty，同一輪接著上傳（Rust `sync::keeps_local_secrets`、Android `Store.keepsLocalSecrets`），兩邊加測試。
- 使用者「發0.2.2 現在開始保留3個版本」：`publish-release.ps1 -Publish` 發完把 GitHub 第 4 舊以後的 release 連 tag 刪掉；本機 dist 照舊只留 3 版。

## 2026-11-30 上午：進場按鈕可取消、清除期初、盤中即時持倉，發佈 0.2.3

- 使用者「我按到我已買進了 重新顯示那個訊息」：進場卡按鈕改成只開記成交表單，送出成交才一起存期初（Android Store.recordEntry、Windows save_trade_with_opening）；兩平台期初表單都有「清除期初」，有成交時先問。
- 使用者「持倉應該要用即時行情去做即時更新」「並進0.2.3」：首頁持股環與帳戶頁持倉卡盤中用盤中成交價（Android engine/Valuation.kt、Windows valuation.rs），小字「依盤中 91.80（富果 13:12）」／「依 11-27 收盤」；加減碼價、到價、建議股數、進場試算、歷史照收盤。前景盤中每 60 秒抓一次（Android repeatOnLifecycle(RESUMED)、Windows schedule::quote_wait）。最佳買價與昨收不算盤中成交。
- 測試：Rust 全過；Android Debug 263／Release 194 個 0 失敗。

## 2026-11-30 上午：手錶版（Wear OS）

- 使用者「做android手錶版本」。規格 `docs/手錶.md`，做法沿用持股看板：手機算、經 Data Layer 推 `WatchSummary`，手錶只顯示（App、Tile、錶面小格），不連網、不登入。
- 新模組 `:watchlink`（共用型別）、`:wear`（同 applicationId app.ladder、同一把簽章，實測兩支 APK 憑證相同）。盤中有手錶時手機背景每 15 分鐘推一次。
- 測試：:app Debug 278／Release 209、:wear 15，0 失敗；手錶截圖 15 張（watch-*.png，看過、沒被圓角切掉）。Tile 版面、真的 Data Layer、錶面小格還沒實機跑過。
- 發版工具一起編手錶 APK（`dist/<版本>/Wear/`、Release 第 5 個附檔、check_dist 也掃），加 `-Rehearse`。手錶這版不自動更新，用無線偵錯 adb install。
- 使用者「以後自動發佈 不用我講」：發 0.2.4（含手錶 APK），GitHub 自動清掉 0.2.1。規則寫進 CLAUDE.md〈發佈〉。
- 使用者「手錶跟手機連線 不獨自連線 主要是耗電問題」：本來就沒連網（standalone=false、沒 INTERNET）；再把 Tile 自己重拉從全天每 15 分鐘改成只有盤中，其他時間只在交易日 09:30、18:00 醒來（`tileRefreshAfter`，:wear 16 個測試）。發 0.2.5。
- 使用者 2026-11-30「過了13:30收盤後會跳到上個交易日的價格…FinLab要過19:00才會更新資料 在這之前要用富果的收盤價」：兩平台的「今天的價」改成工作日 09:00 起到 FinLab 出今天那根為止都用（`IntradayQuote.isToday`／`schedule::quote_window`），成交時間 ≥13:30 的寫「依今天收盤」；收盤後只問一次（Android 13:35 後、Windows 13:32 後）；手錶加 13:40 格點、每日更新那次補問、`Live.closing`、CLOSE_EXPECTED 18:00→21:00；每日更新預設 17:00→19:30（已存的設定不動）。0.2.5 已發，所以發 0.2.6。
- 2026-11-30 晚手錶 0.2.6 經 `tools\lan_relay.py`（OpenVPN 搶路由）裝上，Data Layer 收到手機那份。使用者「手錶應該要顯示目前的總損益」：`Position.invested()／totalPnl()`（兩平台，對 ledger 向量驗「本金＝期初＋淨入金」不變量），手機帳戶頁與電腦持倉卡加「總損益」，`Holdings.pnl／pnlText` 推到手錶 App 與 Tile。發 0.2.7。
- 同晚使用者「手錶請直接顯示 目前的未損益 不用寫百分比%」：手錶那行改成「未實現損益 +1.2 萬」（`Texts.unrealizedShort`，`Holdings.pnl` 改放未實現損益），手機帳戶頁與電腦不動。發 0.2.8。
- 使用者「還不是顯示71% 直接顯示+-？%爲實現損益」：手錶環中央、Tile 中央、錶面小格改成未實現損益占成本 ±%（`Holdings.pnlPctText`），持股 % 移到環下小字。發 0.2.9。
- 使用者「未實現損益 跟 持股71%對調」：中央、Tile 中央、小格換回持股 %，環下與 Tile 那行改成「未實現損益 +6.9%」。只改手錶，手機送的資料不變。發 0.2.10。
- 使用者「不是啦 我是說字對調 圓圈不動 圓圈是+-?% 未實現損益」：0.2.10 理解錯。環弧線照舊是持股，中央大字是未實現損益 ±%，環下「持股 69%」，App 拿掉金額那行；Tile、小格同。發 0.2.11。
- 使用者「持股 71% 上方要寫未實現損益XXXX原」：`pnlText` 改成完整金額「未實現損益 +6,858 元」，手錶 App 與 Tile 放在「持股 69%」上面。發 0.2.12。

## 2026-12-01：電腦版自動更新「存取被拒」，發佈 0.2.13

- 使用者「電腦版下載存取被拒 查查怎麼了」。這是自動更新第一次在真機上跑（裝的是 0.2.6，最新 0.2.12）。
- 根因：安裝版以一般權限執行（`[Run]` 的 `runasoriginaluser`），更新安裝檔卻要下載到 `C:\Program Files\Ladder0050\updates\`（ACL：Users 只有讀取與執行）。
  做法是照淨機 Sweep 搬的，Sweep 以系統管理員執行所以沒事。重現：經 `update::download` 對那個資料夾得到 `Io("存取被拒。 (os error 5)")`。
- 修法：下載到使用者的 `下載\0050加減碼\`（`update::download_dir`／`download_dir_for`）；清舊安裝檔只刪 `Ladder0050-Setup-*`；
  有新版時「到下載頁」一律顯示、Io 錯誤訊息寫明退路。兩個新回歸測試（先紅後綠），`cargo test --workspace` 全過。
- 不放 AppData／Temp 是顧慮這台 Bitdefender 對「執行剛落地在那裡的 exe」的行為偵測；放「下載」會不會被擋**沒驗過**。
- **還沒在真機驗的**：叫起安裝檔 → UAC → 靜默安裝 → 程式自己開回來（以前被下載失敗擋在前面，從沒走到）。0.2.12 以前的安裝版自己更新不了，
  使用者這次手動裝 0.2.13；下一版發佈時請他按「下載並安裝」驗這段。有新版時設定頁的兩顆按鈕沒有 demo 可截圖，沒目視過。
- 測試：Rust 204 個、Android Debug 282／Release 212、手錶 16，0 失敗；dry-run 與 `check_dist.py` 過。已發佈 v0.2.13（versionCode 15，`-Publish -SkipBuild`：
  上傳的就是 dry-run 編的那份，GitHub 的 digest 與本機安裝檔 SHA-256 相同；從 GitHub 抓回 `update.json`／`.sig` 用內建公鑰驗過）。GitHub 自動清掉 v0.2.10。
- 手錶沒換成 0.2.13：`adb mdns services` 找不到（無線偵錯沒開）。這版手錶程式沒變、只有版號，不急。

## 接續交接

1. `cctodo attach "0050 加減碼 Android App"` 看板塊。
2. 等使用者實機試用（還沒有人在真機上跑過）：
   - 手機：裝 `ladder-0050-0.1.0.apk`，用 Google 登入（驗 SHA-1 與 Web 用戶端對）、到價與尾盤通知、下載資料夾備份、匯出入。
   - Windows：跑 `Ladder0050-Setup-0.1.0.exe`，用 Google 登入（開瀏覽器、127.0.0.1 回傳；注意 Bitdefender 有沒有擋）、立即同步，確認跟手機讀到同一份。
   - 兩邊都要在 App 裡填 FinLab token（或從備份匯入）。
3. 下一版要改版號時：兩平台版本號一起改 → `tools\publish-release.ps1 -Version x.y.z -Notes release-notes\x.y.z.json`（dry-run）→ `check_dist.py` 過 → 加 `-Publish`；測試全綠、dry-run 過就自動發，不必問（2026-11-30 起）。
4. 已知小事：Android `USER_NOT_FOUND` 也當 refresh 失效處理（Firebase 文件有列）；沒加 nonce。
5. Windows 版不發系統通知（入金提醒、到價只在手機）。
