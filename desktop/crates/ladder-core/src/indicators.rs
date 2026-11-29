//! 保護用的衍生指標，跟 `money_lab.market()`、`opt_gpu.weekly_ma52()` 同一份定義，全部只用當天收盤以前的資料。

use chrono::NaiveDate;

use crate::model::Bar;

#[derive(Debug, Clone, PartialEq)]
pub struct Market {
    pub sma200: Vec<Option<f64>>,
    /// 收盤 < SMA200 且 SMA200 < 20 天前的 SMA200。
    pub bear: Vec<bool>,
    /// 收盤比近 20 天最高收盤跌 15% 以上。
    pub crash: Vec<bool>,
    /// 上一週（週六到週五為一週）為止的 52 週收盤均線。
    pub weekly_ma52: Vec<Option<f64>>,
}

pub fn market(bars: &[Bar]) -> Market {
    let close: Vec<f64> = bars.iter().map(|b| b.close).collect();
    let sma200 = sma(&close, 200);
    let bear = (0..close.len())
        .map(|t| match (sma200[t], t.checked_sub(20).and_then(|p| sma200[p])) {
            (Some(s), Some(prev)) => close[t] < s && s < prev,
            _ => false,
        })
        .collect();
    let crash = (0..close.len())
        .map(|t| {
            let hi = close[t.saturating_sub(19)..=t].iter().copied().fold(f64::NEG_INFINITY, f64::max);
            close[t] / hi - 1.0 <= -0.15
        })
        .collect();
    let dates: Vec<NaiveDate> = bars.iter().map(|b| b.date).collect();
    Market { sma200, bear, crash, weekly_ma52: weekly_ma52(&dates, &close) }
}

pub fn sma(x: &[f64], n: usize) -> Vec<Option<f64>> {
    (0..x.len()).map(|t| (t + 1 >= n).then(|| x[t + 1 - n..=t].iter().sum::<f64>() / n as f64)).collect()
}

/// pandas 的 `W-FRI`：週六到週五算同一週。1970-01-03 是週六。
fn week_of(d: NaiveDate) -> i64 {
    let days = (d - NaiveDate::from_ymd_opt(1970, 1, 3).unwrap()).num_days();
    days.div_euclid(7)
}

pub fn weekly_ma52(dates: &[NaiveDate], close: &[f64]) -> Vec<Option<f64>> {
    // 只算有交易的週（整週休市的週不算進 52 週）。
    let mut weeks: Vec<(i64, f64)> = Vec::new();
    for (d, c) in dates.iter().zip(close) {
        let w = week_of(*d);
        match weeks.last_mut() {
            Some(last) if last.0 == w => last.1 = *c,
            _ => weeks.push((w, *c)),
        }
    }
    let wk_close: Vec<f64> = weeks.iter().map(|w| w.1).collect();
    let ma = sma(&wk_close, 52);
    let mut out = Vec::with_capacity(dates.len());
    let mut j = 0;
    for d in dates {
        let w = week_of(*d);
        while weeks[j].0 != w {
            j += 1;
        }
        out.push(j.checked_sub(1).and_then(|p| ma[p]));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    #[test]
    fn saturday_starts_a_week() {
        assert_eq!(week_of(d("2026-11-28")), week_of(d("2026-12-04")), "週六到下週五同一週");
        assert_ne!(week_of(d("2026-11-27")), week_of(d("2026-11-28")));
    }

    #[test]
    fn weekly_mean_uses_previous_weeks_only() {
        let start = d("2024-01-01");
        let dates: Vec<NaiveDate> = (0..60).map(|w| start + chrono::Duration::days(7 * w)).collect();
        let close: Vec<f64> = (0..60).map(|w| w as f64).collect();
        let ma = weekly_ma52(&dates, &close);
        assert_eq!(ma[51], None);
        assert_eq!(ma[52], Some((0..52).sum::<i64>() as f64 / 52.0), "第 53 週用前 52 週，不含自己");
    }
}
