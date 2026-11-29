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
        #[command(subcommand)]
        cmd: SyncCmd,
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
    /// 把本機設定上傳；雲端比較新時要加 --force。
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
        Cmd::Sync { cmd: SyncCmd::Push { force } } => sync_push(force),
        Cmd::Sync { cmd: SyncCmd::Pull } => sync_pull(),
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

/// 跟 GUI 的 `merge_token` 同一條：沒帶 FinLab token 就用這台的；登入的 Google 帳號（顯示用）一律是這台的。
fn merge_token(mut incoming: BackupPayload, local: &BackupPayload) -> BackupPayload {
    if incoming.settings.finlab_token.is_empty() {
        incoming.settings.finlab_token = local.settings.finlab_token.clone();
    }
    incoming.settings.firebase_email = local.settings.firebase_email.clone();
    incoming
}

fn import(file: &Path) -> Res {
    let local = state()?;
    let incoming = backup::load(file).map_err(|e| e.to_string())?;
    let merged = merge_token(incoming, &local);
    save_state(&merged)?;
    println!("已從 {} 匯入：{} 筆成交、{} 筆入出金", file.display(), merged.trades.len(), merged.cash_moves.len());
    Ok(())
}

const SIGN_IN_IN_GUI: &str = "先在 ladder-gui 的設定 → 備份與同步按「用 Google 登入」";

/// 狀態、Firebase 設定與一個有效的 session（用 GUI 存的 refreshToken 換）。
fn firebase() -> Result<(BackupPayload, sync::FirebaseConfig, sync::Endpoints, sync::Session), String> {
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
    Ok((st, cfg, ep, session))
}

fn sync_push(force: bool) -> Res {
    let (mut st, cfg, ep, session) = firebase()?;
    let remote = sync::pull(&ep, &cfg, &session).map_err(|e| e.to_string())?;
    if sync::decide(sync::local_updated(&st), remote.as_ref().map(|r| r.updated_at)) == sync::Decision::Download && !force {
        return Err("雲端那份比本機新：要用雲端的就跑 ladder sync pull，確定要蓋掉雲端就加 --force".into());
    }
    let now = Utc::now();
    st.exported_at = backup::now_iso();
    sync::push(&ep, &cfg, &session, &backup::for_export(&st, &st.exported_at), now).map_err(|e| e.to_string())?;
    save_state(&st)?;
    println!("已上傳到 Firebase（{}）", sync::timestamp(now));
    Ok(())
}

fn sync_pull() -> Res {
    let (st, cfg, ep, session) = firebase()?;
    let Some(remote) = sync::pull(&ep, &cfg, &session).map_err(|e| e.to_string())? else {
        println!("雲端還沒有資料，先跑 ladder sync push");
        return Ok(());
    };
    sync::keep_before_sync(&paths::app_dir(), &st).map_err(|e| e.to_string())?;
    save_state(&merge_token(remote.payload, &st))?;
    println!(
        "已套用雲端那份（{}），原本的存在 {}",
        sync::timestamp(remote.updated_at),
        paths::app_dir().join("backup.before-sync.json").display()
    );
    Ok(())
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
