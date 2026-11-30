//! 截圖用的示範資料：0050 到 2026-11-27 的 ADJ 價（`docs\vectors\bars_0050_adj.json`，換算成那天收盤 92.40 的真實價位）
//! 加上一本小成交簿，讓首頁算出「加碼 76.00 買 721 股」那組數字。全部經過真的引擎與 Ledger，不寫死畫面上的數。

use std::path::PathBuf;

use chrono::{NaiveDate, NaiveDateTime, NaiveTime};
use ladder_core::finlab;
use ladder_core::model::{BackupPayload, Bar, CashMove, Opening, PendingBuy, Side, Trade, TradeKind};
use ladder_core::quote::{PriceKind, Quote, Source};
use ladder_core::sync::BundledFirebase;

use crate::args::Demo;
use crate::store::GuiState;

pub const LAST_CLOSE: f64 = 92.40;

/// 從 exe 往上找專案的 `docs\vectors`：示範模式只在 `desktop\target\` 底下跑。
/// 不在編譯時寫死路徑，發佈的 exe 裡才不會留下這台電腦的專案資料夾（`build-installer.ps1 -Release` 會檢查）。
fn bars_path() -> Result<PathBuf, String> {
    let exe = std::env::current_exe().map_err(|e| format!("找不到程式自己的位置：{e}"))?;
    exe.ancestors()
        .map(|dir| dir.join(r"docs\vectors\bars_0050_adj.json"))
        .find(|p| p.is_file())
        .ok_or_else(|| "找不到 docs\\vectors\\bars_0050_adj.json：示範模式只能從專案的 desktop\\target\\ 底下執行".into())
}

fn d(s: &str) -> NaiveDate {
    NaiveDate::parse_from_str(s, "%Y-%m-%d").expect("寫死的日期")
}

pub struct DemoData {
    pub payload: BackupPayload,
    pub bars: Vec<Bar>,
    pub fetched_at: String,
    pub gui: GuiState,
    pub clock: NaiveDateTime,
    pub quote: Quote,
}

pub fn load(which: Demo) -> Result<DemoData, String> {
    let path = bars_path()?;
    let mut bars = finlab::load_bars(&path).map_err(|e| format!("示範行情 {}：{e}", path.display()))?.bars;
    let scale = LAST_CLOSE / bars.last().ok_or("示範行情是空的")?.close;
    for b in &mut bars {
        b.raw_close = b.close * scale;
    }
    let mut p = BackupPayload::default();
    p.settings.finlab_token = "demo".into();
    p.settings.fugle_api_key = "demo".into();
    let filled = which != Demo::HomeEntry;
    if filled {
        p.opening = Opening { date: Some(d("2026-11-03")), shares: 2374.0, avg_cost: 88.12, cash: 117_572.0, ref_price: 0.0 };
    }
    let trade = |id: &str, date: &str, side: Side, shares: f64, price: f64, fee: f64, kind: TradeKind, signal: Option<(&str, f64)>, note: &str| Trade {
        id: id.into(),
        date: d(date),
        side,
        shares,
        price,
        fee: Some(fee),
        tax: None,
        kind,
        signal_date: signal.map(|s| d(s.0)),
        signal_close: signal.map(|s| s.1).unwrap_or(0.0),
        note: note.into(),
    };
    let ref_close = if which == Demo::HomeDue { 102.70 } else { 84.45 };
    p.trades = vec![
        trade("demo-1", "2026-11-05", Side::Sell, 100.0, 91.50, 13.0, TradeKind::Manual, None, "手動減一點"),
        trade("demo-2", "2026-11-21", Side::Buy, 321.0, 84.30, 38.0, TradeKind::Add, Some(("2026-11-20", ref_close)), "零股盤中"),
    ];
    if filled {
        p.cash_moves = vec![CashMove { date: d("2026-11-25"), amount: 10_000.0, note: "11 月入金".into() }];
    } else {
        p.trades.clear();
    }
    if which == Demo::HomePending {
        // 一筆還在下個交易日內（週五入金、週一開盤），一筆已經過期（11-25 入金、下個交易日 11-26 早過了）。
        p.pending_buys = vec![
            PendingBuy { id: "demo-pending-old".into(), date: d("2026-11-25"), shares: 100.0, amount: 100.0 * LAST_CLOSE },
            PendingBuy { id: "demo-pending-fresh".into(), date: d("2026-11-27"), shares: 50.0, amount: 50.0 * LAST_CLOSE },
        ];
    }
    p.exported_at = "2026-11-27T17:02:00+08:00".into();
    let clock = NaiveDateTime::new(d("2026-11-30"), NaiveTime::from_hms_opt(13, 12, 30).expect("合法時間"));
    let gui = GuiState { quota: Some(143.0), limit_size: Some(5000.0), ..GuiState::default() };
    if which == Demo::SettingsSignedIn {
        p.settings.firebase_email = "demo.user@gmail.com".into();
        p.settings.firebase_sync = true;
    }
    let quote = Quote { price: 91.80, kind: PriceKind::Trade, source: Source::Fugle, date: d("2026-11-30"), time: NaiveTime::from_hms_opt(13, 12, 0).expect("合法時間") };
    Ok(DemoData { payload: p, bars, fetched_at: "2026-11-27T17:02:00+08:00".into(), gui, clock, quote })
}

/// 已登入的示範畫面要有「上次同步」那一行。
pub fn sync_state(which: Demo) -> ladder_core::sync::SyncState {
    let mut s = ladder_core::sync::SyncState::default();
    if which == Demo::SettingsSignedIn {
        s.last_at = Some("2026-11-27T09:05:00Z".into());
        s.last_dir = Some(ladder_core::sync::Dir::ToCloud);
    }
    s
}

/// 示範模式的 exe 旁不一定有 firebase.json：給一份假的，同步區才畫得出「有設定 Google 登入」的樣子（示範模式不連網）。
pub fn bundled_firebase() -> BundledFirebase {
    BundledFirebase {
        project_id: "demo".into(),
        api_key: "demo".into(),
        desktop_client_id: "demo.apps.googleusercontent.com".into(),
        desktop_client_secret: String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn demo_bars_are_found_from_the_exe_under_target() {
        let data = load(Demo::Home).unwrap();
        assert!(data.bars.len() > 1000);
        assert!((data.bars.last().unwrap().raw_close - LAST_CLOSE).abs() < 1e-9);
    }
}
