// release 版不開主控台視窗。
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod app;
mod args;
mod autosync;
mod demo;
mod errors;
mod fmt;
mod forms;
mod history;
mod icons;
mod schedule;
mod store;
mod task;
mod theme;
mod ui;
mod valuation;
mod widgets;

use std::io::Write as _;
use std::sync::Arc;
use std::sync::atomic::Ordering;

use eframe::egui;

use crate::app::{App, EXIT_CODE};

const ICON_PNG: &[u8] = include_bytes!("../assets/icon.png");

fn fail(msg: &str) -> ! {
    let _ = writeln!(std::io::stderr(), "{msg}");
    rfd::MessageDialog::new().set_title("0050 加減碼").set_description(msg).set_level(rfd::MessageLevel::Error).show();
    std::process::exit(2);
}

struct Shell {
    app: App,
}

impl eframe::App for Shell {
    fn logic(&mut self, _ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.app.tick();
    }

    fn ui(&mut self, ui: &mut egui::Ui, _frame: &mut eframe::Frame) {
        ui::draw(&mut self.app, ui);
    }

    fn on_exit(&mut self, _gl: Option<&eframe::glow::Context>) {
        self.app.on_exit();
    }
}

fn main() {
    let args = match args::parse(std::env::args_os().skip(1)) {
        Ok(a) => a,
        Err(e) => fail(&e),
    };
    let mut viewport = egui::ViewportBuilder::default()
        .with_title("0050 加減碼")
        .with_inner_size([900.0, 700.0])
        .with_min_inner_size([720.0, 560.0]);
    if let Ok(icon) = eframe::icon_data::from_png_bytes(ICON_PNG) {
        viewport = viewport.with_icon(Arc::new(icon));
    }
    let screenshot = args.screenshot.is_some();
    if screenshot {
        // eframe 畫完第一格一定會把視窗設成可見；放到螢幕外、不搶焦點、不上工作列，使用者看不到截圖跑法。
        viewport = viewport.with_position([-20000.0, -20000.0]).with_active(false).with_taskbar(false);
    }
    let options = eframe::NativeOptions { viewport, centered: !screenshot, ..Default::default() };
    let forced = args.theme;
    let result = eframe::run_native(
        "0050 加減碼",
        options,
        Box::new(move |cc| {
            if theme::install(&cc.egui_ctx).is_none() {
                let _ = writeln!(std::io::stderr(), "找不到 msjh.ttc／msyh.ttc，中文會顯示成方塊");
            }
            match forced {
                Some(args::ForcedTheme::Light) => cc.egui_ctx.set_theme(egui::Theme::Light),
                Some(args::ForcedTheme::Dark) => cc.egui_ctx.set_theme(egui::Theme::Dark),
                None => cc.egui_ctx.set_theme(egui::ThemePreference::System),
            }
            let app = App::new(cc.egui_ctx.clone(), &args).map_err(|e| -> Box<dyn std::error::Error + Send + Sync> { e.into() })?;
            Ok(Box::new(Shell { app }))
        }),
    );
    if let Err(e) = result {
        fail(&format!("視窗開不起來：{e}"));
    }
    std::process::exit(EXIT_CODE.load(Ordering::Relaxed));
}
