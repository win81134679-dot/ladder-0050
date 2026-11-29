//! Arrow 讀取器對 pyarrow 產的夾具：值、空值、日期，而且只讀了一小部分。

mod common;

use chrono::NaiveDate;
use common::{Resp, Server};
use ladder_core::feather::{self, ByteSource, FeatherError, FileSource, RangeSource};

fn expected() -> serde_json::Value {
    serde_json::from_slice(&std::fs::read(common::vectors("arrow_small.json")).unwrap()).unwrap()
}

fn check(col: &feather::Column, exp: &serde_json::Value, name: &str) {
    let dates: Vec<NaiveDate> = exp["dates"].as_array().unwrap().iter().map(|d| NaiveDate::parse_from_str(d.as_str().unwrap(), "%Y-%m-%d").unwrap()).collect();
    assert_eq!(col.dates, dates);
    let want = exp[name].as_array().unwrap();
    assert_eq!(col.values.len(), want.len());
    for (i, (g, w)) in col.values.iter().zip(want).enumerate() {
        match (g, w.as_f64()) {
            (Some(g), Some(w)) => assert!((g - w).abs() < 1e-12, "{name} 第 {i} 列 {g} vs {w}"),
            (None, None) => {}
            other => panic!("{name} 第 {i} 列空值不一致：{other:?}"),
        }
    }
}

#[test]
fn reads_values_nulls_and_dates_from_file() {
    let exp = expected();
    let path = common::vectors("arrow_small.feather");
    let mut src = FileSource::open(&path).unwrap();
    let c = feather::read_column(&mut src, "0050").unwrap();
    assert_eq!(c.names, exp["columns"].as_array().unwrap().iter().map(|x| x.as_str().unwrap().to_string()).collect::<Vec<_>>());
    check(&c, &exp, "0050");
    assert_eq!(c.values[7], None, "0050 第 8 列是空值");
    assert!(src.fetched() * 2 < src.size(), "只讀了 {} / {} bytes", src.fetched(), src.size());

    let mut src = FileSource::open(&path).unwrap();
    let c = feather::read_column(&mut src, "9999").unwrap();
    check(&c, &exp, "9999");
    assert!(c.values[..120].iter().all(Option::is_none) && c.values[120].is_some(), "9999 前 120 列是空值");
}

#[test]
fn missing_column_is_named() {
    let mut src = FileSource::open(&common::vectors("arrow_small.feather")).unwrap();
    assert_eq!(feather::read_column(&mut src, "1234"), Err(FeatherError::NoColumn("1234".into())));
}

#[test]
fn not_arrow_is_a_format_error() {
    let dir = common::tempdir();
    let p = dir.path().join("x.feather");
    std::fs::write(&p, vec![7u8; 1000]).unwrap();
    let mut src = FileSource::open(&p).unwrap();
    assert!(matches!(feather::read_column(&mut src, "0050"), Err(FeatherError::Format(_))));
}

#[test]
fn reads_over_http_range_and_counts_downloaded_bytes() {
    let file = std::fs::read(common::vectors("arrow_small.feather")).unwrap();
    let server = Server::start();
    let f = file.clone();
    server.on(move |req| (req.path == "/blob").then(|| Resp::ranged(&f, req)));
    let mut src = RangeSource::open(&server.url("/blob")).unwrap();
    assert_eq!(src.size(), file.len() as u64);
    let c = feather::read_column(&mut src, "0050").unwrap();
    check(&c, &expected(), "0050");
    let reqs = server.requests();
    assert!(reqs.iter().all(|r| r.header("Range").is_some()), "每個請求都帶 Range");
    let served: u64 = reqs.iter().map(|r| range_len(r, file.len())).sum();
    assert_eq!(src.fetched(), served, "fetched 等於伺服器實際送出的量");
}

fn range_len(r: &common::Req, n: usize) -> u64 {
    let spec = r.header("Range").unwrap().strip_prefix("bytes=").unwrap();
    match spec.split_once('-').unwrap() {
        ("", s) => s.parse::<u64>().unwrap().min(n as u64),
        (a, b) => b.parse::<u64>().unwrap().min(n as u64 - 1) - a.parse::<u64>().unwrap() + 1,
    }
}

#[test]
fn server_without_range_support_is_refused() {
    let file = std::fs::read(common::vectors("arrow_small.feather")).unwrap();
    let server = Server::start();
    server.put("/blob", Resp::new(200, file));
    assert!(matches!(RangeSource::open(&server.url("/blob")), Err(FeatherError::NoRange(200))), "回 200 整檔要拒絕，不能默默下載整份");
}
