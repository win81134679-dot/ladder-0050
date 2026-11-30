//! 持倉推導對 `docs\vectors\ledger_cases.json`（Python 正本產的 10 案）逐欄一致。

mod common;

use chrono::NaiveDate;
use ladder_core::ledger::{self, LedgerError};
use ladder_core::model::{Bar, CashMove, Opening, Rules, Trade};

#[test]
fn every_ledger_case_matches() {
    let v: serde_json::Value = serde_json::from_slice(&std::fs::read(common::vectors("ledger_cases.json")).unwrap()).unwrap();
    let bars: Vec<Bar> = v["bars"]
        .as_array()
        .unwrap()
        .iter()
        .map(|b| {
            let p = b["rawClose"].as_f64().unwrap();
            Bar { date: NaiveDate::parse_from_str(b["date"].as_str().unwrap(), "%Y-%m-%d").unwrap(), open: p, close: p, raw_close: p }
        })
        .collect();
    let cases = v["cases"].as_array().unwrap();
    assert_eq!(cases.len(), 10);
    for c in cases {
        let name = c["name"].as_str().unwrap();
        let rules: Rules = serde_json::from_value(c["rules"].clone()).unwrap();
        let opening: Opening = serde_json::from_value(c["opening"].clone()).unwrap();
        let trades: Vec<Trade> = serde_json::from_value(c["trades"].clone()).unwrap();
        let moves: Vec<CashMove> = serde_json::from_value(c["cashMoves"].clone()).unwrap();
        let got = ledger::position(&opening, &trades, &moves, &rules, &bars);
        if c.get("error").is_some() {
            assert!(matches!(got, Err(LedgerError::Oversold { .. })), "{name}：要是賣超錯誤，得到 {got:?}");
            continue;
        }
        let p = got.unwrap_or_else(|e| panic!("{name}：{e}"));
        let e = &c["expect"];
        let near = |field: &str, g: f64| {
            let w = e[field].as_f64().unwrap();
            assert!((g - w).abs() <= 1e-6, "{name}：{field} {g} vs {w}");
        };
        near("shares", p.shares);
        near("avgCost", p.avg_cost);
        near("costBasis", p.cost_basis);
        near("cash", p.cash);
        near("realizedPnl", p.realized_pnl);
        near("feesPaid", p.fees_paid);
        near("netDeposits", p.net_deposits);
        near("refPrice", p.ref_price);
        let invested = opening.shares * opening.avg_cost + opening.cash + p.net_deposits;
        assert!((p.invested() - invested).abs() <= 1e-6, "{name}：投入本金＝期初＋淨入金");
        assert!((p.total_pnl(100.0) - (p.shares * 100.0 + p.cash - invested)).abs() <= 1e-6, "{name}：總損益＝總資產−投入本金");
        let want_date = e["refDate"].as_str().unwrap();
        assert_eq!(p.ref_date.map(|d| d.to_string()).unwrap_or_default(), want_date, "{name}：refDate");
    }
}

#[test]
fn estimated_fee_has_discount_floor_and_minimum() {
    let rules = Rules { fee_discount: 0.28, min_fee: 1.0, ..Rules::default() };
    assert_eq!(ledger::est_fee(264.0, &rules), 1.0, "264 × 0.1425% × 0.28 不到 1 元，用下限");
    assert_eq!(ledger::est_fee(9120.0, &rules), 3.0, "9120 × 0.1425% × 0.28 = 3.6 捨去到 3");
    assert_eq!(ledger::est_tax(13305.6, &Rules::default()), 13.0, "0.1% 證交稅捨去到元");
}
