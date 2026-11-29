//! 加減碼引擎：Python 正本 `guard_lab.reference()`（入金是 `contrib_lab.reference_contrib()`）的逐日版，
//! 語意跟 Android 的 `Engine.kt` 一樣。
//!
//! 收盤判斷、隔天開盤成交；起始日開盤買進 `initial_weight`；預備金每天計息；參考價＝上次訊號日的收盤（起始日用開盤）；
//! 加碼優先於減碼；保護生效時不加碼，降持股型的保護在開始與結束那天另外重設參考價；股數是連續值。
//! 每月入金在收盤判斷完加減碼之後入帳、不重設參考價，買進的部分隔天開盤排在加減碼那筆之後成交。

use chrono::{Datelike, NaiveDate};

use crate::indicators::{self, Market};
use crate::model::{Account, Action, Bar, ContribPolicy, Fill, Guard, GuardStatus, NextStep, Performance, Rules, SimResult, SimSetup, SizeMode};

const TRADING_DAYS: f64 = 252.0;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EngineError {
    NoBars,
    /// 起始日之後沒有任何一天的資料。
    StartAfterData(NaiveDate),
}

impl std::fmt::Display for EngineError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            EngineError::NoBars => write!(f, "沒有任何價格資料"),
            EngineError::StartAfterData(d) => write!(f, "{d} 之後沒有價格資料"),
        }
    }
}

impl std::error::Error for EngineError {}

pub fn daily_rate(rules: &Rules) -> f64 {
    (1.0 + rules.cash_rate_year).powf(1.0 / TRADING_DAYS) - 1.0
}

/// 第一個日期 ≥ `start` 的交易日。
pub fn start_index(bars: &[Bar], start: NaiveDate) -> Result<usize, EngineError> {
    if bars.is_empty() {
        return Err(EngineError::NoBars);
    }
    bars.iter().position(|b| b.date >= start).ok_or(EngineError::StartAfterData(start))
}

/// `out[t]`＝那天保護是否生效（`t < s` 一律 false）。快速崩跌型的「60 天」從起始日才開始算，跟正本一樣。
fn guard_series(mk: &Market, bars: &[Bar], guard: Guard, s: usize) -> Vec<bool> {
    let mut out = vec![false; bars.len()];
    let mut until: isize = -1;
    for t in s..bars.len() {
        let c = bars[t].close;
        if mk.crash[t] && matches!(guard, Guard::FastStop | Guard::FastDerisk) {
            until = t as isize + 60;
        }
        let below_wk = mk.weekly_ma52[t].is_some_and(|w| w > 0.0 && c < w);
        out[t] = match guard {
            Guard::None => false,
            Guard::BearStop | Guard::BearDerisk => mk.bear[t],
            Guard::FastStop | Guard::FastDerisk => until >= t as isize,
            Guard::WeeklyDerisk | Guard::WeeklyStop => below_wk,
        };
    }
    out
}

/// 每一天保護是否生效（跟 [`simulate`] 用的同一份判斷），歷史圖畫保護區段用。起始日之前一律 false。
pub fn guard_days(bars: &[Bar], guard: Guard, start: NaiveDate) -> Result<Vec<bool>, EngineError> {
    let s = start_index(bars, start)?;
    Ok(guard_series(&indicators::market(bars), bars, guard, s))
}

/// 每個月 `day_of_month` 號起的第一個交易日；那個月之後都沒有交易日就用該月最後一個交易日。
pub fn deposit_days(dates: &[NaiveDate], day_of_month: i32) -> Vec<bool> {
    let mut out = vec![false; dates.len()];
    let mut i = 0;
    while i < dates.len() {
        let mut j = i;
        while j < dates.len() && dates[j].year() == dates[i].year() && dates[j].month() == dates[i].month() {
            j += 1;
        }
        let hit = (i..j).find(|&k| dates[k].day() as i32 >= day_of_month).unwrap_or(j - 1);
        out[hit] = true;
        i = j;
    }
    out
}

#[derive(Debug, Clone, Copy)]
struct Exec {
    shares: f64,
    cash: f64,
    d_shares: f64,
}

/// 以價格 `p` 執行金額 `pend`（正買負賣），買受現金上限、賣受持股上限。
fn execute(sh: f64, cash: f64, pend: f64, p: f64, rules: &Rules) -> Exec {
    if pend > 0.0 {
        let b = pend.min(cash);
        let got = b * (1.0 - rules.fee_buy) / p;
        Exec { shares: sh + got, cash: cash - b, d_shares: got }
    } else if pend < 0.0 {
        let ss = sh.min(-pend / p);
        Exec { shares: sh - ss, cash: cash + ss * p * (1.0 - rules.fee_sell), d_shares: -ss }
    } else {
        Exec { shares: sh, cash, d_shares: 0.0 }
    }
}

fn weight(sh: f64, cash: f64, p: f64) -> f64 {
    let v = sh * p;
    if v + cash > 0.0 { v / (v + cash) } else { 0.0 }
}

fn buy_amount(rules: &Rules, sim: &SimSetup, sh: f64, cash: f64, price: f64) -> f64 {
    match rules.size_mode {
        SizeMode::Cap => rules.add_frac * sim.capital,
        SizeMode::Eq => rules.add_frac * (sh * price + cash),
        SizeMode::Pos => rules.add_frac * cash,
    }
}

fn sell_amount(rules: &Rules, sim: &SimSetup, sh: f64, cash: f64, price: f64) -> f64 {
    match rules.size_mode {
        SizeMode::Cap => rules.cut_frac * sim.capital,
        SizeMode::Eq => rules.cut_frac * (sh * price + cash),
        SizeMode::Pos => rules.cut_frac * sh * price,
    }
}

pub fn simulate(bars: &[Bar], rules: &Rules, sim: &SimSetup) -> Result<SimResult, EngineError> {
    let s = start_index(bars, sim.start_date)?;
    let n = bars.len();
    let mk = indicators::market(bars);
    let gser = guard_series(&mk, bars, rules.guard, s);
    let dates: Vec<NaiveDate> = bars.iter().map(|b| b.date).collect();
    let contrib = sim.contribution;
    let deposits = deposit_days(&dates, contrib.day_of_month);
    let (rate, cap, w0) = (daily_rate(rules), sim.capital, sim.initial_weight);
    let mut cash: f64 = cap;
    let mut sh: f64 = 0.0;
    let mut pend: f64 = 0.0;
    let mut cpend: f64 = 0.0;
    let mut ref_price: f64 = 0.0;
    let mut gact = false;
    let mut pend_idx: Option<usize> = None;
    let mut cpend_idx: Option<usize> = None;
    let mut fills: Vec<Fill> = Vec::new();
    let (mut equity, mut weights) = (Vec::with_capacity(n - s), Vec::with_capacity(n - s));
    for t in s..n {
        let (o, c) = (bars[t].open, bars[t].close);
        if t == s {
            let amt = w0 * cap;
            sh = amt * (1.0 - rules.fee_buy) / o;
            cash -= amt;
            ref_price = o;
        } else {
            for (idx, amount) in [(pend_idx.take(), pend), (cpend_idx.take(), cpend)] {
                let Some(i) = idx else { continue };
                let before = weight(sh, cash, o);
                let ex = execute(sh, cash, amount, o, rules);
                let f = &mut fills[i];
                f.shares_delta = ex.d_shares;
                f.weight_before = before;
                f.weight_after = weight(ex.shares, ex.cash, o);
                f.fill_date = Some(bars[t].date);
                f.fill_price = o;
                sh = ex.shares;
                cash = ex.cash;
            }
        }
        pend = 0.0;
        cpend = 0.0;
        cash *= 1.0 + rate;
        let e = sh * c + cash;
        let gnow = gser[t];
        let derisk = rules.guard.derisk();
        let on = gnow && !gact && derisk;
        let off = !gnow && gact && derisk;
        gact = gnow;
        let dn = !gnow && c <= ref_price * (1.0 - rules.drop_pct);
        let up = !dn && c >= ref_price * (1.0 + rules.rise_pct);
        let mut action = None;
        if dn {
            pend = buy_amount(rules, sim, sh, cash, c);
            ref_price = c;
            action = Some(Action::Add);
        } else if up {
            pend = -sell_amount(rules, sim, sh, cash, c);
            ref_price = c;
            action = Some(Action::Cut);
        }
        if on {
            pend = (rules.floor_weight * e - sh * c).min(0.0);
            ref_price = c;
            action = Some(Action::Derisk);
        } else if off {
            pend = (w0 * e - sh * c).max(0.0);
            ref_price = c;
            action = Some(Action::Restore);
        }
        if let Some(action) = action {
            let ex = execute(sh, cash, pend, c, rules);
            fills.push(Fill {
                date: bars[t].date,
                action,
                signal_close: c,
                amount: pend,
                shares_delta: ex.d_shares,
                weight_before: weight(sh, cash, c),
                weight_after: weight(ex.shares, ex.cash, c),
                fill_date: None,
                fill_price: 0.0,
            });
            pend_idx = Some(fills.len() - 1);
        }
        let mut eq = e;
        let deposit_today = contrib.amount > 0.0
            && deposits[t]
            && t > s
            && t + 1 < n
            && contrib.start_date.is_none_or(|from| bars[t].date >= from);
        if deposit_today {
            let w = if e > 0.0 { sh * c / e } else { w0 };
            cash += contrib.amount;
            eq += contrib.amount;
            let date = bars[t].date;
            fills.push(Fill {
                date,
                action: Action::Deposit,
                signal_close: c,
                amount: contrib.amount,
                shares_delta: 0.0,
                weight_before: w,
                weight_after: sh * c / eq,
                fill_date: Some(date),
                fill_price: 0.0,
            });
            let buy = match contrib.policy {
                ContribPolicy::AllCash => 0.0,
                ContribPolicy::SplitInitial => contrib.amount * w0,
                ContribPolicy::KeepWeight => contrib.amount * w,
                ContribPolicy::GuardAware => {
                    if gnow {
                        0.0
                    } else {
                        contrib.amount * w
                    }
                }
            };
            if buy > 0.0 {
                cpend = buy;
                let ex = execute(sh, cash, buy, c, rules);
                fills.push(Fill {
                    date,
                    action: Action::ContribBuy,
                    signal_close: c,
                    amount: buy,
                    shares_delta: ex.d_shares,
                    weight_before: weight(sh, cash, c),
                    weight_after: weight(ex.shares, ex.cash, c),
                    fill_date: None,
                    fill_price: 0.0,
                });
                cpend_idx = Some(fills.len() - 1);
            }
        }
        equity.push(eq);
        weights.push(if eq > 0.0 { sh * c / eq } else { 0.0 });
    }
    Ok(SimResult { start: s, fills, equity, weight: weights, shares: sh, cash, ref_price, guard_active: gact })
}

fn guard_status(mk: &Market, guard: Guard, gnow: bool, scale: f64) -> GuardStatus {
    let last = mk.sma200.len() - 1;
    let s200 = mk.sma200[last];
    let rising = match (s200, last.checked_sub(20).and_then(|p| mk.sma200[p])) {
        (Some(a), Some(b)) => Some(a > b),
        _ => None,
    };
    let (name, trigger) = match guard {
        Guard::None => ("沒有啟用保護", ""),
        Guard::BearStop => ("空頭停止加碼", "收盤在 SMA200 下且 SMA200 下彎"),
        Guard::BearDerisk => ("空頭降持股", "收盤在 SMA200 下且 SMA200 下彎"),
        Guard::FastStop => ("急殺停止加碼", "20 日內跌 15% 後 60 天內"),
        Guard::FastDerisk => ("急殺降持股", "20 日內跌 15% 後 60 天內"),
        Guard::WeeklyDerisk => ("跌破週 SMA52 降持股", "收盤在週 SMA52 下"),
        Guard::WeeklyStop => ("跌破週 SMA52 停止加碼", "收盤在週 SMA52 下"),
    };
    let detail = if guard == Guard::None {
        name.to_string()
    } else if gnow {
        format!("{name}：已觸發（{trigger}）")
    } else {
        format!("{name}：沒有觸發")
    };
    GuardStatus { active: gnow, sma200: s200.map(|v| v * scale), sma200_rising: rising, detail }
}

/// 最後一天收盤之後的下一步，價位全部換成真實價（ADJ × 最後一天 rawClose／close）。
/// 帳戶有填（股數或預備金 > 0）就用它，參考價沒填用今天收盤；沒填帳戶就用模擬帳戶。
/// 保護的「剛觸發／剛結束」用前一天的狀態判斷，因為真實帳戶沒有模擬的狀態可看。
pub fn next_step(bars: &[Bar], rules: &Rules, sim: &SimSetup, account: &Account) -> Result<NextStep, EngineError> {
    let s0 = start_index(bars, sim.start_date)?;
    let mk = indicators::market(bars);
    let last = bars.len() - 1;
    let last_bar = bars[last];
    let k = last_bar.real_scale();
    let close = last_bar.raw_close;
    let uses_account = account.is_set();
    let (sh, cash, r) = if uses_account {
        (account.shares, account.cash, if account.ref_price > 0.0 { account.ref_price } else { close })
    } else {
        let res = simulate(bars, rules, sim)?;
        (res.shares / k, res.cash, res.ref_price * k)
    };
    let e = sh * close + cash;
    let weight_now = if e > 0.0 { sh * close / e } else { 0.0 };
    let g = guard_series(&mk, bars, rules.guard, s0);
    let gnow = g[last];
    let gprev = last > s0 && g[last - 1];

    // 顯示的價位對齊成交檔位：收盤價一定在檔位上，所以「收盤 ≤ 門檻」等於「收盤 ≤ 往下取的那一檔」，規則不變。
    let add_threshold = r * (1.0 - rules.drop_pct);
    let cut_threshold = r * (1.0 + rules.rise_pct);
    let add_price = tick_floor(add_threshold);
    let add_amount = buy_amount(rules, sim, sh, cash, add_price).min(cash);
    let after_add = execute(sh, cash, add_amount, add_price, rules);
    let cut_price = tick_ceil(cut_threshold);
    let cut_amount = sell_amount(rules, sim, sh, cash, cut_price).min(sh * cut_price);
    let after_cut = execute(sh, cash, -cut_amount, cut_price, rules);

    let dn = !gnow && close <= add_threshold;
    let up = !dn && close >= cut_threshold;
    let derisk = rules.guard.derisk();
    let mut action = None;
    let mut pend = 0.0;
    if dn {
        action = Some(Action::Add);
        pend = buy_amount(rules, sim, sh, cash, close).min(cash);
    } else if up {
        action = Some(Action::Cut);
        pend = -sell_amount(rules, sim, sh, cash, close).min(sh * close);
    }
    if derisk && gnow && !gprev {
        action = Some(Action::Derisk);
        pend = (rules.floor_weight * e - sh * close).min(0.0);
    } else if derisk && !gnow && gprev {
        action = Some(Action::Restore);
        pend = (sim.initial_weight * e - sh * close).max(0.0);
    }
    let mut after: Option<Account> = None;
    let due = action.filter(|_| pend.abs() > 0.0).map(|action| {
        let ex = execute(sh, cash, pend, close, rules);
        after = Some(Account { shares: ex.shares, cash: ex.cash, ref_price: close, ref_date: Some(last_bar.date) });
        Fill {
            date: last_bar.date,
            action,
            signal_close: close,
            amount: pend,
            shares_delta: ex.d_shares,
            weight_before: weight_now,
            weight_after: weight(ex.shares, ex.cash, close),
            fill_date: None,
            fill_price: 0.0,
        }
    });

    Ok(NextStep {
        as_of: last_bar.date,
        close,
        ref_price: r,
        uses_account,
        shares: sh,
        cash,
        weight_now,
        equity: e,
        add_price,
        add_shares: (add_amount / add_price).round() as i64,
        add_amount,
        weight_after_add: weight(after_add.shares, after_add.cash, add_price),
        cut_price,
        cut_shares: (cut_amount / cut_price).round() as i64,
        cut_amount,
        weight_after_cut: weight(after_cut.shares, after_cut.cash, cut_price),
        guard: guard_status(&mk, rules.guard, gnow, k),
        due,
        after_due: match after {
            Some(acc) => {
                let mut n = next_step(bars, rules, sim, &acc)?;
                n.due = None;
                n.after_due = None;
                Some(Box::new(n))
            }
            None => None,
        },
    })
}

/// 年化用 252 個交易日；`equity` 與 `bars` 都從起始日起、等長。
/// 一直抱著＝起始日開盤全買、扣買進手續費。最大回撤是負數，起始資金算進峰值。
pub fn performance(equity: &[f64], bars: &[Bar], capital: f64, fee_buy: f64) -> Performance {
    assert!(equity.len() == bars.len() && !equity.is_empty(), "equity 與 bars 要等長且不為空");
    // 用日曆年：台股一年約 245 個交易日，用 252 會把年數算少、年化算高（TradingView 也用日曆時間）。
    let days = (bars.last().unwrap().date - bars[0].date).num_days().max(1);
    let years = days as f64 / 365.25;
    let units = capital * (1.0 - fee_buy) / bars[0].open;
    let hold: Vec<f64> = bars.iter().map(|b| units * b.close).collect();
    let mdd = |xs: &[f64]| {
        let mut peak = capital;
        let mut worst = 0.0f64;
        for &x in xs {
            peak = peak.max(x);
            worst = worst.min(x / peak - 1.0);
        }
        worst
    };
    let cagr = |end: f64| (end / capital).powf(1.0 / years) - 1.0;
    Performance {
        cagr: cagr(*equity.last().unwrap()),
        max_drawdown: mdd(equity),
        hold_cagr: cagr(*hold.last().unwrap()),
        hold_max_drawdown: mdd(&hold),
        years,
    }
}

/// 台股 ETF 的升降單位：未滿 50 元 0.01、50 元以上 0.05（證交所 ETF 交易制度）。
pub fn tick_size(price: f64) -> f64 {
    if price < 50.0 { 0.01 } else { 0.05 }
}

/// 不高於 `price` 的最高一檔。
pub fn tick_floor(price: f64) -> f64 {
    let t = tick_size(price);
    (((price + 1e-9) / t).floor() * t * 100.0).round() / 100.0
}

/// 不低於 `price` 的最低一檔。
pub fn tick_ceil(price: f64) -> f64 {
    let t = tick_size(price);
    (((price - 1e-9) / t).ceil() * t * 100.0).round() / 100.0
}

#[cfg(test)]
mod tick_tests {
    use super::*;

    #[test]
    fn matches_the_tradingview_panel_for_2026_11_27() {
        assert_eq!(tick_floor(84.45 * 0.9), 76.00);
        assert_eq!(tick_ceil(84.45 * 1.2), 101.35);
    }

    #[test]
    fn on_tick_values_stay_put_despite_float_noise() {
        assert_eq!(tick_floor(100.0 * (1.0 - 0.1)), 90.00);
        assert_eq!(tick_ceil(100.0 * (1.0 + 0.2)), 120.00);
        assert_eq!(tick_floor(89.99), 89.95);
    }

    #[test]
    fn below_fifty_uses_one_cent() {
        assert_eq!(tick_floor(45.019), 45.01);
        assert_eq!(tick_ceil(45.011), 45.02);
    }
}
