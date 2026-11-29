//! 線條圖示，在 24×24 的格子裡畫，縮放到指定的方塊。不帶圖檔、不帶圖示字型。

use std::f32::consts::{FRAC_PI_2, TAU};

use eframe::egui::{Color32, Painter, Pos2, Rect, Shape, Stroke, Vec2, vec2};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Icon {
    /// 下一步：持股環。
    Ring,
    Wallet,
    Chart,
    Gear,
    Refresh,
    Plus,
    Trash,
    Download,
    Upload,
    Cloud,
    Check,
    Edit,
}

pub fn square(c: Pos2, side: f32) -> Rect {
    Rect::from_center_size(c, Vec2::splat(side))
}

fn arc(c: Pos2, r: f32, from: f32, to: f32) -> Vec<Pos2> {
    let n = 24;
    (0..=n).map(|i| from + (to - from) * i as f32 / n as f32).map(|a| c + vec2(a.cos(), a.sin()) * r).collect()
}

pub fn paint(painter: &Painter, rect: Rect, icon: Icon, color: Color32) {
    let s = rect.width() / 24.0;
    let at = |x: f32, y: f32| rect.min + vec2(x * s, y * s);
    let stroke = Stroke::new(1.8 * s.max(0.75), color);
    let line = |pts: Vec<Pos2>| painter.add(Shape::line(pts, stroke));
    let seg = |a: (f32, f32), b: (f32, f32)| painter.line_segment([at(a.0, a.1), at(b.0, b.1)], stroke);
    match icon {
        Icon::Ring => {
            painter.circle_stroke(at(12.0, 12.0), 8.0 * s, Stroke::new(1.2 * s, color.gamma_multiply(0.45)));
            line(arc(at(12.0, 12.0), 8.0 * s, -FRAC_PI_2, -FRAC_PI_2 + TAU * 0.69));
        }
        Icon::Wallet => {
            painter.rect_stroke(Rect::from_min_max(at(3.0, 6.0), at(21.0, 19.0)), 3.0 * s, stroke, eframe::egui::StrokeKind::Middle);
            painter.rect_stroke(Rect::from_min_max(at(14.0, 10.5), at(21.0, 14.5)), 1.5 * s, stroke, eframe::egui::StrokeKind::Middle);
            seg((5.0, 6.0), (16.0, 3.5));
        }
        Icon::Chart => {
            line(vec![at(3.0, 18.0), at(8.0, 12.0), at(12.0, 15.0), at(20.0, 6.0)]);
            seg((3.0, 21.0), (21.0, 21.0));
        }
        Icon::Gear => {
            painter.circle_stroke(at(12.0, 12.0), 3.0 * s, stroke);
            painter.circle_stroke(at(12.0, 12.0), 6.5 * s, stroke);
            for k in 0..8 {
                let a = k as f32 * TAU / 8.0;
                let d = vec2(a.cos(), a.sin());
                painter.line_segment([at(12.0, 12.0) + d * 6.5 * s, at(12.0, 12.0) + d * 9.5 * s], Stroke::new(2.6 * s, color));
            }
        }
        Icon::Refresh => {
            line(arc(at(12.0, 12.0), 7.5 * s, -0.6, TAU - 1.2));
            let tip = at(12.0, 12.0) + vec2((-0.6f32).cos(), (-0.6f32).sin()) * 7.5 * s;
            line(vec![tip + vec2(-4.0 * s, -s), tip, tip + vec2(0.5 * s, -4.0 * s)]);
        }
        Icon::Plus => {
            seg((12.0, 5.0), (12.0, 19.0));
            seg((5.0, 12.0), (19.0, 12.0));
        }
        Icon::Trash => {
            seg((4.0, 7.0), (20.0, 7.0));
            seg((9.0, 7.0), (10.0, 4.0));
            seg((10.0, 4.0), (14.0, 4.0));
            seg((14.0, 4.0), (15.0, 7.0));
            line(vec![at(6.0, 7.0), at(7.0, 20.0), at(17.0, 20.0), at(18.0, 7.0)]);
        }
        Icon::Download | Icon::Upload => {
            seg((4.0, 20.0), (20.0, 20.0));
            seg((12.0, 4.0), (12.0, 16.0));
            if icon == Icon::Download {
                line(vec![at(7.0, 11.0), at(12.0, 16.0), at(17.0, 11.0)]);
            } else {
                line(vec![at(7.0, 9.0), at(12.0, 4.0), at(17.0, 9.0)]);
            }
        }
        Icon::Cloud => {
            line(arc(at(9.0, 14.0), 4.5 * s, FRAC_PI_2, FRAC_PI_2 + 3.6));
            line(arc(at(14.0, 11.0), 5.5 * s, -2.6, 0.2));
            line(arc(at(17.0, 15.5), 3.5 * s, -1.2, FRAC_PI_2));
            seg((9.0, 18.5), (17.0, 19.0));
        }
        Icon::Check => {
            line(vec![at(5.0, 12.5), at(10.0, 17.5), at(19.0, 7.0)]);
        }
        Icon::Edit => {
            line(vec![at(5.0, 19.0), at(5.5, 15.5), at(16.0, 5.0), at(19.0, 8.0), at(8.5, 18.5), at(5.0, 19.0)]);
        }
    }
}
