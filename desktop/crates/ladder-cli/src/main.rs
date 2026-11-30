//! `ladder.exe`：核心的命令列外殼（測試與腳本用）。狀態檔在 `%APPDATA%\ladder-0050\`（`LADDER_APPDIR` 可換）。

use std::path::{Path, PathBuf};
use std::process::ExitCode;

use chrono::{NaiveDate, Utc};
use clap::{Parser, Subcommand};
use ladder_core::model::{Account, Action, BackupPayload, Bar};
use ladder_core::{backup, engine, finlab, ledger, paths, sync, update};

#[derive(Parser)]
#[command(name = "ladder", version, about = "0050 加減碼（核心命令列）")]
struct Cli {
    #[command(subcommand)]
    cmd: Cmd,
}

#[derive(Subcommand)]
enum Cmd {
    /// 從 FinLab 抓 0050（token 用環境變數 finlab_token，沒有就用設定裡的），存到行情快取。
    Fetch {
        #[arg(long, default_value = "0050")]
        symbol: String,
    },
    /// 最後一天收盤之後的下一步：加碼價、減碼價、到價要做什麼。
    Next {
        /// 行情檔（market.json 或 docs\vectors\bars_0050_adj.json），預設用快取。
        #[arg(long)]
        bars: Option<PathBuf>,
        /// 直接指定帳戶（不給就用設定裡的期初＋成交簿，再沒有就印「今天進場」的試算）。
        #[arg(long)]
        shares: Option<f64>,
        #[arg(long)]
        cash: Option<f64>,
        #[arg(long = "ref")]
        ref_price: Option<f64>,
    },
    /// 歷史模擬：每一筆成交與期末結果。
    Sim {
        #[arg(long)]
        bars: Option<PathBuf>,
        /// 起始日 YYYY-MM-DD（預設用設定的）。
        #[arg(long)]
        start: Option<NaiveDate>,
        #[arg(long)]
        capital: Option<f64>,
    },
    Backup {
        #[command(subcommand)]
        cmd: BackupCmd,
    },
    Sync {
        /// 不給子指令＝跑一輪同步（照決策表：雲端沒有就上傳、只有這台改過就上傳、只有雲端改過就套用、兩邊都改過就停下來）。
        #[command(subcommand)]
        cmd: Option<SyncCmd>,
    },
    Update {
        #[command(subcommand)]
        cmd: UpdateCmd,
    },
}

#[derive(Subcommand)]
enum BackupCmd {
    /// 匯出備份檔（預設寫到 文件\0050加減碼\backup.json）。
    Export {
        #[arg(long)]
        out: Option<PathBuf>,
    },
    /// 從備份檔匯入，取代目前的設定。
    Import { file: PathBuf },
}

/// 登入只在 ladder-gui（設定 → 備份與同步 → 用 Google 登入）；這裡沿用它存在本機的 refreshToken。
#[derive(Subcommand)]
enum SyncCmd {
    /// 把本機設定上傳（帶前提條件）；雲端有這台沒看過的版本時要加 --force。
    Push {
        #[arg(long)]
        force: bool,
    },
    /// 下載雲端那一份取代本機（先把本機存成 backup.before-sync.json）。
    Pull,
}

#[derive(Subcommand)]
enum UpdateCmd {
    /// 查 GitHub 上有沒有新版。
    Check,
}

type Res = Result<(), String>;

fn main() -> ExitCode {
    let cli = Cli::parse();
    let r = match cli.cmd {
        Cmd::Fetch { symbol } => fetch(&symbol),
        Cmd::Next { bars, shares, cash, ref_price } => next(bars, shares, cash, ref_price),
        Cmd::Sim { bars, start, capital } => sim(bars, start, capital),
        Cmd::Backup { cmd: BackupCmd::Export { out } } => export(out),
        Cmd::Backup { cmd: BackupCmd::Import { file } } => import(&file),
        Cmd::Sync { cmd: None } => sync_round(),
        Cmd::Sync { cmd: Some(SyncCmd::Push { force }) } => sync_push(force),
        Cmd::Sync { cmd: Some(SyncCmd::Pull) } => sync_pull(),
        Cmd::Update { cmd: UpdateCmd::Check } => update_check(),
    };
    match r {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("錯誤：{e}");
            ExitCode::FAILURE
        }
    }
}

fn state() -> Result<BackupPayload, String> {
    backup::load_state(&paths::state_file()).map_err(|e| e.to_string())
}

fn save_state(p: &BackupPayload) -> Res {
    backup::save(&paths::state_file(), p).map_err(|e| e.to_string())
}

fn load_bars(path: Option<PathBuf>) -> Result<Vec<Bar>, String> {
    let path = path.unwrap_or_else(paths::market_cache);
    if !path.exists() {
        return Err(format!("沒有行情資料（{}），先跑 ladder fetch 或用 --bars 指定", path.display()));
    }
    Ok(finlab::load_bars(&path).map_err(|e| e.to_string())?.bars)
}

fn money(x: f64) -> String {
    let neg = x < 0.0;
    let digits = format!("{:.0}", x.abs());
    let mut out = String::new();
    for (i, ch) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i) % 3 == 0 {
            out.push(',');
        }
        out.push(ch);
    }
    if neg { format!("-{out}") } else { out }
}

fn pct(x: f64) -> String {
    format!("{:.1}%", x * 100.0)
}

/// 「下個交易日（週一 12-01）」，跟畫面同一種寫法；國定假日不知道，括號裡的日期讓人自己核對。
fn next_open(after: NaiveDate) -> String {
    use chrono::Datelike;
    let d = engine::next_trading_day(after);
    let weekday = ["週一", "週二", "週三", "週四", "週五", "週六", "週日"][d.weekday().num_days_from_monday() as usize];
    format!("下個交易日（{weekday} {}）", d.format("%m-%d"))
}

fn fetch(symbol: &str) -> Res {
    let st = state()?;
    let raw = std::env::var("finlab_token").ok().filter(|t| !t.trim().is_empty()).unwrap_or(st.settings.finlab_token.clone());
    let token = finlab::Token::parse(&raw).ok_or("沒有 FinLab token：設環境變數 finlab_token 或在設定裡填")?;
    let t0 = std::time::Instant::now();
    let rep = finlab::fetch_market(finlab::SIGNER, &token, symbol).map_err(|e| e.to_string())?;
    let path = paths::market_cache();
    finlab::save_cache(&path, symbol, &rep.bars).map_err(|e| e.to_string())?;
    let last = rep.bars.last().unwrap();
    println!("{symbol}：{} 筆，{} 到 {}，用了 {:.1} 秒", rep.bars.len(), rep.bars[0].date, last.date, t0.elapsed().as_secs_f64());
    println!("最後一天 {} 收盤 {:.2}（ADJ {:.4}）", last.date, last.raw_close, last.close);
    for (blob, got, size) in &rep.tables {
        println!("  {blob}：讀 {} KB／整檔 {} KB", got / 1024, size / 1024);
    }
    if let (Some(q), Some(l)) = (rep.quota, rep.limit_size) {
        println!("FinLab 額度：quota {q:.0}／limit_size {l:.0}（{}）", rep.role.as_deref().unwrap_or("?"));
    }
    println!("快取：{}", path.display());
    Ok(())
}

/// 設定裡有期初或成交簿就用它推導真實帳戶，否則是空帳戶（用模擬的）。
fn account_from_state(st: &BackupPayload, bars: &[Bar]) -> Result<Account, String> {
    let has_ledger = st.opening.shares > 0.0 || st.opening.cash > 0.0 || !st.trades.is_empty() || !st.cash_moves.is_empty();
    if !has_ledger {
        return Ok(Account::default());
    }
    let pos = ledger::position(&st.opening, &st.trades, &st.cash_moves, &st.rules, bars).map_err(|e| e.to_string())?;
    Ok(pos.account())
}

fn next(bars: Option<PathBuf>, shares: Option<f64>, cash: Option<f64>, ref_price: Option<f64>) -> Res {
    let st = state()?;
    let bars = load_bars(bars)?;
    let account = if shares.is_some() || cash.is_some() {
        Account { shares: shares.unwrap_or(0.0), cash: cash.unwrap_or(0.0), ref_price: ref_price.unwrap_or(0.0), ref_date: None }
    } else {
        account_from_state(&st, &bars)?
    };
    let n = engine::next_step(&bars, &st.rules, &st.sim, &account).map_err(|e| e.to_string())?;
    println!("{} 收盤 {:.2}，參考價 {:.2}", n.as_of, n.close, n.ref_price);
    match &n.entry {
        Some(e) => {
            println!(
                "今天進場（投入 {} 元）：目標持股 {}（策略現在的持股），{}開盤買 {} 股（約 {} 元），預估手續費 {} 元，預備金留 {} 元，持股 0% → {}",
                money(e.capital),
                pct(e.target_weight),
                next_open(n.as_of),
                e.shares,
                money(e.cost),
                money(e.fee),
                money(e.cash_left),
                pct(e.weight)
            );
            println!("進場之後：{:.0} 股＋預備金 {}，總資產 {}，股票 {}", n.shares, money(n.cash), money(n.equity), pct(n.weight_now));
        }
        None => println!("你的帳戶：{:.0} 股＋預備金 {}，總資產 {}，股票 {}", n.shares, money(n.cash), money(n.equity), pct(n.weight_now)),
    }
    let blocked = if n.guard.active { "（保護中不買）" } else { "" };
    println!(
        "加碼價 {:.2}（{:+.1}%）：買 {} 股、{} 元，股票 {} → {}{blocked}",
        n.add_price,
        (n.add_price / n.close - 1.0) * 100.0,
        n.add_shares,
        money(n.add_amount),
        pct(n.weight_now),
        pct(n.weight_after_add)
    );
    println!(
        "減碼價 {:.2}（{:+.1}%）：賣 {} 股、{} 元，股票 {} → {}",
        n.cut_price,
        (n.cut_price / n.close - 1.0) * 100.0,
        n.cut_shares,
        money(n.cut_amount),
        pct(n.weight_now),
        pct(n.weight_after_cut)
    );
    println!("保護：{}", n.guard.detail);
    match n.due {
        Some(f) => println!(
            "今天收盤已到價 → {}開盤{}約 {:.0} 股（{} 元），股票 {} → {}",
            next_open(n.as_of),
            f.action.label(),
            f.shares_delta.abs(),
            money(f.amount.abs()),
            pct(f.weight_before),
            pct(f.weight_after)
        ),
        None => println!("今天沒有到價：到價後，下個交易日開盤才動作，現在不用動"),
    }
    Ok(())
}

fn sim(bars: Option<PathBuf>, start: Option<NaiveDate>, capital: Option<f64>) -> Res {
    let st = state()?;
    let bars = load_bars(bars)?;
    let mut setup = st.sim;
    if let Some(s) = start {
        setup.start_date = s;
    }
    if let Some(c) = capital {
        setup.capital = c;
    }
    let res = engine::simulate(&bars, &st.rules, &setup).map_err(|e| e.to_string())?;
    let k = bars.last().unwrap().real_scale();
    println!("{} 起模擬，起始資金 {}，股票 {}（價位換成今天的真實價）", bars[res.start].date, money(setup.capital), pct(setup.initial_weight));
    for (i, f) in res.fills.iter().enumerate() {
        let fill = match f.fill_date {
            Some(d) if f.action != Action::Deposit => format!("{d} 開盤 {:.2} 成交，股票變 {}", f.fill_price * k, pct(f.weight_after)),
            Some(_) => format!("當天入帳，股票變 {}", pct(f.weight_after)),
            None => "明天開盤成交".to_string(),
        };
        println!("{:>3}. {} {} 收盤 {:.2}，金額 {}；{fill}", i + 1, f.date, f.action.label(), f.signal_close * k, money(f.amount));
    }
    let trades = res.fills.iter().filter(|f| f.action != Action::Deposit).count();
    let last_close = bars.last().unwrap().close;
    let final_eq = res.shares * last_close + res.cash;
    println!("共 {} 筆成交（另有 {} 筆入金）", trades, res.fills.len() - trades);
    println!(
        "期末 {}：資產 {:.4}，股數 {:.2}，預備金 {}，股票 {}",
        bars.last().unwrap().date,
        final_eq,
        res.shares / k,
        money(res.cash),
        pct(*res.weight.last().unwrap())
    );
    let p = engine::performance(&res.equity, &bars[res.start..], setup.capital, st.rules.fee_buy);
    println!(
        "{:.1} 年：年化 {}、最大回撤 {}；一直抱著年化 {}、最大回撤 {}",
        p.years,
        pct(p.cagr),
        pct(p.max_drawdown),
        pct(p.hold_cagr),
        pct(p.hold_max_drawdown)
    );
    Ok(())
}

fn export(out: Option<PathBuf>) -> Res {
    let st = state()?;
    let out = out.unwrap_or_else(paths::backup_file);
    let p = backup::for_export(&st, &backup::now_iso());
    backup::save(&out, &p).map_err(|e| e.to_string())?;
    println!("已匯出到 {}{}", out.display(), if p.settings.finlab_token.is_empty() { "" } else { "（含 FinLab token，傳給別人前請小心）" });
    Ok(())
}

fn import(file: &Path) -> Res {
    let local = state()?;
    let incoming = backup::load(file).map_err(|e| e.to_string())?;
    let merged = sync::keep_local_secrets(incoming, &local);
    save_state(&merged)?;
    let mut ss = sync::SyncState::load(&paths::sync_state());
    ss.mark_dirty();
    ss.save(&paths::sync_state()).map_err(|e| e.to_string())?;
    println!("已從 {} 匯入：{} 筆成交、{} 筆入出金", file.display(), merged.trades.len(), merged.cash_moves.len());
    Ok(())
}

const SIGN_IN_IN_GUI: &str = "先在 ladder-gui 的設定 → 備份與同步按「用 Google 登入」";

struct Fb {
    st: BackupPayload,
    cfg: sync::FirebaseConfig,
    ep: sync::Endpoints,
    session: sync::Session,
    ss: sync::SyncState,
}

impl Fb {
    fn finish(&mut self, base: String, dir: sync::Dir) -> Res {
        self.ss.synced(base, Utc::now(), dir);
        self.ss.save(&paths::sync_state()).map_err(|e| e.to_string())
    }

    fn apply(&mut self, remote: sync::Remote) -> Res {
        sync::keep_before_sync(&paths::app_dir(), &self.st).map_err(|e| e.to_string())?;
        let keeps_secrets = sync::keeps_local_secrets(&remote.payload, &self.st);
        save_state(&sync::keep_local_secrets(remote.payload, &self.st))?;
        println!(
            "已套用雲端那份（{}），原本的存在 {}",
            sync::timestamp(remote.updated_at),
            paths::app_dir().join("backup.before-sync.json").display()
        );
        if keeps_secrets {
            println!("這台的金鑰雲端沒有，下一輪（ladder sync）會傳上去");
            self.ss.synced(remote.update_time, Utc::now(), sync::Dir::FromCloud);
            self.ss.mark_dirty();
            return self.ss.save(&paths::sync_state()).map_err(|e| e.to_string());
        }
        self.finish(remote.update_time, sync::Dir::FromCloud)
    }
}

/// 狀態、Firebase 設定與一個有效的 session（用 GUI 存的 refreshToken 換）。
fn firebase() -> Result<Fb, String> {
    let _ = sync::secret::drop_legacy_password(&paths::app_dir());
    let st = state()?;
    let cfg = sync::FirebaseConfig::resolve(&st.settings, sync::BundledFirebase::load_beside_exe().as_ref())
        .ok_or("沒有 Firebase 專案設定：exe 旁沒有 firebase.json，設定裡也沒填專案 ID 與 Web API 金鑰")?;
    let ep = sync::Endpoints::default();
    let session = sync::resume(&ep, &cfg, &paths::firebase_session()).map_err(|e| match e {
        sync::SyncError::NotSignedIn => format!("這台還沒用 Google 登入：{SIGN_IN_IN_GUI}"),
        sync::SyncError::SignedOut(code) => format!("登入已失效（{code}），已清掉；{SIGN_IN_IN_GUI}重新登入"),
        other => other.to_string(),
    })?;
    let ss = sync::SyncState::load(&paths::sync_state());
    Ok(Fb { st, cfg, ep, session, ss })
}

/// 跑一輪，照決策表（上傳要帶前提條件、被別台搶先就重跑）；兩邊都改過時不自動決定。
fn sync_round() -> Res {
    let mut fb = firebase()?;
    let dirty = fb.ss.is_dirty(&fb.st);
    let local = sync::for_sync(&fb.st, &fb.st.exported_at);
    match sync::round(&fb.ep, &fb.cfg, &fb.session, &local, fb.ss.base.as_deref(), dirty, Utc::now()).map_err(|e| e.to_string())? {
        sync::Round::Nothing { base } => {
            println!("雲端跟這台一致，沒有要做的事");
            fb.finish(base, sync::Dir::NoChange)
        }
        sync::Round::Uploaded { base } => {
            println!("已上傳到 Firebase");
            fb.finish(base, sync::Dir::ToCloud)
        }
        sync::Round::Applied(remote) => fb.apply(remote),
        sync::Round::Conflict(_) => Err("這台跟雲端都改過：要用雲端的就跑 ladder sync pull，要用這台的就跑 ladder sync push --force".into()),
    }
}

fn sync_push(force: bool) -> Res {
    let mut fb = firebase()?;
    let remote = sync::pull(&fb.ep, &fb.cfg, &fb.session).map_err(|e| e.to_string())?;
    if let Some(r) = &remote
        && fb.ss.base.as_deref() != Some(r.update_time.as_str())
        && !force
    {
        return Err("雲端那份跟這台上次同步的不一樣（別台改過）：要用雲端的就跑 ladder sync pull，確定要蓋掉雲端就加 --force".into());
    }
    let pre = match &remote {
        Some(r) => sync::Precondition::UpdateTime(r.update_time.clone()),
        None => sync::Precondition::Absent,
    };
    fb.st.exported_at = backup::now_iso();
    let local = sync::for_sync(&fb.st, &fb.st.exported_at);
    let base = sync::push(&fb.ep, &fb.cfg, &fb.session, &local, Utc::now(), &pre).map_err(|e| match e {
        sync::SyncError::Precondition => "雲端剛被別台改過，再跑一次".to_string(),
        other => other.to_string(),
    })?;
    save_state(&fb.st)?;
    println!("已上傳到 Firebase");
    fb.finish(base, sync::Dir::ToCloud)
}

fn sync_pull() -> Res {
    let mut fb = firebase()?;
    let Some(remote) = sync::pull(&fb.ep, &fb.cfg, &fb.session).map_err(|e| e.to_string())? else {
        println!("雲端還沒有資料，先跑 ladder sync push");
        return Ok(());
    };
    fb.apply(remote)
}

fn update_check() -> Res {
    let state_path = paths::update_state();
    let mut us = update::State::load(&state_path);
    let now = Utc::now();
    let r = update::check(&update::github_api(), &update::PUBLIC_KEY, env!("CARGO_PKG_VERSION"));
    match &r {
        Ok(a) => us.record(now, &a.manifest),
        Err(_) => us.record_attempt(now),
    }
    let _ = us.save(&state_path);
    let a = r.map_err(|e| e.to_string())?;
    if a.newer {
        println!("有新版 {}（目前 {}）：{}", a.manifest.version, env!("CARGO_PKG_VERSION"), a.manifest.notes_for("zh-TW").unwrap_or(""));
        match update::self_install_dir() {
            Some(dir) => println!("可以自動下載安裝到 {}", dir.display()),
            None => println!("這份程式不是裝在 Program Files，請到下載頁更新：{}", update::releases_page()),
        }
    } else {
        println!("已經是最新版（{}）", env!("CARGO_PKG_VERSION"));
    }
    Ok(())
}
