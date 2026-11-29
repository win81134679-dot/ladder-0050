//! 給人看的數字：跟 Android `Fmt` 同一套寫法（價位兩位小數、持股整數 %、口語「萬」、負號用 −）。
//! 數字與單位之間用不換行空格（U+00A0），換行時單位不會被甩到下一行。

use chrono::{Datelike, NaiveDate, Weekday};

pub const NBSP: char = '\u{a0}';

pub fn price(x: f64) -> String {
    format!("{x:.2}")
}

/// 「69%」：持股這種整數 %。
pub fn pct(x: f64) -> String {
    format!("{:.0}%", x * 100.0)
}

/// 「+9.4%」「−17.7%」：漲跌、距離。
pub fn signed_pct(x: f64) -> String {
    let v = x * 100.0;
    let s = format!("{:.1}%", v.abs());
    if v > 0.0499 {
        format!("+{s}")
    } else if v < -0.0499 {
        format!("−{s}")
    } else {
        s
    }
}

/// 「12.3%」：回撤這種本身帶號的數，用 − 而不是 -。
pub fn pct1(x: f64) -> String {
    let s = format!("{:.1}%", (x * 100.0).abs());
    if x < -0.0005 { format!("−{s}") } else { s }
}

fn group(digits: &str) -> String {
    let mut out = String::new();
    for (i, ch) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(ch);
    }
    out
}

/// 「12,929」：元，四捨五入到整數。
pub fn money(x: f64) -> String {
    let r = x.round();
    let body = group(&format!("{:.0}", r.abs()));
    if r < 0.0 { format!("−{body}") } else { body }
}

/// 「+4,288」：損益，正的也帶號。
pub fn signed_money(x: f64) -> String {
    if x.round() > 0.0 { format!("+{}", money(x)) } else { money(x) }
}

/// 股數：整數加千分位；有零股小數時最多兩位。
pub fn shares(x: f64) -> String {
    if (x - x.round()).abs() < 1e-6 { money(x) } else { format!("{:.2}", x) }
}

/// 「721 股」。
pub fn qty(x: f64) -> String {
    format!("{}{NBSP}股", shares(x))
}

/// 「5.5 萬」：一萬以上用萬、一位小數；以下照實寫。
pub fn wan(x: f64) -> String {
    if x.abs() >= 10_000.0 { format!("{:.1}{NBSP}萬", x / 10_000.0) } else { money(x) }
}

pub fn weekday_cn(d: NaiveDate) -> &'static str {
    match d.weekday() {
        Weekday::Mon => "週一",
        Weekday::Tue => "週二",
        Weekday::Wed => "週三",
        Weekday::Thu => "週四",
        Weekday::Fri => "週五",
        Weekday::Sat => "週六",
        Weekday::Sun => "週日",
    }
}

/// 「下個交易日（週一 12-01）」：週末跳到週一；國定假日 App 不知道，括號裡的日期讓人自己核對。
pub fn next_open(after: NaiveDate) -> String {
    let d = crate::schedule::next_trading_day(after);
    format!("下個交易日（{}{NBSP}{}）", weekday_cn(d), d.format("%m-%d"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    #[test]
    fn numbers_read_like_the_android_app() {
        assert_eq!(price(76.004_999), "76.00");
        assert_eq!(pct(0.6875), "69%");
        assert_eq!(signed_pct(-0.177), "−17.7%");
        assert_eq!(signed_pct(0.094), "+9.4%");
        assert_eq!(signed_pct(0.0004), "0.0%");
        assert_eq!(pct1(-0.32), "−32.0%");
        assert_eq!(money(1_234_567.4), "1,234,567");
        assert_eq!(money(-4288.0), "−4,288");
        assert_eq!(signed_money(4288.2), "+4,288");
        assert_eq!(wan(8_900.0), "8,900");
        assert_eq!(shares(721.0), "721");
        assert_eq!(shares(2595.0), "2,595");
        assert_eq!(shares(10.5), "10.50");
    }

    #[test]
    fn a_number_and_its_unit_never_split_across_lines() {
        assert_eq!(wan(54_800.0), "5.5\u{a0}萬");
        assert_eq!(qty(721.0), "721\u{a0}股");
        assert_eq!(qty(2595.0), "2,595\u{a0}股");
    }

    #[test]
    fn the_next_trading_day_skips_the_weekend_and_names_the_weekday() {
        assert_eq!(next_open(d("2026-11-27")), "下個交易日（週一\u{a0}11-30）", "週五之後是週一");
        assert_eq!(next_open(d("2026-11-28")), "下個交易日（週一\u{a0}11-30）", "週六之後也是週一");
        assert_eq!(next_open(d("2026-11-30")), "下個交易日（週二\u{a0}12-01）");
        assert_eq!(weekday_cn(d("2026-11-21")), "週六");
    }
}
