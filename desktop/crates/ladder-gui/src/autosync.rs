//! 自動同步什麼時候跑（`docs\同步與更新.md`〈多裝置自動同步〉）：登入後、視窗拿到焦點（距上次檢查滿 1 分鐘）、
//! 開著每 5 分鐘、內容改動後 5 秒（連改只算一次）。只決定「該不該跑」；做事的是 `app.rs`。

use std::time::{Duration, Instant};

use chrono::{DateTime, NaiveDate};
use ladder_core::sync::SyncState;

use crate::schedule;

pub const INTERVAL: Duration = Duration::from_secs(5 * 60);
pub const FOCUS_GAP: Duration = Duration::from_secs(60);
pub const EDIT_DELAY: Duration = Duration::from_secs(5);

#[derive(Debug, Default)]
pub struct Auto {
    last_check: Option<Instant>,
    edit_due: Option<Instant>,
    focus_due: bool,
    focused: bool,
}

impl Auto {
    fn since_last(&self, now: Instant) -> Option<Duration> {
        self.last_check.map(|t| now.saturating_duration_since(t))
    }

    /// 每一格都叫：視窗從沒焦點變成有焦點、而且距上次檢查滿 1 分鐘，這一輪就該跑。
    pub fn observe_focus(&mut self, now: Instant, focused: bool) {
        if focused && !self.focused && self.since_last(now).is_none_or(|d| d >= FOCUS_GAP) {
            self.focus_due = true;
        }
        self.focused = focused;
    }

    /// 使用者改了內容：5 秒後跑；5 秒內又改就從頭算。
    pub fn note_edit(&mut self, now: Instant) {
        self.edit_due = Some(now + EDIT_DELAY);
    }

    pub fn due(&self, now: Instant) -> bool {
        self.focus_due || self.edit_due.is_some_and(|t| now >= t) || self.since_last(now).is_none_or(|d| d >= INTERVAL)
    }

    /// 一輪開始了（不管成不成功，下一次由下一個時機決定）。
    pub fn started(&mut self, now: Instant) {
        self.last_check = Some(now);
        self.edit_due = None;
        self.focus_due = false;
    }

    /// 要等多久畫面才要再叫醒一次（5 秒防連改的時間點）。
    pub fn wake_in(&self, now: Instant) -> Option<Duration> {
        self.edit_due.map(|t| t.saturating_duration_since(now))
    }
}

/// 設定頁同步區的狀態列。
pub fn status_text(on: bool, conflict: bool, state: &SyncState, today: NaiveDate) -> String {
    if conflict {
        return "這台跟雲端都改過，選一份".into();
    }
    let last = state.last_at.as_deref().and_then(|t| DateTime::parse_from_rfc3339(t).ok()).zip(state.last_dir).map(|(at, dir)| {
        let at = at.with_timezone(&schedule::taipei());
        let when = if at.date_naive() == today { at.format("%H:%M").to_string() } else { at.format("%m-%d %H:%M").to_string() };
        format!("上次 {when}（{}）", dir.label())
    });
    match (on, last) {
        (true, Some(l)) => format!("自動同步中，{l}"),
        (true, None) => "自動同步中，還沒同步過".into(),
        (false, Some(l)) => format!("自動同步沒開，{l}"),
        (false, None) => "還沒同步過".into(),
    }
}

/// 自動那一輪出錯：不跳視窗，寫在狀態列，下個時機再試；登入失效是另一回事（已停止自動同步）。
pub fn auto_failure(reason: &str) -> String {
    if reason == crate::errors::SIGN_IN_AGAIN { reason.to_string() } else { format!("自動同步失敗：{reason}，會再試") }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ladder_core::sync::Dir;

    fn s(n: u64) -> Duration {
        Duration::from_secs(n)
    }

    #[test]
    fn the_first_check_after_opening_or_signing_in_is_due_immediately() {
        let t0 = Instant::now();
        let a = Auto::default();
        assert!(a.due(t0));
    }

    #[test]
    fn it_repeats_every_five_minutes_while_open() {
        let t0 = Instant::now();
        let mut a = Auto::default();
        a.started(t0);
        assert!(!a.due(t0 + s(299)));
        assert!(a.due(t0 + s(300)));
    }

    #[test]
    fn regaining_focus_triggers_only_after_a_minute_since_the_last_check() {
        let t0 = Instant::now();
        let mut a = Auto::default();
        a.observe_focus(t0, true);
        a.started(t0);
        a.observe_focus(t0 + s(10), false);
        a.observe_focus(t0 + s(30), true);
        assert!(!a.due(t0 + s(30)), "才 30 秒，不算");
        a.observe_focus(t0 + s(40), false);
        a.observe_focus(t0 + s(70), true);
        assert!(a.due(t0 + s(70)), "滿 1 分鐘的那次拿到焦點");
        a.started(t0 + s(70));
        assert!(!a.due(t0 + s(71)), "一直有焦點不會重複觸發");
    }

    #[test]
    fn an_edit_syncs_after_five_quiet_seconds_and_further_edits_restart_the_wait() {
        let t0 = Instant::now();
        let mut a = Auto::default();
        a.started(t0);
        a.note_edit(t0 + s(10));
        assert!(!a.due(t0 + s(14)));
        a.note_edit(t0 + s(14));
        assert!(!a.due(t0 + s(18)), "連改：從最後一次改算起");
        assert_eq!(a.wake_in(t0 + s(18)), Some(s(1)));
        assert!(a.due(t0 + s(19)));
        a.started(t0 + s(19));
        assert!(!a.due(t0 + s(20)), "只跑一次");
        assert_eq!(a.wake_in(t0 + s(20)), None);
    }

    #[test]
    fn a_due_check_that_could_not_start_stays_due() {
        let t0 = Instant::now();
        let mut a = Auto::default();
        a.started(t0);
        a.note_edit(t0);
        assert!(a.due(t0 + s(6)) && a.due(t0 + s(7)), "上一輪還在跑時沒 started，之後還是要跑");
    }

    #[test]
    fn status_line_texts() {
        let today = NaiveDate::from_ymd_opt(2026, 11, 30).unwrap();
        let mut st = SyncState::default();
        assert_eq!(status_text(true, false, &st, today), "自動同步中，還沒同步過");
        assert_eq!(status_text(false, false, &st, today), "還沒同步過");
        st.last_at = Some("2026-11-29T23:59:00Z".into());
        st.last_dir = Some(Dir::FromCloud);
        assert_eq!(status_text(true, false, &st, today), "自動同步中，上次 07:59（雲端→這台）");
        st.last_at = Some("2026-11-27T09:10:00Z".into());
        st.last_dir = Some(Dir::ToCloud);
        assert_eq!(status_text(true, false, &st, today), "自動同步中，上次 11-27 17:10（這台→雲端）");
        assert_eq!(status_text(false, false, &st, today), "自動同步沒開，上次 11-27 17:10（這台→雲端）");
        assert_eq!(status_text(true, true, &st, today), "這台跟雲端都改過，選一份");
    }

    #[test]
    fn automatic_failures_say_they_will_retry_but_a_dead_login_does_not() {
        assert_eq!(auto_failure("連不上 Firebase（連線失敗或逾時）"), "自動同步失敗：連不上 Firebase（連線失敗或逾時），會再試");
        assert_eq!(auto_failure(crate::errors::SIGN_IN_AGAIN), "請重新用 Google 登入");
    }
}
