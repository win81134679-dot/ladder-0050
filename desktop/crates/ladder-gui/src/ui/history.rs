//! 歷史：模擬帳戶／我的帳戶、績效卡、持股 % 走勢圖（保護區段淡紫底、底部灰色是 0050 價格縮圖）、成交清單、匯出 CSV。

use eframe::egui::{self, Align, Align2, CornerRadius, FontId, Layout, Pos2, Rect, Sense, Shape, Stroke, Ui, pos2, vec2};

use crate::app::App;
use crate::fmt;
use crate::history::{self, Series};
use crate::icons::Icon;
use crate::theme::{self, Palette};
use crate::widgets::{self, ButtonKind, bold, num, text, wrap};

pub fn page(app: &mut App, ui: &mut Ui, p: &Palette) {
    let series = if app.history_mine { app.d.mine.clone() } else { app.d.sim.clone() };
    let rows = series.as_ref().and_then(|s| s.as_ref().ok()).map(|s| s.rows.clone());
    let mut export = false;
    super::header(ui, p, "歷史", "", |ui| {
        export = widgets::button(ui, ButtonKind::Tonal, Some(Icon::Download), "匯出 CSV", rows.as_ref().is_some_and(|r| !r.is_empty())).clicked();
    });
    if export && let Some(rows) = &rows {
        let name = if app.history_mine { "0050加減碼-我的帳戶.csv" } else { "0050加減碼-模擬帳戶.csv" };
        let dir = app.paths.backup_dir();
        let _ = std::fs::create_dir_all(&dir);
        if let Some(path) = rfd::FileDialog::new().set_directory(&dir).set_file_name(name).add_filter("CSV", &["csv"]).save_file() {
            match std::fs::write(&path, history::csv(rows)) {
                Ok(()) => app.toast(format!("已匯出到 {}", path.display()), None),
                Err(e) => app.toast(format!("匯出失敗：{e}"), None),
            }
        }
    }
    if let Some(i) = widgets::segmented(ui, "who", &["模擬帳戶", "我的帳戶"], if app.history_mine { 1 } else { 0 }) {
        app.history_mine = i == 1;
        app.expanded_row = None;
    }
    ui.add_space(4.0);
    let sub = if app.history_mine {
        "從你的期初或第一筆紀錄起，用你記的成交；入金出金不算報酬（時間加權）".to_string()
    } else {
        format!("從 {} 起、起始資金 {}，照目前的規則跑", app.st.sim.start_date, fmt::money(app.st.sim.capital))
    };
    ui.label(text(sub, 13.0, p.on_surface_variant));
    ui.add_space(10.0);
    let s = match series {
        None if app.bars.is_empty() => {
            widgets::card(ui, p.surface_low, |ui| {
                wrap(ui, text("還沒有行情資料：先到首頁按更新。", 14.5, p.on_surface_variant));
            });
            return;
        }
        None => {
            widgets::card(ui, p.surface_low, |ui| {
                wrap(ui, text("還沒填你的帳戶：到「帳戶」填期初持倉或記第一筆成交。", 14.5, p.on_surface_variant));
            });
            return;
        }
        Some(Err(e)) => {
            widgets::card(ui, p.error_container, |ui| {
                wrap(ui, text(format!("算不出來：{e}"), 14.5, p.on_error_container));
            });
            return;
        }
        Some(Ok(s)) => s,
    };
    perf_card(ui, p, &s, app.history_mine);
    ui.add_space(12.0);
    widgets::card(ui, p.surface_low, |ui| chart(ui, p, &s));
    ui.add_space(14.0);
    fills(app, ui, p, &s);
}

/// 卡片下方固定的一行小字：績效是看過全期資料回放出來的，不是承諾。
fn perf_note(mine: bool) -> &'static str {
    if mine {
        "用你記的成交算，入金出金不算報酬。不偷看未來的驗證：每年比一直抱著少 6～8 點，見〈關於〉。"
    } else {
        "照規則從起始日回放一次（看過全期資料）。不偷看未來的驗證：每年比一直抱著少 6～8 點，見〈關於〉。"
    }
}

fn perf_card(ui: &mut Ui, p: &Palette, s: &Series, mine: bool) {
    let pf = s.perf;
    let short = pf.years < 1.0;
    let total = |cagr: f64| (1.0 + cagr).powf(pf.years) - 1.0;
    widgets::card(ui, p.surface_low, |ui| {
        ui.columns(2, |cols| {
            // 兩邊同色同大小：規則的數字不比一直抱著醒目，免得被讀成「規則比較好」。
            let block = |ui: &mut Ui, title: &str, ret: f64, mdd: f64| {
                ui.label(text(title, 13.5, p.on_surface_variant));
                ui.horizontal(|ui| {
                    let label = if short { "累計" } else { "年化" };
                    let value = fmt::signed_pct(if short { total(ret) } else { ret });
                    ui.label(text(label, 13.5, p.on_surface_variant));
                    ui.label(widgets::num_bold(value, 20.0, p.on_surface));
                    ui.add_space(10.0);
                    ui.label(text("最大回撤", 13.5, p.on_surface_variant));
                    ui.label(widgets::num_bold(fmt::pct1(mdd), 20.0, p.on_surface));
                });
            };
            block(&mut cols[0], "這套規則", pf.cagr, pf.max_drawdown);
            block(&mut cols[1], "一直抱著", pf.hold_cagr, pf.hold_max_drawdown);
        });
        if let (Some(a), Some(b)) = (s.dates.first(), s.dates.last()) {
            let note = if short { "；不到一年，不算年化" } else { "" };
            wrap(ui, num(format!("期間 {a} ～ {b}|（{:.1}{}年）{note}", pf.years, fmt::NBSP), 13.0, p.on_surface_variant));
        }
        ui.add_space(2.0);
        wrap(ui, text(perf_note(mine), 12.5, p.on_surface_variant));
    });
}

/// 「保護中」的底色。深色模式下 `guard_container` 是很飽和的紫，會比橘線還搶眼，改用低透明度的淡紫。
fn guard_fill(p: &Palette, dark: bool) -> egui::Color32 {
    if dark { p.guard.gamma_multiply(0.16) } else { p.guard_container }
}

fn chart(ui: &mut Ui, p: &Palette, s: &Series) {
    let guard_color = guard_fill(p, ui.visuals().dark_mode);
    ui.horizontal(|ui| {
        ui.label(bold("持股 % 走勢", 15.0, p.on_surface));
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            legend(ui, guard_color, "保護中");
            legend(ui, p.on_surface_variant.gamma_multiply(0.35), "0050 價格");
            legend(ui, p.orange, "持股 %");
        });
    });
    let (rect, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 230.0), Sense::hover());
    let n = s.dates.len();
    if n < 2 {
        return;
    }
    let painter = ui.painter_at(rect.expand(2.0));
    let plot = Rect::from_min_max(pos2(rect.left() + 42.0, rect.top() + 8.0), pos2(rect.right() - 6.0, rect.bottom() - 22.0));
    let x = |i: usize| plot.left() + plot.width() * i as f32 / (n - 1) as f32;
    let mut i = 0;
    while i < n {
        if s.guard[i] {
            let start = i;
            while i < n && s.guard[i] {
                i += 1;
            }
            painter.rect_filled(Rect::from_min_max(pos2(x(start), plot.top()), pos2(x(i - 1).max(x(start) + 1.0), plot.bottom())), CornerRadius::ZERO, guard_color);
        } else {
            i += 1;
        }
    }
    let (lo, hi) = s.price.iter().fold((f64::INFINITY, f64::NEG_INFINITY), |(a, b), &v| (a.min(v), b.max(v)));
    let band = plot.height() * 0.3;
    let py = |v: f64| plot.bottom() - band * ((v - lo) / (hi - lo).max(1e-9)) as f32;
    let step = (n / (plot.width() as usize).max(1)).max(1);
    let line: Vec<Pos2> = (0..n).step_by(step).map(|i| pos2(x(i), py(s.price[i]))).collect();
    let gray = p.on_surface_variant;
    for w in line.windows(2) {
        painter.add(Shape::convex_polygon(vec![w[0], w[1], pos2(w[1].x, plot.bottom()), pos2(w[0].x, plot.bottom())], gray.gamma_multiply(0.12), Stroke::NONE));
    }
    painter.add(Shape::line(line, Stroke::new(1.0, gray.gamma_multiply(0.45))));
    for (w, label) in [(0.0, "0%"), (0.5, "50%"), (1.0, "100%")] {
        let y = plot.bottom() - plot.height() * w;
        painter.hline(plot.left()..=plot.right(), y, Stroke::new(1.0, p.outline_variant.gamma_multiply(0.7)));
        painter.text(pos2(plot.left() - 6.0, y), Align2::RIGHT_CENTER, label, FontId::new(11.5, theme::num()), p.on_surface_variant);
    }
    let wy = |w: f64| plot.bottom() - plot.height() * w.clamp(0.0, 1.0) as f32;
    let pts: Vec<Pos2> = (0..n).step_by(step).chain(std::iter::once(n - 1)).map(|i| pos2(x(i), wy(s.weight[i]))).collect();
    painter.add(Shape::line(pts, Stroke::new(2.0, p.orange)));
    let years: Vec<(usize, i32)> = {
        let mut v = Vec::new();
        let mut last = None;
        for (i, d) in s.dates.iter().enumerate() {
            let y = chrono::Datelike::year(d);
            if last != Some(y) {
                v.push((i, y));
                last = Some(y);
            }
        }
        v
    };
    let every = ((years.len() as f32 * 44.0 / plot.width()).ceil() as usize).max(1);
    for (k, (i, y)) in years.iter().enumerate() {
        if k % every == 0 && x(*i) < plot.right() - 20.0 {
            painter.text(pos2(x(*i), plot.bottom() + 4.0), Align2::CENTER_TOP, y.to_string(), FontId::new(11.5, theme::num()), p.on_surface_variant);
        }
    }
    if let Some(pos) = resp.hover_pos().filter(|q| plot.contains(*q)) {
        let i = (((pos.x - plot.left()) / plot.width()) * (n - 1) as f32).round().clamp(0.0, (n - 1) as f32) as usize;
        painter.vline(x(i), plot.top()..=plot.bottom(), Stroke::new(1.0, p.outline));
        painter.circle_filled(pos2(x(i), wy(s.weight[i])), 4.0, p.orange);
        let label = format!("{}  持股 {}  收盤 {}", s.dates[i], fmt::pct(s.weight[i]), fmt::price(s.price[i]));
        let anchor = if x(i) > plot.center().x { Align2::RIGHT_TOP } else { Align2::LEFT_TOP };
        let at = pos2(x(i) + if anchor == Align2::LEFT_TOP { 8.0 } else { -8.0 }, plot.top() + 2.0);
        let galley = painter.layout_no_wrap(label, FontId::new(12.5, theme::num()), p.inverse_on_surface);
        let r = anchor.anchor_size(at, galley.size()).expand2(vec2(6.0, 3.0));
        painter.rect_filled(r, CornerRadius::same(6), p.inverse_surface);
        painter.galley(r.min + vec2(6.0, 3.0), galley, p.inverse_on_surface);
    }
}

fn legend(ui: &mut Ui, color: egui::Color32, label: &str) {
    let p = theme::palette(ui.ctx());
    ui.label(text(label, 12.5, p.on_surface_variant));
    let (r, _) = ui.allocate_exact_size(vec2(14.0, 10.0), Sense::hover());
    ui.painter().rect_filled(r, CornerRadius::same(3), color);
    ui.add_space(6.0);
}

const COLS: [(f32, bool); 6] = [(96.0, false), (104.0, false), (76.0, true), (84.0, true), (72.0, true), (110.0, true)];

fn cells(ui: &mut Ui, values: [egui::RichText; 6]) {
    for ((w, right), v) in COLS.iter().zip(values) {
        let layout = if *right { Layout::right_to_left(Align::Center) } else { Layout::left_to_right(Align::Center) };
        ui.allocate_ui_with_layout(vec2(*w, 22.0), layout, |ui| {
            ui.set_width(*w);
            let job = widgets::tight_text(ui, v);
            ui.add(egui::Label::new(job).truncate());
        });
    }
}

fn fills(app: &mut App, ui: &mut Ui, p: &Palette, s: &Series) {
    widgets::section_title(ui, "成交清單");
    if s.rows.is_empty() {
        ui.label(text("這段期間沒有成交。", 14.0, p.on_surface_variant));
        return;
    }
    let mut toggle = None;
    widgets::card(ui, p.surface_low, |ui| {
        ui.spacing_mut().item_spacing.y = 2.0;
        let head = |s: &str| text(s, 12.5, p.on_surface_variant);
        ui.horizontal(|ui| cells(ui, [head("日期"), head("動作"), head("訊號收盤"), head("成交價"), head("股數"), head("持股 前→後")]));
        widgets::divider(ui);
        for (i, r) in s.rows.iter().enumerate().rev() {
            let color = if r.shares > 0.0 {
                p.add
            } else if r.shares < 0.0 {
                p.cut
            } else {
                p.on_surface
            };
            let opt = |x: Option<f64>| x.map(fmt::price).unwrap_or_else(|| "—".into());
            let fill = match (r.fill_date, r.fill_price) {
                (None, _) => "下個交易日".to_string(),
                (_, Some(v)) => fmt::price(v),
                _ => "—".into(),
            };
            let weights = if r.weight_before.is_finite() { format!("{} → {}", fmt::pct(r.weight_before), fmt::pct(r.weight_after)) } else { "—".into() };
            let shares = if r.shares == 0.0 { "—".to_string() } else { format!("{}{}", if r.shares > 0.0 { "+" } else { "−" }, fmt::shares(r.shares.abs().round())) };
            let row = ui.horizontal(|ui| {
                cells(
                    ui,
                    [
                        num(r.date.to_string(), 14.0, p.on_surface),
                        text(r.label, 14.0, color),
                        num(opt(r.signal_close), 14.0, p.on_surface),
                        num(fill, 14.0, p.on_surface),
                        num(shares, 14.0, p.on_surface),
                        num(weights, 14.0, p.on_surface),
                    ],
                )
            });
            let resp = ui.interact(row.response.rect, ui.make_persistent_id(("fill", i)), Sense::click()).on_hover_cursor(egui::CursorIcon::PointingHand);
            if resp.clicked() {
                toggle = Some(i);
            }
            if app.expanded_row == Some(i) {
                ui.horizontal(|ui| {
                    ui.add_space(COLS[0].0 + 8.0);
                    let share = if r.share_of_equity.is_finite() { format!("占總資產 {}、", fmt::signed_pct(r.share_of_equity).trim_start_matches('+')) } else { String::new() };
                    let when = r.fill_date.map(|d| format!("，{d} 成交")).unwrap_or_default();
                    ui.label(num(format!("{share}金額 {}{when}", fmt::money(r.amount.abs())), 13.0, p.on_surface_variant));
                });
            }
        }
    });
    if let Some(i) = toggle {
        app.expanded_row = if app.expanded_row == Some(i) { None } else { Some(i) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::theme::{DARK, LIGHT};

    #[test]
    fn the_dark_protection_band_is_a_faint_wash_not_a_solid_purple() {
        assert!(guard_fill(&DARK, true).a() < 48, "深色用低透明度，不蓋過橘線");
        assert_eq!(guard_fill(&LIGHT, false), LIGHT.guard_container);
        assert_ne!(guard_fill(&DARK, true), DARK.guard_container);
    }

    #[test]
    fn the_note_under_the_performance_card_is_fixed_and_points_to_the_out_of_sample_check() {
        assert_eq!(perf_note(false), "照規則從起始日回放一次（看過全期資料）。不偷看未來的驗證：每年比一直抱著少 6～8 點，見〈關於〉。");
        assert!(perf_note(true).contains("不偷看未來的驗證：每年比一直抱著少 6～8 點，見〈關於〉。"));
    }
}
