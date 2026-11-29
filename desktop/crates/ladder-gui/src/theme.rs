//! 外觀：Material 3 tonal 配色（跟 Android `Theme.kt` 同一套，種子 #3B6FD8）、台股漲跌色、字型。
//! 淺色與深色各一套，跟著 Windows 的深淺色切換；畫面程式用 `palette(ctx)` 取當下那套。

use std::sync::Arc;

use eframe::egui::{
    self, Color32, CornerRadius, FontData, FontDefinitions, FontFamily, FontId, Margin, Shadow, Stroke, TextStyle, Theme, Visuals,
};

#[derive(Debug, Clone, Copy)]
pub struct Palette {
    pub primary: Color32,
    pub on_primary: Color32,
    pub primary_container: Color32,
    pub on_primary_container: Color32,
    pub secondary_container: Color32,
    pub on_secondary_container: Color32,
    pub tertiary: Color32,
    pub surface: Color32,
    pub surface_low: Color32,
    pub surface_container: Color32,
    pub surface_high: Color32,
    pub surface_highest: Color32,
    pub on_surface: Color32,
    pub on_surface_variant: Color32,
    pub outline: Color32,
    pub outline_variant: Color32,
    pub inverse_surface: Color32,
    pub inverse_on_surface: Color32,
    pub error: Color32,
    pub error_container: Color32,
    pub on_error_container: Color32,
    pub scrim: Color32,
    pub shadow: Color32,
    /// 台股：加碼／上漲＝紅。
    pub add: Color32,
    pub on_add: Color32,
    /// 台股：減碼／下跌＝綠。
    pub cut: Color32,
    pub on_cut: Color32,
    /// 保護中＝淡紫。
    pub guard: Color32,
    pub guard_container: Color32,
    /// 歷史圖的持股線。
    pub orange: Color32,
}

const fn rgb(hex: u32) -> Color32 {
    Color32::from_rgb((hex >> 16) as u8, (hex >> 8) as u8, hex as u8)
}

pub const LIGHT: Palette = Palette {
    primary: rgb(0x2F5FC9),
    on_primary: rgb(0xFFFFFF),
    primary_container: rgb(0xDAE2FF),
    on_primary_container: rgb(0x0E2C6B),
    secondary_container: rgb(0xDCE2F9),
    on_secondary_container: rgb(0x3F4759),
    tertiary: rgb(0x006878),
    surface: rgb(0xF8F9FF),
    surface_low: rgb(0xF2F3FA),
    surface_container: rgb(0xECEDF5),
    surface_high: rgb(0xE6E8F0),
    surface_highest: rgb(0xE0E2EA),
    on_surface: rgb(0x1A1B21),
    on_surface_variant: rgb(0x44464F),
    outline: rgb(0x757780),
    outline_variant: rgb(0xC5C6D0),
    inverse_surface: rgb(0x2F3036),
    inverse_on_surface: rgb(0xF1F0F7),
    error: rgb(0xBA1A1A),
    error_container: rgb(0xFFDAD6),
    on_error_container: rgb(0x93000A),
    scrim: Color32::from_black_alpha(110),
    shadow: Color32::from_black_alpha(36),
    add: rgb(0xC62828),
    on_add: rgb(0xFFFFFF),
    cut: rgb(0x1B7A43),
    on_cut: rgb(0xFFFFFF),
    guard: rgb(0x6B4FA0),
    guard_container: rgb(0xEBDDFF),
    orange: rgb(0xD9690B),
};

pub const DARK: Palette = Palette {
    primary: rgb(0xB2C5FF),
    on_primary: rgb(0x002B73),
    primary_container: rgb(0x1D47A8),
    on_primary_container: rgb(0xDAE2FF),
    secondary_container: rgb(0x404659),
    on_secondary_container: rgb(0xDCE2F9),
    tertiary: rgb(0x80D3E8),
    surface: rgb(0x111318),
    surface_low: rgb(0x1A1B21),
    surface_container: rgb(0x1E1F25),
    surface_high: rgb(0x282A2F),
    surface_highest: rgb(0x33353A),
    on_surface: rgb(0xE2E2E9),
    on_surface_variant: rgb(0xC5C6D0),
    outline: rgb(0x8F9099),
    outline_variant: rgb(0x44464F),
    inverse_surface: rgb(0xE2E2E9),
    inverse_on_surface: rgb(0x2F3036),
    error: rgb(0xFFB4AB),
    error_container: rgb(0x93000A),
    on_error_container: rgb(0xFFDAD6),
    scrim: Color32::from_black_alpha(150),
    shadow: Color32::from_black_alpha(90),
    add: rgb(0xFFB4A9),
    on_add: rgb(0x680003),
    cut: rgb(0x7DDC9A),
    on_cut: rgb(0x00391B),
    guard: rgb(0xD3BBFF),
    guard_container: rgb(0x4F3685),
    orange: rgb(0xFFB77C),
};

pub fn palette_for(theme: Theme) -> &'static Palette {
    match theme {
        Theme::Light => &LIGHT,
        Theme::Dark => &DARK,
    }
}

pub fn palette(ctx: &egui::Context) -> &'static Palette {
    palette_for(ctx.theme())
}

/// 粗體字族：egui 沒有字重，粗體是另一個字型檔。
pub fn bold() -> FontFamily {
    FontFamily::Name("bold".into())
}

/// 數字字族：Segoe UI 的數字預設等寬（tabular），價格、股數上下對得齊；中文仍由正黑體接。
pub fn num() -> FontFamily {
    FontFamily::Name("num".into())
}

pub fn num_bold() -> FontFamily {
    FontFamily::Name("num-bold".into())
}

pub const TITLE: f32 = 22.0;
pub const BODY: f32 = 15.0;
pub const LABEL: f32 = 13.0;

pub const CARD_RADIUS: u8 = 24;
pub const FIELD_RADIUS: u8 = 12;

const REGULAR: (&str, u32) = (r"C:\Windows\Fonts\msjh.ttc", 1);
const BOLD: (&str, u32) = (r"C:\Windows\Fonts\msjhbd.ttc", 1);
const FALLBACK_CJK: (&str, u32) = (r"C:\Windows\Fonts\msyh.ttc", 0);
const DIGITS: (&str, u32) = (r"C:\Windows\Fonts\segoeui.ttf", 0);
const DIGITS_BOLD: (&str, u32) = (r"C:\Windows\Fonts\segoeuib.ttf", 0);
/// 正黑體沒有的符號（−、→、≤、·）由 Segoe UI Symbol 接。
const SYMBOLS: (&str, u32) = (r"C:\Windows\Fonts\seguisym.ttf", 0);

fn load((path, index): (&str, u32)) -> Option<FontData> {
    let bytes = std::fs::read(path).ok()?;
    let mut data = FontData::from_owned(bytes);
    data.index = index;
    Some(data)
}

/// Microsoft JhengHei UI 當內文、`msjhbd.ttc` 當粗體、Segoe UI 當數字。
/// 回傳實際用的內文字型路徑；都讀不到就只用內建字型（中文會變方塊，但程式照樣能用）。
pub fn install(ctx: &egui::Context) -> Option<&'static str> {
    let mut fonts = FontDefinitions::default();
    let (regular_path, regular) = [REGULAR, FALLBACK_CJK].into_iter().find_map(|f| load(f).map(|d| (f.0, d)))?;
    fonts.font_data.insert("ui".into(), Arc::new(regular));
    let has_bold = load(BOLD).map(|d| fonts.font_data.insert("ui-bold".into(), Arc::new(d))).is_some();
    let has_digits = load(DIGITS).map(|d| fonts.font_data.insert("digits".into(), Arc::new(d))).is_some();
    let has_digits_bold = load(DIGITS_BOLD).map(|d| fonts.font_data.insert("digits-bold".into(), Arc::new(d))).is_some();
    let has_symbols = load(SYMBOLS).map(|d| fonts.font_data.insert("symbols".into(), Arc::new(d))).is_some();

    let base: Vec<String> = fonts.families.get(&FontFamily::Proportional).cloned().unwrap_or_default();
    let chain = |first: &[&str]| {
        let mut v: Vec<String> = first.iter().map(|s| s.to_string()).collect();
        v.extend(base.iter().cloned());
        if has_symbols {
            v.push("symbols".into());
        }
        v
    };
    let bold_face = if has_bold { "ui-bold" } else { "ui" };
    fonts.families.insert(FontFamily::Proportional, chain(&["ui"]));
    fonts.families.insert(FontFamily::Monospace, chain(&["ui"]));
    fonts.families.insert(bold(), chain(&[bold_face]));
    let digits = if has_digits { vec!["digits", "ui"] } else { vec!["ui"] };
    fonts.families.insert(num(), chain(&digits));
    let digits_bold = if has_digits_bold { vec!["digits-bold", bold_face] } else { vec![bold_face] };
    fonts.families.insert(num_bold(), chain(&digits_bold));
    ctx.set_fonts(fonts);

    for theme in [Theme::Light, Theme::Dark] {
        ctx.set_visuals_of(theme, visuals(palette_for(theme), theme == Theme::Dark));
        ctx.style_mut_of(theme, |s| {
            s.text_styles = [
                (TextStyle::Heading, FontId::new(TITLE, bold())),
                (TextStyle::Body, FontId::proportional(BODY)),
                (TextStyle::Button, FontId::proportional(BODY)),
                (TextStyle::Small, FontId::proportional(LABEL)),
                (TextStyle::Monospace, FontId::new(14.0, num())),
            ]
            .into();
            let sp = &mut s.spacing;
            sp.item_spacing = egui::vec2(8.0, 8.0);
            sp.button_padding = egui::vec2(16.0, 8.0);
            sp.interact_size = egui::vec2(40.0, 32.0);
            sp.window_margin = Margin::same(24);
            sp.menu_margin = Margin::same(8);
            sp.combo_width = 220.0;
            sp.text_edit_width = 200.0;
            sp.scroll = egui::style::ScrollStyle::floating();
            sp.scroll.bar_width = 8.0;
            sp.scroll.floating_width = 3.0;
            s.interaction.selectable_labels = false;
        });
    }
    Some(regular_path)
}

fn visuals(p: &Palette, dark: bool) -> Visuals {
    let mut v = if dark { Visuals::dark() } else { Visuals::light() };
    let field = CornerRadius::same(FIELD_RADIUS);
    let widget = |bg: Color32, fg: Color32, stroke: Stroke| egui::style::WidgetVisuals {
        bg_fill: bg,
        weak_bg_fill: bg,
        bg_stroke: stroke,
        corner_radius: field,
        fg_stroke: Stroke::new(1.5, fg),
        expansion: 0.0,
    };
    v.override_text_color = None;
    v.weak_text_color = Some(p.on_surface_variant);
    v.widgets.noninteractive = egui::style::WidgetVisuals {
        corner_radius: CornerRadius::same(CARD_RADIUS),
        ..widget(p.surface, p.on_surface, Stroke::new(1.0, p.outline_variant))
    };
    v.widgets.inactive = widget(p.surface_high, p.on_surface, Stroke::new(1.0, p.outline_variant));
    v.widgets.hovered = widget(p.surface_highest, p.on_surface, Stroke::new(1.0, p.outline));
    v.widgets.active = widget(p.secondary_container, p.on_secondary_container, Stroke::new(1.0, p.primary));
    v.widgets.open = widget(p.secondary_container, p.on_secondary_container, Stroke::NONE);
    v.selection.bg_fill = p.primary.gamma_multiply(0.35);
    v.selection.stroke = Stroke::new(1.5, p.primary);
    v.hyperlink_color = p.primary;
    v.faint_bg_color = p.surface_low;
    v.extreme_bg_color = p.surface_low;
    v.text_edit_bg_color = Some(p.surface_low);
    v.code_bg_color = p.surface_container;
    v.warn_fg_color = p.tertiary;
    v.error_fg_color = p.error;
    v.window_corner_radius = CornerRadius::same(28);
    v.window_shadow = Shadow { offset: [0, 8], blur: 28, spread: 0, color: p.shadow };
    v.popup_shadow = Shadow { offset: [0, 4], blur: 16, spread: 0, color: p.shadow };
    v.window_fill = p.surface_high;
    v.window_stroke = Stroke::NONE;
    v.menu_corner_radius = CornerRadius::same(16);
    v.panel_fill = p.surface;
    v.text_cursor.stroke = Stroke::new(2.0, p.primary);
    v.button_frame = true;
    v.striped = false;
    v.interact_cursor = Some(egui::CursorIcon::PointingHand);
    v.disabled_alpha = 0.45;
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn digits_are_the_same_width_so_columns_line_up() {
        let ctx = egui::Context::default();
        if install(&ctx).is_none() {
            return;
        }
        ctx.run_ui(Default::default(), |_| {}).textures_delta.clear();
        let width = |s: &str| ctx.fonts_mut(|f| f.layout_no_wrap(s.into(), FontId::new(16.0, num()), Color32::WHITE).size().x);
        let ones = width("1111111111");
        for d in ["0000000000", "8888888888", "4444444444"] {
            assert!((width(d) - ones).abs() < 0.5, "{d} 跟 1111111111 一樣寬（{} vs {ones}）", width(d));
        }
    }
}
