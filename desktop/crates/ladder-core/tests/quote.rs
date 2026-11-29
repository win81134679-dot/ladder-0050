//! 盤中現價對本機假伺服器：富果優先、沒金鑰或限流時退到證交所 MIS。

mod common;

use common::{Resp, Server};
use ladder_core::quote::{self, Endpoints, PriceKind, QuoteError, Source};

const FUGLE_OK: &str = r#"{"date":"2026-11-27","symbol":"0050","lastPrice":91.8,"lastUpdated":1795756320000000,
    "lastTrade":{"price":91.8,"size":3,"time":1795756320000000,"serial":1}}"#;
const TWSE_OK: &str = r#"{"msgArray":[{"c":"0050","z":"91.75","b":"91.70_","y":"92.40","d":"20261127","t":"13:12:05"}],"rtcode":"0000"}"#;

fn server(fugle: Resp) -> (Server, Endpoints) {
    let s = Server::start();
    s.put("/fugle/0050", fugle);
    s.put("/twse?ex_ch=tse_0050.tw&json=1", Resp::new(200, TWSE_OK));
    let ep = Endpoints { fugle: s.url("/fugle"), twse: s.url("/twse") };
    (s, ep)
}

#[test]
fn fugle_answers_when_a_key_is_set() {
    let (s, ep) = server(Resp::new(200, FUGLE_OK));
    let q = quote::fetch(&ep, "KEY-1", "0050").unwrap();
    assert_eq!((q.source, q.price, q.kind), (Source::Fugle, 91.8, PriceKind::Trade));
    let reqs = s.requests();
    assert_eq!(reqs.len(), 1, "富果成功就不問證交所");
    assert_eq!(reqs[0].header("X-API-KEY"), Some("KEY-1"));
}

#[test]
fn no_key_goes_straight_to_twse() {
    let (s, ep) = server(Resp::new(200, FUGLE_OK));
    let q = quote::fetch(&ep, "  ", "0050").unwrap();
    assert_eq!((q.source, q.price), (Source::Twse, 91.75));
    assert!(s.requests().iter().all(|r| !r.path.starts_with("/fugle")), "沒金鑰不打富果");
}

#[test]
fn rate_limited_or_broken_fugle_falls_back_to_twse() {
    for fugle in [Resp::new(429, "too many"), Resp::new(401, "bad key"), Resp::new(200, "not json")] {
        let (s, ep) = server(fugle);
        let q = quote::fetch(&ep, "KEY-1", "0050").unwrap();
        assert_eq!(q.source, Source::Twse);
        assert_eq!(s.requests().len(), 2);
    }
}

#[test]
fn both_down_reports_the_twse_error() {
    let s = Server::start();
    s.put("/fugle/0050", Resp::new(429, "x"));
    s.put("/twse?ex_ch=tse_0050.tw&json=1", Resp::new(503, "down"));
    let ep = Endpoints { fugle: s.url("/fugle"), twse: s.url("/twse") };
    assert_eq!(quote::fetch(&ep, "KEY-1", "0050"), Err(QuoteError::Status(503)));
}
