//! 什麼時候自己去抓：FinLab 每天一次（設定的時間之後、還沒有今天的資料才抓，沒出資料每小時重試、最多 3 次）；
//! 盤中現價開著程式時盤中每 60 秒問一次（13:15、13:20 的尾盤預警照舊會問），手動按至少隔一分鐘；
//! 收盤後 13:32 起問到一次今天的收盤價就停（FinLab 約 19:00 後才出今天那根，這段時間持倉用它）。全部用台北時間。

use chrono::{DateTime, Datelike, Duration, FixedOffset, NaiveDate, NaiveDateTime, NaiveTime, Utc, Weekday};
use serde::{Deserialize, Serialize};

pub fn taipei() -> FixedOffset {
    FixedOffset::east_opt(8 * 3600).expect("+08:00 是合法時區")
}

pub fn now() -> DateTime<FixedOffset> {
    Utc::now().with_timezone(&taipei())
}

fn hm(h: u32, m: u32) -> NaiveTime {
    NaiveTime::from_hms_opt(h, m, 0).expect("合法時間")
}

pub fn weekday(d: NaiveDate) -> bool {
    !matches!(d.weekday(), Weekday::Sat | Weekday::Sun)
}

/// 嚴格晚於 `d` 的下一個平日。國定假日 App 不知道，只跳週末。
pub fn next_trading_day(d: NaiveDate) -> NaiveDate {
    ladder_core::engine::next_trading_day(d)
}

/// 今天抓過幾次 FinLab、最後一次什麼時候（落地在 gui-state.json，重開程式也算數）。
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct FetchLog {
    pub day: Option<NaiveDate>,
    pub attempts: u32,
    pub last: Option<NaiveDateTime>,
}

impl FetchLog {
    pub fn record(&mut self, at: NaiveDateTime) {
        if self.day != Some(at.date()) {
            self.day = Some(at.date());
            self.attempts = 0;
        }
        self.attempts += 1;
        self.last = Some(at);
    }

    fn today(&self, d: NaiveDate) -> u32 {
        if self.day == Some(d) { self.attempts } else { 0 }
    }
}

pub const RETRIES: u32 = 3;

pub fn finlab_due(now: NaiveDateTime, enabled: bool, at: NaiveTime, last_bar: Option<NaiveDate>, log: &FetchLog) -> bool {
    let today = now.date();
    if !enabled || !weekday(today) || now.time() < at || last_bar.is_some_and(|d| d >= today) {
        return false;
    }
    if log.today(today) > RETRIES {
        return false;
    }
    !log.last.is_some_and(|l| l.date() == today && now - l < Duration::hours(1))
}

/// 資料列的「下次 …」。
pub fn next_fetch_text(now: NaiveDateTime, enabled: bool, at: NaiveTime, last_bar: Option<NaiveDate>, log: &FetchLog) -> String {
    if !enabled {
        return "自動更新已關閉".into();
    }
    let today = now.date();
    let have_today = last_bar.is_some_and(|d| d >= today);
    let tries = log.today(today);
    let clock = |t: NaiveTime| t.format("%H:%M").to_string();
    if weekday(today) && !have_today && tries <= RETRIES {
        if now.time() < at {
            return format!("下次 今天 {}", clock(at));
        }
        if let Some(l) = log.last.filter(|l| l.date() == today) {
            return format!("下次 今天 {}", clock((l + Duration::hours(1)).time()));
        }
        return "下次 馬上".into();
    }
    let mut d = today + Duration::days(1);
    while !weekday(d) {
        d += Duration::days(1);
    }
    let day = if d == today + Duration::days(1) { "明天".to_string() } else { format!("{}", d.format("%m-%d")) };
    format!("下次 {day} {}", clock(at))
}

pub fn in_session(now: NaiveDateTime) -> bool {
    weekday(now.date()) && now.time() >= hm(9, 0) && now.time() <= hm(13, 30)
}

/// 工作日 09:00 以後（含收盤後）：盤中問成交價，收盤後問今天的收盤價。
pub fn quote_window(now: NaiveDateTime) -> bool {
    weekday(now.date()) && now.time() >= hm(9, 0)
}

/// 成交時間在 13:30 以後＝今天的收盤價（不會再變）。
pub fn is_closing(time: NaiveTime) -> bool {
    time >= hm(13, 30)
}

/// 收盤後第一次問的時間：留兩分鐘給收盤集合競價的結果出來。
pub const AFTER_CLOSE: (u32, u32) = (13, 32);

/// 尾盤預警的兩個時間點（使用者 2026-11-30：「最好是13:15提醒 20再次提醒」）。
pub const QUOTE_SLOTS: [(u32, u32); 2] = [(13, 15), (13, 20)];

/// 盤中每隔這麼多秒問一次。
pub const QUOTE_POLL_SECS: i64 = 60;

/// 盤中、而且今天還沒問過、離上次問滿 60 秒，或剛跨過 13:15／13:20。
/// 收盤後（`closing_done`＝今天收盤後已經問到價，或日 K 已經有今天那根）：13:32 起問，失敗每 60 秒再試，問到就停。
pub fn quote_due(now: NaiveDateTime, last: Option<NaiveDateTime>, closing_done: bool) -> bool {
    if !in_session(now) {
        if !quote_window(now) || closing_done || now.time() < hm(AFTER_CLOSE.0, AFTER_CLOSE.1) {
            return false;
        }
        return !last.is_some_and(|l| l.date() == now.date() && now - l < Duration::seconds(QUOTE_POLL_SECS));
    }
    let Some(last) = last.filter(|l| l.date() == now.date()) else { return true };
    now - last >= Duration::seconds(QUOTE_POLL_SECS) || QUOTE_SLOTS.iter().map(|&(h, m)| hm(h, m)).any(|s| last.time() < s && s <= now.time())
}

/// 距離下一次該問還要多久，拿去排 `request_repaint_after`；不用再問回 `None`（開盤由原本的定時醒來接手）。
pub fn quote_wait(now: NaiveDateTime, last: Option<NaiveDateTime>, closing_done: bool) -> Option<std::time::Duration> {
    if !in_session(now) {
        if !quote_window(now) || closing_done {
            return None;
        }
        let first = now.date().and_time(hm(AFTER_CLOSE.0, AFTER_CLOSE.1));
        let retry = last.filter(|l| l.date() == now.date()).map_or(first, |l| (l + Duration::seconds(QUOTE_POLL_SECS)).max(first));
        return Some((retry - now).to_std().unwrap_or_default());
    }
    let Some(last) = last.filter(|l| l.date() == now.date()) else { return Some(std::time::Duration::ZERO) };
    let slot = QUOTE_SLOTS.iter().map(|&(h, m)| now.date().and_time(hm(h, m))).filter(|s| *s > last && *s >= now).min();
    let next = (last + Duration::seconds(QUOTE_POLL_SECS)).min(slot.unwrap_or(NaiveDateTime::MAX));
    Some((next - now).to_std().unwrap_or_default())
}

pub const MANUAL_QUOTE_GAP_SECS: i64 = 60;

#[cfg(test)]
mod tests {
    use super::*;

    fn at(s: &str) -> NaiveDateTime {
        NaiveDateTime::parse_from_str(s, "%Y-%m-%d %H:%M").unwrap()
    }
    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    #[test]
    fn finlab_waits_for_the_set_time_and_stops_once_today_is_in() {
        let five = hm(17, 0);
        let log = FetchLog::default();
        assert!(!finlab_due(at("2026-11-30 16:59"), true, five, Some(d("2026-11-27")), &log), "還沒到時間");
        assert!(finlab_due(at("2026-11-30 17:00"), true, five, Some(d("2026-11-27")), &log));
        assert!(!finlab_due(at("2026-11-30 17:00"), true, five, Some(d("2026-11-30")), &log), "已經有今天的");
        assert!(!finlab_due(at("2026-11-30 17:00"), false, five, Some(d("2026-11-27")), &log), "關掉自動更新");
        assert!(!finlab_due(at("2026-11-29 17:00"), true, five, Some(d("2026-11-27")), &log), "週日不抓");
    }

    #[test]
    fn finlab_retries_hourly_at_most_three_times() {
        let five = hm(17, 0);
        let last = Some(d("2026-11-27"));
        let mut log = FetchLog::default();
        log.record(at("2026-11-30 17:00"));
        assert!(!finlab_due(at("2026-11-30 17:30"), true, five, last, &log), "一小時內不重試");
        assert!(finlab_due(at("2026-11-30 18:00"), true, five, last, &log));
        log.record(at("2026-11-30 18:00"));
        log.record(at("2026-11-30 19:00"));
        log.record(at("2026-11-30 20:00"));
        assert!(!finlab_due(at("2026-11-30 21:30"), true, five, last, &log), "第一次＋重試 3 次之後今天就停");
        assert!(finlab_due(at("2026-12-01 17:05"), true, five, Some(d("2026-11-30")), &log), "隔天重新算");
    }

    #[test]
    fn next_fetch_reads_naturally() {
        let five = hm(17, 0);
        let log = FetchLog::default();
        assert_eq!(next_fetch_text(at("2026-11-30 13:12"), true, five, Some(d("2026-11-27")), &log), "下次 今天 17:00");
        assert_eq!(next_fetch_text(at("2026-11-30 17:02"), true, five, Some(d("2026-11-30")), &log), "下次 明天 17:00");
        assert_eq!(next_fetch_text(at("2026-11-27 17:02"), true, five, Some(d("2026-11-27")), &log), "下次 11-30 17:00", "週五之後是週一");
        let mut tried = FetchLog::default();
        tried.record(at("2026-11-30 17:00"));
        assert_eq!(next_fetch_text(at("2026-11-30 17:10"), true, five, Some(d("2026-11-27")), &tried), "下次 今天 18:00");
    }

    fn at_s(s: &str) -> NaiveDateTime {
        NaiveDateTime::parse_from_str(s, "%Y-%m-%d %H:%M:%S").unwrap()
    }

    #[test]
    fn quote_is_asked_on_open_then_every_sixty_seconds_during_the_session() {
        assert!(!quote_due(at("2026-11-30 08:59"), None, false), "開盤前");
        assert!(quote_due(at("2026-11-30 10:00"), None, false), "開程式時問一次");
        assert!(!quote_due(at_s("2026-11-30 10:00:59"), Some(at("2026-11-30 10:00")), false), "不滿 60 秒不問");
        assert!(quote_due(at_s("2026-11-30 10:01:00"), Some(at("2026-11-30 10:00")), false));
        assert!(quote_due(at("2026-11-30 10:00"), Some(at("2026-11-29 13:20")), false), "上次是昨天");
        assert!(!quote_due(at("2026-11-30 13:31"), Some(at("2026-11-30 13:20")), false), "收盤後");
        assert!(quote_due(at_s("2026-11-30 13:30:00"), Some(at_s("2026-11-30 13:29:00")), false), "13:30 還算盤中");
        assert!(!quote_due(at("2026-11-29 10:00"), None, false), "週日");
    }

    #[test]
    fn the_two_closing_slots_still_fire_even_inside_the_sixty_seconds() {
        assert!(quote_due(at_s("2026-11-30 13:15:00"), Some(at_s("2026-11-30 13:14:40")), false), "跨過 13:15");
        assert!(!quote_due(at_s("2026-11-30 13:15:30"), Some(at_s("2026-11-30 13:15:00")), false), "13:15 問過就不重複");
        assert!(quote_due(at_s("2026-11-30 13:20:00"), Some(at_s("2026-11-30 13:19:30")), false), "跨過 13:20");
    }

    #[test]
    fn the_next_wake_is_exact_so_the_screen_is_not_redrawn_in_between() {
        use std::time::Duration as D;
        assert_eq!(quote_wait(at("2026-11-30 08:00"), None, false), None);
        assert_eq!(quote_wait(at("2026-11-30 10:00"), None, false), Some(D::ZERO));
        assert_eq!(quote_wait(at_s("2026-11-30 10:00:20"), Some(at("2026-11-30 10:00")), false), Some(D::from_secs(40)));
        assert_eq!(quote_wait(at_s("2026-11-30 13:14:50"), Some(at_s("2026-11-30 13:14:30")), false), Some(D::from_secs(10)), "13:15 比 60 秒更早到");
        assert_eq!(quote_wait(at("2026-11-30 13:31"), Some(at("2026-11-30 13:20")), false), Some(D::from_secs(60)), "收盤後 13:32 問今天的收盤");
        assert_eq!(quote_wait(at("2026-11-30 13:40"), Some(at("2026-11-30 13:32")), true), None, "問到了就不再醒");
    }

    #[test]
    fn after_the_close_the_closing_price_is_asked_once_until_finlab_has_today() {
        assert!(!quote_due(at("2026-11-30 13:31"), Some(at("2026-11-30 13:30")), false), "收盤集合競價結果還沒出來");
        assert!(quote_due(at("2026-11-30 13:32"), Some(at("2026-11-30 13:30")), false));
        assert!(quote_due(at("2026-11-30 17:00"), None, false), "傍晚才開程式也問");
        assert!(!quote_due(at_s("2026-11-30 17:00:30"), Some(at("2026-11-30 17:00")), false), "失敗了隔 60 秒再試");
        assert!(quote_due(at("2026-11-30 17:01"), Some(at("2026-11-30 17:00")), false));
        assert!(!quote_due(at("2026-11-30 17:05"), Some(at("2026-11-30 17:00")), true), "問到了（或 FinLab 已有今天那根）就停");
        assert!(!quote_due(at("2026-11-29 17:00"), None, false), "週日");
        assert!(quote_window(at("2026-11-30 20:00")) && !quote_window(at("2026-11-30 08:59")));
        assert!(is_closing(hm(13, 30)) && !is_closing(NaiveTime::from_hms_opt(13, 29, 59).unwrap()));
    }
}
