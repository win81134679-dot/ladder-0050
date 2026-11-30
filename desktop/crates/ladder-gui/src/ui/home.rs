//! 下一步（首頁）：現價卡、到價橫幅、持股環、下次加碼／減碼卡、保護卡、資料列。文字照 `docs\畫面.md`〈1. 下一步〉與〈正本文字與一致性規則〉。

use chrono::{DateTime, NaiveDate};
use eframe::egui::{self, Align, Color32, Layout, Ui};
use ladder_core::model::{Action, EntryPlan, Guard, NextStep, PendingBuy, TradeKind};
use ladder_core::quote::PriceKind;

use crate::app::{App, Dialog};
use crate::args::Page;
use crate::fmt;
use crate::forms::{self, TradeForm};
use crate::icons::Icon;
use crate::schedule;
use crate::theme::Palette;
use crate::valuation;
use crate::widgets::{self, ButtonKind, bold, num, num_bold, text, wrap};

pub fn page(app: &mut App, ui: &mut Ui, p: &Palette) {
    super::header(ui, p, "下一步", "", |_| {});
    let no_token = app.st.settings.finlab_token.trim().is_empty();
    if app.bars.is_empty() {
        empty(app, ui, p, no_token);
        return;
    }
    let next = match &app.d.next {
        Some(Ok(n)) => n.clone(),
        Some(Err(e)) => {
            widgets::card(ui, p.error_container, |ui| {
                wrap(ui, text(format!("算不出下一步：{e}"), 15.0, p.on_error_container));
            });
            return;
        }
        None => return,
    };
    if let Some(Err(e)) = &app.d.position {
        widgets::card(ui, p.error_container, |ui| {
            wrap(ui, text(format!("成交簿有問題，先用模擬帳戶算：{e}。到「帳戶」修正那一筆。"), 14.0, p.on_error_container));
        });
        ui.add_space(12.0);
    }
    price_card(app, ui, p, &next);
    if next.due.is_some() {
        ui.add_space(12.0);
        due_banner(app, ui, p, &next);
    }
    for buy in app.st.pending_buys.clone() {
        ui.add_space(12.0);
        pending_banner(app, ui, p, &buy, next.close);
    }
    ui.add_space(12.0);
    let wide = ui.available_width() >= 600.0;
    if wide {
        ui.horizontal_top(|ui| {
            let left = 250.0;
            ui.allocate_ui_with_layout(egui::vec2(left, 0.0), Layout::top_down(Align::Min), |ui| ring_card(app, ui, p, &next));
            ui.add_space(4.0);
            ui.allocate_ui_with_layout(egui::vec2(ui.available_width(), 0.0), Layout::top_down(Align::Min), |ui| {
                if entry_card(app, ui, p, &next) {
                    ui.add_space(12.0);
                }
                level_card(ui, p, &next, true);
                ui.add_space(12.0);
                level_card(ui, p, &next, false);
            });
        });
    } else {
        ring_card(app, ui, p, &next);
        ui.add_space(12.0);
        if entry_card(app, ui, p, &next) {
            ui.add_space(12.0);
        }
        level_card(ui, p, &next, true);
        ui.add_space(12.0);
        level_card(ui, p, &next, false);
    }
    if app.st.rules.guard != Guard::None {
        ui.add_space(12.0);
        guard_card(app, ui, p, &next);
    }
    ui.add_space(14.0);
    data_row(app, ui, p);
}

fn empty(app: &mut App, ui: &mut Ui, p: &Palette, no_token: bool) {
    widgets::card(ui, p.surface_low, |ui| {
        if no_token {
            ui.label(bold("先到設定填 FinLab token", 18.0, p.on_surface));
            wrap(ui, text("App 每天從 FinLab 抓 0050 的收盤價來算加碼價與減碼價。token 在 ai.finlab.tw/api_token。", 14.0, p.on_surface_variant));
            ui.add_space(8.0);
            if widgets::button(ui, ButtonKind::Filled, Some(Icon::Gear), "到設定", true).clicked() {
                app.page = Page::Settings;
            }
        } else {
            ui.label(bold("還沒有行情資料", 18.0, p.on_surface));
            wrap(ui, text("按「更新」從 FinLab 抓 0050（每張表只讀約 0.6 MB）。", 14.0, p.on_surface_variant));
            ui.add_space(8.0);
            let busy = app.fetching();
            if widgets::button(ui, ButtonKind::Filled, Some(Icon::Refresh), if busy { "FinLab 更新中…" } else { "更新" }, !busy).clicked() {
                app.refresh();
            }
            if let Some(e) = &app.fetch_error {
                ui.add_space(4.0);
                wrap(ui, text(e, 13.0, p.error));
            }
        }
    });
}

fn short_date(d: NaiveDate) -> String {
    d.format("%m-%d").to_string()
}

fn price_card(app: &mut App, ui: &mut Ui, p: &Palette, n: &NextStep) {
    let now = app.now();
    let busy = app.fetching();
    widgets::card(ui, p.surface_low, |ui| {
        ui.horizontal(|ui| {
            ui.vertical(|ui| {
                ui.spacing_mut().item_spacing.y = 2.0;
                ui.horizontal(|ui| {
                    ui.label(bold("0050", 20.0, p.on_surface_variant));
                    ui.add_space(6.0);
                    ui.label(num_bold(fmt::price(n.close), 40.0, p.on_surface));
                });
                let when = if n.as_of == now.date() { format!("{} 收盤", n.as_of) } else { format!("資料到 {}", short_date(n.as_of)) };
                ui.label(text(when, 14.0, p.on_surface_variant));
            });
            ui.with_layout(Layout::right_to_left(Align::Min), |ui| {
                if widgets::icon_button(ui, Icon::Refresh, "更新：從 FinLab 抓最新收盤", busy).clicked() {
                    app.refresh();
                }
                if busy {
                    ui.label(text("FinLab 更新中…", 13.0, p.on_surface_variant));
                }
            });
        });
        ui.add_space(6.0);
        // 收盤後到 FinLab 晚上出今天那根之前，這行換成今天的收盤價。
        let want_today = schedule::quote_window(now) && app.bars.last().is_some_and(|b| b.date < now.date());
        if want_today {
            match &app.quote {
                Some(q) if q.date == now.date() => {
                    // 到價那天改量成交後的價位：舊價位已經是要成交的那一筆，不能再拿來比。
                    let lv: &NextStep = n.after_due.as_deref().unwrap_or(n);
                    let src = format!("{} {}", q.source.label(), q.time.format("%H:%M"));
                    let closing = q.kind == PriceKind::Trade && schedule::is_closing(q.time);
                    match q.kind {
                        PriceKind::Trade if closing => {
                            widgets::line(ui, num(format!("今天收盤 {}（{}）", fmt::price(q.price), q.source.label()), 14.5, p.on_surface));
                            widgets::line(ui, num(quote_distance("距今天收盤", q.price, lv), 14.5, p.on_surface));
                        }
                        PriceKind::Trade | PriceKind::Bid => {
                            let label = if q.kind == PriceKind::Trade { "盤中" } else { "盤中 委買" };
                            widgets::line(ui, num(format!("{label} {}（{src}）", fmt::price(q.price)), 14.5, p.on_surface));
                            widgets::line(ui, num(quote_distance("距盤中價", q.price, lv), 14.5, p.on_surface));
                        }
                        PriceKind::PrevClose => {
                            widgets::line(ui, num(format!("盤中還沒有成交（昨收 {}，{src}）", fmt::price(q.price)), 14.5, p.on_surface));
                        }
                    }
                }
                _ if app.quoting() => {
                    ui.label(num(if schedule::in_session(now) { "盤中現價抓取中…" } else { "今天收盤價抓取中…" }, 14.5, p.on_surface));
                }
                _ if schedule::in_session(now) => {
                    ui.label(num(app.quote_error.clone().unwrap_or_else(|| "盤中現價：未設定".into()), 14.5, p.on_surface));
                }
                _ => {
                    if let Some(e) = &app.quote_error {
                        ui.label(num(e.clone(), 14.5, p.on_surface));
                    }
                }
            }
        }
        if let Some(r) = &app.d.ref_info {
            let when = r.date.map(|d| format!("，{} {}", short_date(d), r.label)).unwrap_or_default();
            let last = if r.heading == "距上次訊號" { "上次訊號" } else { "上次" };
            widgets::line(ui, num(format!("{} {}（{last} {}{when}）", r.heading, fmt::signed_pct(n.close / r.price - 1.0), fmt::price(r.price)), 14.5, p.on_surface_variant));
        }
        if let Some(e) = &app.fetch_error {
            wrap(ui, text(e, 13.5, p.error));
        } else if let Some(note) = &app.fetch_note {
            wrap(ui, text(note, 13.5, p.on_surface_variant));
        }
    });
}

/// 盤中（或收盤後今天收盤）那行的距離：兩個價位各自離這個價多遠（卡片上的百分比是離 FinLab 收盤，兩個都標出來才不會看成衝突）。
fn quote_distance(label: &str, price: f64, lv: &NextStep) -> String {
    let dist = |level: f64| fmt::signed_pct(level / price - 1.0);
    format!("{label}：加碼價{}{}　減碼價{}{}", fmt::NBSP, dist(lv.add_price), fmt::NBSP, dist(lv.cut_price))
}

/// 到價橫幅內文：下個交易日開盤做什麼。括號金額＝顯示的股數×收盤，不是預算。
fn due_body(as_of: NaiveDate, buy: bool, shares: f64, close: f64, weight_before: f64, weight_after: f64) -> String {
    format!(
        "{}開盤{}{}（{}），持股 {} → {}",
        fmt::next_open(as_of),
        if buy { "買 " } else { "賣 " },
        fmt::qty(shares),
        fmt::wan(shares * close),
        fmt::pct(weight_before),
        fmt::pct(weight_after)
    )
}

fn due_text(n: &NextStep) -> Option<(bool, String, String, i64, TradeKind)> {
    let due = n.due?;
    let buy = due.amount > 0.0;
    let shares = (due.amount.abs() / n.close).round() as i64;
    let (title, kind) = match due.action {
        Action::Add => ("今天到加碼價！", TradeKind::Add),
        Action::Cut => ("今天到減碼價！", TradeKind::Cut),
        Action::Derisk => ("今天保護觸發！", TradeKind::Derisk),
        Action::Restore => ("今天保護結束！", TradeKind::Restore),
        _ => ("今天到價！", TradeKind::Manual),
    };
    let body = due_body(n.as_of, buy, shares as f64, n.close, due.weight_before, due.weight_after);
    Some((buy, title.to_string(), body, shares, kind))
}

/// 今天到價時環外圈的顏色：加碼紅、減碼綠、保護類淡紫。
fn due_color(p: &Palette, n: &NextStep) -> Option<Color32> {
    n.due.map(|f| match f.action {
        Action::Add => p.add,
        Action::Cut => p.cut,
        _ => p.guard,
    })
}

fn due_banner(app: &mut App, ui: &mut Ui, p: &Palette, n: &NextStep) {
    let Some((buy, title, body, shares, kind)) = due_text(n) else { return };
    let (bg, fg) = if buy { (p.add, p.on_add) } else { (p.cut, p.on_cut) };
    let mut record = false;
    widgets::card(ui, bg, |ui| {
        widgets::text_and_action(
            ui,
            160.0,
            |ui| {
                ui.label(bold(title, 17.0, fg));
                wrap(ui, num(body, 15.5, fg));
            },
            |ui| {
                let label = if buy { "我買了，記一筆" } else { "我賣了，記一筆" };
                record = widgets::colored_button(ui, ButtonKind::Filled, None, label, true, Some((fg, bg))).clicked();
            },
        );
    });
    if record {
        let mut f = TradeForm::new(kind, app.now().date(), Some(shares as f64), Some(n.close));
        f.refresh_estimates(&app.st.rules, &app.bars);
        app.dialog = Some(Dialog::Trade(f));
    }
}

/// 入金待買橫幅的兩行字。過了下個交易日還沒記，就改成提醒「還沒買」。
fn pending_lines(buy: &PendingBuy, today: NaiveDate) -> (String, String) {
    let open = fmt::next_open(buy.date);
    if today > schedule::next_trading_day(buy.date) {
        (format!("{} 入金，還沒買 {}", short_date(buy.date), fmt::qty(buy.shares)), format!("約 {}；過了{open}還沒記", fmt::wan(buy.amount)))
    } else {
        (format!("入金待買：{open}開盤買 {}", fmt::qty(buy.shares)), format!("{} 入金，約 {}", short_date(buy.date), fmt::wan(buy.amount)))
    }
}

fn pending_banner(app: &mut App, ui: &mut Ui, p: &Palette, buy: &PendingBuy, close: f64) {
    let mut record = false;
    let (head, sub) = pending_lines(buy, app.now().date());
    widgets::card(ui, p.primary_container, |ui| {
        widgets::text_and_action(
            ui,
            160.0,
            |ui| {
                wrap(ui, num(head, 15.5, p.on_primary_container));
                wrap(ui, num(sub, 13.0, p.on_primary_container));
            },
            |ui| {
                record = widgets::button(ui, ButtonKind::Filled, None, "我買了，記一筆", true).clicked();
            },
        );
    });
    if record {
        let mut f = TradeForm::new(TradeKind::ContribBuy, app.now().date(), Some(buy.shares), Some(close));
        f.pending_id = Some(buy.id.clone());
        f.refresh_estimates(&app.st.rules, &app.bars);
        app.dialog = Some(Dialog::Trade(f));
    }
}

fn ring_card(app: &mut App, ui: &mut Ui, p: &Palette, n: &NextStep) {
    let v = app.valuation();
    let m = v.map_or(valuation::mark(n.shares, n.cash, n.close), |v| valuation::mark(n.shares, n.cash, v.price));
    widgets::card(ui, p.surface_low, |ui| {
        ui.vertical_centered(|ui| {
            ui.spacing_mut().item_spacing.y = 4.0;
            widgets::position_ring(ui, 168.0, m.weight, !n.uses_account, n.guard.active, due_color(p, n));
            ui.add_space(4.0);
            ui.label(num(format!("股票 {}｜預備金 {}", fmt::pct(m.weight), fmt::pct(1.0 - m.weight)), 14.5, p.on_surface));
            ui.label(num(format!("總資產 約 {}", fmt::wan(m.equity)), 14.5, p.on_surface_variant));
            if let Some(v) = v {
                ui.label(text(v.note(), 12.5, p.on_surface_variant));
            }
            if !n.uses_account {
                let r = ui.add(egui::Label::new(text("今天進場的試算（去「帳戶」填你的）", 13.5, p.primary)).sense(egui::Sense::click()));
                if r.on_hover_cursor(egui::CursorIcon::PointingHand).clicked() {
                    app.page = Page::Account;
                }
            }
        });
    });
}

/// 進場卡的三行字（標題、大字、補充）。持股從 0 起算；買不起 1 股時不叫人進場。
fn entry_lines(e: &EntryPlan, as_of: NaiveDate) -> (String, String, String) {
    let title = format!("今天進場（投入 {}）", fmt::wan(e.capital));
    if e.shares <= 0 {
        return (title, format!("投入{}{}{}買不起 1 股", fmt::NBSP, fmt::wan(e.capital), fmt::NBSP), "到設定〈模擬帳戶〉把投入資金調高。".into());
    }
    let same = if fmt::pct(e.weight) == fmt::pct(e.target_weight) { "跟策略現在一樣".to_string() } else { format!("策略現在是{}{}", fmt::NBSP, fmt::pct(e.target_weight)) };
    (
        title,
        format!("{}開盤買 {}（約 {}）", fmt::next_open(as_of), fmt::qty(e.shares as f64), fmt::wan(e.cost)),
        format!("預備金留 {}，持股 0% → {}（{same}）", fmt::wan(e.cash_left), fmt::pct(e.weight)),
    )
}

/// 帳戶沒填時的「今天進場」卡；回傳有沒有畫（呼叫端據此決定要不要加間距）。
fn entry_card(app: &mut App, ui: &mut Ui, p: &Palette, n: &NextStep) -> bool {
    let Some(e) = n.entry else { return false };
    let (title, big, rest) = entry_lines(&e, n.as_of);
    let mut go = false;
    widgets::card(ui, p.primary_container, |ui| {
        ui.spacing_mut().item_spacing.y = 4.0;
        ui.label(bold(title, 14.0, p.on_primary_container));
        wrap(ui, num_bold(big, 22.0, p.on_primary_container));
        wrap(ui, num(rest, 14.5, p.on_primary_container));
        wrap(ui, text("投入金額到設定〈模擬帳戶〉改。", 12.5, p.on_primary_container));
        if e.shares > 0 {
            ui.add_space(4.0);
            go = widgets::button(ui, ButtonKind::Filled, None, "我照這個進場了", true).clicked();
        }
    });
    if go {
        app.begin_entry(n);
    }
    true
}

fn level_card(ui: &mut Ui, p: &Palette, step: &NextStep, add: bool) {
    // 到價那天改顯示「這筆成交之後」的下一步（參考價換成今天收盤），不然會叫人用舊價位再做一次。
    let after_fill = step.after_due.is_some();
    let n: &NextStep = step.after_due.as_deref().unwrap_or(step);
    let accent = if add { p.add } else { p.cut };
    let blocked = add && n.guard.active;
    let (title, cmp, verb) = match (add, after_fill) {
        (true, false) => ("下次加碼", "以下", "買"),
        (false, false) => ("下次減碼", "以上", "賣"),
        (true, true) => ("成交後的下次加碼", "以下", "買"),
        (false, true) => ("成交後的下次減碼", "以上", "賣"),
    };
    let (price, shares, after) = if add { (n.add_price, n.add_shares, n.weight_after_add) } else { (n.cut_price, n.cut_shares, n.weight_after_cut) };
    widgets::accent_card(ui, if blocked { accent.gamma_multiply(0.35) } else { accent }, |ui| {
        ui.spacing_mut().item_spacing.y = 3.0;
        ui.label(bold(title, 14.0, accent));
        wrap(ui, num_bold(format!("收盤 {} {cmp}|（距收盤{}{}）", fmt::price(price), fmt::NBSP, fmt::signed_pct(price / n.close - 1.0)), 22.0, p.on_surface));
        if blocked {
            ui.label(text("保護中：到價也不買", 14.5, p.on_surface_variant));
        } else if shares <= 0 {
            ui.label(text(if add { "預備金不夠買 1 股" } else { "沒有股票可賣" }, 14.5, p.on_surface_variant));
        } else {
            let money = fmt::wan(shares as f64 * price);
            wrap(ui, num(format!("→ 到價後，下個交易日開盤{verb} |{}（約 {money}）", fmt::qty(shares as f64)), 15.5, p.on_surface));
            ui.label(num(format!("持股 {} → {}", fmt::pct(n.weight_now), fmt::pct(after)), 14.5, p.on_surface_variant));
        }
    });
}

fn guard_card(app: &App, ui: &mut Ui, p: &Palette, n: &NextStep) {
    let g = &n.guard;
    let title = forms::guard_headline(app.st.rules.guard, g.active, app.st.rules.floor_weight);
    let fill = if g.active { p.guard_container } else { p.surface_low };
    widgets::card(ui, fill, |ui| {
        ui.spacing_mut().item_spacing.y = 3.0;
        wrap(ui, bold(title, 15.0, if g.active { p.guard } else { p.on_surface }));
        if let Some(sma) = g.sma200 {
            let trend = match g.sma200_rising {
                Some(true) => "，比 20 天前高",
                Some(false) => "，比 20 天前低",
                None => "",
            };
            ui.label(num(format!("SMA200 {}{trend}", fmt::price(sma)), 14.0, p.on_surface_variant));
        }
    });
}

fn data_row(app: &App, ui: &mut Ui, p: &Palette) {
    let mut parts = Vec::new();
    if let (Some(q), Some(l)) = (app.gui.quota, app.gui.limit_size) {
        parts.push(format!("FinLab 今日配額 {}／{}{}MB", fmt::money(q), fmt::money(l), fmt::NBSP));
    }
    if let Ok(t) = DateTime::parse_from_rfc3339(&app.fetched_at) {
        let t = t.with_timezone(&schedule::taipei());
        let when = if t.date_naive() == app.now().date() { t.format("%H:%M").to_string() } else { t.format("%m-%d %H:%M").to_string() };
        parts.push(format!("上次更新 {when}"));
    }
    parts.push(app.next_fetch_text());
    wrap(ui, num(parts.join(" · |"), 12.5, p.on_surface_variant));
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::theme::{DARK, LIGHT};

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    #[test]
    fn a_friday_signal_says_monday_open_with_the_date_to_double_check() {
        let body = due_body(d("2026-11-27"), true, 721.0, 76.0, 0.69, 0.82);
        assert_eq!(body, "下個交易日（週一\u{a0}11-30）開盤買 721\u{a0}股（5.5\u{a0}萬），持股 69% → 82%");
        let sell = due_body(d("2026-11-26"), false, 519.0, 101.35, 0.69, 0.56);
        assert_eq!(sell, "下個交易日（週五\u{a0}11-27）開盤賣 519\u{a0}股（5.3\u{a0}萬），持股 69% → 56%", "括號金額是 519 股×101.35＝52,601，不是預算");
    }

    #[test]
    fn a_deposit_waiting_to_be_bought_turns_into_a_nag_after_the_next_trading_day() {
        let buy = PendingBuy { id: "p".into(), date: d("2026-11-25"), shares: 100.0, amount: 9_240.0 };
        let (head, sub) = pending_lines(&buy, d("2026-11-26"));
        assert_eq!(head, "入金待買：下個交易日（週四\u{a0}11-26）開盤買 100\u{a0}股", "下個交易日當天還算待買");
        assert_eq!(sub, "11-25 入金，約 9,240");
        let (head, sub) = pending_lines(&buy, d("2026-11-27"));
        assert_eq!(head, "11-25 入金，還沒買 100\u{a0}股", "過了下個交易日");
        assert_eq!(sub, "約 9,240；過了下個交易日（週四\u{a0}11-26）還沒記");
        let friday = PendingBuy { date: d("2026-11-27"), ..buy };
        assert_eq!(pending_lines(&friday, d("2026-11-30")).0, "入金待買：下個交易日（週一\u{a0}11-30）開盤買 100\u{a0}股", "週五入金，週一才是下個交易日");
        assert!(pending_lines(&friday, d("2026-12-01")).0.contains("還沒買"));
    }

    #[test]
    fn intraday_distance_is_labelled_as_from_the_intraday_price() {
        let n = sample_step(76.0, 101.35);
        assert_eq!(quote_distance("距盤中價", 91.8, &n), "距盤中價：加碼價\u{a0}−17.2%　減碼價\u{a0}+10.4%");
    }

    #[test]
    fn the_due_ring_takes_the_direction_color_and_protection_is_lilac_not_teal() {
        for pal in [&LIGHT, &DARK] {
            let mut n = sample_step(76.0, 101.35);
            assert_eq!(due_color(pal, &n), None);
            for (action, want) in [(Action::Add, pal.add), (Action::Cut, pal.cut), (Action::Derisk, pal.guard), (Action::Restore, pal.guard)] {
                n.due = Some(ladder_core::model::Fill {
                    date: d("2026-11-27"),
                    action,
                    signal_close: 92.4,
                    amount: 1.0,
                    shares_delta: 1.0,
                    weight_before: 0.5,
                    weight_after: 0.6,
                    fill_date: None,
                    fill_price: 0.0,
                });
                assert_eq!(due_color(pal, &n), Some(want));
                assert_ne!(due_color(pal, &n), Some(pal.tertiary));
            }
        }
    }

    fn sample_step(add_price: f64, cut_price: f64) -> NextStep {
        NextStep {
            as_of: d("2026-11-27"),
            close: 92.4,
            ref_price: 84.45,
            uses_account: true,
            shares: 0.0,
            cash: 0.0,
            weight_now: 0.69,
            equity: 0.0,
            add_price,
            add_shares: 0,
            add_amount: 0.0,
            weight_after_add: 0.0,
            cut_price,
            cut_shares: 0,
            cut_amount: 0.0,
            weight_after_cut: 0.0,
            guard: ladder_core::model::GuardStatus { active: false, sma200: None, sma200_rising: None, detail: String::new() },
            due: None,
            after_due: None,
            entry: None,
        }
    }

    #[test]
    fn the_entry_card_says_what_to_buy_next_open_and_what_stays_in_cash() {
        let e = EntryPlan { capital: 50_000.0, price: 92.4, target_weight: 0.6866, shares: 371, cost: 34_280.4, fee: 48.0, cash_left: 15_671.6, weight: 0.6863 };
        let (title, big, rest) = entry_lines(&e, d("2026-11-30"));
        assert_eq!(title, "今天進場（投入 5.0\u{a0}萬）");
        assert_eq!(big, "下個交易日（週二\u{a0}12-01）開盤買 371\u{a0}股（約 3.4\u{a0}萬）");
        assert_eq!(rest, "預備金留 1.6\u{a0}萬，持股 0% → 69%（跟策略現在一樣）");
        let far = EntryPlan { weight: 0.60, ..e };
        assert!(entry_lines(&far, d("2026-11-30")).2.ends_with("（策略現在是\u{a0}69%）"));
        let none = EntryPlan { shares: 0, cost: 0.0, fee: 0.0, cash_left: 50.0, weight: 0.0, capital: 50.0, ..e };
        assert_eq!(entry_lines(&none, d("2026-11-30")).1, "投入\u{a0}50\u{a0}買不起 1 股");
    }
}
