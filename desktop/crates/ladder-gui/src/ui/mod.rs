//! 版面：左側膠囊導覽（下一步、帳戶、歷史、設定）＋主區。四頁的元件與文字照 `docs\畫面.md`。

mod account;
mod dialogs;
mod history;
mod home;
mod settings;

use eframe::egui::{self, Align, Align2, CornerRadius, Layout, Margin, Sense, Ui, Vec2, vec2};

use crate::app::App;
use crate::args::Page;
use crate::icons::Icon;
use crate::theme::{self, Palette};
use crate::widgets::{self, ButtonKind, bold, text};

pub const NAV_WIDTH: f32 = 200.0;
const CONTENT_MAX: f32 = 760.0;

pub fn draw(app: &mut App, ui: &mut Ui) {
    let ctx = ui.ctx().clone();
    let p = theme::palette(&ctx);
    egui::Panel::left("nav")
        .exact_size(NAV_WIDTH)
        .resizable(false)
        .show_separator_line(false)
        .frame(egui::Frame::new().fill(p.surface_container).inner_margin(Margin { left: 12, right: 12, top: 18, bottom: 14 }))
        .show(ui, |ui| sidebar(app, ui, p));
    egui::CentralPanel::default().frame(egui::Frame::new().fill(p.surface)).show(ui, |ui| {
        let mut area = egui::ScrollArea::vertical().id_salt(("page", app.page as u8)).auto_shrink([false, false]);
        if let Some(y) = app.scroll {
            area = area.vertical_scroll_offset(y);
        }
        let out = area.show(ui, |ui| {
            let w = ui.available_width();
            let content = w.min(CONTENT_MAX + 48.0);
            ui.horizontal(|ui| {
                ui.add_space(((w - content) / 2.0).max(0.0));
                ui.vertical(|ui| {
                    egui::Frame::new().inner_margin(Margin { left: 24, right: 24, top: 22, bottom: 28 }).show(ui, |ui| {
                        ui.set_width(content - 48.0);
                        match app.page {
                            Page::Home => home::page(app, ui, p),
                            Page::Account => account::page(app, ui, p),
                            Page::History => history::page(app, ui, p),
                            Page::Settings => settings::page(app, ui, p),
                        }
                    });
                });
            });
        });
        // egui 不夾住超出內容的要求位置，會畫出一整頁空白；內容量到之後把要求夾到底部。
        if let Some(y) = app.scroll {
            app.scroll = Some(y.min((out.content_size.y - out.inner_rect.height()).max(0.0)));
        }
    });
    dialogs::show(app, &ctx, p);
    snackbar(app, &ctx, p);
}

fn sidebar(app: &mut App, ui: &mut Ui, p: &Palette) {
    ui.horizontal(|ui| {
        ui.add_space(6.0);
        let (r, _) = ui.allocate_exact_size(Vec2::splat(36.0), Sense::hover());
        logo(ui, r);
        ui.add_space(2.0);
        ui.vertical(|ui| {
            ui.spacing_mut().item_spacing.y = 0.0;
            ui.label(bold("0050 加減碼", 17.0, p.on_surface));
            ui.label(text(format!("Windows 版 {}", env!("CARGO_PKG_VERSION")), 12.0, p.on_surface_variant));
        });
    });
    ui.add_space(20.0);
    ui.spacing_mut().item_spacing.y = 4.0;
    for (page, icon, label) in [(Page::Home, Icon::Ring, "下一步"), (Page::Account, Icon::Wallet, "帳戶"), (Page::History, Icon::Chart, "歷史"), (Page::Settings, Icon::Gear, "設定")] {
        if widgets::nav_item(ui, icon, label, app.page == page).clicked() {
            app.page = page;
        }
    }
    ui.with_layout(Layout::bottom_up(Align::Min), |ui| {
        ui.spacing_mut().item_spacing.y = 2.0;
        if let Some(e) = &app.save_error {
            ui.add(egui::Label::new(text(format!("存檔失敗：{e}"), 12.0, p.error)).wrap());
        }
        let source = if app.bars.is_empty() { "還沒有行情".to_string() } else { "資料來源 FinLab".to_string() };
        ui.label(text(source, 12.0, p.on_surface_variant));
    });
}

/// 跟 exe 圖示同一個造型（原始檔 tools\make_logo.py）：主色圓角方塊、白色持股環 69%、環內往上三階。
/// 座標照 make_logo.py 的 108 格、前景放大 1.45 倍換算。
fn logo(ui: &Ui, r: egui::Rect) {
    let painter = ui.painter();
    painter.rect_filled(r, CornerRadius::same(8), egui::Color32::from_rgb(0x2F, 0x5F, 0xC9));
    let u = r.width() / 108.0 * 1.45;
    let c = r.center();
    let at = |x: f32, y: f32| c + vec2((x - 54.0) * u, (y - 54.0) * u);
    let ring = 23.0 * u;
    let w = 7.0 * u;
    let arc = |from: f32, to: f32| -> Vec<egui::Pos2> {
        (0..=40)
            .map(|i| -std::f32::consts::FRAC_PI_2 + std::f32::consts::TAU * (from + (to - from) * i as f32 / 40.0))
            .map(|a| c + vec2(a.cos(), a.sin()) * ring)
            .collect()
    };
    painter.add(egui::Shape::line(arc(0.69, 1.0), egui::Stroke::new(w, egui::Color32::from_white_alpha(82))));
    let solid = arc(0.0, 0.69);
    for end in [solid[0], solid[solid.len() - 1]] {
        painter.circle_filled(end, w / 2.0, egui::Color32::WHITE);
    }
    painter.add(egui::Shape::line(solid, egui::Stroke::new(w, egui::Color32::WHITE)));
    let steps: Vec<egui::Pos2> = [(44.5, 63.5), (50.5, 63.5), (50.5, 57.5), (56.5, 57.5), (56.5, 51.5), (62.5, 51.5), (62.5, 44.5)]
        .iter()
        .map(|&(x, y)| at(x, y))
        .collect();
    for p in &steps {
        painter.circle_filled(*p, 2.5 * u, egui::Color32::WHITE);
    }
    painter.add(egui::Shape::line(steps, egui::Stroke::new(5.0 * u, egui::Color32::WHITE)));
}

/// 頁面標題列：標題、說明、右側動作。
pub fn header(ui: &mut Ui, p: &Palette, title: &str, subtitle: &str, actions: impl FnOnce(&mut Ui)) {
    ui.horizontal(|ui| {
        ui.vertical(|ui| {
            ui.spacing_mut().item_spacing.y = 2.0;
            ui.label(bold(title, theme::TITLE, p.on_surface));
            if !subtitle.is_empty() {
                ui.label(text(subtitle, theme::LABEL, p.on_surface_variant));
            }
        });
        ui.with_layout(Layout::right_to_left(Align::Center), actions);
    });
    ui.add_space(10.0);
}

fn snackbar(app: &mut App, ctx: &egui::Context, p: &Palette) {
    let Some(toast) = &app.toast else { return };
    let msg = toast.text.clone();
    let has_undo = toast.undo.is_some();
    let mut undo = false;
    egui::Area::new(egui::Id::unique("snackbar")).anchor(Align2::CENTER_BOTTOM, vec2(NAV_WIDTH / 2.0, -24.0)).show(ctx, |ui| {
        egui::Frame::new()
            .fill(p.inverse_surface)
            .corner_radius(CornerRadius::same(12))
            .inner_margin(Margin::symmetric(16, 10))
            .shadow(egui::Shadow { offset: [0, 3], blur: 12, spread: 0, color: p.shadow })
            .show(ui, |ui| {
                ui.set_max_width(520.0);
                ui.horizontal(|ui| {
                    ui.add(egui::Label::new(text(msg, 14.0, p.inverse_on_surface)).wrap());
                    if has_undo {
                        undo = widgets::colored_button(ui, ButtonKind::Text, None, "復原", true, Some((egui::Color32::TRANSPARENT, p.primary_container)))
                            .clicked();
                    }
                });
            });
    });
    if undo {
        app.undo();
    }
    ctx.request_repaint_after(std::time::Duration::from_millis(500));
}

/// 卡片底部的紅字原因／綠字結果。
pub fn status_line(ui: &mut Ui, p: &Palette, msg: &(bool, String)) {
    let color = if msg.0 { p.primary } else { p.error };
    ui.add(egui::Label::new(text(&msg.1, 13.0, color)).wrap());
}
