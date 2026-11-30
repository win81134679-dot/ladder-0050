//! 備份檔：寫了讀得回來、讀得懂規格文件裡的範例（Android 寫的就是這個形狀）、缺欄位補預設、太新的版本拒絕。

mod common;

use chrono::NaiveDate;
use ladder_core::backup::{self, BackupError};
use ladder_core::model::{BackupPayload, CashMove, ContribPolicy, Guard, Opening, PendingBuy, RefMode, Side, SizeMode, Trade, TradeKind};

fn d(s: &str) -> NaiveDate {
    NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
}

fn spec_example() -> String {
    let doc = std::fs::read_to_string(common::vectors("x").parent().unwrap().parent().unwrap().join("同步與更新.md")).unwrap();
    let start = doc.find("```json").expect("規格文件裡有範例 JSON") + "```json".len();
    let end = start + doc[start..].find("```").unwrap();
    doc[start..end].to_string()
}

fn sample() -> BackupPayload {
    let mut p = BackupPayload::default();
    p.exported_at = "2026-11-30T09:00:00+08:00".into();
    p.settings.finlab_token = "x".repeat(64);
    p.rules.guard = Guard::WeeklyDerisk;
    p.rules.size_mode = SizeMode::Cap;
    p.rules.ref_mode = RefMode::MyFillPrice;
    p.sim.contribution.amount = 10_000.0;
    p.sim.contribution.policy = ContribPolicy::GuardAware;
    p.sim.contribution.start_date = Some(d("2026-12-01"));
    p.opening = Opening { date: Some(d("2026-11-01")), shares: 400.0, avg_cost: 88.12, cash: 40_000.0, ref_price: 0.0 };
    p.trades = vec![
        Trade {
            id: "t1".into(),
            date: d("2026-11-21"),
            side: Side::Buy,
            shares: 321.0,
            price: 84.3,
            fee: Some(11.0),
            tax: None,
            kind: TradeKind::Add,
            signal_date: Some(d("2026-11-20")),
            signal_close: 84.45,
            note: "零股盤中".into(),
        },
        Trade {
            id: "t2".into(),
            date: d("2026-11-28"),
            side: Side::Sell,
            shares: 50.0,
            price: 90.0,
            fee: None,
            tax: Some(13.0),
            kind: TradeKind::Manual,
            signal_date: None,
            signal_close: 0.0,
            note: String::new(),
        },
    ];
    p.cash_moves = vec![CashMove { date: d("2026-11-25"), amount: -5000.0, note: "出金".into() }];
    p
}

#[test]
fn written_file_reads_back_identical() {
    let dir = common::tempdir();
    let path = dir.path().join("0050加減碼").join("backup.json");
    let p = sample();
    backup::save(&path, &p).unwrap();
    assert_eq!(backup::load(&path).unwrap(), p);
    assert_eq!(std::fs::read_dir(path.parent().unwrap()).unwrap().count(), 1, "暫存檔不留下來");

    let mut q = p.clone();
    q.opening.shares = 401.0;
    backup::save(&path, &q).unwrap();
    assert_eq!(backup::load(&path).unwrap().opening.shares, 401.0, "覆寫既有的檔");
}

#[test]
fn wire_format_matches_kotlin() {
    let v: serde_json::Value = serde_json::from_slice(&backup::to_json(&sample())).unwrap();
    assert_eq!(v["rules"]["sizeMode"], "CAP");
    assert_eq!(v["rules"]["guard"], "WEEKLY_DERISK");
    assert_eq!(v["rules"]["refMode"], "MY_FILL_PRICE");
    assert_eq!(v["sim"]["contribution"]["policy"], "GUARD_AWARE");
    assert_eq!(v["sim"]["startDate"], "2008-01-01");
    assert_eq!(v["opening"]["avgCost"], 88.12);
    assert_eq!(v["trades"][0]["side"], "BUY");
    assert_eq!(v["trades"][0]["kind"], "ADD");
    assert_eq!(v["trades"][0]["signalDate"], "2026-11-20");
    assert_eq!(v["trades"][1]["signalDate"], "", "沒有日期寫空字串，跟 Kotlin 一樣");
    assert!(v["trades"][1]["fee"].is_null());
    assert_eq!(v["cashMoves"][0]["amount"], -5000.0);
    assert_eq!(v["settings"]["includeTokenInBackup"], true);
}

#[test]
fn reads_the_example_in_the_spec() {
    let p = backup::parse(spec_example().as_bytes()).unwrap();
    assert_eq!(p.version, 1);
    assert_eq!(p.exported_at, "2026-11-29T23:00:00+08:00");
    assert_eq!(p.rules.guard, Guard::BearStop);
    assert_eq!(p.rules.ref_mode, RefMode::SignalClose);
    assert_eq!(p.rules.min_fee, 1.0);
    assert_eq!(p.sim.contribution.policy, ContribPolicy::KeepWeight);
    assert_eq!(p.sim.contribution.start_date, None);
    assert_eq!(p.opening, Opening { date: Some(d("2026-11-01")), shares: 400.0, avg_cost: 88.12, cash: 40_000.0, ref_price: 0.0 });
    let t = &p.trades[0];
    assert_eq!((t.side, t.kind, t.fee, t.tax), (Side::Buy, TradeKind::Add, Some(11.0), None));
    assert_eq!((t.date, t.signal_date, t.note.as_str()), (d("2026-11-21"), Some(d("2026-11-20")), "零股盤中"));
    assert_eq!(p.cash_moves, vec![CashMove { date: d("2026-11-25"), amount: 10_000.0, note: "11 月入金".into() }]);
    assert!(!p.settings.firebase_sync, "範例沒有的欄位用預設");
}

#[test]
fn missing_fields_take_defaults_and_unknown_fields_are_ignored() {
    let p = backup::parse(br#"{"version":1,"rules":{"dropPct":0.05},"account":{"shares":1},"myFills":[],"futureThing":42}"#).unwrap();
    assert_eq!(p.rules.drop_pct, 0.05);
    assert_eq!(p.rules.rise_pct, 0.20);
    assert_eq!((p.settings.update_hour, p.settings.update_minute), (19, 30));
    assert_eq!(p.sim.capital, 50_000.0);
    assert!(p.trades.is_empty() && p.cash_moves.is_empty());
    assert_eq!(backup::parse(b"{}").unwrap(), BackupPayload::default());
}

#[test]
fn newer_version_is_refused_with_its_number() {
    assert_eq!(backup::parse(br#"{"version":2,"rules":"whatever the new shape is"}"#), Err(BackupError::TooNew(2)));
    assert!(matches!(backup::parse(b"not json"), Err(BackupError::Json(_))));
}

#[test]
fn export_drops_token_only_when_asked() {
    let mut s = sample();
    assert_eq!(backup::for_export(&s, "2026-11-30T10:00:00+08:00").settings.finlab_token.len(), 64);
    s.settings.include_token_in_backup = false;
    let e = backup::for_export(&s, "2026-11-30T10:00:00+08:00");
    assert!(e.settings.finlab_token.is_empty());
    assert_eq!(e.exported_at, "2026-11-30T10:00:00+08:00");
    assert_eq!(s.settings.finlab_token.len(), 64, "本機狀態不動");
}

const ANDROID_SHAPE: &str = r#"{
  "version": 1,
  "exportedAt": "2026-11-30T09:00:00+08:00",
  "settings": {
    "dailyUpdate": true, "updateHour": 17, "updateMinute": 0,
    "notifyPreClose": false, "preCloseTimes": ["13:10"], "autoCheckUpdate": false,
    "depositReminder": true, "depositReminderDay": 15, "depositReminderAmount": 12000.0
  },
  "pendingBuys": [
    {"id": "9b2f6c1e-0a4d-4e0b-8f55-3f7f2f0c1a11", "date": "2026-11-25", "shares": 123.0, "amount": 11000.0},
    {"id": "second", "date": "2026-11-26", "shares": 45.5, "amount": 4000.0}
  ]
}"#;

#[test]
fn android_pending_buys_and_deposit_reminder_survive_a_write_back() {
    let p = backup::parse(ANDROID_SHAPE.as_bytes()).unwrap();
    assert_eq!(p.pending_buys.len(), 2);
    assert_eq!(p.pending_buys[0], PendingBuy { id: "9b2f6c1e-0a4d-4e0b-8f55-3f7f2f0c1a11".into(), date: d("2026-11-25"), shares: 123.0, amount: 11_000.0 });
    let s = &p.settings;
    assert!(!s.notify_pre_close && !s.auto_check_update && s.deposit_reminder);
    assert_eq!((s.pre_close_times.as_slice(), s.deposit_reminder_day, s.deposit_reminder_amount), (["13:10".to_string()].as_slice(), 15, 12_000.0));

    let v: serde_json::Value = serde_json::from_slice(&backup::to_json(&p)).unwrap();
    assert_eq!(v["pendingBuys"][1]["id"], "second");
    assert_eq!(v["pendingBuys"][1]["date"], "2026-11-26");
    assert_eq!(v["pendingBuys"][1]["shares"], 45.5);
    assert_eq!(v["settings"]["depositReminder"], true);
    assert_eq!(v["settings"]["depositReminderDay"], 15);
    assert_eq!(v["settings"]["preCloseTimes"][0], "13:10");

    assert_eq!(backup::parse(&backup::to_json(&p)).unwrap(), p);
}

#[test]
fn files_without_pending_buys_or_reminder_read_as_defaults() {
    let p = backup::parse(br#"{"version":1,"settings":{"updateHour":9}}"#).unwrap();
    assert!(p.pending_buys.is_empty());
    let s = &p.settings;
    assert_eq!(s.update_hour, 9);
    assert!(!s.deposit_reminder && s.deposit_reminder_day == 1 && s.deposit_reminder_amount == 0.0);
    assert!(s.notify_pre_close && s.auto_check_update);
    assert_eq!(s.pre_close_times, ["13:15", "13:20"]);
}

/// docs/vectors/backup_android.json 是 Android BackupCodec 直接印出的檔，每個欄位都不是預設值；
/// 讀進來再寫出、再讀，要一模一樣（Android 端的 CrossPlatformBackupTest 驗反方向）。
#[test]
fn android_export_round_trips_without_losing_fields() {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../docs/vectors/backup_android.json");
    let a = backup::parse(&std::fs::read(&path).unwrap()).unwrap();
    assert_eq!(a.pending_buys.len(), 1);
    assert_eq!(a.trades.len(), 2);
    assert!(a.settings.deposit_reminder && a.settings.deposit_reminder_day == 5);
    assert_eq!(a.rules.ref_mode, RefMode::MyFillPrice);
    let b = backup::parse(&backup::to_json(&a)).unwrap();
    assert_eq!(a, b);
}
