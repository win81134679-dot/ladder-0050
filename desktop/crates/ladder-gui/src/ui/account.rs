//! 帳戶：持倉卡、期初／記一筆成交／入金出金的入口、成交簿與入出金清單。文字照 `docs\畫面.md`〈2. 帳戶〉。

use eframe::egui::{self, Align, Layout, Sense, Ui, vec2};
use ladder_core::ledger;
use ladder_core::model::Side;

use crate::app::{App, Dialog};
use crate::fmt;
use crate::forms::{self, CashForm, OpeningForm, TradeForm};
use crate::icons::Icon;
use crate::theme::Palette;
use crate::widgets::{self, ButtonKind, bold, num, text, wrap};

pub fn page(app: &mut App, ui: &mut Ui, p: &Palette) {
    super::header(ui, p, "帳戶", "以你自己記的成交為準；持倉全部由期初＋成交簿＋入金出金推出來", |_| {});
    position_card(app, ui, p);
    ui.add_space(12.0);
    ui.horizontal(|ui| {
        let today = app.now().date();
        if widgets::button(ui, ButtonKind::Filled, Some(Icon::Plus), "記一筆成交", true).clicked() {
            let price = app.bars.last().map(|b| b.raw_close);
            let mut f = TradeForm::new(ladder_core::model::TradeKind::Manual, today, None, price);
            f.refresh_estimates(&app.st.rules, &app.bars);
            app.dialog = Some(Dialog::Trade(f));
        }
        if widgets::button(ui, ButtonKind::Tonal, None, "入金／出金", true).clicked() {
            app.dialog = Some(Dialog::Cash(CashForm::new(today)));
        }
        if widgets::button(ui, ButtonKind::Outlined, None, "期初持倉", true).clicked() {
            app.dialog = Some(Dialog::Opening(OpeningForm::from(&app.st.opening, today)));
        }
    });
    ui.add_space(16.0);
    trades(app, ui, p);
    if !app.st.cash_moves.is_empty() {
        ui.add_space(16.0);
        cash_moves(app, ui, p);
    }
    ui.add_space(16.0);
    deposit_reminder(app, ui, p);
    ui.add_space(14.0);
    wrap(
        ui,
        text(
            format!("加碼價、減碼價預設從策略的參考價算：規則從 {} 回放到今天、最後一次訊號那天的收盤（跟 TradingView 版、研究一致），不是你的成交價。帳戶只決定買賣幾股。要改成用你的成交價，到設定〈規則〉切換；那個模式下自己決定的成交不改參考價。", app.st.sim.start_date),
            12.5,
            p.on_surface_variant,
        ),
    );
}

fn deposit_reminder(app: &mut App, ui: &mut Ui, p: &Palette) {
    widgets::section_title(ui, "入金提醒");
    let mut changed = false;
    widgets::card(ui, p.surface_low, |ui| {
        ui.spacing_mut().item_spacing.y = 10.0;
        let s = &mut app.st.settings;
        widgets::setting(ui, "每月入金提醒", "只是提醒，不自動入帳；每次金額可以不同", |ui| {
            changed |= widgets::switch(ui, &mut s.deposit_reminder, true).changed();
        });
        if s.deposit_reminder {
            widgets::setting(ui, "每月幾號", "沒有那一天就用月底", |ui| {
                let mut day = s.deposit_reminder_day as f64;
                if widgets::stepper(ui, &mut day, 1.0, 1.0, 1.0..=31.0, 0, " 號") {
                    s.deposit_reminder_day = day as i32;
                    changed = true;
                }
            });
            widgets::setting(ui, "建議金額", "提醒裡寫的金額，入金時可改", |ui| {
                changed |= widgets::stepper(ui, &mut s.deposit_reminder_amount, 1.0, 1000.0, 0.0..=1e9, 0, " 元");
            });
        }
        wrap(ui, text("提醒由手機發；Windows 版只同步這個設定。", 12.5, p.on_surface_variant));
    });
    if changed {
        app.changed();
    }
}

fn position_card(app: &App, ui: &mut Ui, p: &Palette) {
    let Some(pos) = &app.d.position else {
        widgets::card(ui, p.surface_low, |ui| {
            ui.label(bold("還沒填你的帳戶", 17.0, p.on_surface));
            wrap(ui, text("首頁現在是「今天進場」的試算。按「期初持倉」填開始用 App 那天的股數、平均成本、預備金；之前的成交不用一筆筆補。", 14.0, p.on_surface_variant));
        });
        return;
    };
    let pos = match pos {
        Ok(pos) => pos,
        Err(e) => {
            widgets::card(ui, p.error_container, |ui| {
                wrap(ui, text(format!("成交簿算不下去：{e}。點那一筆修改股數，或補記之前的買進。"), 14.5, p.on_error_container));
            });
            return;
        }
    };
    let val = app.valuation();
    let price = val.map_or(pos.avg_cost, |v| v.price);
    let value = pos.shares * price;
    let unreal = pos.unrealized_pnl(price);
    let pnl_color = |x: f64| {
        if x.round() > 0.0 {
            p.add
        } else if x.round() < 0.0 {
            p.cut
        } else {
            p.on_surface
        }
    };
    let unreal_pct = if pos.cost_basis > 0.0 { format!("（{}）", fmt::signed_pct(unreal / pos.cost_basis)) } else { String::new() };
    widgets::card(ui, p.surface_low, |ui| {
        ui.horizontal(|ui| {
            ui.label(bold("持倉", 17.0, p.on_surface));
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if let Some(v) = val {
                    ui.label(text(v.note(), 12.5, p.on_surface_variant));
                }
            });
        });
        ui.add_space(4.0);
        ui.spacing_mut().item_spacing.x = 40.0;
        ui.columns(2, |cols| {
            let l = &mut cols[0];
            widgets::stat_row(l, "股數", &fmt::qty(pos.shares), p.on_surface);
            widgets::stat_row(l, "平均成本", &fmt::price(pos.avg_cost), p.on_surface);
            widgets::stat_row(l, "市值", &fmt::money(value), p.on_surface);
            widgets::stat_row(l, "未實現損益", &format!("{}{unreal_pct}", fmt::signed_money(unreal)), pnl_color(unreal));
            widgets::stat_row(l, "已實現損益", &fmt::signed_money(pos.realized_pnl), pnl_color(pos.realized_pnl));
            let total = pos.total_pnl(price);
            let total_pct = if pos.invested() > 0.0 { format!("（{}）", fmt::signed_pct(total / pos.invested())) } else { String::new() };
            widgets::stat_row(l, "總損益", &format!("{}{total_pct}", fmt::signed_money(total)), pnl_color(total));
            let r = &mut cols[1];
            widgets::stat_row(r, "預備金", &fmt::money(pos.cash), p.on_surface);
            widgets::stat_row(r, "總資產", &fmt::money(value + pos.cash), p.on_surface);
            widgets::stat_row(r, "累計手續費與稅", &fmt::money(pos.fees_paid), p.on_surface);
            widgets::stat_row(r, "淨入金", &fmt::signed_money(pos.net_deposits), p.on_surface);
        });
        let o = &app.st.opening;
        if let Some(d) = o.date {
            ui.add_space(4.0);
            ui.label(num(
                format!("期初 {d}：{} 股、均價 {}、預備金 {}", fmt::shares(o.shares), fmt::price(o.avg_cost), fmt::money(o.cash)),
                12.5,
                p.on_surface_variant,
            ));
        }
    });
}

const COLS: [(f32, bool); 7] = [(92.0, false), (64.0, false), (32.0, false), (60.0, true), (60.0, true), (56.0, true), (100.0, true)];

fn cells(ui: &mut Ui, values: [egui::RichText; 7]) {
    for ((w, right), v) in COLS.iter().zip(values) {
        let layout = if *right { Layout::right_to_left(Align::Center) } else { Layout::left_to_right(Align::Center) };
        ui.allocate_ui_with_layout(vec2(*w, 22.0), layout, |ui| {
            ui.set_width(*w);
            let job = widgets::tight_text(ui, v);
            ui.add(egui::Label::new(job).truncate());
        });
    }
}

fn trades(app: &mut App, ui: &mut Ui, p: &Palette) {
    widgets::section_title(ui, "成交簿");
    if app.st.trades.is_empty() {
        ui.label(text("還沒有成交紀錄。照首頁的建議買賣之後，按「記一筆成交」。", 14.0, p.on_surface_variant));
        return;
    }
    let mut order: Vec<usize> = (0..app.st.trades.len()).collect();
    order.sort_by_key(|&i| std::cmp::Reverse(app.st.trades[i].date));
    let mut edit = None;
    let mut delete = None;
    widgets::card(ui, p.surface_low, |ui| {
        ui.spacing_mut().item_spacing.y = 2.0;
        let head = |s: &str| text(s, 12.5, p.on_surface_variant);
        ui.horizontal(|ui| cells(ui, [head("日期"), head("類型"), head("買賣"), head("股數"), head("成交價"), head("費＋稅"), head("收付（含費）")]));
        widgets::divider(ui);
        for i in order {
            let t = &app.st.trades[i];
            let gross = t.shares * t.price;
            let fee = t.fee.unwrap_or_else(|| ledger::est_fee(gross, &app.st.rules));
            let tax = if t.side == Side::Sell { t.tax.unwrap_or_else(|| ledger::est_tax(gross, &app.st.rules)) } else { 0.0 };
            let (side, side_color) = match t.side {
                Side::Buy => ("買", p.add),
                Side::Sell => ("賣", p.cut),
            };
            let cash = cash_flow(t.side, gross, fee, tax);
            let row = ui.horizontal(|ui| {
                cells(
                    ui,
                    [
                        num(t.date.to_string(), 14.0, p.on_surface),
                        text(forms::kind_label(t.kind), 14.0, p.on_surface),
                        text(side, 14.0, side_color),
                        num(fmt::shares(t.shares), 14.0, p.on_surface),
                        num(fmt::price(t.price), 14.0, p.on_surface),
                        num(fmt::money(fee + tax), 14.0, p.on_surface),
                        num(fmt::signed_money(cash), 14.0, p.on_surface),
                    ],
                );
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if small_icon(ui, Icon::Trash, "刪除這筆（可復原）", p).clicked() {
                        delete = Some(t.id.clone());
                    }
                    if small_icon(ui, Icon::Edit, "修改這筆", p).clicked() {
                        edit = Some(i);
                    }
                });
            });
            // 右邊的修改、刪除鈕不算在整列的點擊範圍裡，否則後註冊的整列會搶走它們的點擊。
            let mut hit = row.response.rect;
            hit.max.x -= 68.0;
            let r = ui.interact(hit, ui.make_persistent_id(("trade-row", &t.id)), Sense::click()).on_hover_cursor(egui::CursorIcon::PointingHand);
            if r.clicked() {
                edit = Some(i);
            }
            if !t.note.is_empty() {
                ui.horizontal(|ui| {
                    ui.add_space(COLS[0].0 + 8.0);
                    ui.label(text(&t.note, 12.5, p.on_surface_variant));
                });
            }
        }
    });
    if let Some(i) = edit {
        let mut f = TradeForm::edit(&app.st.trades[i]);
        f.refresh_estimates(&app.st.rules, &app.bars);
        app.dialog = Some(Dialog::Trade(f));
    }
    if let Some(id) = delete {
        app.delete_trade(&id);
    }
}

/// 成交簿的「收付（含費）」：買進＝付出（股數×價＋費）寫負的，賣出＝收到（股數×價−費−稅）寫正的。
fn cash_flow(side: Side, gross: f64, fee: f64, tax: f64) -> f64 {
    match side {
        Side::Buy => -(gross + fee),
        Side::Sell => gross - fee - tax,
    }
}

fn small_icon(ui: &mut Ui, icon: Icon, tip: &str, p: &Palette) -> egui::Response {
    let (rect, resp) = ui.allocate_exact_size(vec2(28.0, 28.0), Sense::click());
    if resp.hovered() {
        ui.painter().circle_filled(rect.center(), 14.0, p.on_surface.gamma_multiply(0.08));
    }
    crate::icons::paint(ui.painter(), crate::icons::square(rect.center(), 18.0), icon, p.on_surface_variant);
    resp.on_hover_text(tip).on_hover_cursor(egui::CursorIcon::PointingHand)
}

fn cash_moves(app: &mut App, ui: &mut Ui, p: &Palette) {
    widgets::section_title(ui, "入金出金");
    let mut delete = None;
    widgets::card(ui, p.surface_low, |ui| {
        ui.spacing_mut().item_spacing.y = 2.0;
        for (i, m) in app.st.cash_moves.iter().enumerate().rev() {
            ui.horizontal(|ui| {
                ui.allocate_ui_with_layout(vec2(96.0, 22.0), Layout::left_to_right(Align::Center), |ui| {
                    ui.label(num(m.date.to_string(), 14.0, p.on_surface));
                });
                ui.allocate_ui_with_layout(vec2(72.0, 22.0), Layout::left_to_right(Align::Center), |ui| {
                    ui.label(text(if m.amount >= 0.0 { "入金" } else { "出金" }, 14.0, p.on_surface));
                });
                ui.allocate_ui_with_layout(vec2(100.0, 22.0), Layout::right_to_left(Align::Center), |ui| {
                    ui.label(num(fmt::signed_money(m.amount), 14.0, p.on_surface));
                });
                ui.add_space(12.0);
                ui.label(text(&m.note, 13.0, p.on_surface_variant));
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if small_icon(ui, Icon::Trash, "刪除這筆（可復原）", p).clicked() {
                        delete = Some(i);
                    }
                });
            });
        }
    });
    if let Some(i) = delete {
        app.delete_cash_move(i);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_book_shows_cash_paid_negative_and_cash_received_positive_with_fees_in() {
        let buy = cash_flow(Side::Buy, 321.0 * 84.30, 38.0, 0.0);
        assert_eq!(fmt::signed_money(buy), "−27,098", "27,060.3 ＋ 費 38");
        let sell = cash_flow(Side::Sell, 100.0 * 91.50, 13.0, 9.0);
        assert_eq!(fmt::signed_money(sell), "+9,128", "9,150 − 費 13 − 稅 9");
    }
}
