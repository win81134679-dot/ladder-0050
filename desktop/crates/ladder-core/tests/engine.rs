//! 引擎對 Python 正本產的向量逐筆一致（五種規則＋兩種每月入金），加上「下一步」的行為。

mod common;

use chrono::NaiveDate;
use ladder_core::engine;
use ladder_core::finlab;
use ladder_core::model::{Account, Action, Bar, ContribPolicy, Contribution, Guard, RefMode, Rules, SimSetup, SizeMode};

fn d(s: &str) -> NaiveDate {
    NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
}

fn vector_bars() -> Vec<Bar> {
    finlab::load_bars(&common::vectors("bars_0050_adj.json")).unwrap().bars
}

fn guard_of(gd: u64) -> Guard {
    [Guard::None, Guard::BearStop, Guard::BearDerisk, Guard::FastStop, Guard::FastDerisk, Guard::WeeklyDerisk, Guard::WeeklyStop][gd as usize]
}

fn action_of(label: &str) -> Action {
    match label {
        "加碼" => Action::Add,
        "減碼" => Action::Cut,
        "保護：降持股" => Action::Derisk,
        "保護結束：買回" => Action::Restore,
        "DEPOSIT" => Action::Deposit,
        "CONTRIB_BUY" => Action::ContribBuy,
        other => panic!("向量裡有沒見過的動作 {other}"),
    }
}

fn round2(x: f64) -> f64 {
    format!("{x:.2}").parse().unwrap()
}

fn check_vector(name: &str) {
    let bars = vector_bars();
    let v: serde_json::Value = serde_json::from_slice(&std::fs::read(common::vectors(&format!("ladder_{name}.json"))).unwrap()).unwrap();
    let p = &v["params"];
    let f = |k: &str| p[k].as_f64().unwrap();
    let rules = Rules {
        drop_pct: f("x"),
        rise_pct: f("y"),
        add_frac: f("b"),
        cut_frac: f("u"),
        size_mode: match p["sz"].as_str().unwrap() {
            "pos" => SizeMode::Pos,
            "eq" => SizeMode::Eq,
            _ => SizeMode::Cap,
        },
        guard: guard_of(p["gd"].as_u64().unwrap()),
        floor_weight: p.get("floor").and_then(|x| x.as_f64()).unwrap_or(0.0),
        fee_buy: f("fee_buy"),
        fee_sell: f("fee_sell"),
        cash_rate_year: f("rate_year"),
        ..Rules::default()
    };
    let contribution = match p.get("contribution") {
        Some(c) => Contribution {
            amount: c["amount"].as_f64().unwrap(),
            day_of_month: c["day_of_month"].as_i64().unwrap() as i32,
            start_date: None,
            policy: serde_json::from_value::<ContribPolicy>(c["policy"].clone()).unwrap(),
        },
        None => Contribution::default(),
    };
    let sim = SimSetup { start_date: d(p["start"].as_str().unwrap()), capital: f("e0"), initial_weight: f("w0"), contribution };
    let res = engine::simulate(&bars, &rules, &sim).unwrap();
    let want = v["fills"].as_array().unwrap();
    assert_eq!(res.fills.len(), want.len(), "{name}：成交筆數");
    for (i, (g, w)) in res.fills.iter().zip(want).enumerate() {
        let ctx = format!("{name} 第 {} 筆（{}）", i + 1, w["date"]);
        assert_eq!(g.date, d(w["date"].as_str().unwrap()), "{ctx}：訊號日");
        assert_eq!(g.date, bars[res.start + w["bar"].as_u64().unwrap() as usize].date, "{ctx}：bar 索引");
        assert_eq!(g.action, action_of(w["action"].as_str().unwrap()), "{ctx}：動作");
        assert!((round2(g.signal_close) - w["signal_close"].as_f64().unwrap()).abs() <= 1e-6, "{ctx}：訊號收盤 {}", g.signal_close);
        assert_eq!(g.amount.round_ties_even() as i64, w["amount"].as_i64().unwrap(), "{ctx}：金額 {}", g.amount);
    }
    for s in v["samples"].as_array().unwrap() {
        let i = s["bar"].as_u64().unwrap() as usize;
        assert!((res.equity[i] - s["equity"].as_f64().unwrap()).abs() <= 0.01, "{name} 第 {i} 天資產 {} vs {}", res.equity[i], s["equity"]);
        assert!((res.weight[i] - s["weight"].as_f64().unwrap()).abs() <= 1e-9, "{name} 第 {i} 天持股 {} vs {}", res.weight[i], s["weight"]);
    }
    let fin = &v["final"];
    let last_close = bars.last().unwrap().close;
    assert_eq!(res.equity.len() as u64, fin["bars"].as_u64().unwrap(), "{name}：天數");
    assert!((res.shares * last_close + res.cash - fin["equity"].as_f64().unwrap()).abs() <= 0.01, "{name}：期末資產");
    assert!((res.weight.last().unwrap() - fin["weight"].as_f64().unwrap()).abs() <= 1e-9, "{name}：期末持股");
}

#[test]
fn vector_default() {
    check_vector("default");
}

#[test]
fn vector_noguard_eq() {
    check_vector("noguard_eq");
}

#[test]
fn vector_derisk_cap() {
    check_vector("derisk_cap");
}

#[test]
fn vector_fast_wk() {
    check_vector("fast_wk");
}

#[test]
fn vector_wk_stop() {
    check_vector("wk_stop");
}

#[test]
fn vector_contrib_keep() {
    check_vector("contrib_keep");
}

#[test]
fn vector_contrib_allcash() {
    check_vector("contrib_allcash");
}

#[test]
fn executed_fills_record_the_next_open() {
    let bars = vector_bars();
    let res = engine::simulate(&bars, &Rules::default(), &SimSetup::default()).unwrap();
    let last = bars.last().unwrap().date;
    for f in &res.fills {
        let t = bars.iter().position(|b| b.date == f.date).unwrap();
        if f.date == last {
            assert_eq!(f.fill_date, None, "最後一天的訊號還沒成交");
            continue;
        }
        assert_eq!(f.fill_date, Some(bars[t + 1].date), "訊號日的下一個交易日成交");
        assert_eq!(f.fill_price, bars[t + 1].open);
        assert_eq!(f.shares_delta > 0.0, f.amount > 0.0, "{}：買進股數為正、賣出為負", f.date);
    }
}

#[test]
fn deposit_day_is_first_trading_day_on_or_after_the_day_of_month() {
    let dates = [d("2026-01-02"), d("2026-01-05"), d("2026-01-06"), d("2026-01-20"), d("2026-02-02"), d("2026-02-03")];
    let hits: Vec<NaiveDate> = dates.iter().zip(engine::deposit_days(&dates, 5)).filter(|x| x.1).map(|x| *x.0).collect();
    assert_eq!(hits, vec![d("2026-01-05"), d("2026-02-03")], "2 月 5 號之後沒有交易日 → 用 2 月最後一個交易日");
    let first: Vec<bool> = engine::deposit_days(&dates, 1);
    assert_eq!(first, vec![true, false, false, false, true, false]);
}

/// 250 天平盤在 `flat`，最後一天收在 `last`；`scale` 倍的 ADJ（真實價 = ADJ／scale）。
fn flat_then(flat: f64, last: f64, scale: f64) -> Vec<Bar> {
    let start = d("2025-01-01");
    let mut bars: Vec<Bar> = (0..250)
        .map(|i| {
            let p = flat * scale;
            Bar { date: start + chrono::Duration::days(i), open: p, close: p, raw_close: flat }
        })
        .collect();
    bars.push(Bar { date: start + chrono::Duration::days(250), open: flat * scale, close: last * scale, raw_close: last });
    bars
}

fn sim_from_start() -> SimSetup {
    SimSetup { start_date: d("2025-01-01"), ..SimSetup::default() }
}

fn my_account() -> Account {
    Account { shares: 1000.0, cash: 100_000.0, ref_price: 100.0, ref_date: Some(d("2025-03-01")) }
}

#[test]
fn next_step_levels_come_from_my_reference_price_in_real_prices() {
    let bars = flat_then(100.0, 95.0, 8.0);
    let rules = Rules { guard: Guard::None, ..Rules::default() };
    let n = engine::next_step(&bars, &rules, &sim_from_start(), &my_account()).unwrap();
    assert!(n.uses_account);
    assert!((n.close - 95.0).abs() < 1e-9, "收盤用真實價，不是 ADJ");
    assert!((n.add_price - 90.0).abs() < 1e-9 && (n.cut_price - 120.0).abs() < 1e-9);
    assert!((n.add_amount - 50_000.0).abs() < 1e-6, "庫存 %：預備金的一半");
    assert_eq!(n.add_shares, 556, "50000／90 四捨五入");
    assert!((n.cut_amount - 24_000.0).abs() < 1e-6, "股票市值（用減碼價算）的 20%");
    assert_eq!(n.cut_shares, 200);
    assert!((n.weight_now - 95_000.0 / 195_000.0).abs() < 1e-12);
    assert!(n.weight_after_add > n.weight_now && n.weight_after_cut < n.weight_now);
    assert!(n.due.is_none(), "95 沒有到加碼價 90 也沒到減碼價 120");
}

#[test]
fn my_fill_price_mode_defaults_to_todays_close_when_account_has_no_reference() {
    let bars = flat_then(100.0, 95.0, 1.0);
    let acct = Account { ref_price: 0.0, ..my_account() };
    let rules = Rules { guard: Guard::None, ref_mode: RefMode::MyFillPrice, ..Rules::default() };
    let n = engine::next_step(&bars, &rules, &sim_from_start(), &acct).unwrap();
    assert!((n.ref_price - 95.0).abs() < 1e-9);
    assert!((n.add_price - 85.5).abs() < 1e-9);
}

#[test]
fn signal_close_mode_uses_the_strategys_reference_not_the_account_one() {
    let bars = flat_then(100.0, 95.0, 1.0);
    let sim = sim_from_start();
    for ledger_ref in [0.0, 50.0, 100.0, 500.0] {
        let acct = Account { ref_price: ledger_ref, ..my_account() };
        let n = engine::next_step(&bars, &Rules { guard: Guard::None, ..Rules::default() }, &sim, &acct).unwrap();
        assert!((n.ref_price - 100.0).abs() < 1e-9, "期初參考價 {ledger_ref} 不該影響：策略從起始日開盤 100 買進，之後沒有訊號");
        assert!((n.add_price - 90.0).abs() < 1e-9 && (n.cut_price - 120.0).abs() < 1e-9);
        assert!((n.shares - 1000.0).abs() < 1e-9 && (n.cash - 100_000.0).abs() < 1e-9, "股數與預備金仍用你的帳戶");
        assert!(n.uses_account && n.entry.is_none());
    }
}

#[test]
fn strategy_reference_on_a_signal_day_is_the_one_before_todays_signal() {
    let bars = flat_then(100.0, 89.0, 1.0);
    let rules = Rules { guard: Guard::None, ..Rules::default() };
    let wrong_ledger_ref = Account { ref_price: 500.0, ..my_account() };
    let n = engine::next_step(&bars, &rules, &sim_from_start(), &wrong_ledger_ref).unwrap();
    assert!((n.ref_price - 100.0).abs() < 1e-9, "simulate 在今天出訊號時已把參考價換成今天收盤，直接用會讓今天的到價判斷落空");
    assert_eq!(n.due.expect("收盤 89 ≤ 90，到加碼價").action, Action::Add);
    assert!((n.after_due.expect("到價那天").ref_price - 89.0).abs() < 1e-9);

    let mine = Rules { ref_mode: RefMode::MyFillPrice, ..rules };
    let n = engine::next_step(&bars, &mine, &sim_from_start(), &wrong_ledger_ref).unwrap();
    assert!((n.ref_price - 500.0).abs() < 1e-9, "我的成交價模式照舊用帳戶推出來的參考價");
    assert_eq!(n.due.expect("89 ≥ 500×0.8？不是，但 89 ≤ 450 是加碼").action, Action::Add);
}

#[test]
fn close_at_or_below_add_price_is_due_tomorrow() {
    let bars = flat_then(100.0, 89.0, 1.0);
    let rules = Rules { guard: Guard::None, ..Rules::default() };
    let due = engine::next_step(&bars, &rules, &sim_from_start(), &my_account()).unwrap().due.expect("到價了");
    assert_eq!(due.action, Action::Add);
    assert_eq!(due.date, bars.last().unwrap().date);
    assert!((due.amount - 50_000.0).abs() < 1e-6);
    assert!((due.shares_delta - 50_000.0 * (1.0 - rules.fee_buy) / 89.0).abs() < 1e-9, "扣手續費後買得到的股數");
    assert_eq!(due.fill_date, None, "還沒成交");
    assert!(due.weight_after > due.weight_before);
}

#[test]
fn due_day_also_gives_the_levels_after_the_fill() {
    let bars = flat_then(100.0, 89.0, 1.0);
    let rules = Rules { guard: Guard::None, ..Rules::default() };
    let n = engine::next_step(&bars, &rules, &sim_from_start(), &my_account()).unwrap();
    let due = n.due.expect("到價了");
    let a = n.after_due.expect("到價那天要給成交後的下一步");
    assert!((a.ref_price - 89.0).abs() < 1e-9, "成交後參考價是今天收盤");
    assert!((a.add_price - 80.10).abs() < 1e-9, "89×0.9＝80.1，往下取檔位");
    assert!((a.cut_price - 106.80).abs() < 1e-9, "89×1.2＝106.8，往上取檔位");
    assert!((a.weight_now - due.weight_after).abs() < 1e-12);
    assert!(a.due.is_none() && a.after_due.is_none());

    let quiet = engine::next_step(&flat_then(100.0, 95.0, 1.0), &rules, &sim_from_start(), &my_account()).unwrap();
    assert!(quiet.after_due.is_none(), "沒到價就沒有成交後的下一步");
}

#[test]
fn guard_blocks_buying_but_not_selling() {
    let bars = flat_then(100.0, 89.0, 1.0);
    let n = engine::next_step(&bars, &Rules::default(), &sim_from_start(), &my_account()).unwrap();
    assert!(n.guard.active, "收盤跌破 SMA200 且 SMA200 下彎 → 空頭保護");
    assert_eq!(n.guard.sma200_rising, Some(false));
    assert!(n.due.is_none(), "保護中到價也不加碼");

    let up = flat_then(100.0, 121.0, 1.0);
    let n = engine::next_step(&up, &Rules::default(), &sim_from_start(), &my_account()).unwrap();
    let due = n.due.expect("減碼價到了");
    assert_eq!(due.action, Action::Cut);
    assert!((due.amount + 0.2 * 1000.0 * 121.0).abs() < 1e-6);
    assert!((due.shares_delta + 200.0).abs() < 1e-9);
}

/// 向量行情換成 2026-11-27 收盤 92.40 的真實價位（跟 GUI 示範資料同一個換法）。
fn bars_scaled_to_92_40() -> Vec<Bar> {
    let mut bars = vector_bars();
    let scale = 92.40 / bars.last().unwrap().close;
    for b in &mut bars {
        b.raw_close = b.close * scale;
    }
    bars
}

fn four(x: f64) -> String {
    format!("{x:.4}")
}

#[test]
fn entry_plan_buys_the_most_whole_shares_inside_budget_including_the_fee() {
    let rules = Rules::default();
    let p = engine::entry_plan(50_000.0, 0.6865905936706739, 92.40, &rules);
    assert_eq!((p.shares, p.fee), (371, 48.0));
    assert!((p.cost - 34_280.40).abs() < 1e-9 && (p.cash_left - 15_671.60).abs() < 1e-9);
    let budget = 50_000.0 * 0.6865905936706739;
    assert!(p.cost + p.fee <= budget, "含費用在預算內");
    assert!((372.0 * 92.40) + ladder_core::ledger::est_fee(372.0 * 92.40, &rules) > budget, "再多 1 股就超過");

    let none = engine::entry_plan(50_000.0, 0.0, 92.40, &rules);
    assert_eq!((none.shares, none.fee, none.cash_left, none.weight), (0, 0.0, 50_000.0, 0.0));
    let tiny = engine::entry_plan(50.0, 1.0, 92.40, &rules);
    assert_eq!((tiny.shares, tiny.cash_left), (0, 50.0), "一股都買不起就不進場，也不收費");

    let fixed_fee = Rules { min_fee: 20.0, ..rules };
    let q = engine::entry_plan(10_000.0, 1.0, 100.0, &fixed_fee);
    assert_eq!(q.shares, 99, "100 股要 10,000 + 費 20 超過預算，退到 99 股");
}

#[test]
fn empty_account_gives_todays_entry_at_the_strategys_weight() {
    let bars = bars_scaled_to_92_40();
    let n = engine::next_step(&bars, &Rules::default(), &SimSetup::default(), &Account::default()).unwrap();
    assert!(!n.uses_account);
    let e = n.entry.expect("帳戶沒填要有進場試算");
    assert_eq!((e.shares, e.fee), (371, 48.0));
    assert_eq!(
        [four(e.capital), four(e.price), four(e.target_weight), four(e.cost), four(e.cash_left), four(e.weight)],
        ["50000.0000", "92.4000", "0.6866", "34280.4000", "15671.6000", "0.6863"]
    );
    assert_eq!([four(n.shares), four(n.cash), four(n.equity), four(n.weight_now)], ["371.0000", "15671.6000", "49952.0000", "0.6863"], "之後的帳戶是進場之後的");
    assert_eq!([four(n.ref_price), four(n.add_price), four(n.cut_price)], ["84.4500", "76.0000", "101.3500"], "跟 TradingView 版同一組價位");
    assert_eq!([n.add_shares, n.cut_shares], [103, 74]);
    assert_eq!([four(n.add_amount), four(n.weight_after_add)], ["7835.8000", "0.8213"]);
    assert_eq!([four(n.cut_amount), four(n.weight_after_cut)], ["7520.1700", "0.5649"]);
    assert!(n.due.is_none() && n.after_due.is_none());
}

#[test]
fn entry_numbers_on_the_raw_vector_prices() {
    let bars = vector_bars();
    let n = engine::next_step(&bars, &Rules::default(), &SimSetup::default(), &Account::default()).unwrap();
    let e = n.entry.unwrap();
    assert_eq!((four(e.price), e.shares, e.fee), ("731.5884".to_string(), 46, 47.0), "向量檔沒有 rawClose，真實價就是 ADJ 收盤");
    assert_eq!([four(e.target_weight), four(e.cash_left), four(e.weight)], ["0.6866", "16299.9350", "0.6737"]);
    assert_eq!([four(n.ref_price), four(n.add_price), four(n.cut_price)], ["668.6433", "601.7500", "802.4000"]);
    assert_eq!([n.add_shares, n.cut_shares], [14, 9]);
}

#[test]
fn entry_on_a_signal_day_uses_the_weight_after_the_fill_and_todays_close_as_reference() {
    let bars = flat_then(100.0, 89.0, 1.0);
    let rules = Rules { guard: Guard::None, ..Rules::default() };
    let n = engine::next_step(&bars, &rules, &sim_from_start(), &Account::default()).unwrap();
    let e = n.entry.unwrap();
    assert!(e.target_weight > 0.73 && e.target_weight < 0.74, "起始日買 50%（250 股），在 89 加碼預備金的一半之後約 73%：{}", e.target_weight);
    assert!(n.due.is_none() && n.after_due.is_none(), "進場試算不另外顯示到價橫幅");
    assert!((n.ref_price - 89.0).abs() < 1e-9, "到價那天，進場之後的下次加碼、減碼從今天收盤算");
    assert!((n.add_price - 80.10).abs() < 1e-9 && (n.cut_price - 106.80).abs() < 1e-9);
}

#[test]
fn performance_compares_with_buy_and_hold() {
    let bars = vector_bars();
    let rules = Rules::default();
    let sim = SimSetup::default();
    let res = engine::simulate(&bars, &rules, &sim).unwrap();
    let p = engine::performance(&res.equity, &bars[res.start..], sim.capital, rules.fee_buy);
    let span = &bars[res.start..];
    let years = (span.last().unwrap().date - span[0].date).num_days() as f64 / 365.25;
    assert!((p.years - years).abs() < 1e-12, "日曆年，不是交易日數÷252");
    let want = (res.equity.last().unwrap() / sim.capital).powf(1.0 / years) - 1.0;
    assert!((p.cagr - want).abs() < 1e-12);
    // 2026-11-27 TradingView 面板：年化 +10.8%、最大回撤 −32.1%；一直抱著 +13.5%、−52.4%。
    assert_eq!(format!("{:.1} {:.1} {:.1} {:.1}", p.cagr * 100.0, p.max_drawdown * 100.0, p.hold_cagr * 100.0, p.hold_max_drawdown * 100.0), "10.8 -32.1 13.5 -52.4");
    assert!(p.max_drawdown < 0.0 && p.hold_max_drawdown < p.max_drawdown, "抱著的回撤比較深");
    assert!(p.hold_cagr > p.cagr, "研究結論：年化輸一直抱著");
}

#[test]
fn start_after_data_is_an_error() {
    let bars = vector_bars();
    let sim = SimSetup { start_date: d("2030-01-01"), ..SimSetup::default() };
    assert_eq!(engine::simulate(&bars, &Rules::default(), &sim), Err(engine::EngineError::StartAfterData(d("2030-01-01"))));
    assert_eq!(engine::simulate(&[], &Rules::default(), &sim), Err(engine::EngineError::NoBars));
}

#[test]
fn guard_days_match_where_the_simulation_derisks_and_restores() {
    let bars = vector_bars();
    let rules = Rules { guard: Guard::BearDerisk, ..Rules::default() };
    let sim = SimSetup::default();
    let res = engine::simulate(&bars, &rules, &sim).unwrap();
    let g = engine::guard_days(&bars, rules.guard, sim.start_date).unwrap();
    assert_eq!(g.len(), bars.len());
    assert!(g[..res.start].iter().all(|x| !x), "起始日之前不算");
    assert!(g.iter().any(|x| *x), "2008 起的資料一定有空頭區段");
    let idx = |day: NaiveDate| bars.iter().position(|b| b.date == day).unwrap();
    let mut seen = 0;
    for f in &res.fills {
        let t = idx(f.date);
        match f.action {
            Action::Derisk => assert!(g[t] && !g[t - 1], "{}：降持股那天剛進保護", f.date),
            Action::Restore => assert!(!g[t] && g[t - 1], "{}：買回那天剛離開保護", f.date),
            _ => continue,
        }
        seen += 1;
    }
    assert!(seen >= 2, "至少一進一出");
}

#[test]
fn guard_days_never_coincide_with_an_add() {
    let bars = vector_bars();
    let res = engine::simulate(&bars, &Rules::default(), &SimSetup::default()).unwrap();
    let g = engine::guard_days(&bars, Guard::BearStop, SimSetup::default().start_date).unwrap();
    for f in res.fills.iter().filter(|f| f.action == Action::Add) {
        let t = bars.iter().position(|b| b.date == f.date).unwrap();
        assert!(!g[t], "{}：保護中不加碼", f.date);
    }
    assert!(engine::guard_days(&bars, Guard::None, SimSetup::default().start_date).unwrap().iter().all(|x| !x));
}
