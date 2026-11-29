//! FinLab：簽名網址的請求與錯誤（假伺服器），端到端讀一欄；設了 `finlab_token` 就真的連 FinLab。

mod common;

use common::{Resp, Server};
use ladder_core::finlab::{self, FinlabError, Token};

fn token() -> Token {
    Token::parse(&format!("{}#vip_m", "t".repeat(64))).unwrap()
}

#[test]
fn signer_gets_form_with_64_char_token_and_returns_url() {
    let s = Server::start();
    let blob = std::fs::read(common::vectors("arrow_small.feather")).unwrap();
    let base = s.base.clone();
    s.on(move |req| match req.path.as_str() {
        "/sign" => Some(Resp::json(200, serde_json::json!({"url": format!("{base}/blob"), "quota": 4321.5, "limit_size": 5000, "role": "vip_m"}))),
        "/blob" => Some(Resp::ranged(&blob, req)),
        _ => None,
    });
    let f = finlab::fetch_column(&s.url("/sign"), &token(), finlab::BLOB_CLOSE, "0050").unwrap();
    assert_eq!(f.column.values.len(), 300);
    assert_eq!((f.signed.quota, f.signed.limit_size, f.signed.role.as_deref()), (Some(4321.5), Some(5000.0), Some("vip_m")));
    assert_eq!(f.file_size, std::fs::metadata(common::vectors("arrow_small.feather")).unwrap().len());
    let sign_req = &s.requests()[0];
    assert_eq!(sign_req.method, "POST");
    let body = String::from_utf8(sign_req.body.clone()).unwrap();
    assert_eq!(
        body,
        format!("bucket_name=finlab_tw_stock_item&blob_name=price%23%E6%94%B6%E7%9B%A4%E5%83%B9.feather&api_token={}", "t".repeat(64)),
        "token 只送前 64 字元，表名照 UTF-8 百分比編碼"
    );
}

#[test]
fn rejected_token_is_unauthorized_and_never_echoed() {
    let s = Server::start();
    let secret = "t".repeat(64);
    s.put("/sign", Resp::new(401, format!("invalid api_token {secret}")));
    let err = finlab::sign(&s.url("/sign"), &token(), finlab::BLOB_CLOSE).unwrap_err();
    assert!(matches!(&err, FinlabError::Unauthorized(m) if m.contains("<token>")), "{err:?}");
    assert!(!err.to_string().contains(&secret), "錯誤訊息裡不能有 token");
}

#[test]
fn quota_message_without_url_is_quota() {
    let s = Server::start();
    s.put("/sign", Resp::json(200, serde_json::json!({"error": "daily quota exceeded"})));
    assert!(matches!(finlab::sign(&s.url("/sign"), &token(), finlab::BLOB_CLOSE), Err(FinlabError::Quota(_))));
    s.put("/sign", Resp::new(429, "slow down"));
    assert!(matches!(finlab::sign(&s.url("/sign"), &token(), finlab::BLOB_CLOSE), Err(FinlabError::Quota(_))));
}

#[test]
fn cache_round_trips_bars() {
    let dir = common::tempdir();
    let path = dir.path().join("market.json");
    let bars = finlab::load_bars(&common::vectors("bars_0050_adj.json")).unwrap().bars;
    finlab::save_cache(&path, "0050", &bars).unwrap();
    let back = finlab::load_bars(&path).unwrap();
    assert_eq!(back.symbol, "0050");
    assert_eq!(back.bars, bars);
}

/// 真的連 FinLab：環境變數 `finlab_token` 沒設就跳過。
#[test]
fn live_finlab_close_of_0050() {
    let Some(tok) = std::env::var("finlab_token").ok().and_then(|t| Token::parse(&t)) else {
        eprintln!("沒有 finlab_token，跳過真連線測試");
        return;
    };
    let f = finlab::fetch_column(finlab::SIGNER, &tok, finlab::BLOB_CLOSE, "0050").unwrap_or_else(|e| panic!("{e}"));
    let (last_date, last) = f.column.dates.iter().zip(&f.column.values).rev().find_map(|(d, v)| v.map(|v| (*d, v))).unwrap();
    eprintln!(
        "FinLab price:收盤價 0050 最後 {last_date} = {last}；讀了 {} / {} bytes；配額 {:?}／{:?}（{:?}）",
        f.fetched, f.file_size, f.signed.quota, f.signed.limit_size, f.signed.role
    );
    let age = (chrono::Local::now().date_naive() - last_date).num_days();
    assert!((0..=10).contains(&age), "最後一天 {last_date} 太舊");
    assert!(last > 10.0 && last < 1000.0, "0050 真實收盤 {last}");
    assert!(f.fetched * 4 < f.file_size, "只讀一小部分");
}
