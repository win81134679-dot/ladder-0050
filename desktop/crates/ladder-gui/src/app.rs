//! 程式狀態：一份 `BackupPayload`（設定＋規則＋期初＋成交簿＋入金出金，就是備份檔的形狀）、行情、由它們推導出來的數字，
//! 以及背景工作（FinLab、盤中現價、Firebase、更新檢查）。畫面只讀 `App` 與呼叫這裡的動作。

use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use chrono::{NaiveDate, NaiveDateTime, Utc};
use eframe::egui;
use ladder_core::engine;
use ladder_core::finlab::{self, MarketReport, Signed};
use ladder_core::ledger::{self, LedgerError, Position};
use ladder_core::model::{Account, BackupPayload, Bar, NextStep, Opening, PendingBuy, RefMode, TradeKind};
use ladder_core::quote::{self, Quote};
use ladder_core::oauth::{self, GoogleClient};
use ladder_core::sync::{self, BundledFirebase, Session, SyncError};
use ladder_core::update::{self, Available};
use ladder_core::{backup, model};

use crate::args::{Args, Demo, Page};
use crate::autosync::{self, Auto};
use crate::errors;
use crate::forms::{CashForm, OpeningForm, TradeForm};
use crate::history::{self, Series};
use crate::schedule;
use crate::store::{GuiState, Paths};
use crate::task::{self, Poll, Task};
use crate::valuation::{self, Valuation};

pub static EXIT_CODE: std::sync::atomic::AtomicI32 = std::sync::atomic::AtomicI32::new(0);

pub const SYMBOL: &str = "0050";

/// 參考價從哪來：首頁「距上次訊號 +9.4%（上次訊號 84.45，11-20 加碼）」；「我的成交價」模式是「距上次成交 …（上次 84.45，…）」。
#[derive(Debug, Clone, PartialEq)]
pub struct RefInfo {
    /// 「距上次訊號」或「距上次成交」。
    pub heading: &'static str,
    pub price: f64,
    pub date: Option<NaiveDate>,
    pub label: &'static str,
}

/// 由狀態與行情推導出來的數字；狀態一改就整份重算。
#[derive(Default)]
pub struct Derived {
    /// 帳戶有填（期初、成交、入出金任一）才有。
    pub position: Option<Result<Position, LedgerError>>,
    pub next: Option<Result<NextStep, String>>,
    pub ref_info: Option<RefInfo>,
    pub sim: Option<Result<Series, String>>,
    pub mine: Option<Result<Series, String>>,
}

pub enum Dialog {
    Trade(TradeForm),
    Cash(CashForm),
    Opening(OpeningForm),
    Import { from: PathBuf, payload: Box<BackupPayload> },
    /// 這台跟雲端都改過：要用哪一份。
    SyncConflict(Box<sync::Remote>),
}

pub struct Toast {
    pub text: String,
    pub until: Instant,
    pub undo: Option<Undo>,
}

pub enum Undo {
    Trade(usize, model::Trade),
    CashMove(usize, model::CashMove),
}

#[derive(Clone)]
enum SyncOp {
    /// 「用 Google 登入」：開瀏覽器登入，存下 refreshToken，接著跑一輪。
    SignIn,
    /// 一輪同步（決策表）。`auto`＝自動觸發的（失敗時狀態列寫「會再試」）。
    Round { auto: bool },
    /// 「從雲端還原」：不管 dirty，雲端那份直接套用。
    Restore,
    /// 衝突時選「用這台的」：只在雲端還是 `over` 那一版時蓋掉。
    Overwrite { over: String },
}

enum SyncDone {
    Uploaded { base: String },
    Nothing { base: String },
    Apply(Box<sync::Remote>),
    Conflict(Box<sync::Remote>),
    /// 還原時雲端沒有文件。
    NoCloudDoc,
}

/// 背景同步做完回來的：剛用 Google 登入成功時帶 email（之後的同步失敗也算已登入）。
struct SyncOutcome {
    email: Option<String>,
    result: Result<SyncDone, String>,
    op: SyncOp,
    /// 開工時的修改序號；做完時序號變了，代表途中使用者又改了東西。
    seq: u64,
}

/// 背景執行緒需要的全部東西（不借 `App`）。
struct SyncJob {
    op: SyncOp,
    cfg: sync::FirebaseConfig,
    client: Option<GoogleClient>,
    token_file: PathBuf,
    local: BackupPayload,
    base: Option<String>,
    dirty: bool,
    cancel: Arc<AtomicBool>,
}

fn run_sync(job: &SyncJob, email: &mut Option<String>) -> Result<SyncDone, String> {
    let ep = sync::Endpoints::default();
    let err = |e: SyncError| errors::sync(&e);
    let session: Session = match job.op {
        SyncOp::SignIn => {
            let client = job.client.as_ref().ok_or(errors::NO_GOOGLE_CLIENT)?;
            let cancel = job.cancel.clone();
            let signed = sync::google_sign_in(&ep, &job.cfg, client, &|| cancel.load(Ordering::Relaxed), &oauth::open_in_browser).map_err(err)?;
            sync::secret::save_refresh_token(&job.token_file, &signed.session.refresh_token).map_err(err)?;
            *email = Some(signed.email);
            signed.session
        }
        _ => sync::resume(&ep, &job.cfg, &job.token_file).map_err(err)?,
    };
    match &job.op {
        SyncOp::SignIn | SyncOp::Round { .. } => {
            let r = sync::round(&ep, &job.cfg, &session, &job.local, job.base.as_deref(), job.dirty, Utc::now()).map_err(err)?;
            Ok(match r {
                sync::Round::Nothing { base } => SyncDone::Nothing { base },
                sync::Round::Uploaded { base } => SyncDone::Uploaded { base },
                sync::Round::Applied(r) => SyncDone::Apply(Box::new(r)),
                sync::Round::Conflict(r) => SyncDone::Conflict(Box::new(r)),
            })
        }
        SyncOp::Restore => Ok(match sync::pull(&ep, &job.cfg, &session).map_err(err)? {
            None => SyncDone::NoCloudDoc,
            Some(r) => SyncDone::Apply(Box::new(r)),
        }),
        SyncOp::Overwrite { over } => {
            let pre = sync::Precondition::UpdateTime(over.clone());
            let base = sync::push(&ep, &job.cfg, &session, &job.local, Utc::now(), &pre).map_err(err)?;
            Ok(SyncDone::Uploaded { base })
        }
    }
}

enum UpdateDone {
    Checked(Box<Result<Available, String>>),
    Installing,
    Failed(String),
}

pub struct Screenshot {
    pub path: PathBuf,
    pub at: Instant,
    pub requested: bool,
    pub done: Arc<AtomicBool>,
}

pub struct App {
    pub ctx: egui::Context,
    pub paths: Paths,
    pub demo: Option<Demo>,
    /// 示範用的固定時間（台北）；平常是 `None`＝現在。
    clock: Option<NaiveDateTime>,
    pub st: BackupPayload,
    pub gui: GuiState,
    pub bars: Vec<Bar>,
    pub fetched_at: String,
    pub d: Derived,
    pub page: Page,
    pub dialog: Option<Dialog>,
    pub toast: Option<Toast>,
    dirty_since: Option<Instant>,
    pub save_error: Option<String>,

    fetch: Option<Task<(), Result<MarketReport, String>>>,
    pub fetch_error: Option<String>,
    pub fetch_note: Option<String>,
    pub quote: Option<Quote>,
    quote_task: Option<Task<(), Result<Quote, String>>>,
    quote_asked: Option<NaiveDateTime>,
    quote_manual: Option<Instant>,
    pub quote_error: Option<String>,
    finlab_test: Option<Task<(), Result<Signed, String>>>,
    pub finlab_test_msg: Option<(bool, String)>,
    sync_task: Option<Task<(), SyncOutcome>>,
    sync_cancel: Arc<AtomicBool>,
    pub sync_state: sync::SyncState,
    edit_seq: u64,
    auto: Auto,
    /// 兩邊都改過、等使用者選一份（不在背景跳對話框）。
    pub sync_conflict: Option<Box<sync::Remote>>,
    pub sync_msg: Option<(bool, String)>,
    /// exe 旁的 `firebase.json`（啟動時讀一次；示範模式用假的）。
    pub bundled: Option<BundledFirebase>,
    /// 這台存著 refreshToken（用 Google 登入過、還沒登出或失效）。
    pub signed_in: bool,
    /// 正在等瀏覽器那邊完成 Google 登入。
    pub signing_in: bool,
    update_task: Option<Task<(u64, u64), UpdateDone>>,
    pub update: Option<Result<Available, String>>,
    pub update_msg: Option<String>,
    pub history_mine: bool,
    pub expanded_row: Option<usize>,
    pub screenshot: Option<Screenshot>,
    pub scroll: Option<f32>,
    quitting: bool,
}

/// 匯入或套用雲端那份時留下這台自己的金鑰與登入帳號（規則在 `sync::keep_local_secrets`）。
pub fn merge_token(incoming: BackupPayload, local: &BackupPayload) -> BackupPayload {
    sync::keep_local_secrets(incoming, local)
}

pub fn has_ledger(st: &BackupPayload) -> bool {
    st.opening.shares > 0.0 || st.opening.cash > 0.0 || !st.trades.is_empty() || !st.cash_moves.is_empty()
}

fn ref_info(st: &BackupPayload, next: &NextStep, pos: Option<&Position>, sim: Option<&Series>) -> Option<RefInfo> {
    if next.uses_account && st.rules.ref_mode == RefMode::MyFillPrice {
        let pos = pos?;
        let from_trade = st
            .trades
            .iter()
            .rev()
            .find(|t| matches!(t.kind, TradeKind::Add | TradeKind::Cut | TradeKind::Derisk | TradeKind::Restore) && Some(t.signal_date.unwrap_or(t.date)) == pos.ref_date);
        let label = match from_trade.map(|t| t.kind) {
            Some(TradeKind::Add) => "加碼",
            Some(TradeKind::Cut) => "減碼",
            Some(TradeKind::Derisk) => "保護賣出",
            Some(TradeKind::Restore) => "保護買回",
            _ if pos.ref_date == st.opening.date => "期初",
            _ => "自己決定",
        };
        return Some(RefInfo { heading: "距上次成交", price: next.ref_price, date: pos.ref_date, label });
    }
    let last = sim?.rows.iter().rev().find(|r| r.signal_close.is_some() && r.label != "入金買進")?;
    Some(RefInfo { heading: "距上次訊號", price: last.signal_close?, date: Some(last.date), label: last.label })
}

impl App {
    pub fn new(ctx: egui::Context, args: &Args) -> Result<App, String> {
        let paths = Paths::new(args.data_dir.as_deref());
        let (st, gui, bars, fetched_at, clock, quote) = match args.demo {
            Some(which) => {
                let demo = crate::demo::load(which)?;
                (demo.payload, demo.gui, demo.bars, demo.fetched_at, Some(demo.clock), Some(demo.quote))
            }
            None => {
                let st = backup::load_state(&paths.state).map_err(|e| format!("{e}\n\n設定檔：{}", paths.state.display()))?;
                let (bars, fetched_at) = match finlab::load_bars(&paths.market) {
                    Ok(c) => (c.bars, c.fetched_at),
                    Err(_) => (Vec::new(), String::new()),
                };
                (st, GuiState::load(&paths.gui_state), bars, fetched_at, None, None)
            }
        };
        let (bundled, signed_in) = match args.demo {
            Some(which) => (Some(crate::demo::bundled_firebase()), which == Demo::SettingsSignedIn),
            None => {
                let _ = sync::secret::drop_legacy_password(&paths.app_dir);
                (BundledFirebase::load_beside_exe(), paths.firebase_session.exists())
            }
        };
        let sync_state = match args.demo {
            Some(which) => crate::demo::sync_state(which),
            None => sync::SyncState::load(&paths.sync_state),
        };
        let mut app = App {
            ctx,
            paths,
            demo: args.demo,
            clock,
            st,
            gui,
            bars,
            fetched_at,
            d: Derived::default(),
            page: args.demo.map(Demo::page).unwrap_or_default(),
            dialog: None,
            toast: None,
            dirty_since: None,
            save_error: None,
            fetch: None,
            fetch_error: None,
            fetch_note: None,
            quote,
            quote_task: None,
            quote_asked: None,
            quote_manual: None,
            quote_error: None,
            finlab_test: None,
            finlab_test_msg: None,
            sync_task: None,
            sync_cancel: Arc::new(AtomicBool::new(false)),
            sync_state,
            edit_seq: 0,
            auto: Auto::default(),
            sync_conflict: None,
            sync_msg: None,
            bundled,
            signed_in,
            signing_in: false,
            update_task: None,
            update: None,
            update_msg: None,
            history_mine: false,
            expanded_row: None,
            screenshot: args.screenshot.clone().map(|path| Screenshot {
                path,
                at: Instant::now() + Duration::from_millis(1500),
                requested: false,
                done: Arc::new(AtomicBool::new(false)),
            }),
            scroll: args.scroll,
            quitting: false,
        };
        app.recompute();
        match app.demo {
            None => app.start_up(),
            Some(Demo::Trade) => {
                let close = app.bars.last().map(|b| b.raw_close);
                let mut f = TradeForm::new(TradeKind::Add, app.now().date(), Some(721.0), close);
                f.refresh_estimates(&app.st.rules, &app.bars);
                app.dialog = Some(Dialog::Trade(f));
            }
            Some(Demo::TradeFilled) => {
                let close = app.bars.last().map(|b| b.raw_close);
                let saturday = crate::forms::parse_date("2026-11-28").expect("寫死的日期");
                let mut f = TradeForm::new(TradeKind::Add, saturday, Some(721.0), close);
                f.price = "76.00".into();
                f.refresh_estimates(&app.st.rules, &app.bars);
                app.dialog = Some(Dialog::Trade(f));
            }
            Some(Demo::Cash) => {
                let mut f = CashForm::new(app.now().date());
                f.amount = "20000".into();
                app.dialog = Some(Dialog::Cash(f));
            }
            Some(_) => {}
        }
        Ok(app)
    }

    pub fn online(&self) -> bool {
        self.demo.is_none()
    }

    /// 台北時間。
    pub fn now(&self) -> NaiveDateTime {
        self.clock.unwrap_or_else(|| schedule::now().naive_local())
    }

    fn start_up(&mut self) {
        let us = update::State::load(&self.paths.update_state);
        if self.st.settings.auto_check_update && us.due(Utc::now()) {
            self.check_update();
        }
        if self.bars.is_empty() && !self.st.settings.finlab_token.trim().is_empty() {
            self.refresh();
        }
    }

    pub fn recompute(&mut self) {
        let st = &self.st;
        let position = has_ledger(st).then(|| ledger::position(&st.opening, &st.trades, &st.cash_moves, &st.rules, &self.bars));
        if self.bars.is_empty() {
            self.d = Derived { position, ..Derived::default() };
            return;
        }
        let account = match &position {
            Some(Ok(p)) => p.account(),
            _ => Account::default(),
        };
        let next = engine::next_step(&self.bars, &st.rules, &st.sim, &account).map_err(|e| e.to_string());
        let sim = history::simulated(&self.bars, &st.rules, &st.sim).map_err(|e| e.to_string());
        let mine = history::mine(&self.bars, st).map(|r| r.map_err(|e| e.to_string()));
        let ref_info = next.as_ref().ok().and_then(|n| ref_info(st, n, position.as_ref().and_then(|p| p.as_ref().ok()), sim.as_ref().ok()));
        self.d = Derived { position, next: Some(next), ref_info, sim: Some(sim), mine };
    }

    /// 使用者改了會進備份的內容：蓋上修改時間、重算、稍後寫檔（連續拖動數字時不每一格都寫），
    /// 並記成「上次同步之後改過」、5 秒後自動同步一輪。
    pub fn changed(&mut self) {
        self.sync_state.mark_dirty();
        self.edit_seq += 1;
        self.auto.note_edit(Instant::now());
        self.touch();
    }

    /// 不算使用者改內容的寫入（登出清掉 email）：存檔，但不影響同步。
    fn touch(&mut self) {
        self.st.exported_at = backup::now_iso();
        self.recompute();
        self.dirty_since = Some(Instant::now());
    }

    fn save_sync_state(&mut self) {
        if !self.online() {
            return;
        }
        if let Err(e) = self.sync_state.save(&self.paths.sync_state) {
            self.save_error = Some(e.to_string());
        }
    }

    fn save_now(&mut self) {
        self.dirty_since = None;
        self.save_sync_state();
        let r = backup::save(&self.paths.state, &self.st).and_then(|_| {
            if self.st.settings.auto_backup {
                backup::save(&self.paths.backup, &backup::for_export(&self.st, &self.st.exported_at))
            } else {
                Ok(())
            }
        });
        self.save_error = r.err().map(|e| e.to_string());
    }

    fn save_gui(&mut self) {
        if let Err(e) = self.gui.save(&self.paths.gui_state) {
            self.save_error = Some(e.to_string());
        }
    }

    pub fn toast(&mut self, text: impl Into<String>, undo: Option<Undo>) {
        self.toast = Some(Toast { text: text.into(), until: Instant::now() + Duration::from_secs(6), undo });
    }

    pub fn on_exit(&mut self) {
        if self.dirty_since.is_some() {
            self.save_now();
        }
    }

    // ---- FinLab ----

    pub fn fetching(&self) -> bool {
        self.fetch.is_some()
    }

    pub fn refresh(&mut self) {
        if self.fetch.is_some() || !self.online() {
            return;
        }
        let Some(token) = finlab::Token::parse(&self.st.settings.finlab_token) else {
            self.fetch_error = Some("還沒填 FinLab token：到設定〈資料〉貼上".into());
            return;
        };
        self.gui.fetch_log.record(self.now());
        self.save_gui();
        self.fetch_error = None;
        let cache = self.paths.market.clone();
        self.fetch = Some(task::spawn(&self.ctx, move |_| {
            let rep = finlab::fetch_market(finlab::SIGNER, &token, SYMBOL).map_err(|e| errors::finlab(&e))?;
            finlab::save_cache(&cache, SYMBOL, &rep.bars).map_err(|e| format!("存行情快取失敗：{e}"))?;
            Ok(rep)
        }));
        self.ask_quote(true);
    }

    pub fn clear_cache_and_refetch(&mut self) {
        if !self.online() {
            return;
        }
        if let Err(e) = std::fs::remove_file(&self.paths.market)
            && e.kind() != std::io::ErrorKind::NotFound
        {
            self.fetch_error = Some(format!("清不掉行情快取：{e}"));
            return;
        }
        self.bars.clear();
        self.fetched_at.clear();
        self.recompute();
        self.refresh();
    }

    pub fn test_finlab(&mut self) {
        if self.finlab_test.is_some() || !self.online() {
            return;
        }
        let Some(token) = finlab::Token::parse(&self.st.settings.finlab_token) else {
            self.finlab_test_msg = Some((false, "先貼上 token".into()));
            return;
        };
        self.finlab_test_msg = None;
        self.finlab_test =
            Some(task::spawn(&self.ctx, move |_| finlab::sign(finlab::SIGNER, &token, finlab::BLOB_ADJ_CLOSE).map_err(|e| errors::finlab(&e))));
    }

    pub fn testing_finlab(&self) -> bool {
        self.finlab_test.is_some()
    }

    // ---- 盤中現價 ----

    pub fn quoting(&self) -> bool {
        self.quote_task.is_some()
    }

    /// 「現在的部位」用的價（盤中價或最新收盤）；沒有行情時是 `None`。
    pub fn valuation(&self) -> Option<Valuation> {
        self.bars.last().map(|b| valuation::valuation_price(self.quote.as_ref(), b, self.now()))
    }

    /// 收盤後不用再問：FinLab 已經有今天那根，或今天收盤後（13:32 以後）已經問到價（假日問到的是上個交易日，也算）。
    pub fn closing_done(&self) -> bool {
        let now = self.now();
        if self.bars.last().is_some_and(|b| b.date >= now.date()) {
            return true;
        }
        let after = now.date().and_time(chrono::NaiveTime::from_hms_opt(schedule::AFTER_CLOSE.0, schedule::AFTER_CLOSE.1, 0).unwrap_or_default());
        self.quote.is_some() && self.quote_error.is_none() && self.quote_task.is_none() && self.quote_asked.is_some_and(|a| a >= after)
    }

    /// `manual`：使用者按了更新；至少隔一分鐘，免得連點打爆對方。
    pub fn ask_quote(&mut self, manual: bool) {
        let now = self.now();
        if self.quote_task.is_some() || !self.online() || !schedule::quote_window(now) || (!schedule::in_session(now) && self.closing_done()) {
            return;
        }
        if manual && self.quote_manual.is_some_and(|t| t.elapsed().as_secs() < schedule::MANUAL_QUOTE_GAP_SECS as u64) {
            return;
        }
        if manual {
            self.quote_manual = Some(Instant::now());
        }
        self.quote_asked = Some(self.now());
        let key = self.st.settings.fugle_api_key.clone();
        self.quote_task = Some(task::spawn(&self.ctx, move |_| {
            quote::fetch(&quote::Endpoints::default(), &key, SYMBOL).map_err(|e| errors::quote(&e))
        }));
    }

    // ---- Firebase ----

    pub fn syncing(&self) -> bool {
        self.sync_task.is_some()
    }

    /// 這一版有沒有設定 Google 登入（exe 旁的 firebase.json 帶了桌面 OAuth 用戶端）。
    pub fn google_client(&self) -> Option<GoogleClient> {
        self.bundled.as_ref().and_then(BundledFirebase::google_client)
    }

    pub fn sign_in(&mut self) {
        self.start_sync(SyncOp::SignIn);
    }

    pub fn cancel_sign_in(&mut self) {
        self.sync_cancel.store(true, Ordering::Relaxed);
    }

    pub fn sign_out(&mut self) {
        if self.sync_task.is_some() || !self.online() {
            return;
        }
        if let Err(e) = sync::secret::forget(&self.paths.firebase_session) {
            self.sync_msg = Some((false, errors::sync(&e)));
            return;
        }
        self.signed_in = false;
        self.sync_conflict = None;
        // 下次可能登別的 Google 帳號：舊帳號雲端的版本不能拿來比（Android 是 base 綁 uid，效果相同）
        self.sync_state.base = None;
        self.save_sync_state();
        self.st.settings.firebase_email.clear();
        self.touch();
        self.sync_msg = Some((true, "已登出；這台不再同步，雲端那份還在".into()));
    }

    /// 「立即同步」：馬上跑一輪。
    pub fn sync_now(&mut self) {
        self.start_sync(SyncOp::Round { auto: false });
    }

    pub fn restore_from_cloud(&mut self) {
        self.start_sync(SyncOp::Restore);
    }

    /// 兩邊都改過、使用者按「選一份」：用現有的比對對話框。
    pub fn open_sync_conflict(&mut self) {
        if let Some(r) = self.sync_conflict.clone() {
            self.dialog = Some(Dialog::SyncConflict(r));
        }
    }

    /// 對話框選「用這台的」：只在雲端還是使用者看到的那一版時蓋掉。
    pub fn overwrite_cloud(&mut self, seen: &sync::Remote) {
        self.sync_conflict = None;
        self.start_sync(SyncOp::Overwrite { over: seen.update_time.clone() });
    }

    /// Firebase 同步開著、這台登入了。
    pub fn auto_sync_on(&self) -> bool {
        self.online() && self.st.settings.firebase_sync && self.signed_in
    }

    pub fn sync_status(&self) -> String {
        autosync::status_text(self.auto_sync_on(), self.sync_conflict.is_some(), &self.sync_state, self.now().date())
    }

    fn start_sync(&mut self, op: SyncOp) {
        if self.sync_task.is_some() || !self.online() {
            return;
        }
        let sign_in = matches!(op, SyncOp::SignIn);
        if !sign_in && !self.signed_in {
            self.sync_msg = Some((false, "請先用 Google 登入".into()));
            return;
        }
        let Some(cfg) = sync::FirebaseConfig::resolve(&self.st.settings, self.bundled.as_ref()) else {
            self.sync_msg = Some((false, "這版沒有內建 Firebase 專案：專案 ID 與 Web API 金鑰都要填".into()));
            return;
        };
        let client = self.google_client();
        if sign_in && client.is_none() {
            self.sync_msg = Some((false, errors::NO_GOOGLE_CLIENT.into()));
            return;
        }
        self.sync_cancel = Arc::new(AtomicBool::new(false));
        self.signing_in = sign_in;
        if !matches!(op, SyncOp::Round { auto: true }) {
            self.sync_msg = None;
        }
        self.auto.started(Instant::now());
        let seq = self.edit_seq;
        let job = SyncJob {
            op: op.clone(),
            cfg,
            client,
            token_file: self.paths.firebase_session.clone(),
            local: sync::for_sync(&self.st, &self.st.exported_at),
            base: self.sync_state.base.clone(),
            dirty: self.sync_state.is_dirty(&self.st),
            cancel: self.sync_cancel.clone(),
        };
        self.sync_task = Some(task::spawn(&self.ctx, move |_| {
            let mut email = None;
            let result = run_sync(&job, &mut email);
            SyncOutcome { email, result, op, seq }
        }));
    }

    /// 背景那一輪做完了。途中使用者又改了東西（`seq` 變了）時，不套用雲端那份、也不清 dirty，下一輪再說。
    fn finish_sync(&mut self, out: SyncOutcome) {
        self.signing_in = false;
        self.signed_in = self.paths.firebase_session.exists();
        if let Some(email) = out.email {
            self.st.settings.firebase_email = email;
            self.st.settings.firebase_sync = true;
            self.write_files();
        }
        let untouched = out.seq == self.edit_seq;
        let now = Utc::now();
        let auto = matches!(out.op, SyncOp::Round { auto: true });
        match out.result {
            Ok(SyncDone::Uploaded { base }) => {
                self.sync_conflict = None;
                self.sync_state.synced(base, now, sync::Dir::ToCloud);
                self.after_round(untouched);
                self.sync_msg = (!auto).then(|| (true, "已同步".to_string()));
            }
            Ok(SyncDone::Nothing { base }) => {
                self.sync_conflict = None;
                self.sync_state.synced(base, now, sync::Dir::NoChange);
                self.after_round(untouched);
                self.sync_msg = (!auto).then(|| (true, "雲端跟這台一致".to_string()));
            }
            Ok(SyncDone::Apply(remote)) if untouched => {
                self.sync_conflict = None;
                self.apply_remote(*remote);
            }
            Ok(SyncDone::Apply(_)) => {}
            Ok(SyncDone::Conflict(remote)) => {
                self.sync_conflict = Some(remote);
                self.sync_msg = None;
            }
            Ok(SyncDone::NoCloudDoc) => self.sync_msg = Some((true, "雲端還沒有資料：先按「立即同步」上傳".into())),
            Err(e) => {
                let cancelled = e == errors::SIGN_IN_CANCELLED;
                self.sync_msg = Some((cancelled, if auto { autosync::auto_failure(&e) } else { e }));
            }
        }
    }

    /// 一輪成功之後：存同步記錄；做的時候使用者又改了東西，dirty 要留著。
    fn after_round(&mut self, untouched: bool) {
        if !untouched {
            self.sync_state.mark_dirty();
        }
        self.save_sync_state();
    }

    /// 只寫狀態檔與自動備份，不蓋修改時間、不排上傳（登入、套用雲端那份之後用）。
    fn write_files(&mut self) {
        let r = backup::save(&self.paths.state, &self.st).and_then(|_| {
            if self.st.settings.auto_backup {
                backup::save(&self.paths.backup, &backup::for_export(&self.st, &self.st.exported_at))
            } else {
                Ok(())
            }
        });
        self.save_error = r.err().map(|e| e.to_string());
    }

    /// 套用雲端或匯入的那一份：先把現在的寫一份到旁邊。
    pub fn apply_remote(&mut self, remote: sync::Remote) {
        if let Err(e) = sync::keep_before_sync(&self.paths.app_dir, &self.st) {
            self.sync_msg = Some((false, errors::sync(&e)));
            return;
        }
        let keeps_secrets = sync::keeps_local_secrets(&remote.payload, &self.st);
        self.st = merge_token(remote.payload, &self.st);
        self.recompute();
        self.dirty_since = None;
        self.write_files();
        self.sync_conflict = None;
        self.sync_state.synced(remote.update_time, Utc::now(), sync::Dir::FromCloud);
        if keeps_secrets {
            self.sync_state.mark_dirty();
            self.edit_seq += 1;
            self.auto.note_edit(Instant::now());
        }
        self.save_sync_state();
        self.sync_msg = Some((true, "已套用雲端那一份，原本的存成 backup.before-sync.json".into()));
    }

    // ---- 匯出匯入 ----

    pub fn export_to(&mut self, path: PathBuf) {
        let p = backup::for_export(&self.st, &backup::now_iso());
        match backup::save(&path, &p) {
            Ok(()) => {
                let warn = if p.settings.finlab_token.is_empty() { "" } else { "（含 FinLab token，傳給別人前請小心）" };
                self.toast(format!("已匯出到 {}{warn}", path.display()), None);
            }
            Err(e) => self.toast(e.to_string(), None),
        }
    }

    pub fn import_from(&mut self, path: PathBuf) {
        match backup::load(&path) {
            Ok(p) => self.dialog = Some(Dialog::Import { from: path, payload: Box::new(p) }),
            Err(e) => self.toast(e.to_string(), None),
        }
    }

    pub fn confirm_import(&mut self, payload: BackupPayload) {
        let keep = self.paths.backup_dir().join("backup.before-import.json");
        if let Err(e) = backup::save(&keep, &self.st) {
            self.toast(format!("匯入前備份現狀失敗，沒有匯入：{e}"), None);
            return;
        }
        self.st = merge_token(payload, &self.st);
        self.changed();
        self.toast(format!("已匯入；原本的存成 {}", keep.display()), None);
    }

    // ---- 成交簿 ----

    /// 首頁進場卡：只開記成交表單，什麼都還沒存；期初要等那筆成交送出時才一起存。
    pub fn begin_entry(&mut self, n: &NextStep) {
        let Some(e) = n.entry else { return };
        let mut f = TradeForm::new(TradeKind::ContribBuy, self.now().date(), Some(e.shares as f64), Some(n.close));
        f.entry_opening = Some(Opening { date: Some(n.as_of), shares: 0.0, avg_cost: 0.0, cash: e.capital, ref_price: 0.0 });
        f.refresh_estimates(&self.st.rules, &self.bars);
        self.dialog = Some(Dialog::Trade(f));
    }

    /// 存成交；`opening` 有值時同一次改動把期初也存好，不會只存一半。
    /// `pending_id` 是從哪一條待買橫幅進來的；手動記一筆「入金買進」沒指定時，照 Android 清掉最舊的一筆，免得待買永遠留著。
    pub fn save_trade_with_opening(&mut self, t: model::Trade, pending_id: Option<String>, opening: Option<Opening>) {
        if let Some(o) = opening {
            self.st.opening = o;
        }
        match self.st.trades.iter().position(|x| x.id == t.id) {
            Some(i) => self.st.trades[i] = t,
            None => {
                if t.kind == TradeKind::ContribBuy {
                    let id = pending_id.or_else(|| self.st.pending_buys.first().map(|b| b.id.clone()));
                    if let Some(id) = id {
                        self.st.pending_buys.retain(|b| b.id != id);
                    }
                }
                self.st.trades.push(t)
            }
        }
        self.changed();
    }

    /// 期初表單的「清除期初」：成交簿有資料時回傳筆數（要先問），沒有就直接清。
    pub fn request_clear_opening(&mut self) -> Option<usize> {
        if self.st.trades.is_empty() {
            self.clear_opening();
            None
        } else {
            Some(self.st.trades.len())
        }
    }

    pub fn clear_opening(&mut self) {
        self.st.opening = Opening::default();
        self.changed();
    }

    pub fn delete_trade(&mut self, id: &str) {
        if let Some(i) = self.st.trades.iter().position(|x| x.id == id) {
            let t = self.st.trades.remove(i);
            self.changed();
            self.toast(format!("已刪除 {} 那筆", t.date), Some(Undo::Trade(i, t)));
        }
    }

    pub fn delete_cash_move(&mut self, i: usize) {
        if i < self.st.cash_moves.len() {
            let m = self.st.cash_moves.remove(i);
            self.changed();
            self.toast(format!("已刪除 {} 的{}", m.date, if m.amount >= 0.0 { "入金" } else { "出金" }), Some(Undo::CashMove(i, m)));
        }
    }

    pub fn undo(&mut self) {
        let Some(undo) = self.toast.take().and_then(|t| t.undo) else { return };
        match undo {
            Undo::Trade(i, t) => self.st.trades.insert(i.min(self.st.trades.len()), t),
            Undo::CashMove(i, m) => self.st.cash_moves.insert(i.min(self.st.cash_moves.len()), m),
        }
        self.changed();
    }

    pub fn add_cash_move(&mut self, m: model::CashMove, buy: Option<PendingBuy>) {
        self.st.cash_moves.push(m);
        self.st.pending_buys.extend(buy);
        self.changed();
    }

    // ---- 更新 ----

    pub fn updating(&self) -> bool {
        self.update_task.is_some()
    }

    pub fn update_progress(&self) -> Option<(u64, u64)> {
        self.update_task.as_ref().map(|t| t.progress)
    }

    pub fn check_update(&mut self) {
        if self.update_task.is_some() || !self.online() {
            return;
        }
        let state_path = self.paths.update_state.clone();
        self.update_msg = None;
        self.update_task = Some(task::spawn(&self.ctx, move |_| {
            let mut us = update::State::load(&state_path);
            let now = Utc::now();
            let r = update::check(&update::github_api(), &update::PUBLIC_KEY, env!("CARGO_PKG_VERSION"));
            match &r {
                Ok(a) => us.record(now, &a.manifest),
                Err(_) => us.record_attempt(now),
            }
            let _ = us.save(&state_path);
            UpdateDone::Checked(Box::new(r.map_err(|e| errors::update(&e))))
        }));
    }

    pub fn install_update(&mut self) {
        let (Some(Ok(available)), Some(dir)) = (self.update.clone(), update::self_install_dir()) else { return };
        if self.update_task.is_some() {
            return;
        }
        self.update_task = Some(task::spawn(&self.ctx, move |r| {
            let cancel = AtomicBool::new(false);
            let path = match update::download(&available, &dir, &cancel, &mut |done, total| r.progress((done, total))) {
                Ok(p) => p,
                Err(e) => return UpdateDone::Failed(errors::update(&e)),
            };
            match update::launch_installer(&path, &available) {
                Ok(()) => UpdateDone::Installing,
                Err(e) => UpdateDone::Failed(errors::update(&e)),
            }
        }));
    }

    // ---- 每一格 ----

    pub fn tick(&mut self) {
        let now = self.now();
        if let Some(t) = &mut self.fetch {
            match t.poll() {
                Poll::Running => {}
                Poll::Done(r) => {
                    self.fetch = None;
                    match r {
                        Ok(rep) => {
                            self.bars = rep.bars;
                            self.fetched_at = backup::now_iso();
                            self.gui.quota = rep.quota.or(self.gui.quota);
                            self.gui.limit_size = rep.limit_size.or(self.gui.limit_size);
                            self.save_gui();
                            let last = self.bars.last().map(|b| b.date);
                            self.fetch_note = (schedule::weekday(now.date()) && last.is_some_and(|d| d < now.date()))
                                .then(|| format!("今天還沒出資料，{} 再試", self.next_fetch_text().trim_start_matches("下次 ").trim_start_matches("今天 ")));
                            self.recompute();
                        }
                        Err(e) => self.fetch_error = Some(e),
                    }
                }
                Poll::Crashed => {
                    self.fetch = None;
                    self.fetch_error = Some("更新時程式出錯了，請再按一次".into());
                }
            }
        }
        if let Some(t) = &mut self.quote_task {
            match t.poll() {
                Poll::Running => {}
                Poll::Done(r) => {
                    self.quote_task = None;
                    match r {
                        Ok(q) => {
                            self.quote = Some(q);
                            self.quote_error = None;
                        }
                        Err(e) => self.quote_error = Some(e),
                    }
                }
                Poll::Crashed => self.quote_task = None,
            }
        }
        if let Some(t) = &mut self.finlab_test {
            match t.poll() {
                Poll::Running => {}
                Poll::Done(r) => {
                    self.finlab_test = None;
                    self.finlab_test_msg = Some(match r {
                        Ok(s) => {
                            self.gui.quota = s.quota.or(self.gui.quota);
                            self.gui.limit_size = s.limit_size.or(self.gui.limit_size);
                            self.save_gui();
                            let quota = match (s.quota, s.limit_size) {
                                (Some(q), Some(l)) => format!("，今日配額 {}／{} MB", crate::fmt::money(q), crate::fmt::money(l)),
                                _ => String::new(),
                            };
                            (true, format!("連線成功：方案 {}{quota}", s.role.as_deref().unwrap_or("（FinLab 沒回）")))
                        }
                        Err(e) => (false, e),
                    });
                }
                Poll::Crashed => self.finlab_test = None,
            }
        }
        if let Some(t) = &mut self.sync_task {
            match t.poll() {
                Poll::Running => {}
                Poll::Done(out) => {
                    self.sync_task = None;
                    self.finish_sync(out);
                }
                Poll::Crashed => {
                    self.sync_task = None;
                    self.signing_in = false;
                }
            }
        }
        if let Some(t) = &mut self.update_task {
            match t.poll() {
                Poll::Running => {}
                Poll::Done(UpdateDone::Checked(r)) => {
                    self.update_task = None;
                    self.update = Some(*r);
                }
                Poll::Done(UpdateDone::Installing) => {
                    self.update_task = None;
                    self.quitting = true;
                    self.ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                }
                Poll::Done(UpdateDone::Failed(e)) => {
                    self.update_task = None;
                    self.update_msg = Some(e);
                }
                Poll::Crashed => self.update_task = None,
            }
        }
        if self.dirty_since.is_some_and(|t| t.elapsed() >= Duration::from_millis(700)) {
            self.save_now();
        }
        if self.dirty_since.is_some() {
            self.ctx.request_repaint_after(Duration::from_millis(750));
        }
        if self.auto_sync_on() {
            let at = Instant::now();
            let focused = self.ctx.input(|i| i.viewport().focused).unwrap_or(true);
            self.auto.observe_focus(at, focused);
            if self.sync_task.is_none() && self.auto.due(at) {
                self.start_sync(SyncOp::Round { auto: true });
            }
            if let Some(wait) = self.auto.wake_in(at) {
                self.ctx.request_repaint_after(wait);
            }
        }
        if self.online() {
            let s = &self.st.settings;
            let at = chrono::NaiveTime::from_hms_opt(s.update_hour.clamp(0, 23) as u32, s.update_minute.clamp(0, 59) as u32, 0).unwrap_or_default();
            let last = self.bars.last().map(|b| b.date);
            if self.fetch.is_none()
                && !s.finlab_token.trim().is_empty()
                && schedule::finlab_due(now, s.daily_update, at, last, &self.gui.fetch_log)
            {
                self.refresh();
            }
            let done = self.closing_done();
            if schedule::quote_due(now, self.quote_asked, done) {
                self.ask_quote(false);
            }
            let wake = schedule::quote_wait(now, self.quote_asked, done).map_or(Duration::from_secs(30), |w| w.clamp(Duration::from_secs(1), Duration::from_secs(30)));
            self.ctx.request_repaint_after(wake);
        }
        if self.toast.as_ref().is_some_and(|t| Instant::now() >= t.until) {
            self.toast = None;
        }
        self.screenshot_tick();
    }

    pub fn next_fetch_text(&self) -> String {
        let s = &self.st.settings;
        let at = chrono::NaiveTime::from_hms_opt(s.update_hour.clamp(0, 23) as u32, s.update_minute.clamp(0, 59) as u32, 0).unwrap_or_default();
        schedule::next_fetch_text(self.now(), s.daily_update, at, self.bars.last().map(|b| b.date), &self.gui.fetch_log)
    }

    fn screenshot_tick(&mut self) {
        let Some(shot) = &mut self.screenshot else { return };
        if shot.done.load(Ordering::Relaxed) {
            if !self.quitting {
                self.quitting = true;
                self.ctx.send_viewport_cmd(egui::ViewportCommand::Close);
            }
            return;
        }
        if shot.requested {
            return;
        }
        let wait = shot.at.saturating_duration_since(Instant::now());
        if !wait.is_zero() {
            self.ctx.request_repaint_after(wait);
            return;
        }
        shot.requested = true;
        let (path, done, ctx) = (shot.path.clone(), shot.done.clone(), self.ctx.clone());
        self.ctx.request_screenshot(move |img| {
            let [w, h] = img.size;
            let bytes: Vec<u8> = img.pixels.iter().flat_map(|c| c.to_array()).collect();
            if let Some(dir) = path.parent() {
                let _ = std::fs::create_dir_all(dir);
            }
            if let Err(e) = image::save_buffer(&path, &bytes, w as u32, h as u32, image::ColorType::Rgba8) {
                eprintln!("截圖存不了：{e}");
                EXIT_CODE.store(1, Ordering::Relaxed);
            }
            done.store(true, Ordering::Relaxed);
            ctx.request_repaint();
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ladder_core::model::{CashMove, Side, Trade};

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    fn app() -> App {
        let tmp = tempfile::tempdir().unwrap();
        let args = Args { demo: Some(Demo::Home), data_dir: Some(tmp.path().to_path_buf()), ..Args::default() };
        let mut app = App::new(egui::Context::default(), &args).unwrap();
        app.st.pending_buys.clear();
        app
    }

    fn pending(id: &str, shares: f64) -> PendingBuy {
        PendingBuy { id: id.into(), date: d("2026-11-25"), shares, amount: shares * 90.0 }
    }

    fn contrib_buy(id: &str) -> Trade {
        Trade {
            id: id.into(),
            date: d("2026-11-26"),
            side: Side::Buy,
            shares: 100.0,
            price: 90.0,
            fee: None,
            tax: None,
            kind: TradeKind::ContribBuy,
            signal_date: None,
            signal_close: 0.0,
            note: String::new(),
        }
    }

    fn entry_app() -> App {
        let tmp = tempfile::tempdir().unwrap();
        let args = Args { demo: Some(Demo::HomeEntry), data_dir: Some(tmp.path().to_path_buf()), ..Args::default() };
        App::new(egui::Context::default(), &args).unwrap()
    }

    fn entry_step(app: &App) -> NextStep {
        let n = app.d.next.as_ref().unwrap().as_ref().unwrap().clone();
        assert!(n.entry.is_some() && !has_ledger(&app.st), "進場試算要在");
        n
    }

    #[test]
    fn pressing_entry_and_cancelling_changes_nothing_and_keeps_the_entry_card() {
        let mut app = entry_app();
        let n = entry_step(&app);
        let seq = app.edit_seq;
        let before = app.st.opening.clone();
        app.begin_entry(&n);
        let Some(Dialog::Trade(f)) = app.dialog.take() else { panic!("要開記成交表單") };
        assert!(f.entry_opening.is_some() && f.shares == n.entry.unwrap().shares.to_string());
        assert_eq!((app.st.opening.clone(), app.edit_seq), (before, seq), "只開表單不存任何東西");
        app.recompute();
        assert!(app.d.next.as_ref().unwrap().as_ref().unwrap().entry.is_some(), "取消之後進場卡還在");
    }

    #[test]
    fn submitting_the_entry_trade_saves_the_opening_and_the_trade_in_one_change() {
        let mut app = entry_app();
        let n = entry_step(&app);
        app.begin_entry(&n);
        let Some(Dialog::Trade(mut f)) = app.dialog.take() else { panic!("要開記成交表單") };
        f.price = "92.40".into();
        let t = f.build(|| "t1".into()).unwrap();
        let seq = app.edit_seq;
        app.save_trade_with_opening(t, None, f.entry_opening.clone());
        assert_eq!(app.edit_seq, seq + 1, "只算一次使用者改內容");
        let o = &app.st.opening;
        assert_eq!((o.date, o.shares, o.cash), (Some(n.as_of), 0.0, n.entry.unwrap().capital));
        assert_eq!(app.st.trades.len(), 1);
        assert!(has_ledger(&app.st));
    }

    #[test]
    fn clearing_the_opening_without_trades_goes_back_to_the_entry_estimate() {
        let mut app = entry_app();
        app.st.opening = Opening { date: Some(d("2026-11-03")), shares: 10.0, avg_cost: 90.0, cash: 1_000.0, ref_price: 0.0 };
        app.recompute();
        assert!(has_ledger(&app.st));
        assert_eq!(app.request_clear_opening(), None, "沒有成交就直接清");
        assert_eq!(app.st.opening, Opening::default());
        assert!(!has_ledger(&app.st));
        assert!(app.d.next.as_ref().unwrap().as_ref().unwrap().entry.is_some());
    }

    #[test]
    fn clearing_the_opening_with_trades_asks_first_and_only_clears_the_opening() {
        let mut app = entry_app();
        app.st.opening = Opening { date: Some(d("2026-11-03")), shares: 10.0, avg_cost: 90.0, cash: 1_000.0, ref_price: 0.0 };
        app.st.trades.push(contrib_buy("t1"));
        let seq = app.edit_seq;
        assert_eq!(app.request_clear_opening(), Some(1));
        assert_eq!((app.st.opening.shares, app.edit_seq), (10.0, seq), "問的時候不動");
        app.clear_opening();
        assert_eq!((app.st.opening.clone(), app.st.trades.len()), (Opening::default(), 1));
    }

    fn ids(app: &App) -> Vec<&str> {
        app.st.pending_buys.iter().map(|b| b.id.as_str()).collect()
    }

    #[test]
    fn a_deposit_adds_a_pending_buy_to_the_synced_state_and_the_backup() {
        let mut app = app();
        app.add_cash_move(CashMove { date: d("2026-11-25"), amount: 10_000.0, note: String::new() }, Some(pending("a", 100.0)));
        app.add_cash_move(CashMove { date: d("2026-11-26"), amount: 5_000.0, note: String::new() }, None);
        assert_eq!(ids(&app), ["a"], "沒有要買的那筆入金不留待買");
        let exported = backup::for_export(&app.st, "2026-11-30T10:00:00+08:00");
        assert_eq!(backup::parse(&backup::to_json(&exported)).unwrap().pending_buys, app.st.pending_buys);
    }

    #[test]
    fn recording_the_buy_clears_only_the_banner_it_came_from() {
        let mut app = app();
        app.st.pending_buys = vec![pending("a", 100.0), pending("b", 50.0)];
        app.save_trade_with_opening(contrib_buy("t1"), Some("b".into()), None);
        assert_eq!(ids(&app), ["a"]);
        assert!(app.st.trades.iter().any(|t| t.id == "t1"));
    }

    #[test]
    fn a_hand_entered_contrib_buy_clears_the_oldest_and_other_kinds_clear_nothing() {
        let mut app = app();
        app.st.pending_buys = vec![pending("a", 100.0), pending("b", 50.0)];
        let mut manual = contrib_buy("t0");
        manual.kind = TradeKind::Manual;
        app.save_trade_with_opening(manual, None, None);
        assert_eq!(ids(&app), ["a", "b"]);
        app.save_trade_with_opening(contrib_buy("t1"), None, None);
        assert_eq!(ids(&app), ["b"]);
    }

    #[test]
    fn importing_or_applying_the_cloud_copy_keeps_this_machines_google_account() {
        let mut local = BackupPayload::default();
        local.settings.firebase_email = "me@gmail.com".into();
        local.settings.finlab_token = "mine".into();
        let mut incoming = BackupPayload::default();
        incoming.settings.firebase_email = "someone@gmail.com".into();
        incoming.opening.shares = 5.0;
        let merged = merge_token(incoming, &local);
        assert_eq!((merged.settings.firebase_email.as_str(), merged.settings.finlab_token.as_str(), merged.opening.shares), ("me@gmail.com", "mine", 5.0));
    }

    #[test]
    fn the_signed_in_demo_shows_an_account_and_the_plain_one_does_not() {
        let tmp = tempfile::tempdir().unwrap();
        let open = |demo| App::new(egui::Context::default(), &Args { demo: Some(demo), data_dir: Some(tmp.path().to_path_buf()), ..Args::default() }).unwrap();
        let signed = open(Demo::SettingsSignedIn);
        assert!(signed.signed_in && signed.google_client().is_some());
        assert!(!signed.st.settings.firebase_email.is_empty());
        let plain = open(Demo::Settings);
        assert!(!plain.signed_in && plain.google_client().is_some());
    }

    fn remote(shares: f64, version: &str) -> sync::Remote {
        let mut p = BackupPayload::default();
        p.opening.shares = shares;
        p.settings.finlab_token = "FAKE-cloud-finlab".into();
        p.settings.fugle_api_key = "FAKE-cloud-fugle".into();
        sync::Remote { payload: p, updated_at: Utc::now(), update_time: version.into() }
    }

    fn outcome(app: &App, op: SyncOp, result: Result<SyncDone, String>) -> SyncOutcome {
        SyncOutcome { email: None, result, op, seq: app.edit_seq }
    }

    #[test]
    fn user_edits_mark_the_machine_dirty_but_signing_out_and_applying_the_cloud_copy_do_not() {
        let mut app = app();
        assert_eq!(app.sync_state.dirty, None);
        app.touch();
        assert_eq!(app.sync_state.dirty, None, "登出清 email 不算改內容");
        app.changed();
        assert_eq!(app.sync_state.dirty, Some(true));
        let seq = app.edit_seq;
        app.apply_remote(remote(7.0, "v9"));
        assert_eq!((app.sync_state.dirty, app.sync_state.base.as_deref(), app.st.opening.shares), (Some(false), Some("v9"), 7.0), "套用雲端那份不算改");
        assert_eq!(app.edit_seq, seq);
        assert!(app.paths.app_dir.join("backup.before-sync.json").exists(), "套用前先留這台原本的");
    }

    #[test]
    fn applying_a_cloud_copy_without_keys_keeps_this_machines_keys_and_uploads_them_next() {
        let mut app = app();
        app.st.settings.finlab_token = "FAKE-finlab".into();
        let mut no_keys = remote(7.0, "v9");
        no_keys.payload.settings.finlab_token.clear();
        no_keys.payload.settings.fugle_api_key.clear();
        app.apply_remote(no_keys);
        assert_eq!(app.st.settings.finlab_token, "FAKE-finlab", "雲端沒金鑰不能把這台的清掉");
        assert_eq!((app.sync_state.dirty, app.sync_state.base.as_deref()), (Some(true), Some("v9")), "這台有、雲端沒有的金鑰要再上傳");
        let mut with_keys = remote(7.0, "v10");
        with_keys.payload.settings.finlab_token = "FAKE-other".into();
        app.apply_remote(with_keys);
        assert_eq!((app.st.settings.finlab_token.as_str(), app.sync_state.dirty), ("FAKE-other", Some(false)), "雲端有金鑰就用雲端的，不必再傳");
    }

    #[test]
    fn a_finished_upload_clears_dirty_only_when_nothing_was_edited_meanwhile() {
        let mut app = app();
        app.changed();
        let out = outcome(&app, SyncOp::Round { auto: true }, Ok(SyncDone::Uploaded { base: "v2".into() }));
        app.finish_sync(out);
        assert_eq!((app.sync_state.dirty, app.sync_state.base.as_deref(), app.sync_state.last_dir), (Some(false), Some("v2"), Some(sync::Dir::ToCloud)));
        assert!(app.sync_msg.is_none(), "自動的成功不吵人");

        app.changed();
        let started = outcome(&app, SyncOp::Round { auto: true }, Ok(SyncDone::Uploaded { base: "v3".into() }));
        app.changed();
        app.finish_sync(started);
        assert_eq!((app.sync_state.dirty, app.sync_state.base.as_deref()), (Some(true), Some("v3")), "途中又改了：dirty 留著，base 照記");
    }

    #[test]
    fn a_cloud_copy_that_arrives_after_a_local_edit_is_not_applied() {
        let mut app = app();
        app.changed();
        let started = outcome(&app, SyncOp::Round { auto: true }, Ok(SyncDone::Apply(Box::new(remote(7.0, "v5")))));
        app.st.opening.shares = 3.0;
        app.changed();
        app.finish_sync(started);
        assert_eq!(app.st.opening.shares, 3.0, "不蓋掉剛改的");
        assert_eq!(app.sync_state.dirty, Some(true));
    }

    #[test]
    fn applying_the_cloud_copy_keeps_this_machines_empty_keys() {
        let mut app = app();
        app.st.settings.finlab_token = "FAKE-TOKEN".into();
        app.st.settings.fugle_api_key = "FAKE-FUGLE".into();
        let mut no_keys = remote(7.0, "v5");
        no_keys.payload.settings.finlab_token.clear();
        no_keys.payload.settings.fugle_api_key.clear();
        let out = outcome(&app, SyncOp::Round { auto: true }, Ok(SyncDone::Apply(Box::new(no_keys))));
        app.finish_sync(out);
        assert_eq!((app.st.opening.shares, app.st.settings.finlab_token.as_str(), app.st.settings.fugle_api_key.as_str()), (7.0, "FAKE-TOKEN", "FAKE-FUGLE"));
        assert_eq!(app.sync_state.dirty, Some(true), "留下的金鑰下一輪要傳上去");
    }

    #[test]
    fn both_changed_waits_for_the_user_without_a_dialog_and_choosing_the_cloud_resolves_it() {
        let mut app = app();
        let mine = app.st.opening.shares;
        assert_ne!(mine, 7.0);
        app.changed();
        let out = outcome(&app, SyncOp::Round { auto: true }, Ok(SyncDone::Conflict(Box::new(remote(7.0, "v6")))));
        app.finish_sync(out);
        assert!(app.dialog.is_none(), "不在背景跳對話框");
        assert_eq!(app.st.opening.shares, mine, "沒選之前不動這台");
        assert_eq!(app.sync_state.dirty, Some(true), "沒解決前還是改過");
        assert!(app.sync_status().starts_with("這台跟雲端都改過，選一份"));
        app.open_sync_conflict();
        let Some(Dialog::SyncConflict(r)) = app.dialog.take() else { panic!("按了「選一份」要開比對對話框") };
        app.apply_remote(*r);
        assert!(app.sync_conflict.is_none());
        assert_eq!((app.st.opening.shares, app.sync_state.dirty, app.sync_state.base.as_deref()), (7.0, Some(false), Some("v6")));
    }

    #[test]
    fn automatic_failures_stay_in_the_status_line_and_promise_a_retry() {
        let mut app = app();
        let out = outcome(&app, SyncOp::Round { auto: true }, Err("連不上 Firebase（連線失敗或逾時）".into()));
        app.finish_sync(out);
        assert!(app.dialog.is_none());
        assert_eq!(app.sync_msg, Some((false, "自動同步失敗：連不上 Firebase（連線失敗或逾時），會再試".into())));
        let out = outcome(&app, SyncOp::Round { auto: false }, Err("連不上 Firebase（連線失敗或逾時）".into()));
        app.finish_sync(out);
        assert_eq!(app.sync_msg, Some((false, "連不上 Firebase（連線失敗或逾時）".into())), "手動按的照原樣");
    }

    #[test]
    fn editing_an_existing_contrib_buy_leaves_the_pending_list_alone() {
        let mut app = app();
        app.save_trade_with_opening(contrib_buy("t1"), None, None);
        app.st.pending_buys = vec![pending("a", 100.0)];
        let mut edited = contrib_buy("t1");
        edited.shares = 99.0;
        app.save_trade_with_opening(edited, None, None);
        assert_eq!(ids(&app), ["a"]);
    }
}
