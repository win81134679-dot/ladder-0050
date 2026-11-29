//! 歷史頁要的資料：模擬帳戶照引擎跑；我的帳戶照成交簿逐日推持倉（績效用時間加權，入金出金不算報酬）。

use chrono::NaiveDate;
use ladder_core::engine::{self, EngineError};
use ladder_core::ledger::{self, LedgerError};
use ladder_core::model::{Action, BackupPayload, Bar, Performance, Rules, Side, SimSetup, TradeKind};

/// 成交清單的一列。價位與金額都是真實價（元）；`shares` 正買負賣。
#[derive(Debug, Clone, PartialEq)]
pub struct Row {
    pub date: NaiveDate,
    pub label: &'static str,
    pub signal_close: Option<f64>,
    pub fill_date: Option<NaiveDate>,
    pub fill_price: Option<f64>,
    pub shares: f64,
    pub amount: f64,
    pub weight_before: f64,
    pub weight_after: f64,
    /// 這筆占當時總資產幾 %。
    pub share_of_equity: f64,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Series {
    pub dates: Vec<NaiveDate>,
    pub weight: Vec<f64>,
    pub price: Vec<f64>,
    pub guard: Vec<bool>,
    pub perf: Performance,
    pub rows: Vec<Row>,
}

pub fn simulated(bars: &[Bar], rules: &Rules, sim: &SimSetup) -> Result<Series, EngineError> {
    let res = engine::simulate(bars, rules, sim)?;
    let span = &bars[res.start..];
    let k = bars.last().map(|b| b.real_scale()).unwrap_or(1.0);
    let guard = engine::guard_days(bars, rules.guard, sim.start_date)?[res.start..].to_vec();
    let rows = res
        .fills
        .iter()
        .map(|f| {
            let t = span.iter().position(|b| b.date == f.date).unwrap_or(0);
            let deposit = f.action == Action::Deposit;
            Row {
                date: f.date,
                label: f.action.label(),
                signal_close: (!deposit).then_some(f.signal_close * k),
                fill_date: f.fill_date,
                fill_price: f.fill_date.filter(|_| !deposit).map(|_| f.fill_price * k),
                shares: f.shares_delta / k,
                amount: f.amount,
                weight_before: f.weight_before,
                weight_after: f.weight_after,
                share_of_equity: f.amount.abs() / res.equity[t].max(1e-9),
            }
        })
        .collect();
    Ok(Series {
        dates: span.iter().map(|b| b.date).collect(),
        weight: res.weight.clone(),
        price: span.iter().map(|b| b.close * k).collect(),
        guard,
        perf: engine::performance(&res.equity, span, sim.capital, rules.fee_buy),
        rows,
    })
}

fn kind_label(k: TradeKind) -> &'static str {
    match k {
        TradeKind::Add => "加碼",
        TradeKind::Cut => "減碼",
        TradeKind::ContribBuy => "入金買進",
        TradeKind::Derisk => "保護賣出",
        TradeKind::Restore => "保護買回",
        TradeKind::Manual => "自己決定",
    }
}

/// 從期初（或第一筆紀錄）那天起。帳戶什麼都沒填時是 `None`。
pub fn mine(bars: &[Bar], st: &BackupPayload) -> Option<Result<Series, LedgerError>> {
    let first = [st.opening.date, st.trades.iter().map(|t| t.date).min(), st.cash_moves.iter().map(|m| m.date).min()]
        .into_iter()
        .flatten()
        .min()?;
    let s = bars.iter().position(|b| b.date >= first)?;
    let span = &bars[s..];
    let at = |d: NaiveDate| {
        let trades: Vec<_> = st.trades.iter().filter(|t| t.date <= d).cloned().collect();
        let moves: Vec<_> = st.cash_moves.iter().filter(|m| m.date <= d).cloned().collect();
        ledger::position(&st.opening, &trades, &moves, &st.rules, bars)
    };
    let mut weight = Vec::with_capacity(span.len());
    let mut index = Vec::with_capacity(span.len());
    let (mut prev_eq, mut prev_dep) = (0.0f64, 0.0f64);
    for b in span {
        let p = match at(b.date) {
            Ok(p) => p,
            Err(e) => return Some(Err(e)),
        };
        let eq = p.shares * b.raw_close + p.cash;
        weight.push(if eq > 0.0 { p.shares * b.raw_close / eq } else { 0.0 });
        let flow = p.net_deposits - prev_dep;
        let last = index.last().copied().unwrap_or(1.0);
        index.push(if prev_eq > 0.0 { last * (eq - flow) / prev_eq } else { last });
        prev_eq = eq;
        prev_dep = p.net_deposits;
    }
    let mut rows = Vec::new();
    for t in &st.trades {
        let before: Vec<_> = st.trades.iter().filter(|x| x.date < t.date).cloned().collect();
        let moves: Vec<_> = st.cash_moves.iter().filter(|m| m.date <= t.date).cloned().collect();
        let Ok(pb) = ledger::position(&st.opening, &before, &moves, &st.rules, bars) else { continue };
        let mut with = before.clone();
        with.push(t.clone());
        let Ok(pa) = ledger::position(&st.opening, &with, &moves, &st.rules, bars) else { continue };
        let w = |sh: f64, cash: f64| {
            let e = sh * t.price + cash;
            if e > 0.0 { sh * t.price / e } else { 0.0 }
        };
        let gross = t.shares * t.price;
        let signed = if t.side == Side::Buy { 1.0 } else { -1.0 };
        rows.push(Row {
            date: t.date,
            label: kind_label(t.kind),
            signal_close: (t.signal_close > 0.0).then_some(t.signal_close),
            fill_date: Some(t.date),
            fill_price: Some(t.price),
            shares: signed * t.shares,
            amount: signed * gross,
            weight_before: w(pb.shares, pb.cash),
            weight_after: w(pa.shares, pa.cash),
            share_of_equity: gross / (pb.shares * t.price + pb.cash).max(1e-9),
        });
    }
    for m in &st.cash_moves {
        rows.push(Row {
            date: m.date,
            label: if m.amount >= 0.0 { "入金" } else { "出金" },
            signal_close: None,
            fill_date: Some(m.date),
            fill_price: None,
            shares: 0.0,
            amount: m.amount,
            weight_before: f64::NAN,
            weight_after: f64::NAN,
            share_of_equity: f64::NAN,
        });
    }
    rows.sort_by_key(|r| r.date);
    let guard = engine::guard_days(bars, st.rules.guard, first).map(|g| g[s..].to_vec()).unwrap_or_else(|_| vec![false; span.len()]);
    Some(Ok(Series {
        dates: span.iter().map(|b| b.date).collect(),
        weight,
        price: span.iter().map(|b| b.raw_close).collect(),
        guard,
        perf: engine::performance(&index, span, 1.0, st.rules.fee_buy),
        rows,
    }))
}

fn cell(x: Option<f64>, digits: usize) -> String {
    x.filter(|v| v.is_finite()).map(|v| format!("{v:.digits$}")).unwrap_or_default()
}

/// Excel 直接開得了的 CSV（UTF-8 帶 BOM）。
pub fn csv(rows: &[Row]) -> Vec<u8> {
    let mut out = String::from("\u{feff}日期,動作,訊號收盤,成交日,成交價,股數,金額,持股前,持股後\r\n");
    for r in rows {
        let pct = |w: f64| if w.is_finite() { format!("{:.1}%", w * 100.0) } else { String::new() };
        out.push_str(&format!(
            "{},{},{},{},{},{},{:.0},{},{}\r\n",
            r.date,
            r.label,
            cell(r.signal_close, 2),
            r.fill_date.map(|d| d.to_string()).unwrap_or_else(|| "下個交易日開盤".into()),
            cell(r.fill_price, 2),
            cell(Some(r.shares), 2),
            r.amount,
            pct(r.weight_before),
            pct(r.weight_after),
        ));
    }
    out.into_bytes()
}

#[cfg(test)]
mod tests {
    use super::*;
    use ladder_core::model::{CashMove, Opening, Trade};

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    fn flat(days: i64, price: f64) -> Vec<Bar> {
        (0..days).map(|i| Bar { date: d("2026-01-01") + chrono::Duration::days(i), open: price, close: price, raw_close: price }).collect()
    }

    #[test]
    fn deposits_do_not_count_as_return() {
        let bars = flat(300, 100.0);
        let st = BackupPayload {
            opening: Opening { date: Some(d("2026-01-01")), shares: 100.0, avg_cost: 100.0, cash: 10_000.0, ref_price: 0.0 },
            cash_moves: vec![CashMove { date: d("2026-03-01"), amount: 50_000.0, note: String::new() }],
            ..BackupPayload::default()
        };
        let s = mine(&bars, &st).unwrap().unwrap();
        assert_eq!(s.dates.len(), 300);
        assert!(s.perf.cagr.abs() < 1e-9, "價格沒動、只有入金：報酬是 0，不是 +250%");
        assert!((s.weight[0] - 0.5).abs() < 1e-9 && (s.weight[299] - 10_000.0 / 70_000.0).abs() < 1e-9);
        assert_eq!(s.rows.len(), 1);
        assert_eq!(s.rows[0].label, "入金");
    }

    #[test]
    fn a_trade_row_shows_weight_before_and_after() {
        let bars = flat(30, 100.0);
        let st = BackupPayload {
            opening: Opening { date: Some(d("2026-01-01")), shares: 100.0, avg_cost: 100.0, cash: 10_000.0, ref_price: 0.0 },
            trades: vec![Trade {
                id: "t1".into(),
                date: d("2026-01-10"),
                side: Side::Buy,
                shares: 50.0,
                price: 100.0,
                fee: Some(0.0),
                tax: None,
                kind: TradeKind::Add,
                signal_date: Some(d("2026-01-09")),
                signal_close: 100.0,
                note: String::new(),
            }],
            ..BackupPayload::default()
        };
        let s = mine(&bars, &st).unwrap().unwrap();
        let r = &s.rows[0];
        assert_eq!((r.label, r.shares, r.amount), ("加碼", 50.0, 5_000.0));
        assert!((r.weight_before - 0.5).abs() < 1e-9 && (r.weight_after - 0.75).abs() < 1e-9);
        assert!((r.share_of_equity - 0.25).abs() < 1e-9);
    }

    #[test]
    fn nothing_filled_means_no_history_of_mine() {
        assert!(mine(&flat(10, 100.0), &BackupPayload::default()).is_none());
    }

    #[test]
    fn csv_has_a_bom_and_one_line_per_row() {
        let bars = flat(300, 100.0);
        let s = simulated(&bars, &Rules::default(), &SimSetup { start_date: d("2026-01-01"), ..SimSetup::default() }).unwrap();
        let text = String::from_utf8(csv(&s.rows)).unwrap();
        assert!(text.starts_with('\u{feff}'));
        assert_eq!(text.lines().count(), 1 + s.rows.len());
    }
}
