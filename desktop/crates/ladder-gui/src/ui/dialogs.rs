//! 對話框：記一筆成交、入金出金、期初持倉、匯入預覽、同步衝突。手機版的「底部表單」在桌面上是置中的對話框。

use eframe::egui::{self, Align, CornerRadius, Layout, Margin, Ui};
use ladder_core::ledger;
use ladder_core::model::{BackupPayload, PendingBuy, RefMode, Rules, Side};

use crate::app::{App, Dialog};
use crate::fmt;
use crate::forms::{self, CashForm, OpeningForm, TradeForm, parse_date, parse_num};
use crate::theme::Palette;
use crate::widgets::{self, ButtonKind, bold, num, text, wrap};

enum Outcome {
    Keep,
    Close,
}

const LABEL_W: f32 = 96.0;

fn frame(p: &Palette) -> egui::Frame {
    egui::Frame::new().fill(p.surface_high).corner_radius(CornerRadius::same(28)).inner_margin(Margin::same(24))
}

pub fn show(app: &mut App, ctx: &egui::Context, p: &Palette) {
    let Some(mut dialog) = app.dialog.take() else { return };
    let mut out = Outcome::Keep;
    let max_h = (ctx.content_rect().height() - 120.0).max(240.0);
    // 置中的 Area 會拿「上一格的高度」決定位置，捲動區又拿「剩下的高度」決定自己多高，兩個互相遷就就縮成一小塊；
    // 把上一格量到的內容高度當捲動區的最小高度，才會撐到內容那麼高（視窗太矮時才捲動）。
    let height_key = egui::Id::unique("dialog-content-height");
    let known_h: f32 = ctx.data(|d| d.get_temp(height_key)).unwrap_or(0.0);
    let resp = egui::Modal::new(egui::Id::unique("dialog")).backdrop_color(p.scrim).frame(frame(p)).show(ctx, |ui| {
        ui.set_width(480.0);
        let scrolled = egui::ScrollArea::vertical().max_height(max_h).min_scrolled_height(known_h.min(max_h)).auto_shrink([false, true]).show(ui, |ui| {
            out = match &mut dialog {
                Dialog::Trade(f) => trade(app, ui, p, f),
                Dialog::Cash(f) => cash(app, ui, p, f),
                Dialog::Opening(f) => opening(app, ui, p, f),
                Dialog::Import { from, payload } => import(app, ui, p, from, payload),
                Dialog::SyncConflict(remote) => conflict(app, ui, p, remote),
            };
        });
        ctx.data_mut(|d| d.insert_temp(height_key, scrolled.content_size.y));
    });
    let closed = matches!(out, Outcome::Close) || resp.should_close();
    if !closed && app.dialog.is_none() {
        app.dialog = Some(dialog);
    }
}

fn title(ui: &mut Ui, p: &Palette, s: &str) {
    ui.label(bold(s, 20.0, p.on_surface));
    ui.add_space(8.0);
}

fn row(ui: &mut Ui, p: &Palette, label: &str, add: impl FnOnce(&mut Ui)) {
    ui.horizontal(|ui| {
        ui.allocate_ui_with_layout(egui::vec2(LABEL_W, 30.0), Layout::left_to_right(Align::Center), |ui| {
            ui.set_width(LABEL_W);
            ui.label(text(label, 14.0, p.on_surface_variant));
        });
        add(ui);
    });
}

/// 欄位右邊的一句說明。
fn helper(ui: &mut Ui, p: &Palette, s: &str) {
    ui.label(text(s, 12.5, p.on_surface_variant));
}

fn buttons(ui: &mut Ui, ok_label: &str, ok_enabled: bool) -> (bool, bool) {
    let mut ok = false;
    let mut cancel = false;
    ui.add_space(12.0);
    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
        ok = widgets::button(ui, ButtonKind::Filled, None, ok_label, ok_enabled).clicked();
        cancel = widgets::button(ui, ButtonKind::Text, None, "取消", true).clicked();
    });
    (ok, cancel)
}

fn new_id() -> String {
    format!("t{}", chrono::Utc::now().timestamp_millis())
}

fn trade(app: &mut App, ui: &mut Ui, p: &Palette, f: &mut TradeForm) -> Outcome {
    title(ui, p, if f.id.is_some() { "修改這筆成交" } else { "記一筆成交" });
    if let Some(o) = &f.entry_opening {
        let day = o.date.map(|d| d.format("%m-%d").to_string()).unwrap_or_default();
        wrap(ui, text(format!("送出後期初設成\u{a0}{day}、預備金\u{a0}{}", fmt::wan(o.cash)), 13.0, p.on_surface_variant));
        ui.add_space(6.0);
    }
    row(ui, p, "類型", |ui| {
        let mut kind = f.kind;
        egui::ComboBox::from_id_salt("kind").selected_text(forms::kind_label(kind)).show_ui(ui, |ui| {
            for k in forms::KINDS {
                ui.selectable_value(&mut kind, k, forms::kind_label(k));
            }
        });
        f.set_kind(kind);
    });
    row(ui, p, "成交日期", |ui| {
        if widgets::field(ui, &mut f.date, "2026-11-21", 130.0, false).changed() {
            f.signal_edited = false;
        }
    });
    if let Some(hint) = f.weekend_hint() {
        row(ui, p, "", |ui| {
            ui.label(text(hint, 13.0, p.orange));
        });
    }
    row(ui, p, "買賣", |ui| {
        if forms::side_locked(f.kind) {
            let (label, color) = if f.side == Side::Buy { ("買進", p.add) } else { ("賣出", p.cut) };
            ui.label(bold(label, 15.0, color));
            helper(ui, p, "類型決定買賣；要自己選請選「自己決定」");
        } else if let Some(i) = widgets::segmented(ui, "side", &["買進", "賣出"], if f.side == Side::Buy { 0 } else { 1 }) {
            f.side = if i == 0 { Side::Buy } else { Side::Sell };
        }
    });
    row(ui, p, "股數", |ui| {
        widgets::field(ui, &mut f.shares, "股", 130.0, false);
        helper(ui, p, "可零股");
    });
    row(ui, p, "成交價", |ui| {
        let hint = f.price_hint();
        widgets::field(ui, &mut f.price, &hint, 220.0, false);
        helper(ui, p, "你實際的成交價");
    });
    row(ui, p, "手續費", |ui| {
        if widgets::field(ui, &mut f.fee, "照費率估", 130.0, false).changed() {
            f.fee_edited = true;
        }
        helper(ui, p, if f.fee_edited { "照對帳單" } else { "預估，可改" });
    });
    if f.side == Side::Sell {
        row(ui, p, "證交稅", |ui| {
            if widgets::field(ui, &mut f.tax, "照費率估", 130.0, false).changed() {
                f.tax_edited = true;
            }
            helper(ui, p, if f.tax_edited { "照對帳單" } else { "預估，可改" });
        });
    }
    if forms::has_signal(f.kind) {
        row(ui, p, "訊號日", |ui| {
            if widgets::field(ui, &mut f.signal_date, "2026-11-20", 130.0, false).changed() {
                f.signal_edited = true;
            }
            helper(ui, p, "成交日前一個交易日");
        });
        row(ui, p, "訊號收盤", |ui| {
            if widgets::field(ui, &mut f.signal_close, "那天收盤", 130.0, false).changed() {
                f.signal_edited = true;
            }
            helper(ui, p, "下一個價位從這裡算");
        });
    }
    row(ui, p, "備註", |ui| {
        widgets::field(ui, &mut f.note, "例如：零股盤中", 260.0, false);
    });
    f.refresh_estimates(&app.st.rules, &app.bars);

    let built = f.build(new_id);
    let incomplete = parse_num(&f.shares).is_none() || parse_num(&f.price).is_none();
    let preview = built.as_ref().map_err(Clone::clone).and_then(|t| {
        let mut trades = app.st.trades.clone();
        match trades.iter().position(|x| x.id == t.id) {
            Some(i) => trades[i] = t.clone(),
            None => trades.push(t.clone()),
        }
        ledger::position(f.entry_opening.as_ref().unwrap_or(&app.st.opening), &trades, &app.st.cash_moves, &app.st.rules, &app.bars)
            .map_err(|ledger::LedgerError::Oversold { date, selling, have }| {
                format!("賣超過持股：{date} 要賣 {} 股，但那時只有 {} 股", fmt::shares(selling), fmt::shares(have))
            })
    });
    ui.add_space(8.0);
    match &preview {
        Ok(pos) if pos.cash < -0.5 => {
            // 買超過預備金不擋（可能是入金還沒記），但要看得出來；琥珀色是提醒，不是錯誤。
            wrap(ui, num(format!("送出後：{}，|均價 {}，|預備金 {}（不夠，入金記了嗎？）", fmt::qty(pos.shares), fmt::price(pos.avg_cost), fmt::money(pos.cash)), 15.0, p.orange));
        }
        Ok(pos) => {
            wrap(ui, num(format!("送出後：{}，|均價 {}，|預備金 {}", fmt::qty(pos.shares), fmt::price(pos.avg_cost), fmt::money(pos.cash)), 15.0, p.on_surface));
        }
        Err(_) if incomplete => {
            wrap(ui, text("填好股數與成交價，這裡會顯示送出後的持倉。", 14.0, p.on_surface_variant));
        }
        Err(e) => {
            wrap(ui, text(e, 14.0, p.error));
        }
    }
    let mut delete = false;
    let mut ok = false;
    let mut cancel = false;
    ui.add_space(12.0);
    ui.horizontal(|ui| {
        if f.id.is_some() {
            delete = widgets::colored_button(ui, ButtonKind::Text, None, "刪除", true, Some((egui::Color32::TRANSPARENT, p.error))).clicked();
        }
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            ok = widgets::button(ui, ButtonKind::Filled, None, if f.id.is_some() { "儲存" } else { "記下" }, preview.is_ok()).clicked();
            cancel = widgets::button(ui, ButtonKind::Text, None, "取消", true).clicked();
        });
    });
    if delete && let Some(id) = f.id.clone() {
        app.delete_trade(&id);
        return Outcome::Close;
    }
    if ok && let (Ok(t), Ok(_)) = (built, &preview) {
        app.save_trade_with_opening(t, f.pending_id.clone(), f.entry_opening.clone());
        return Outcome::Close;
    }
    if cancel { Outcome::Close } else { Outcome::Keep }
}

fn cash(app: &mut App, ui: &mut Ui, p: &Palette, f: &mut CashForm) -> Outcome {
    title(ui, p, "入金／出金");
    row(ui, p, "", |ui| {
        if let Some(i) = widgets::segmented(ui, "dir", &["入金", "出金"], if f.deposit { 0 } else { 1 }) {
            f.deposit = i == 0;
            f.buy_edited = false;
        }
    });
    row(ui, p, "金額", |ui| {
        if widgets::field(ui, &mut f.amount, "元", 130.0, false).changed() {
            f.buy_edited = false;
        }
    });
    row(ui, p, "日期", |ui| {
        widgets::field(ui, &mut f.date, "2026-11-25", 130.0, false);
    });
    row(ui, p, "備註", |ui| {
        widgets::field(ui, &mut f.note, "例如：11 月入金", 260.0, false);
    });
    let next = app.d.next.as_ref().and_then(|n| n.as_ref().ok()).cloned();
    let price = next.as_ref().map(|n| n.close).unwrap_or(0.0);
    let policy = app.st.sim.contribution.policy;
    let amount = parse_num(&f.amount).unwrap_or(0.0);
    let cash_now = match &app.d.position {
        Some(Ok(pos)) => pos.cash,
        _ => 0.0,
    };
    let rules = app.st.rules.clone();
    let mut error = None;
    ui.add_space(6.0);
    if f.deposit {
        f.suggest(policy, next.as_ref().map(|n| n.weight_now).unwrap_or(0.0), app.st.sim.initial_weight, next.as_ref().is_some_and(|n| n.guard.active), price, &rules);
        let mut all_cash = f.all_cash;
        ui.horizontal(|ui| {
            if ui.checkbox(&mut all_cash, text("全部進預備金", 14.0, p.on_surface)).changed() {
                f.all_cash = all_cash;
                f.buy_edited = false;
            }
            helper(ui, p, "不買，等下次加碼");
        });
        if !f.all_cash && price > 0.0 {
            row(ui, p, "開盤買", |ui| {
                if widgets::field(ui, &mut f.buy_shares, "股", 90.0, false).changed() {
                    f.buy_edited = true;
                }
                ui.label(text("股", 14.0, p.on_surface_variant));
                helper(ui, p, &format!("照收盤 {} 估", fmt::price(price)));
            });
        }
        let shares = if f.all_cash { 0.0 } else { parse_num(&f.buy_shares).unwrap_or(0.0).max(0.0) };
        let spend = shares * price;
        let rest = forms::deposit_rest(amount, shares, price, &rules);
        if amount > 0.0 {
            let policy_name = forms::policy_label(policy);
            let line = if shares > 0.0 {
                let day = parse_date(&f.date).unwrap_or_else(|| app.now().date());
                format!("照「{policy_name}」：|{}開盤買 {}（約 {}），|其餘 {} 進預備金", fmt::next_open(day), fmt::qty(shares), fmt::wan(spend), fmt::money(rest.max(0.0)))
            } else if f.all_cash {
                format!("全部 {} 進預備金", fmt::money(amount))
            } else {
                format!("照「{policy_name}」：全部 {} 進預備金", fmt::money(amount))
            };
            wrap(ui, num(line, 14.5, p.on_surface));
            if shares > 0.0 && rest >= 0.0 {
                wrap(ui, text(format!("其餘已扣預估手續費 {}", fmt::money(ledger::est_fee(spend, &rules))), 12.5, p.on_surface_variant));
            }
            if rest < 0.0 {
                error = Some(format!("買 {} 加預估手續費要 {}，超過這筆入金", fmt::qty(shares), fmt::money(spend + ledger::est_fee(spend, &rules))));
            }
        }
        wrap(ui, text("分配政策在設定〈模擬帳戶〉的「新錢怎麼分」改。", 12.5, p.on_surface_variant));
    } else if amount > cash_now + 1e-6 {
        error = Some(format!("預備金只有 {}，不夠出金：要先賣", fmt::money(cash_now)));
    } else if amount > 0.0 {
        wrap(ui, num(format!("從預備金扣 {}，剩 {}", fmt::money(amount), fmt::money(cash_now - amount)), 14.5, p.on_surface));
    }
    if let Some(e) = &error {
        wrap(ui, text(e, 14.0, p.error));
    }
    let built = f.build();
    if let Err(e) = &built
        && amount > 0.0
    {
        wrap(ui, text(e, 14.0, p.error));
    }
    let (ok, cancel) = buttons(ui, "確認", built.is_ok() && error.is_none());
    if ok && let Ok((m, buy)) = built {
        let pending = (buy > 0.0).then_some(PendingBuy { id: new_id(), date: m.date, shares: buy, amount: buy * price });
        let what = if m.amount >= 0.0 { "入金" } else { "出金" };
        app.add_cash_move(m, pending);
        app.toast(format!("已記一筆{what}"), None);
        return Outcome::Close;
    }
    if cancel { Outcome::Close } else { Outcome::Keep }
}

fn opening(app: &mut App, ui: &mut Ui, p: &Palette, f: &mut OpeningForm) -> Outcome {
    title(ui, p, "期初持倉");
    wrap(ui, text("開始用 App 那天的持倉（第一次使用，或之後想重設）。之前的成交不用一筆筆補。", 14.0, p.on_surface_variant));
    ui.add_space(6.0);
    row(ui, p, "日期", |ui| {
        widgets::field(ui, &mut f.date, "2026-11-01", 130.0, false);
    });
    row(ui, p, "股數", |ui| {
        widgets::field(ui, &mut f.shares, "可零股", 130.0, false);
    });
    row(ui, p, "平均成本", |ui| {
        widgets::field(ui, &mut f.avg_cost, "含手續費", 130.0, false);
    });
    row(ui, p, "預備金", |ui| {
        widgets::field(ui, &mut f.cash, "元", 130.0, false);
    });
    if app.st.rules.ref_mode == RefMode::MyFillPrice {
        row(ui, p, "參考價", |ui| {
            widgets::field(ui, &mut f.ref_price, "空白＝那天收盤", 130.0, false);
        });
    }
    let built = f.build();
    if let Err(e) = &built {
        ui.add_space(4.0);
        wrap(ui, text(e, 14.0, p.error));
    }
    if f.confirm_clear {
        ui.add_space(8.0);
        wrap(ui, text(format!("成交簿還有 {} 筆，只清期初？", app.st.trades.len()), 14.5, p.on_surface));
        let mut yes = false;
        let mut no = false;
        ui.add_space(8.0);
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            yes = widgets::button(ui, ButtonKind::Filled, None, "只清期初", true).clicked();
            no = widgets::button(ui, ButtonKind::Text, None, "取消", true).clicked();
        });
        if yes {
            app.clear_opening();
            return Outcome::Close;
        }
        if no {
            f.confirm_clear = false;
        }
        return Outcome::Keep;
    }
    let mut clear = false;
    let mut ok = false;
    let mut cancel = false;
    ui.add_space(12.0);
    ui.horizontal(|ui| {
        clear = widgets::colored_button(ui, ButtonKind::Text, None, "清除期初", true, Some((egui::Color32::TRANSPARENT, p.error))).clicked();
        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
            ok = widgets::button(ui, ButtonKind::Filled, None, "儲存", built.is_ok()).clicked();
            cancel = widgets::button(ui, ButtonKind::Text, None, "取消", true).clicked();
        });
    });
    if clear {
        if app.request_clear_opening().is_none() {
            return Outcome::Close;
        }
        f.confirm_clear = true;
        return Outcome::Keep;
    }
    if ok && let Ok(o) = built {
        app.st.opening = o;
        app.changed();
        return Outcome::Close;
    }
    if cancel { Outcome::Close } else { Outcome::Keep }
}

fn import(app: &mut App, ui: &mut Ui, p: &Palette, from: &std::path::Path, payload: &BackupPayload) -> Outcome {
    title(ui, p, "從檔案匯入");
    ui.label(text(from.display().to_string(), 12.5, p.on_surface_variant));
    ui.add_space(6.0);
    let pos = ledger::position(&payload.opening, &payload.trades, &payload.cash_moves, &payload.rules, &app.bars);
    let exported = if payload.exported_at.is_empty() { "（沒有寫）".to_string() } else { payload.exported_at.clone() };
    widgets::stat_row(ui, "匯出時間", &exported, p.on_surface);
    match &pos {
        Ok(pos) => {
            widgets::stat_row(ui, "股數", &fmt::qty(pos.shares), p.on_surface);
            widgets::stat_row(ui, "預備金", &fmt::money(pos.cash), p.on_surface);
        }
        Err(e) => {
            wrap(ui, text(format!("成交簿算不下去：{e}"), 14.0, p.error));
        }
    }
    let default_rules = payload.rules == Rules::default();
    widgets::stat_row(ui, "規則", if default_rules { "預設" } else { "改過（不是預設）" }, p.on_surface);
    widgets::stat_row(ui, "成交／入出金", &format!("{} 筆／{} 筆", payload.trades.len(), payload.cash_moves.len()), p.on_surface);
    ui.add_space(6.0);
    wrap(ui, text("套用前會把現在的設定存成 backup.before-import.json。", 12.5, p.on_surface_variant));
    let (ok, cancel) = buttons(ui, "套用", true);
    if ok {
        app.confirm_import(payload.clone());
        return Outcome::Close;
    }
    if cancel { Outcome::Close } else { Outcome::Keep }
}

fn conflict(app: &mut App, ui: &mut Ui, p: &Palette, remote: &ladder_core::sync::Remote) -> Outcome {
    title(ui, p, "這台跟雲端都改過");
    let when = remote.updated_at.with_timezone(&crate::schedule::taipei()).format("%m-%d %H:%M");
    wrap(ui, text(format!("雲端那份是 {when} 存的，這台上次同步之後也改過。要用哪一份？|用雲端的之前，這台現在的會存成 backup.before-sync.json。"), 14.5, p.on_surface));
    let mut choice = 0;
    ui.add_space(12.0);
    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
        if widgets::button(ui, ButtonKind::Filled, None, "用雲端的", true).clicked() {
            choice = 1;
        }
        if widgets::button(ui, ButtonKind::Outlined, None, "用這台的（蓋掉雲端）", true).clicked() {
            choice = 2;
        }
        if widgets::button(ui, ButtonKind::Text, None, "取消", true).clicked() {
            choice = 3;
        }
    });
    match choice {
        1 => {
            app.apply_remote(remote.clone());
            Outcome::Close
        }
        2 => {
            app.overwrite_cloud(remote);
            Outcome::Close
        }
        3 => Outcome::Close,
        _ => Outcome::Keep,
    }
}
