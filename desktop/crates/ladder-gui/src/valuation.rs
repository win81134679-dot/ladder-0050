//! 「現在的部位值多少」用哪個價：有今天的成交價就用它（盤中價；收盤後到 FinLab 晚上出今天那根之前是今天的收盤價），其他一律用最新收盤。
//! 只管市值、持股 %、總資產；加碼價、減碼價、到價、建議股數、進場試算、歷史都照收盤（規則看收盤），不經過這裡。

use chrono::{NaiveDate, NaiveDateTime, NaiveTime};
use ladder_core::model::Bar;
use ladder_core::quote::{PriceKind, Quote, Source};

use crate::fmt;
use crate::schedule;

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Basis {
    Intraday { source: Source, time: NaiveTime },
    Close { date: NaiveDate },
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Valuation {
    pub price: f64,
    pub basis: Basis,
}

impl Valuation {
    #[cfg(test)]
    pub fn is_intraday(&self) -> bool {
        matches!(self.basis, Basis::Intraday { .. })
    }

    /// 持股環下方、持倉卡標題旁的小字。
    pub fn note(&self) -> String {
        match self.basis {
            Basis::Intraday { source, time } if schedule::is_closing(time) => format!("依今天收盤 {}（{}）", fmt::price(self.price), source.label()),
            Basis::Intraday { source, time } => format!("依盤中 {}（{} {}）", fmt::price(self.price), source.label(), time.format("%H:%M")),
            Basis::Close { date } => format!("依 {} 收盤", date.format("%m-%d")),
        }
    }
}

/// 工作日 09:00 以後、報價是今天的、日 K 還沒有今天那根、而且真的有成交或委買（`PrevClose` 只是昨收）才用它。
pub fn valuation_price(quote: Option<&Quote>, last_bar: &Bar, now: NaiveDateTime) -> Valuation {
    if let Some(q) = quote
        && schedule::quote_window(now)
        && q.date == now.date()
        && last_bar.date != now.date()
        && q.kind != PriceKind::PrevClose
        && q.price > 0.0
    {
        return Valuation { price: q.price, basis: Basis::Intraday { source: q.source, time: q.time } };
    }
    Valuation { price: last_bar.raw_close, basis: Basis::Close { date: last_bar.date } }
}

/// 用某個價重算持股環的數字。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Marked {
    pub value: f64,
    pub equity: f64,
    pub weight: f64,
}

pub fn mark(shares: f64, cash: f64, price: f64) -> Marked {
    let value = shares * price;
    let equity = value + cash;
    Marked { value, equity, weight: if equity > 0.0 { value / equity } else { 0.0 } }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ladder_core::engine;
    use ladder_core::model::{Account, Rules, SimSetup};

    fn at(s: &str) -> NaiveDateTime {
        NaiveDateTime::parse_from_str(s, "%Y-%m-%d %H:%M").unwrap()
    }
    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }
    fn bar() -> Bar {
        Bar { date: d("2026-11-27"), open: 92.0, close: 92.4, raw_close: 92.4 }
    }
    fn quote(date: &str, time: &str, kind: PriceKind) -> Quote {
        Quote { price: 91.8, kind, source: Source::Fugle, date: d(date), time: NaiveTime::parse_from_str(time, "%H:%M").unwrap() }
    }

    #[test]
    fn in_session_with_todays_trade_uses_the_intraday_price() {
        let v = valuation_price(Some(&quote("2026-11-30", "13:12", PriceKind::Trade)), &bar(), at("2026-11-30 13:12"));
        assert_eq!(v.price, 91.8);
        assert!(v.is_intraday());
        assert_eq!(v.note(), "依盤中 91.80（富果 13:12）");
    }

    #[test]
    fn in_session_without_a_quote_uses_the_last_close() {
        let v = valuation_price(None, &bar(), at("2026-11-30 10:00"));
        assert_eq!((v.price, v.is_intraday()), (92.4, false));
        assert_eq!(v.note(), "依 11-27 收盤");
    }

    #[test]
    fn after_the_close_todays_closing_price_is_used_until_finlab_has_today() {
        let q = quote("2026-11-30", "13:30", PriceKind::Trade);
        let v = valuation_price(Some(&q), &bar(), at("2026-11-30 17:00"));
        assert_eq!((v.price, v.is_intraday()), (91.8, true), "不跳回上個交易日的收盤");
        assert_eq!(v.note(), "依今天收盤 91.80（富果）");
        let mid = quote("2026-11-30", "13:12", PriceKind::Trade);
        assert_eq!(valuation_price(Some(&mid), &bar(), at("2026-11-30 17:00")).note(), "依盤中 91.80（富果 13:12）", "只有盤中問到的價就照實寫");
        let today = Bar { date: d("2026-11-30"), open: 92.0, close: 92.1, raw_close: 92.1 };
        assert_eq!(valuation_price(Some(&q), &today, at("2026-11-30 20:00")).note(), "依 11-30 收盤", "FinLab 出了今天那根就用它");
        assert!(!valuation_price(Some(&q), &bar(), at("2026-12-01 08:59")).is_intraday(), "隔天開盤前");
        assert!(!valuation_price(Some(&q), &bar(), at("2026-11-30 08:59")).is_intraday(), "開盤前");
        assert!(valuation_price(Some(&q), &bar(), at("2026-11-30 13:30")).is_intraday());
    }

    #[test]
    fn on_a_weekend_the_close_is_used() {
        let q = quote("2026-11-28", "11:00", PriceKind::Trade);
        assert!(!valuation_price(Some(&q), &bar(), at("2026-11-28 11:00")).is_intraday());
    }

    #[test]
    fn a_quote_from_yesterday_is_not_an_intraday_price() {
        let q = quote("2026-11-27", "13:30", PriceKind::Trade);
        let v = valuation_price(Some(&q), &bar(), at("2026-11-30 10:00"));
        assert_eq!((v.price, v.is_intraday()), (92.4, false));
    }

    #[test]
    fn a_previous_close_placeholder_is_not_a_trade() {
        let q = quote("2026-11-30", "09:00", PriceKind::PrevClose);
        assert!(!valuation_price(Some(&q), &bar(), at("2026-11-30 09:00")).is_intraday());
        let bid = quote("2026-11-30", "09:05", PriceKind::Bid);
        assert!(valuation_price(Some(&bid), &bar(), at("2026-11-30 09:05")).is_intraday());
    }

    #[test]
    fn marking_at_the_close_reproduces_the_engine_and_the_intraday_price_only_moves_the_ring() {
        let data = crate::demo::load(crate::args::Demo::Home).unwrap();
        let acct = Account { shares: 721.0, cash: 20_000.0, ref_price: 0.0, ref_date: None };
        let (rules, sim) = (Rules::default(), SimSetup::default());
        let before = engine::next_step(&data.bars, &rules, &sim, &acct).unwrap();
        let at_close = mark(before.shares, before.cash, before.close);
        assert!((at_close.weight - before.weight_now).abs() < 1e-12 && (at_close.equity - before.equity).abs() < 1e-6);

        let q = quote("2026-11-30", "13:12", PriceKind::Trade);
        let v = valuation_price(Some(&q), data.bars.last().unwrap(), at("2026-11-30 13:12"));
        let live = mark(before.shares, before.cash, v.price);
        assert_ne!(live.equity, before.equity, "盤中價改了總資產");
    }
}
