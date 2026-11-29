//! Material 3 風格的元件（照 VPN快傳 的 widgets.rs）：膠囊按鈕、開關、分段切換、卡片、導覽項，加上本 App 的持股環與步進器。
//! 行為（點擊、hover、鍵盤焦點）仍走 egui 的 Response。

use std::f32::consts::{FRAC_PI_2, TAU};

use eframe::egui::{
    self, Align2, Color32, CornerRadius, FontId, Margin, Pos2, Rect, Response, RichText, Sense, Shape, Stroke, StrokeKind, TextFormat, Ui,
    Vec2, pos2, text::LayoutJob, vec2,
};

use crate::icons::{self, Icon};
use crate::theme::{self, Palette};

pub fn text(s: impl Into<String>, size: f32, color: Color32) -> RichText {
    RichText::new(s).size(size).color(color)
}

pub fn bold(s: impl Into<String>, size: f32, color: Color32) -> RichText {
    RichText::new(s).size(size).color(color).family(theme::bold())
}

/// 數字（等寬數字字型）。
pub fn num(s: impl Into<String>, size: f32, color: Color32) -> RichText {
    RichText::new(s).size(size).color(color).family(theme::num())
}

pub fn num_bold(s: impl Into<String>, size: f32, color: Color32) -> RichText {
    RichText::new(s).size(size).color(color).family(theme::num_bold())
}

const BREAK_AFTER: &str = "，；：、。！？";
const NEVER_STARTS_A_LINE: &str = "，；：、。！？）」』”";

/// 可以換行的地方：句讀之後，或字串裡明寫的 `|`。其餘（含空格）都連在一起。
/// egui 對中文每個字之間都能斷，不處理就會斷成「進預備／金」這種詞中間。
pub fn phrases(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut pending = false;
    for ch in s.chars() {
        if ch == '|' {
            if !cur.is_empty() {
                out.push(std::mem::take(&mut cur));
            }
            pending = false;
            continue;
        }
        if pending && ch != ' ' && !NEVER_STARTS_A_LINE.contains(ch) {
            out.push(std::mem::take(&mut cur));
            pending = false;
        }
        cur.push(ch);
        if BREAK_AFTER.contains(ch) {
            pending = true;
        }
    }
    if !cur.is_empty() {
        out.push(cur);
    }
    out
}

fn text_format(ui: &Ui, s: &RichText) -> TextFormat {
    egui::WidgetText::from(s.clone())
        .into_layout_job(ui.style(), egui::FontSelection::Default, egui::Align::Center)
        .sections
        .first()
        .map(|sec| sec.format.clone())
        .unwrap_or_default()
}

/// 正黑體的全形括號把筆畫放在字格正中，兩側各空半個字；貼著內容的那一側收掉，括號就不會離內容一大截。
/// 字串裡沒有多的空白，那段距離是字型自己的。`extra_letter_spacing` 作用在那個字「之前」，
/// 所以收「（」右側＝拉「（」後面那個字，收「）」左側＝拉「）」本身。
fn tight_job(s: &str, format: &TextFormat) -> LayoutJob {
    let pull = -format.font_id.size * 0.3;
    let chars: Vec<char> = s.chars().collect();
    let mut job = LayoutJob::default();
    let mut run = String::new();
    let mut run_tight = false;
    for (i, &ch) in chars.iter().enumerate() {
        let tight = ch == '）' || (i > 0 && chars[i - 1] == '（');
        if tight != run_tight && !run.is_empty() {
            job.append(&std::mem::take(&mut run), 0.0, TextFormat { extra_letter_spacing: if run_tight { pull } else { 0.0 }, ..format.clone() });
        }
        run_tight = tight;
        run.push(ch);
    }
    if !run.is_empty() {
        job.append(&run, 0.0, TextFormat { extra_letter_spacing: if run_tight { pull } else { 0.0 }, ..format.clone() });
    }
    job
}

/// 括號收緊的一段字，給要自己組 `Label`／提示字的地方用。
pub fn tight_text(ui: &Ui, s: RichText) -> LayoutJob {
    let format = text_format(ui, &s);
    tight_job(s.text(), &format)
}

/// 不換行的一行字（括號收緊）。
pub fn line(ui: &mut Ui, s: RichText) -> Response {
    let format = text_format(ui, &s);
    ui.add(egui::Label::new(tight_job(s.text(), &format)).extend())
}

/// 一段會換行的字：每個片語整個放得下就整個放，放不下才換到下一行；單一片語比整列還寬時退回一般換行。
pub fn wrap(ui: &mut Ui, s: RichText) -> Response {
    let format = text_format(ui, &s);
    let full = s.text().to_string();
    let width = ui.available_width();
    ui.scope(|ui| {
        let sp = ui.spacing_mut();
        sp.item_spacing = vec2(0.0, 3.0);
        sp.interact_size.y = 0.0;
        ui.horizontal_wrapped(|ui| {
            for phrase in phrases(&full) {
                let job = tight_job(&phrase, &format);
                let natural = ui.painter().layout_job(job.clone()).size().x;
                let label = egui::Label::new(job);
                ui.add(if natural > width { label.wrap() } else { label.extend() });
            }
        });
    })
    .response
}

/// 左邊一段會換行的字、右邊固定寬度的動作鈕。文字欄寬先扣掉動作的寬度，不然換行的字會把按鈕擠出卡片。
pub fn text_and_action(ui: &mut Ui, action_w: f32, left: impl FnOnce(&mut Ui), action: impl FnOnce(&mut Ui)) {
    ui.horizontal(|ui| {
        let w = (ui.available_width() - action_w - 12.0).max(120.0);
        ui.allocate_ui_with_layout(vec2(w, 0.0), egui::Layout::top_down(egui::Align::Min), |ui| {
            ui.spacing_mut().item_spacing.y = 2.0;
            left(ui);
        });
        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), action);
    });
}

#[cfg(test)]
mod tests {
    use super::phrases;

    #[test]
    fn lines_only_break_after_punctuation_or_at_a_marked_bar() {
        assert_eq!(phrases("照「維持持股比例」：明天買 123 股（約 1.1 萬），其餘 8,900 進預備金"), ["照「維持持股比例」：", "明天買 123 股（約 1.1 萬），", "其餘 8,900 進預備金"]);
        assert_eq!(phrases("開盤買|721 股"), ["開盤買", "721 股"]);
    }

    #[test]
    fn closing_punctuation_and_spaces_never_start_a_line() {
        assert_eq!(phrases("（5.5 萬），持股"), ["（5.5 萬），", "持股"]);
        assert_eq!(phrases("下個交易日（週二 12-01）開盤買 148 股"), ["下個交易日（週二 12-01）開盤買 148 股"], "右括號後面接字不是換行點");
        assert_eq!(phrases("一，  二。三"), ["一，  ", "二。", "三"]);
        assert_eq!(phrases("沒有標點的一整句"), ["沒有標點的一整句"]);
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ButtonKind {
    Filled,
    Tonal,
    Outlined,
    Text,
}

/// 狀態層：hover 8%、按下 12% 的前景色疊在底色上（Material 3 的做法）。
fn state_layer(base: Color32, on: Color32, resp: &Response) -> Color32 {
    let a = if resp.is_pointer_button_down_on() {
        0.12
    } else if resp.hovered() {
        0.08
    } else {
        0.0
    };
    blend(base, on, a)
}

pub fn blend(base: Color32, over: Color32, a: f32) -> Color32 {
    let mix = |b: u8, o: u8| (b as f32 + (o as f32 - b as f32) * a).round() as u8;
    if base.a() == 0 {
        return over.gamma_multiply(a);
    }
    Color32::from_rgb(mix(base.r(), over.r()), mix(base.g(), over.g()), mix(base.b(), over.b()))
}

fn focus_ring(ui: &Ui, rect: Rect, resp: &Response, p: &Palette) {
    if resp.has_focus() {
        ui.painter().rect_stroke(rect.expand(3.0), CornerRadius::same(255), Stroke::new(2.0, p.primary), StrokeKind::Outside);
    }
}

pub fn button(ui: &mut Ui, kind: ButtonKind, icon: Option<Icon>, label: &str, enabled: bool) -> Response {
    colored_button(ui, kind, icon, label, enabled, None)
}

/// `colors`＝(底色, 字色)，給到價橫幅這種自己有顏色的地方用。
pub fn colored_button(ui: &mut Ui, kind: ButtonKind, icon: Option<Icon>, label: &str, enabled: bool, colors: Option<(Color32, Color32)>) -> Response {
    let p = theme::palette(ui.ctx());
    let font = FontId::proportional(theme::BODY);
    let galley = ui.painter().layout_no_wrap(label.to_string(), font, Color32::PLACEHOLDER);
    let icon_w = if icon.is_some() { 18.0 + 8.0 } else { 0.0 };
    let pad = if icon.is_some() { 16.0 } else { 20.0 };
    let pad = if kind == ButtonKind::Text { pad - 8.0 } else { pad };
    let size = vec2(pad * 2.0 + icon_w + galley.size().x, 40.0);
    let sense = if enabled { Sense::click() } else { Sense::hover() };
    let (rect, resp) = ui.allocate_exact_size(size, sense);
    let (bg, fg) = match (kind, enabled, colors) {
        (_, true, Some(c)) => c,
        (ButtonKind::Text, false, _) => (Color32::TRANSPARENT, p.on_surface.gamma_multiply(0.38)),
        (_, false, _) => (p.on_surface.gamma_multiply(0.12), p.on_surface.gamma_multiply(0.38)),
        (ButtonKind::Filled, true, _) => (p.primary, p.on_primary),
        (ButtonKind::Tonal, true, _) => (p.secondary_container, p.on_secondary_container),
        (ButtonKind::Outlined | ButtonKind::Text, true, _) => (Color32::TRANSPARENT, p.primary),
    };
    let bg = if enabled { state_layer(bg, fg, &resp) } else { bg };
    let painter = ui.painter();
    let radius = CornerRadius::same(255);
    painter.rect_filled(rect, radius, bg);
    if kind == ButtonKind::Outlined {
        painter.rect_stroke(rect, radius, Stroke::new(1.0, p.outline), StrokeKind::Inside);
    }
    let mut x = rect.left() + pad;
    if let Some(icon) = icon {
        icons::paint(painter, icons::square(pos2(x + 9.0, rect.center().y), 18.0), icon, fg);
        x += 26.0;
    }
    painter.galley(pos2(x, rect.center().y - galley.size().y / 2.0), galley, fg);
    focus_ring(ui, rect, &resp, p);
    if enabled { resp.on_hover_cursor(egui::CursorIcon::PointingHand) } else { resp }
}

/// 圓形圖示鈕；`busy` 時畫一圈轉動的弧代替圖示。
pub fn icon_button(ui: &mut Ui, icon: Icon, tooltip: &str, busy: bool) -> Response {
    let p = theme::palette(ui.ctx());
    let (rect, resp) = ui.allocate_exact_size(Vec2::splat(40.0), if busy { Sense::hover() } else { Sense::click() });
    let bg = state_layer(p.surface_high, p.on_surface_variant, &resp);
    ui.painter().circle_filled(rect.center(), 20.0, bg);
    if busy {
        spinner(ui, rect.center(), 9.0, p.primary);
    } else {
        icons::paint(ui.painter(), icons::square(rect.center(), 20.0), icon, p.on_surface_variant);
    }
    focus_ring(ui, rect, &resp, p);
    resp.on_hover_text(tooltip).on_hover_cursor(egui::CursorIcon::PointingHand)
}

pub fn spinner(ui: &Ui, c: Pos2, r: f32, color: Color32) {
    let t = ui.input(|i| i.time) as f32;
    let start = t * 4.0;
    let pts: Vec<Pos2> = (0..=20).map(|i| start + 4.2 * i as f32 / 20.0).map(|a| c + vec2(a.cos(), a.sin()) * r).collect();
    ui.painter().add(Shape::line(pts, Stroke::new(2.5, color)));
    ui.ctx().request_repaint();
}

/// Material 3 開關：52×32 軌道，開時 primary 底、白點右移。
pub fn switch(ui: &mut Ui, on: &mut bool, enabled: bool) -> Response {
    let p = theme::palette(ui.ctx());
    let (rect, mut resp) = ui.allocate_exact_size(vec2(52.0, 32.0), if enabled { Sense::click() } else { Sense::hover() });
    if enabled && resp.clicked() {
        *on = !*on;
        resp.mark_changed();
    }
    let t = ui.ctx().animate_bool_with_time(resp.id, *on, 0.2);
    let dim = |c: Color32| if enabled { c } else { c.gamma_multiply(0.45) };
    let painter = ui.painter();
    painter.rect_filled(rect, CornerRadius::same(255), dim(lerp_color(p.surface_highest, p.primary, t)));
    if t < 1.0 {
        painter.rect_stroke(rect, CornerRadius::same(255), Stroke::new(2.0, dim(p.outline).gamma_multiply(1.0 - t)), StrokeKind::Inside);
    }
    let r = 8.0 + 4.0 * t;
    let cx = egui::lerp((rect.left() + 16.0)..=(rect.right() - 16.0), t);
    painter.circle_filled(pos2(cx, rect.center().y), r, dim(lerp_color(p.outline, p.on_primary, t)));
    if t > 0.5 {
        icons::paint(painter, icons::square(pos2(cx, rect.center().y), 14.0), Icon::Check, dim(p.primary));
    }
    focus_ring(ui, rect, &resp, p);
    if enabled { resp.on_hover_cursor(egui::CursorIcon::PointingHand) } else { resp }
}

pub fn lerp_color(a: Color32, b: Color32, t: f32) -> Color32 {
    blend(a, b, t.clamp(0.0, 1.0))
}

pub fn card(ui: &mut Ui, fill: Color32, add: impl FnOnce(&mut Ui)) -> Response {
    egui::Frame::new()
        .fill(fill)
        .corner_radius(CornerRadius::same(theme::CARD_RADIUS))
        .inner_margin(Margin::same(20))
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            add(ui);
        })
        .response
}

pub fn section_title(ui: &mut Ui, s: &str) {
    let p = theme::palette(ui.ctx());
    ui.label(bold(s, 17.0, p.on_surface));
}

pub fn nav_item(ui: &mut Ui, icon: Icon, label: &str, selected: bool) -> Response {
    let p = theme::palette(ui.ctx());
    let (rect, resp) = ui.allocate_exact_size(vec2(ui.available_width(), 48.0), Sense::click());
    let t = ui.ctx().animate_bool_with_time(resp.id, selected, 0.2);
    let bg = lerp_color(p.surface_container, p.secondary_container, t);
    let bg = if resp.hovered() && !selected { blend(bg, p.on_surface, 0.08) } else { bg };
    let painter = ui.painter();
    painter.rect_filled(rect, CornerRadius::same(255), bg);
    let fg = if selected { p.on_secondary_container } else { p.on_surface_variant };
    icons::paint(painter, icons::square(pos2(rect.left() + 18.0 + 11.0, rect.center().y), 22.0), icon, fg);
    let font = if selected { FontId::new(theme::BODY, theme::bold()) } else { FontId::proportional(theme::BODY) };
    let color = if selected { p.on_secondary_container } else { p.on_surface };
    painter.text(pos2(rect.left() + 18.0 + 22.0 + 14.0, rect.center().y), Align2::LEFT_CENTER, label, font, color);
    focus_ring(ui, rect, &resp, p);
    resp.on_hover_cursor(egui::CursorIcon::PointingHand)
}

/// 分段切換（膠囊軌道＋選中段）。回傳被點的那一段。
pub fn segmented(ui: &mut Ui, id: &str, items: &[&str], selected: usize) -> Option<usize> {
    let p = theme::palette(ui.ctx());
    let font = FontId::proportional(14.0);
    let widths: Vec<f32> = items.iter().map(|l| 32.0 + ui.painter().layout_no_wrap(l.to_string(), font.clone(), p.on_surface).size().x).collect();
    let total = widths.iter().sum::<f32>() + 8.0;
    let (rect, _) = ui.allocate_exact_size(vec2(total, 40.0), Sense::hover());
    ui.painter().rect_filled(rect, CornerRadius::same(255), p.surface_container);
    let mut x = rect.left() + 4.0;
    let mut clicked = None;
    for (i, (label, w)) in items.iter().zip(widths).enumerate() {
        let r = Rect::from_min_size(pos2(x, rect.top() + 4.0), vec2(w, 32.0));
        let resp = ui.interact(r, ui.make_persistent_id((id, i)), Sense::click()).on_hover_cursor(egui::CursorIcon::PointingHand);
        let sel = i == selected;
        let bg = if sel { p.secondary_container } else { p.surface_container };
        let bg = if resp.hovered() && !sel { blend(bg, p.on_surface, 0.08) } else { bg };
        ui.painter().rect_filled(r, CornerRadius::same(255), bg);
        let fg = if sel { p.on_secondary_container } else { p.on_surface_variant };
        let f = if sel { FontId::new(14.0, theme::bold()) } else { font.clone() };
        ui.painter().text(r.center(), Align2::CENTER_CENTER, *label, f, fg);
        if resp.clicked() {
            clicked = Some(i);
        }
        x += w;
    }
    clicked
}

/// 「標籤……數值」一列；數值靠右、等寬數字。
pub fn stat_row(ui: &mut Ui, label: &str, value: &str, color: Color32) {
    let p = theme::palette(ui.ctx());
    ui.horizontal(|ui| {
        ui.label(text(label, 14.0, p.on_surface_variant));
        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
            line(ui, num(value, 16.0, color));
        });
    });
}

/// 簽名造型：持股比例環。實線段＝股票、空段＝預備金；`dashed`＝模擬帳戶；`guard`＝保護中（淡紫）；
/// `due`＝今天到價時外圈的顏色（加碼紅、減碼綠、保護類淡紫）。
pub fn position_ring(ui: &mut Ui, size: f32, weight: f64, dashed: bool, guard: bool, due: Option<Color32>) {
    let p = theme::palette(ui.ctx());
    let (rect, resp) = ui.allocate_exact_size(Vec2::splat(size), Sense::hover());
    let painter = ui.painter();
    let stroke = size * 0.09;
    let c = rect.center();
    let r = size / 2.0 - stroke / 2.0 - if due.is_some() { stroke * 0.9 } else { 0.0 };
    if let Some(color) = due {
        painter.circle_stroke(c, size / 2.0 - stroke * 0.25, Stroke::new(stroke * 0.35, color));
    }
    let track = p.secondary_container;
    let fill = if guard { p.guard } else { p.primary };
    let dash = |from: f32, to: f32, color: Color32| {
        let pts = |a: f32, b: f32| -> Vec<Pos2> {
            let n = (((b - a) / TAU) * 96.0).ceil().max(2.0) as usize;
            (0..=n).map(|i| a + (b - a) * i as f32 / n as f32).map(|t| c + vec2(t.cos(), t.sin()) * r).collect()
        };
        if dashed {
            let (on, off) = (stroke * 0.9 / r, stroke * 0.6 / r);
            let mut a = from;
            while a < to {
                painter.add(Shape::line(pts(a, (a + on).min(to)), Stroke::new(stroke, color)));
                a += on + off;
            }
        } else {
            painter.add(Shape::line(pts(from, to), Stroke::new(stroke, color)));
        }
    };
    if dashed {
        dash(0.0, TAU, track);
    } else {
        painter.circle_stroke(c, r, Stroke::new(stroke, track));
    }
    let sweep = (weight.clamp(0.0, 1.0) as f32) * TAU;
    if sweep > 0.0 {
        let start = -FRAC_PI_2;
        dash(start, start + sweep, fill);
        if !dashed {
            painter.circle_filled(c + vec2(start.cos(), start.sin()) * r, stroke / 2.0, fill);
            let end = start + sweep;
            painter.circle_filled(c + vec2(end.cos(), end.sin()) * r, stroke / 2.0, fill);
        }
    }
    painter.text(c - vec2(0.0, 8.0), Align2::CENTER_CENTER, crate::fmt::pct(weight), FontId::new(size * 0.21, theme::num_bold()), p.on_surface);
    painter.text(c + vec2(0.0, size * 0.14), Align2::CENTER_CENTER, "股票", FontId::proportional(13.0), p.on_surface_variant);
    resp.on_hover_text(format!("股票 {}，預備金 {}", crate::fmt::pct(weight), crate::fmt::pct(1.0 - weight)));
}

/// 數字輸入：[−] 可直接打字的欄位 [+]。`scale` 是顯示倍數（比例存 0.1、顯示 10）。回傳有沒有改。
pub fn stepper(ui: &mut Ui, value: &mut f64, scale: f64, step: f64, range: std::ops::RangeInclusive<f64>, decimals: usize, suffix: &str) -> bool {
    let p = theme::palette(ui.ctx());
    let mut shown = *value * scale;
    let before = shown;
    // 固定寬度、自己的左到右版面：放在設定列右邊（右到左版面）時，− 仍在左、+ 仍在右。
    let field_w = 112.0;
    ui.allocate_ui_with_layout(vec2(30.0 + 4.0 + field_w + 4.0 + 30.0, 32.0), egui::Layout::left_to_right(egui::Align::Center), |ui| {
        ui.spacing_mut().item_spacing.x = 4.0;
        if small_round(ui, "−", p).clicked() {
            shown = (shown - step).max(*range.start());
        }
        ui.add_sized(
            [field_w, 30.0],
            egui::DragValue::new(&mut shown).speed(step / 4.0).range(range.clone()).fixed_decimals(decimals).suffix(suffix),
        );
        if small_round(ui, "+", p).clicked() {
            shown = (shown + step).min(*range.end());
        }
    });
    let changed = (shown - before).abs() > 1e-12;
    if changed {
        *value = shown / scale;
    }
    changed
}

fn small_round(ui: &mut Ui, label: &str, p: &Palette) -> Response {
    let (rect, resp) = ui.allocate_exact_size(Vec2::splat(30.0), Sense::click());
    let bg = state_layer(p.surface_high, p.on_surface, &resp);
    ui.painter().circle_filled(rect.center(), 15.0, bg);
    ui.painter().text(rect.center(), Align2::CENTER_CENTER, label, FontId::proportional(17.0), p.on_surface);
    resp.on_hover_cursor(egui::CursorIcon::PointingHand)
}

/// 單行文字框；`masked` 時顯示圓點（token、金鑰）。
pub fn field(ui: &mut Ui, value: &mut String, hint: &str, width: f32, masked: bool) -> Response {
    let p = theme::palette(ui.ctx());
    ui.add(
        egui::TextEdit::singleline(value)
            .hint_text(tight_text(ui, RichText::new(hint).color(p.on_surface_variant.gamma_multiply(0.8)).size(15.0)))
            .desired_width(width)
            .password(masked)
            .margin(Margin::symmetric(10, 7))
            .font(egui::FontId::new(15.0, theme::num())),
    )
}

/// 一個設定項：左邊名稱與一句說明，右邊控制項。
pub fn setting(ui: &mut Ui, title: &str, help: &str, control: impl FnOnce(&mut Ui)) {
    let p = theme::palette(ui.ctx());
    ui.horizontal(|ui| {
        let right = 300.0f32.min(ui.available_width() * 0.5);
        ui.allocate_ui_with_layout(vec2(ui.available_width() - right - 8.0, 0.0), egui::Layout::top_down(egui::Align::Min), |ui| {
            ui.spacing_mut().item_spacing.y = 2.0;
            ui.label(text(title, 15.0, p.on_surface));
            if !help.is_empty() {
                wrap(ui, text(help, 12.5, p.on_surface_variant));
            }
        });
        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), control);
    });
}

pub fn divider(ui: &mut Ui) {
    let p = theme::palette(ui.ctx());
    let (r, _) = ui.allocate_exact_size(vec2(ui.available_width(), 9.0), Sense::hover());
    ui.painter().hline(r.left()..=r.right(), r.center().y, Stroke::new(1.0, p.outline_variant));
}

/// 左邊一條色條的卡片（加碼紅、減碼綠）。
pub fn accent_card(ui: &mut Ui, accent: Color32, add: impl FnOnce(&mut Ui)) -> Response {
    let p = theme::palette(ui.ctx());
    let resp = egui::Frame::new()
        .fill(p.surface_low)
        .corner_radius(CornerRadius::same(theme::CARD_RADIUS))
        .inner_margin(Margin { left: 28, right: 20, top: 18, bottom: 18 })
        .show(ui, |ui| {
            ui.set_width(ui.available_width());
            add(ui);
        })
        .response;
    let r = resp.rect;
    let bar = Rect::from_min_max(pos2(r.left() + 14.0, r.top() + 20.0), pos2(r.left() + 18.0, r.bottom() - 20.0));
    ui.painter().rect_filled(bar, CornerRadius::same(2), accent);
    resp
}
