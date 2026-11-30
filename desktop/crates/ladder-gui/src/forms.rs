//! 帳戶頁的三張表單：記一筆成交、入金出金、期初持倉。欄位是使用者打的字，送出時才解析成核心的型別（只在這裡驗）。

use chrono::{Datelike, NaiveDate, Weekday};
use ladder_core::ledger;
use ladder_core::model::{Bar, CashMove, ContribPolicy, Guard, Opening, Rules, Side, Trade, TradeKind};

pub fn parse_num(s: &str) -> Option<f64> {
    let t: String = s.trim().chars().filter(|c| *c != ',' && *c != '，').collect();
    if t.is_empty() {
        return None;
    }
    t.parse::<f64>().ok().filter(|x| x.is_finite())
}

pub fn parse_date(s: &str) -> Option<NaiveDate> {
    NaiveDate::parse_from_str(s.trim(), "%Y-%m-%d").ok()
}

fn num_text(x: f64) -> String {
    if (x - x.round()).abs() < 1e-9 { format!("{x:.0}") } else { format!("{x}") }
}

pub const KINDS: [TradeKind; 6] = [TradeKind::Add, TradeKind::Cut, TradeKind::ContribBuy, TradeKind::Derisk, TradeKind::Restore, TradeKind::Manual];

pub fn kind_label(k: TradeKind) -> &'static str {
    match k {
        TradeKind::Add => "加碼",
        TradeKind::Cut => "減碼",
        TradeKind::ContribBuy => "入金買進",
        TradeKind::Derisk => "保護賣出",
        TradeKind::Restore => "保護買回",
        TradeKind::Manual => "自己決定",
    }
}

pub fn default_side(k: TradeKind) -> Side {
    match k {
        TradeKind::Cut | TradeKind::Derisk => Side::Sell,
        _ => Side::Buy,
    }
}

/// 類型決定買賣；只有「自己決定」能自己選。
pub fn side_locked(k: TradeKind) -> bool {
    k != TradeKind::Manual
}

/// 只有照加碼／減碼訊號做的成交才有訊號日與訊號收盤。
pub fn has_signal(k: TradeKind) -> bool {
    matches!(k, TradeKind::Add | TradeKind::Cut)
}

#[derive(Debug, Clone, PartialEq)]
pub struct TradeForm {
    /// 改既有的那一筆時是它的 id。
    pub id: Option<String>,
    /// 從「入金待買」橫幅進來的，存成功後要清掉的那一筆待買。
    pub pending_id: Option<String>,
    /// 從首頁進場卡進來的：送出這筆成交時才一起存成期初，取消就什麼都不改。
    pub entry_opening: Option<Opening>,
    pub kind: TradeKind,
    pub side: Side,
    pub date: String,
    pub shares: String,
    pub price: String,
    /// 成交價欄的提示字用的今收；不預填成價格，免得沒改就把 App 算的價當成你的成交價存進去。
    pub close_hint: Option<f64>,
    pub fee: String,
    /// 使用者改過費稅欄就不再自動估。
    pub fee_edited: bool,
    pub tax: String,
    pub tax_edited: bool,
    pub signal_date: String,
    pub signal_close: String,
    pub signal_edited: bool,
    pub note: String,
}

impl TradeForm {
    pub fn new(kind: TradeKind, today: NaiveDate, shares: Option<f64>, close_hint: Option<f64>) -> TradeForm {
        TradeForm {
            id: None,
            pending_id: None,
            entry_opening: None,
            kind,
            side: default_side(kind),
            date: today.to_string(),
            shares: shares.map(num_text).unwrap_or_default(),
            price: String::new(),
            close_hint,
            fee: String::new(),
            fee_edited: false,
            tax: String::new(),
            tax_edited: false,
            signal_date: String::new(),
            signal_close: String::new(),
            signal_edited: false,
            note: String::new(),
        }
    }

    pub fn edit(t: &Trade) -> TradeForm {
        TradeForm {
            id: Some(t.id.clone()),
            pending_id: None,
            entry_opening: None,
            kind: t.kind,
            side: t.side,
            date: t.date.to_string(),
            shares: num_text(t.shares),
            price: format!("{:.2}", t.price),
            close_hint: None,
            fee: t.fee.map(num_text).unwrap_or_default(),
            fee_edited: t.fee.is_some(),
            tax: t.tax.map(num_text).unwrap_or_default(),
            tax_edited: t.tax.is_some(),
            signal_date: t.signal_date.map(|d| d.to_string()).unwrap_or_default(),
            signal_close: if t.signal_close > 0.0 { format!("{:.2}", t.signal_close) } else { String::new() },
            signal_edited: true,
            note: t.note.clone(),
        }
    }

    pub fn price_hint(&self) -> String {
        match self.close_hint {
            Some(c) => format!("實際成交價（今收 {c:.2}）"),
            None => "實際成交價".to_string(),
        }
    }

    /// 日期落在週六、週日時的提示（不擋，國定假日 App 不知道）。
    pub fn weekend_hint(&self) -> Option<String> {
        let d = parse_date(&self.date)?;
        matches!(d.weekday(), Weekday::Sat | Weekday::Sun).then(|| format!("{} 是{}，不是交易日；確定嗎？", d.format("%m-%d"), crate::fmt::weekday_cn(d)))
    }

    pub fn set_kind(&mut self, k: TradeKind) {
        if k != self.kind {
            self.kind = k;
            self.side = default_side(k);
            self.signal_edited = false;
        }
    }

    /// 沒改過的費、稅、訊號欄跟著股數、價格、日期重估。
    pub fn refresh_estimates(&mut self, rules: &Rules, bars: &[Bar]) {
        let gross = parse_num(&self.shares).unwrap_or(0.0) * parse_num(&self.price).unwrap_or(0.0);
        if !self.fee_edited {
            self.fee = if gross > 0.0 { num_text(ledger::est_fee(gross, rules)) } else { String::new() };
        }
        if !self.tax_edited {
            self.tax = if gross > 0.0 && self.side == Side::Sell { num_text(ledger::est_tax(gross, rules)) } else { String::new() };
        }
        if !self.signal_edited {
            match (has_signal(self.kind), parse_date(&self.date).and_then(|d| ledger::signal_for(bars, d))) {
                (true, Some((d, c))) => {
                    self.signal_date = d.to_string();
                    self.signal_close = format!("{c:.2}");
                }
                _ => {
                    self.signal_date.clear();
                    self.signal_close.clear();
                }
            }
        }
    }

    pub fn build(&self, new_id: impl FnOnce() -> String) -> Result<Trade, String> {
        let date = parse_date(&self.date).ok_or("日期請寫成 2026-11-21")?;
        let shares = parse_num(&self.shares).filter(|x| *x > 0.0).ok_or("股數要大於 0")?;
        let price = parse_num(&self.price).filter(|x| *x > 0.0).ok_or("成交價要大於 0")?;
        let money = |s: &str, what: &str| -> Result<Option<f64>, String> {
            match s.trim() {
                "" => Ok(None),
                t => parse_num(t).filter(|x| *x >= 0.0).map(Some).ok_or(format!("{what}要是 0 以上的數字")),
            }
        };
        let fee = if self.fee_edited { money(&self.fee, "手續費")? } else { None };
        let tax = if self.side == Side::Sell && self.tax_edited { money(&self.tax, "證交稅")? } else { None };
        let (signal_date, signal_close) = if has_signal(self.kind) {
            let d = match self.signal_date.trim() {
                "" => None,
                s => Some(parse_date(s).ok_or("訊號日請寫成 2026-11-20")?),
            };
            (d, parse_num(&self.signal_close).filter(|x| *x > 0.0).unwrap_or(0.0))
        } else {
            (None, 0.0)
        };
        Ok(Trade {
            id: self.id.clone().unwrap_or_else(new_id),
            date,
            side: self.side,
            shares,
            price,
            fee,
            tax,
            kind: self.kind,
            signal_date,
            signal_close,
            note: self.note.trim().to_string(),
        })
    }
}

pub fn policy_label(p: ContribPolicy) -> &'static str {
    match p {
        ContribPolicy::AllCash => "全進預備金",
        ContribPolicy::SplitInitial => "照起始比例買",
        ContribPolicy::KeepWeight => "維持持股比例",
        ContribPolicy::GuardAware => "保護中全進預備金",
    }
}

pub fn guard_name(g: Guard) -> &'static str {
    match g {
        Guard::None => "不保護",
        Guard::BearStop => "空頭停止加碼",
        Guard::BearDerisk => "空頭時降持股",
        Guard::FastStop => "20 日內跌 15% 後 60 天停止加碼",
        Guard::FastDerisk => "20 日內跌 15% 後 60 天降持股",
        Guard::WeeklyStop => "跌破週 SMA52 停止加碼",
        Guard::WeeklyDerisk => "跌破週 SMA52 降持股",
    }
}

fn guard_condition(g: Guard) -> &'static str {
    match g {
        Guard::None => "",
        Guard::BearStop | Guard::BearDerisk => "收盤在 200 日均線下、均線下彎",
        Guard::FastStop | Guard::FastDerisk => "20 日內跌 15%，60 天內",
        Guard::WeeklyStop | Guard::WeeklyDerisk => "收盤在週 SMA52 下",
    }
}

/// 保護卡的標題：沒觸發寫保護名稱，觸發中寫條件與後果（跟 Android 同一句）。
pub fn guard_headline(g: Guard, active: bool, floor_weight: f64) -> String {
    let cond = guard_condition(g);
    if !active {
        format!("{}：沒有觸發", guard_name(g))
    } else if g.derisk() {
        format!("觸發中：{cond} → 持股降到 {}，到加碼價也不買", crate::fmt::pct(floor_weight))
    } else {
        format!("觸發中：{cond} → 到加碼價也不買，減碼照常")
    }
}

/// 新錢照政策要買的金額（元）。`weight_now` 是現在的持股比例、`guard` 是保護是否生效。
pub fn contribution_buy(policy: ContribPolicy, amount: f64, weight_now: f64, initial_weight: f64, guard: bool) -> f64 {
    match policy {
        ContribPolicy::AllCash => 0.0,
        ContribPolicy::SplitInitial => amount * initial_weight,
        ContribPolicy::KeepWeight => amount * weight_now,
        ContribPolicy::GuardAware if guard => 0.0,
        ContribPolicy::GuardAware => amount * weight_now,
    }
}

/// 入金買股之後進預備金的其餘：金額 − 股數×收盤 − 預估手續費（負的表示這筆錢不夠買）。
pub fn deposit_rest(amount: f64, shares: f64, price: f64, rules: &Rules) -> f64 {
    let gross = shares * price;
    if shares <= 0.0 { amount } else { amount - gross - ledger::est_fee(gross, rules) }
}

#[derive(Debug, Clone, PartialEq)]
pub struct CashForm {
    pub deposit: bool,
    pub amount: String,
    pub date: String,
    pub note: String,
    pub buy_shares: String,
    pub buy_edited: bool,
    pub all_cash: bool,
}

impl CashForm {
    pub fn new(today: NaiveDate) -> CashForm {
        CashForm { deposit: true, amount: String::new(), date: today.to_string(), note: String::new(), buy_shares: String::new(), buy_edited: false, all_cash: false }
    }

    /// 入金時建議下個交易日開盤買的股數：無條件捨去到整股，而且連預估手續費一起不超過這筆入金。
    pub fn suggest(&mut self, policy: ContribPolicy, weight_now: f64, initial_weight: f64, guard: bool, price: f64, rules: &Rules) {
        if self.buy_edited {
            return;
        }
        let amount = parse_num(&self.amount).unwrap_or(0.0);
        let mut shares = if self.deposit && !self.all_cash && price > 0.0 {
            (contribution_buy(policy, amount, weight_now, initial_weight, guard) / price).floor()
        } else {
            0.0
        };
        while shares > 0.0 && deposit_rest(amount, shares, price, rules) < 0.0 {
            shares -= 1.0;
        }
        self.buy_shares = num_text(shares);
    }

    pub fn build(&self) -> Result<(CashMove, f64), String> {
        let date = parse_date(&self.date).ok_or("日期請寫成 2026-11-25")?;
        let amount = parse_num(&self.amount).filter(|x| *x > 0.0).ok_or("金額要大於 0")?;
        let buy = if self.deposit && !self.all_cash { parse_num(&self.buy_shares).unwrap_or(0.0).max(0.0) } else { 0.0 };
        let signed = if self.deposit { amount } else { -amount };
        Ok((CashMove { date, amount: signed, note: self.note.trim().to_string() }, buy))
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct OpeningForm {
    pub date: String,
    pub shares: String,
    pub avg_cost: String,
    pub cash: String,
    /// 空白＝那天收盤。
    pub ref_price: String,
    /// 按了「清除期初」但成交簿還有資料，正在等使用者確認。
    pub confirm_clear: bool,
}

impl OpeningForm {
    pub fn from(o: &Opening, today: NaiveDate) -> OpeningForm {
        let n = |x: f64| if x > 0.0 { num_text(x) } else { String::new() };
        OpeningForm {
            date: o.date.unwrap_or(today).to_string(),
            shares: n(o.shares),
            avg_cost: if o.avg_cost > 0.0 { format!("{:.2}", o.avg_cost) } else { String::new() },
            cash: n(o.cash),
            ref_price: if o.ref_price > 0.0 { format!("{:.2}", o.ref_price) } else { String::new() },
            confirm_clear: false,
        }
    }

    pub fn build(&self) -> Result<Opening, String> {
        let date = parse_date(&self.date).ok_or("日期請寫成 2026-11-01")?;
        let nonneg = |s: &str, what: &str| -> Result<f64, String> {
            match s.trim() {
                "" => Ok(0.0),
                t => parse_num(t).filter(|x| *x >= 0.0).ok_or(format!("{what}要是 0 以上的數字")),
            }
        };
        let shares = nonneg(&self.shares, "股數")?;
        let avg_cost = nonneg(&self.avg_cost, "平均成本")?;
        if shares > 0.0 && avg_cost <= 0.0 {
            return Err("有股數就要填平均成本".into());
        }
        Ok(Opening { date: Some(date), shares, avg_cost, cash: nonneg(&self.cash, "預備金")?, ref_price: nonneg(&self.ref_price, "參考價")? })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(s: &str) -> NaiveDate {
        parse_date(s).unwrap()
    }

    fn bars() -> Vec<Bar> {
        ["2026-11-19", "2026-11-20", "2026-11-21"]
            .iter()
            .zip([85.0, 84.45, 84.6])
            .map(|(s, c)| Bar { date: d(s), open: c, close: c, raw_close: c })
            .collect()
    }

    #[test]
    fn a_new_add_prefills_fee_and_the_previous_days_signal() {
        let mut f = TradeForm::new(TradeKind::Add, d("2026-11-21"), Some(321.0), Some(84.30));
        f.price = "84.30".into();
        f.refresh_estimates(&Rules::default(), &bars());
        assert_eq!(f.side, Side::Buy);
        assert_eq!(f.fee, "38", "321×84.30×0.1425% 無條件捨去");
        assert_eq!((f.signal_date.as_str(), f.signal_close.as_str()), ("2026-11-20", "84.45"));
        let t = f.build(|| "n1".into()).unwrap();
        assert_eq!(t.fee, None, "沒改過就交給 Ledger 估，規則改了會跟著變");
        assert_eq!((t.signal_date, t.signal_close), (Some(d("2026-11-20")), 84.45));
    }

    #[test]
    fn typed_fee_wins_and_manual_trades_have_no_signal() {
        let mut f = TradeForm::new(TradeKind::Manual, d("2026-11-21"), Some(100.0), Some(91.5));
        f.price = "91.5".into();
        f.side = Side::Sell;
        f.fee = "20".into();
        f.fee_edited = true;
        f.refresh_estimates(&Rules::default(), &bars());
        assert_eq!(f.fee, "20");
        assert_eq!(f.tax, "9");
        let t = f.build(|| "n2".into()).unwrap();
        assert_eq!((t.fee, t.tax, t.signal_date), (Some(20.0), None, None));
    }

    #[test]
    fn bad_input_says_what_is_wrong() {
        let mut f = TradeForm::new(TradeKind::Add, d("2026-11-21"), None, Some(84.3));
        assert_eq!(f.build(|| "x".into()).unwrap_err(), "股數要大於 0");
        f.shares = "10".into();
        assert_eq!(f.build(|| "x".into()).unwrap_err(), "成交價要大於 0", "成交價不預填，沒填就不能送出");
        f.shares = "1,000".into();
        f.date = "11/21".into();
        assert!(f.build(|| "x".into()).unwrap_err().contains("日期"));
    }

    #[test]
    fn editing_keeps_the_id() {
        let mut f = TradeForm::new(TradeKind::Add, d("2026-11-21"), Some(1.0), Some(80.0));
        f.price = "80".into();
        let t = f.build(|| "keep".into()).unwrap();
        f = TradeForm::edit(&t);
        f.shares = "2".into();
        let t2 = f.build(|| "other".into()).unwrap();
        assert_eq!((t2.id.as_str(), t2.shares), ("keep", 2.0));
    }

    #[test]
    fn deposits_split_by_policy() {
        assert_eq!(contribution_buy(ContribPolicy::AllCash, 20_000.0, 0.69, 0.5, false), 0.0);
        assert_eq!(contribution_buy(ContribPolicy::SplitInitial, 20_000.0, 0.69, 0.5, false), 10_000.0);
        assert!((contribution_buy(ContribPolicy::KeepWeight, 20_000.0, 0.69, 0.5, false) - 13_800.0).abs() < 1e-9);
        assert_eq!(contribution_buy(ContribPolicy::GuardAware, 20_000.0, 0.69, 0.5, true), 0.0);
        let mut f = CashForm::new(d("2026-11-25"));
        f.amount = "20000".into();
        f.suggest(ContribPolicy::KeepWeight, 0.69, 0.5, false, 92.4, &Rules::default());
        assert_eq!(f.buy_shares, "149", "13,800／92.40 無條件捨去");
        let (m, buy) = f.build().unwrap();
        assert_eq!((m.amount, buy), (20_000.0, 149.0));
        f.deposit = false;
        assert_eq!(f.build().unwrap(), (CashMove { date: d("2026-11-25"), amount: -20_000.0, note: String::new() }, 0.0));
    }

    #[test]
    fn the_rest_that_goes_to_cash_is_net_of_the_estimated_fee() {
        let rules = Rules::default();
        let rest = deposit_rest(20_000.0, 149.0, 92.4, &rules);
        assert!((rest - (20_000.0 - 149.0 * 92.4 - 19.0)).abs() < 1e-9, "13,767.6 買股、預估費 19，其餘 6,213.4：{rest}");
        assert_eq!(deposit_rest(20_000.0, 0.0, 92.4, &rules), 20_000.0, "不買就全進預備金，沒有手續費");
        let mut f = CashForm::new(d("2026-11-25"));
        f.amount = "13780".into();
        f.suggest(ContribPolicy::KeepWeight, 1.0, 0.5, false, 92.4, &rules);
        assert_eq!(f.buy_shares, "148", "149 股加手續費會超過 13,780，退一股");
    }

    #[test]
    fn the_kind_decides_buy_or_sell_and_only_manual_is_free() {
        for (k, side) in [
            (TradeKind::Add, Side::Buy),
            (TradeKind::ContribBuy, Side::Buy),
            (TradeKind::Restore, Side::Buy),
            (TradeKind::Cut, Side::Sell),
            (TradeKind::Derisk, Side::Sell),
        ] {
            assert_eq!((default_side(k), side_locked(k)), (side, true), "{}", kind_label(k));
        }
        assert!(!side_locked(TradeKind::Manual));
        let mut f = TradeForm::new(TradeKind::Add, d("2026-11-23"), None, None);
        f.set_kind(TradeKind::Cut);
        assert_eq!(f.side, Side::Sell, "改成減碼，買賣跟著變");
    }

    #[test]
    fn the_price_starts_blank_with_a_hint_and_weekends_are_flagged_not_blocked() {
        let f = TradeForm::new(TradeKind::Add, d("2026-11-21"), Some(721.0), Some(92.4));
        assert_eq!(f.price, "");
        assert_eq!(f.price_hint(), "實際成交價（今收 92.40）");
        assert_eq!(f.weekend_hint().as_deref(), Some("11-21 是週六，不是交易日；確定嗎？"));
        let mut g = TradeForm::new(TradeKind::Add, d("2026-11-22"), None, None);
        assert_eq!(g.weekend_hint().as_deref(), Some("11-22 是週日，不是交易日；確定嗎？"));
        g.date = "2026-11-23".into();
        assert_eq!(g.weekend_hint(), None, "週一");
        assert_eq!(g.price_hint(), "實際成交價");
        g.date = "亂打".into();
        assert_eq!(g.weekend_hint(), None, "日期還沒打完不提示");
    }

    #[test]
    fn the_guard_card_says_what_triggered_and_what_it_does() {
        assert_eq!(guard_headline(Guard::BearStop, false, 0.3), "空頭停止加碼：沒有觸發");
        assert_eq!(guard_headline(Guard::BearStop, true, 0.3), "觸發中：收盤在 200 日均線下、均線下彎 → 到加碼價也不買，減碼照常");
        assert_eq!(guard_headline(Guard::BearDerisk, true, 0.3), "觸發中：收盤在 200 日均線下、均線下彎 → 持股降到 30%，到加碼價也不買");
    }

    #[test]
    fn opening_needs_a_cost_when_it_has_shares() {
        let mut f = OpeningForm::from(&Opening::default(), d("2026-11-01"));
        f.shares = "400".into();
        assert!(f.build().is_err());
        f.avg_cost = "88.12".into();
        f.cash = "40000".into();
        let o = f.build().unwrap();
        assert_eq!((o.date, o.shares, o.avg_cost, o.cash, o.ref_price), (Some(d("2026-11-01")), 400.0, 88.12, 40_000.0, 0.0));
    }
}
