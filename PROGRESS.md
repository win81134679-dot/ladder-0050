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

## 接續交接

1. `cctodo attach "0050 加減碼 Android App"` 看板塊。
2. **進行中（背景 worker）**：Android 與 Windows 各一個，照 `docs\畫面.md`〈正本文字與一致性規則〉修畫面並重拍截圖。回報後：自己重跑兩邊全套測試（Android `:app:testDebugUnitTest`、Rust `cargo test --workspace`）、Read 幾張關鍵截圖（home-due、account、history、settings）、確認每處折行。
3. 畫面修完後：`tools\publish-release.ps1 -Version 0.1.0 -Notes release-notes\0.1.0.json`（dry-run）重產 dist → `tools\check_dist.py` 要過。
4. 等使用者：
   - 建公開 repo `win81134679-dot/ladder-0050`、推送、`-Publish` 發 v0.1.0（要使用者同意；推之前 `check_dist.py`＋掃原始碼有無本機路徑、金鑰）。
   - FinLab token 跑 live（`tools\run_live.py gradle|cargo`），跟 TV 面板同日對數字。
   - Firebase 主控台已開 Google 登入與 Firestore（2026-11-30）；Android 端已改成只用 Google 登入（Credential Manager），真機登入待使用者驗，再跟 Windows 版同帳號同步一次。
   - 實機：手機裝 APK 驗通知、下載資料夾備份、SAF 匯出入、更新安裝；Windows 手動裝一次安裝檔（`docs\安裝程式.md`〈驗收〉）。
5. 收尾：`closeout_check.py --mine <104 專案> --project <104 專案>`；git 還沒有任何 commit（commit 要使用者交代）。
6. Windows 版不發系統通知（入金提醒、到價只在手機）。
