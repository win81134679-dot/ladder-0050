//! 設定：規則、模擬帳戶、資料、通知、備份與同步、更新、關於。分組與每一句說明照 `docs\畫面.md`〈4. 設定〉。
//! 改任何一項就呼叫 `App::changed()`：重算首頁，稍後寫狀態檔與自動備份。

use chrono::NaiveDate;
use eframe::egui::{self, Ui};
use ladder_core::model::{ContribPolicy, Guard, RefMode, Rules, SizeMode};
use ladder_core::update;

use crate::app::App;
use crate::errors;
use crate::forms;
use crate::icons::Icon;
use crate::theme::Palette;
use crate::widgets::{self, ButtonKind, bold, text, wrap};

pub fn page(app: &mut App, ui: &mut Ui, p: &Palette) {
    super::header(ui, p, "設定", "改了就自動存，並寫一份備份檔", |_| {});
    let mut changed = false;
    group(ui, p, "規則", |ui| changed |= rules(app, ui, p));
    group(ui, p, "模擬帳戶", |ui| changed |= sim(app, ui, p));
    group(ui, p, "資料", |ui| changed |= data(app, ui, p));
    group(ui, p, "通知", |ui| notifications(app, ui, p));
    group(ui, p, "備份與同步", |ui| changed |= backup(app, ui, p));
    group(ui, p, "更新", |ui| updates(app, ui, p));
    group(ui, p, "關於", |ui| about(ui, p));
    if changed {
        app.changed();
    }
}

fn group(ui: &mut Ui, p: &Palette, title: &str, add: impl FnOnce(&mut Ui)) {
    widgets::section_title(ui, title);
    widgets::card(ui, p.surface_low, |ui| {
        ui.spacing_mut().item_spacing.y = 10.0;
        add(ui);
    });
    ui.add_space(18.0);
}

fn pct_stepper(ui: &mut Ui, v: &mut f64, step: f64, max: f64) -> bool {
    widgets::stepper(ui, v, 100.0, step, 0.0..=max, 0, " %")
}

fn rules(app: &mut App, ui: &mut Ui, p: &Palette) -> bool {
    let mut c = false;
    let r = &mut app.st.rules;
    ui.label(bold("研究結論：固定用這組，不要重調參數。", 14.5, p.primary));
    widgets::setting(ui, "跌幾 % 加碼", "收盤 ≤ 參考價 ×（1 − 這個 %）→ 下個交易日開盤加碼", |ui| c |= pct_stepper(ui, &mut r.drop_pct, 1.0, 90.0));
    widgets::setting(ui, "每次加碼多少", ADD_FRAC_HELP, |ui| c |= pct_stepper(ui, &mut r.add_frac, 5.0, 100.0));
    widgets::setting(ui, "漲幾 % 減碼", "收盤 ≥ 參考價 ×（1 + 這個 %）→ 下個交易日開盤減碼", |ui| c |= pct_stepper(ui, &mut r.rise_pct, 1.0, 200.0));
    widgets::setting(ui, "每次減碼多少", CUT_FRAC_HELP, |ui| c |= pct_stepper(ui, &mut r.cut_frac, 5.0, 100.0));
    ui.add_space(8.0);
    ui.label(text("每次買賣多少", 15.0, p.on_surface));
    for (mode, label, note) in SIZE_MODES {
        c |= choice(ui, p, &mut r.size_mode, mode, label, note);
    }
    widgets::setting(ui, "崩盤保護", GUARD_HELP, |ui| {
        let before = r.guard;
        let current = widgets::tight_text(ui, egui::RichText::new(guard_label(r.guard)));
        egui::ComboBox::from_id_salt("guard").width(260.0).selected_text(current).show_ui(ui, |ui| {
            for g in [Guard::None, Guard::BearStop, Guard::BearDerisk, Guard::FastStop, Guard::FastDerisk, Guard::WeeklyStop, Guard::WeeklyDerisk] {
                let label = widgets::tight_text(ui, egui::RichText::new(guard_label(g)));
                ui.selectable_value(&mut r.guard, g, label);
            }
        });
        c |= before != r.guard;
    });
    if r.guard.derisk() {
        widgets::setting(ui, "降持股時降到", "保護開始那天賣到總資產的這個 %，結束時買回起始比例", |ui| c |= pct_stepper(ui, &mut r.floor_weight, 5.0, 100.0));
    }
    widgets::setting(ui, "買進手續費", "預設 0.1425 %", |ui| c |= widgets::stepper(ui, &mut r.fee_buy, 100.0, 0.01, 0.0..=2.0, 4, " %"));
    widgets::setting(ui, "賣出手續費＋稅", "預設 0.2425 %（ETF）；個股改 0.4425", |ui| c |= widgets::stepper(ui, &mut r.fee_sell, 100.0, 0.01, 0.0..=2.0, 4, " %"));
    widgets::setting(ui, "預備金年利率", "預備金每天照這個利率計息（模擬用）", |ui| c |= widgets::stepper(ui, &mut r.cash_rate_year, 100.0, 0.1, 0.0..=10.0, 1, " %"));
    let ref_help = match r.ref_mode {
        RefMode::SignalClose => "預設：從起始日回放規則，最後一次訊號那天的收盤，跟 TradingView 版一致",
        RefMode::MyFillPrice => "從你的期初與每筆加碼、減碼成交價算",
    };
    widgets::setting(ui, "參考價用", ref_help, |ui| {
        if let Some(i) = widgets::segmented(ui, "ref", &["策略的訊號收盤（預設）", "我的成交價"], if r.ref_mode == RefMode::SignalClose { 0 } else { 1 }) {
            r.ref_mode = if i == 0 { RefMode::SignalClose } else { RefMode::MyFillPrice };
            c = true;
        }
    });
    widgets::setting(ui, "券商手續費折扣", "1＝不打折；例：0.28＝2.8 折。只用來預估，實付以每筆成交為準", |ui| {
        c |= widgets::stepper(ui, &mut r.fee_discount, 1.0, 0.01, 0.01..=1.0, 2, "")
    });
    widgets::setting(ui, "單筆手續費下限", "零股常見 1 元、整股 20 元。只用來預估", |ui| c |= widgets::stepper(ui, &mut r.min_fee, 1.0, 1.0, 0.0..=100.0, 0, " 元"));
    if widgets::button(ui, ButtonKind::Outlined, None, "恢復預設", *r != Rules::default()).clicked() {
        *r = Rules::default();
        c = true;
    }
    c
}

const ADD_FRAC_HELP: &str = "庫存 %＝現在預備金的幾 %；其他兩種＝總資產或起始資金的幾 %。";
const CUT_FRAC_HELP: &str = "庫存 %＝現在股票的幾 %；其他兩種同上。";

/// 三種「每次買賣多少」的名稱與說明，照 `docs\畫面.md` 正本抄。
const SIZE_MODES: [(SizeMode, &str, &str); 3] = [
    (SizeMode::Pos, "庫存 %（預設）", "減碼賣現在股票的幾 %、加碼用現在預備金的幾 %，跟著部位大小走。看過全期：0050 年化 +9.1%、最差回撤 −32%。"),
    (SizeMode::Eq, "總資產 %", "每次買賣總資產的幾 %。看過全期：年化 +9.0%、最差回撤 −32%。"),
    (SizeMode::Cap, "起始資金 %（舊版）", "每次買賣起始資金的固定金額；帳戶變大後每次只動總資產 1～2%，持股幾乎不變。看過全期：年化 +9.2%、最差回撤 −33%。"),
];

const GUARD_HELP: &str = "預設「空頭停止加碼」：最差回撤較淺（−48%→−33%），年化少約 0.8 點。保護中到了加碼價也不買；降持股類在保護開始時賣到保底持股。";

fn guard_label(g: Guard) -> String {
    if g == Guard::BearStop { format!("{}（預設）", forms::guard_name(g)) } else { forms::guard_name(g).to_string() }
}

/// 單選一項：圓點與名稱一行，說明放在名稱下一行，不跟名稱擠在同一列。
fn choice<T: PartialEq + Copy>(ui: &mut Ui, p: &Palette, value: &mut T, this: T, label: &str, note: &str) -> bool {
    let selected = *value == this;
    let mut clicked = false;
    ui.vertical(|ui| {
        ui.spacing_mut().item_spacing.y = 0.0;
        ui.horizontal(|ui| {
            ui.add_space(8.0);
            let name = widgets::tight_text(ui, text(label, 14.5, p.on_surface));
            clicked = ui.radio(selected, name).clicked();
        });
        ui.horizontal(|ui| {
            ui.spacing_mut().interact_size.y = 0.0;
            ui.add_space(8.0 + 26.0);
            ui.vertical(|ui| {
                wrap(ui, text(note, 12.5, p.on_surface_variant));
            });
        });
    });
    if clicked && !selected {
        *value = this;
        return true;
    }
    false
}

/// 日期欄：打的字先放在 egui 的暫存裡，解析得出合法日期才寫回。
fn date_field(ui: &mut Ui, id: &str, value: &mut Option<NaiveDate>, hint: &str) -> bool {
    let key = egui::Id::unique(("date-field", id));
    let mut s: String = ui.data(|d| d.get_temp(key)).unwrap_or_else(|| value.map(|d| d.to_string()).unwrap_or_default());
    let resp = widgets::field(ui, &mut s, hint, 130.0, false);
    let mut changed = false;
    if resp.changed() {
        let parsed = if s.trim().is_empty() { Some(None) } else { forms::parse_date(&s).map(Some) };
        if let Some(v) = parsed
            && v != *value
        {
            *value = v;
            changed = true;
        }
    }
    if resp.has_focus() {
        ui.data_mut(|d| d.insert_temp(key, s));
    } else {
        ui.data_mut(|d| d.remove::<String>(key));
    }
    changed
}

fn sim(app: &mut App, ui: &mut Ui, p: &Palette) -> bool {
    let mut c = false;
    let s = &mut app.st.sim;
    widgets::setting(ui, "訊號從哪天開始算", "預設 2008-01-01。加碼價、減碼價是規則從這天一路算下來的，改了參考價會變", |ui| {
        let mut d = Some(s.start_date);
        if date_field(ui, "sim-start", &mut d, "2008-01-01")
            && let Some(d) = d
        {
            s.start_date = d;
            c = true;
        }
    });
    widgets::setting(ui, "投入資金", "預設 50,000。帳戶還沒填時，首頁照這個金額算今天進場；歷史頁的回測也從這個金額起算，年化、回撤跟金額無關", |ui| {
        c |= widgets::stepper(ui, &mut s.capital, 1.0, 10_000.0, 1_000.0..=100_000_000.0, 0, " 元")
    });
    widgets::setting(ui, "一開始先買", "投入資金的幾 %，其餘是預備金；只用在起始日那天", |ui| c |= pct_stepper(ui, &mut s.initial_weight, 5.0, 100.0));
    let k = &mut s.contribution;
    widgets::setting(ui, "模擬的每月入金", "填了歷史模擬就每月入一筆；0＝不入金", |ui| c |= widgets::stepper(ui, &mut k.amount, 1.0, 1_000.0, 0.0..=10_000_000.0, 0, " 元"));
    widgets::setting(ui, "每月幾號", "那天收盤後入帳（非交易日順延）", |ui| {
        let mut day = k.day_of_month as f64;
        if widgets::stepper(ui, &mut day, 1.0, 1.0, 1.0..=28.0, 0, " 號") {
            k.day_of_month = day as i32;
            c = true;
        }
    });
    ui.add_space(8.0);
    ui.label(text("新錢怎麼分", 15.0, p.on_surface));
    for (pol, note) in [
        (ContribPolicy::AllCash, "全部進預備金，等加碼價再買"),
        (ContribPolicy::SplitInitial, "照「一開始先買」的比例買一部分"),
        (ContribPolicy::KeepWeight, "照現在的持股比例買一部分（預設：四種實測分不出好壞，選最簡單的）"),
        (ContribPolicy::GuardAware, "保護中全進預備金，其餘照現在比例：最差回撤淺一點、每年少賺約 0.6～0.8 點"),
    ] {
        c |= choice(ui, p, &mut k.policy, pol, forms::policy_label(pol), note);
    }
    wrap(ui, text("這個政策也用在真實帳戶的每一筆入金。", 12.5, p.on_surface_variant));
    c
}

fn data(app: &mut App, ui: &mut Ui, p: &Palette) -> bool {
    let mut c = false;
    widgets::setting(ui, "富果 API 金鑰", "盤中現價用；空白就只用證交所 MIS", |ui| {
        c |= widgets::field(ui, &mut app.st.settings.fugle_api_key, "可留空", 260.0, true).changed();
    });
    let mut test = false;
    widgets::setting(ui, "FinLab API token", "token 在 ai.finlab.tw/api_token，貼完整串即可", |ui| {
        let busy = app.testing_finlab();
        test = widgets::button(ui, ButtonKind::Tonal, None, if busy { "測試中…" } else { "測試連線" }, !busy && app.online()).clicked();
        c |= widgets::field(ui, &mut app.st.settings.finlab_token, "貼上 token", 180.0, true).changed();
    });
    if test {
        app.test_finlab();
    }
    if let Some(m) = app.finlab_test_msg.clone() {
        super::status_line(ui, p, &m);
    }
    let s = &mut app.st.settings;
    widgets::setting(ui, "每天自動更新", "開著程式時，到了更新時間自動抓；沒出資料時每小時重試（最多 3 次）", |ui| {
        c |= widgets::switch(ui, &mut s.daily_update, true).changed();
    });
    widgets::setting(ui, "更新時間", "FinLab 約 19:00 後出當天資料", |ui| {
        let mut m = s.update_minute as f64;
        if widgets::stepper(ui, &mut m, 1.0, 5.0, 0.0..=55.0, 0, " 分") {
            s.update_minute = m as i32;
            c = true;
        }
        let mut h = s.update_hour as f64;
        if widgets::stepper(ui, &mut h, 1.0, 1.0, 0.0..=23.0, 0, " 點") {
            s.update_hour = h as i32;
            c = true;
        }
    });
    ui.horizontal(|ui| {
        let busy = app.fetching();
        if widgets::button(ui, ButtonKind::Filled, Some(Icon::Refresh), if busy { "更新中…" } else { "立即更新" }, !busy && app.online()).clicked() {
            app.refresh();
        }
        if widgets::button(ui, ButtonKind::Outlined, None, "清除快取重抓", !busy && app.online()).clicked() {
            app.clear_cache_and_refetch();
        }
    });
    if let Some(e) = app.fetch_error.clone() {
        super::status_line(ui, p, &(false, e));
    }
    c
}

fn notifications(app: &mut App, ui: &mut Ui, p: &Palette) {
    wrap(
        ui,
        text(
            "Windows 版這一版還不發系統通知：開著程式時，到價會在首頁顯示橫幅，盤中 13:15 與 13:20 各更新一次現價。下面三項跟 Android 同步，在手機上生效。",
            13.5,
            p.on_surface_variant,
        ),
    );
    let s = &mut app.st.settings;
    widgets::setting(ui, "到價通知", "今天收盤到加碼價／減碼價時通知，寫明下個交易日開盤買賣幾股", |ui| {
        widgets::switch(ui, &mut s.notify_due, false);
    });
    let mut tail = s.notify_pre_close;
    widgets::setting(ui, "尾盤預警", "13:15 與 13:20 用盤中現價檢查，已經過加碼／減碼價就通知", |ui| {
        widgets::switch(ui, &mut tail, false);
    });
    widgets::setting(ui, "每日摘要", "每天更新後通知現價、距加碼價、距減碼價", |ui| {
        widgets::switch(ui, &mut s.notify_daily, false);
    });
}

fn backup(app: &mut App, ui: &mut Ui, p: &Palette) -> bool {
    let mut c = false;
    let path = app.paths.backup.display().to_string();
    let s = &mut app.st.settings;
    widgets::setting(ui, "自動備份到檔案", &format!("每次改設定就寫到 {path}"), |ui| c |= widgets::switch(ui, &mut s.auto_backup, true).changed());
    widgets::setting(ui, "備份含 FinLab token", "只管匯出檔與自動備份檔；Google 同步一律會帶金鑰", |ui| c |= widgets::switch(ui, &mut s.include_token_in_backup, true).changed());
    let mut export = false;
    let mut import = false;
    ui.horizontal(|ui| {
        export = widgets::button(ui, ButtonKind::Tonal, Some(Icon::Upload), "立即匯出…", true).clicked();
        import = widgets::button(ui, ButtonKind::Tonal, Some(Icon::Download), "從檔案匯入…", true).clicked();
    });
    let dir = app.paths.backup_dir();
    if export {
        let _ = std::fs::create_dir_all(&dir);
        if let Some(to) = rfd::FileDialog::new().set_directory(&dir).set_file_name("backup.json").add_filter("備份檔", &["json"]).save_file() {
            app.export_to(to);
        }
    }
    if import && let Some(from) = rfd::FileDialog::new().set_directory(&dir).add_filter("備份檔", &["json"]).pick_file() {
        app.import_from(from);
    }
    widgets::divider(ui);
    let has_bundled = app.bundled.is_some();
    let s = &mut app.st.settings;
    widgets::setting(ui, "Firebase 同步", "開著而且登入了，才會自動同步；同一個 Google 帳號的手機與電腦共用一份", |ui| {
        c |= widgets::switch(ui, &mut s.firebase_sync, true).changed();
    });
    widgets::setting(ui, "專案 ID", "Firebase 主控台的專案 ID", |ui| {
        let hint = if has_bundled { "已內建" } else { "my-project" };
        c |= widgets::field(ui, &mut s.firebase_project_id, hint, 220.0, false).changed();
    });
    widgets::setting(ui, "Web API 金鑰", "專案設定 → 一般 → Web API 金鑰", |ui| {
        let hint = if has_bundled { "已內建" } else { "AIza…" };
        c |= widgets::field(ui, &mut s.firebase_api_key, hint, 220.0, true).changed();
    });
    google_account(app, ui);
    let conflict = app.sync_conflict.is_some();
    let status = app.sync_status();
    ui.horizontal(|ui| {
        ui.label(text(status, 13.0, if conflict { p.orange } else { p.on_surface_variant }));
        if conflict && widgets::button(ui, ButtonKind::Tonal, None, "選一份…", true).clicked() {
            app.open_sync_conflict();
        }
    });
    if let Some(m) = app.sync_msg.clone() {
        super::status_line(ui, p, &m);
    }
    wrap(
        ui,
        text(
            "登入同一個 Google 帳號的手機與電腦會自動同步同一份資料：打開 App、每 5 分鐘、你改了東西之後都會同步。兩台在同步之前都改過時，不會自動蓋掉，會請你選一份。",
            12.5,
            p.on_surface_variant,
        ),
    );
    c
}

/// 同步區的帳號列：這版沒設定 Google 登入／登入中／已登入／沒登入，四種樣子。
/// 按鈕不看 `online()`：動作本身在示範模式不做事，截圖才畫得出平常的樣子。
fn google_account(app: &mut App, ui: &mut Ui) {
    let busy = app.syncing();
    if app.google_client().is_none() {
        widgets::setting(ui, "Google 帳號", errors::NO_GOOGLE_CLIENT, |ui| {
            widgets::button(ui, ButtonKind::Filled, Some(Icon::Cloud), "用 Google 登入", false);
        });
    } else if app.signing_in {
        let mut cancel = false;
        widgets::setting(ui, "Google 帳號", "已開啟瀏覽器，請在瀏覽器完成 Google 登入…", |ui| {
            cancel = widgets::button(ui, ButtonKind::Outlined, None, "取消", true).clicked();
        });
        if cancel {
            app.cancel_sign_in();
        }
    } else if app.signed_in {
        let email = app.st.settings.firebase_email.trim();
        let who = if email.is_empty() { "已登入".to_string() } else { format!("已登入 {email}") };
        widgets::setting(ui, "Google 帳號", &who, |ui| {
            if widgets::button(ui, ButtonKind::Text, None, "登出", !busy).clicked() {
                app.sign_out();
            }
        });
        ui.horizontal(|ui| {
            if widgets::button(ui, ButtonKind::Filled, Some(Icon::Cloud), if busy { "同步中…" } else { "立即同步" }, !busy).clicked() {
                app.sync_now();
            }
            if widgets::button(ui, ButtonKind::Outlined, None, "從雲端還原", !busy).clicked() {
                app.restore_from_cloud();
            }
        });
    } else {
        let mut go = false;
        widgets::setting(ui, "Google 帳號", "按下會開瀏覽器登入；手機用同一個 Google 帳號就讀寫同一份", |ui| {
            go = widgets::button(ui, ButtonKind::Filled, Some(Icon::Cloud), "用 Google 登入", !busy).clicked();
        });
        if go {
            app.sign_in();
        }
    }
}

fn updates(app: &mut App, ui: &mut Ui, p: &Palette) {
    let no_key = update::PUBLIC_KEY.iter().all(|b| *b == 0);
    widgets::setting(ui, "目前版本", "啟動時自動檢查（24 小時內不重查）", |ui| {
        let busy = app.updating();
        if widgets::button(ui, ButtonKind::Tonal, None, if busy { "檢查中…" } else { "檢查更新" }, !busy && app.online()).clicked() {
            app.check_update();
        }
        ui.label(widgets::num(env!("CARGO_PKG_VERSION"), 16.0, p.on_surface));
    });
    if no_key {
        ui.label(text(errors::NO_PUBLIC_KEY, 13.5, p.on_surface_variant));
    }
    if let Some((done, total)) = app.update_progress().filter(|(_, t)| *t > 0) {
        ui.add(egui::ProgressBar::new(done as f32 / total as f32).text(format!("下載中 {} / {} KB", done / 1024, total / 1024)));
    }
    let mut install = false;
    match app.update.clone() {
        Some(Ok(a)) if a.newer => {
            ui.label(bold(format!("有新版 {}", a.manifest.version), 15.0, p.on_surface));
            if let Some(n) = a.manifest.notes_for("zh-TW") {
                wrap(ui, text(n, 13.5, p.on_surface_variant));
            }
            ui.horizontal(|ui| {
                let installed = update::download_dir().is_some();
                if installed {
                    install = widgets::button(ui, ButtonKind::Filled, Some(Icon::Download), "下載並安裝", !app.updating()).clicked();
                }
                // 下載頁一律給：自動安裝失敗（寫不進資料夾、被防毒擋）時還有路可走。0.2.12 以前只有「下載並安裝」，失敗就卡住。
                if widgets::button(ui, if installed { ButtonKind::Text } else { ButtonKind::Filled }, None, "到下載頁", true).clicked() {
                    ui.ctx().open_url(egui::OpenUrl::new_tab(update::releases_page()));
                }
            });
        }
        Some(Ok(_)) => {
            ui.label(text("已經是最新版", 13.5, p.on_surface_variant));
        }
        Some(Err(e)) if !(no_key && e == errors::NO_PUBLIC_KEY) => {
            super::status_line(ui, p, &(false, e));
        }
        _ => {}
    }
    if let Some(e) = app.update_msg.clone() {
        super::status_line(ui, p, &(false, e));
    }
    if install {
        app.install_update();
    }
}

const RULES_TEXT: &str = "參考價＝策略上一次訊號那天的收盤價（規則從起始日回放，第一天用開盤價買 50%，其餘是預備金）。\
收盤 ≤ 參考價 ×（1−10%）→ 下個交易日開盤加碼：用掉現在預備金的 50%。\
收盤 ≥ 參考價 ×（1+20%）→ 下個交易日開盤減碼：賣掉現在股票的 20%。每減一次庫存少一截，越減越少。\
每次訊號後參考價改成那天收盤。\
崩盤保護（預設「空頭停止加碼」）：收盤在 SMA200 下、而且 SMA200 比 20 天前低時，到了加碼價也不買；減碼照常。";

const TESTED_TEXT: &str = "不偷看未來的驗證（2026-11-29）：跟一直抱著比，每年少 6～8 點；跟同風險的固定比例再平衡比，固定用這組預設略好（SPY 每年約 +0.4 點）、每年重調參數就分不出來；所以固定用這組規則、不要重調參數。（參考，看過全期資料：0050 2008 起每月一個起點各抱 10 年，預設年化 +9.1%／平均回撤 −17%／最差 −32%，一直抱著 +12.8%／−32%／−52%。2026-11 六週跌 27% 的急殺，保護沒觸發。）";

fn about(ui: &mut Ui, p: &Palette) {
    ui.label(bold("規則", 15.0, p.on_surface));
    wrap(ui, text(RULES_TEXT, 13.5, p.on_surface));
    ui.label(bold("實測", 15.0, p.on_surface));
    wrap(ui, text(TESTED_TEXT, 13.5, p.on_surface));
    ui.add_space(4.0);
    wrap(ui, text(format!("資料來源：FinLab（收盤）、富果／證交所 MIS（盤中現價）。版本 {}。", env!("CARGO_PKG_VERSION")), 13.0, p.on_surface_variant));
    ui.hyperlink_to(text("開放原始碼：github.com/win81134679-dot/ladder-0050", 13.0, p.primary), format!("https://github.com/{}", update::REPO));
}
