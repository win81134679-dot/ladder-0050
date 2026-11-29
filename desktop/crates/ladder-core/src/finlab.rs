//! FinLab 原始 API：token 換 GCS 簽名網址，再用 Range 只讀 0050 那一欄（不經伺服器、不抓整檔）。
//!
//! 三張表：`etl:adj_close`（訊號與指標用，含息還原）、`price:收盤價`（換成今天的真實價位）、
//! `price:開盤價`（歷史模擬的成交價；換成 ADJ：開盤 × 當天 adj／收盤）。日期取三表交集。
//! token 不印、不 log：[`Token`] 的 Debug 只顯示長度，錯誤訊息裡出現 token 就遮掉。

use std::path::Path;

use chrono::NaiveDate;
use serde::{Deserialize, Serialize};

use crate::backup;
use crate::feather::{self, Column, FeatherError, RangeSource};
use crate::model::Bar;
use crate::net::{self, NetError, Request};

pub const SIGNER: &str = "https://asia-east2-fdata-299302.cloudfunctions.net/auth_generate_data_url";
pub const BUCKET: &str = "finlab_tw_stock_item";
pub const BLOB_ADJ_CLOSE: &str = "etl#adj_close.feather";
pub const BLOB_CLOSE: &str = "price#收盤價.feather";
pub const BLOB_OPEN: &str = "price#開盤價.feather";

/// FinLab API token。原始字串是 64 字元＋方案後綴（`#vip_m`），送出只用前 64 字元。
#[derive(Clone, PartialEq, Eq)]
pub struct Token(String);

impl Token {
    pub fn parse(raw: &str) -> Option<Token> {
        let t: String = raw.trim().chars().take(64).collect();
        (!t.is_empty()).then_some(Token(t))
    }

    fn redact(&self, text: &str) -> String {
        text.replace(&self.0, "<token>")
    }
}

impl std::fmt::Debug for Token {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Token(<{} 字元>)", self.0.len())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FinlabError {
    /// token 錯、過期、方案不夠：只有使用者能處理。
    Unauthorized(String),
    /// 今天的下載額度用完了。
    Quota(String),
    Network(NetError),
    BadResponse(String),
    Feather(FeatherError),
    /// 三張表沒有共同的日期（或沒有這個代號）。
    NoData(String),
}

impl std::fmt::Display for FinlabError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            FinlabError::Unauthorized(m) => write!(f, "FinLab 拒絕這個 token：{m}"),
            FinlabError::Quota(m) => write!(f, "FinLab 今天的下載額度用完了：{m}"),
            FinlabError::Network(e) => write!(f, "連 FinLab 失敗：{e}"),
            FinlabError::BadResponse(m) => write!(f, "FinLab 回的資料看不懂：{m}"),
            FinlabError::Feather(e) => write!(f, "{e}"),
            FinlabError::NoData(m) => write!(f, "沒有資料：{m}"),
        }
    }
}

impl std::error::Error for FinlabError {}

impl From<FeatherError> for FinlabError {
    fn from(e: FeatherError) -> Self {
        FinlabError::Feather(e)
    }
}

/// 簽名網址與 FinLab 回報的額度（欄位 FinLab 沒給就是 `None`）。
#[derive(Debug, Clone, PartialEq)]
pub struct Signed {
    pub url: String,
    pub quota: Option<f64>,
    pub limit_size: Option<f64>,
    pub role: Option<String>,
}

pub fn sign(signer: &str, token: &Token, blob: &str) -> Result<Signed, FinlabError> {
    let body = net::form(&[("bucket_name", BUCKET), ("blob_name", blob), ("api_token", &token.0)]);
    let resp = net::send(&Request::new("POST", signer).body("application/x-www-form-urlencoded", body).max_bytes(256 * 1024))
        .map_err(FinlabError::Network)?;
    let text = token.redact(&String::from_utf8_lossy(&resp.body));
    match resp.status {
        200 => {}
        401 | 403 => return Err(FinlabError::Unauthorized(short(&text))),
        429 => return Err(FinlabError::Quota(short(&text))),
        s => return Err(FinlabError::BadResponse(format!("HTTP {s}：{}", short(&text)))),
    }
    let v: serde_json::Value = serde_json::from_slice(&resp.body).map_err(|_| FinlabError::BadResponse(short(&text)))?;
    let num = |k: &str| v.get(k).and_then(|x| x.as_f64().or_else(|| x.as_str().and_then(|s| s.parse().ok())));
    let Some(url) = v.get("url").and_then(|u| u.as_str()) else {
        let msg = short(&text);
        let lower = msg.to_lowercase();
        return Err(if lower.contains("quota") || lower.contains("limit") { FinlabError::Quota(msg) } else { FinlabError::Unauthorized(msg) });
    };
    Ok(Signed {
        url: url.to_string(),
        quota: num("quota"),
        limit_size: num("limit_size"),
        role: v.get("role").and_then(|r| r.as_str()).map(String::from),
    })
}

fn short(s: &str) -> String {
    s.chars().take(300).collect()
}

/// 一張表的一欄，加上實際下載量。
#[derive(Debug, Clone, PartialEq)]
pub struct Fetched {
    pub column: Column,
    pub fetched: u64,
    pub file_size: u64,
    pub signed: Signed,
}

pub fn fetch_column(signer: &str, token: &Token, blob: &str, symbol: &str) -> Result<Fetched, FinlabError> {
    let signed = sign(signer, token, blob)?;
    let mut src = RangeSource::open(&signed.url)?;
    let column = feather::read_column(&mut src, symbol)?;
    use feather::ByteSource;
    Ok(Fetched { column, fetched: src.fetched(), file_size: src.size(), signed })
}

/// 三表合成 [`Bar`]：日期取三表都有值的交集，照日期排。`open` 換成 ADJ：真實開盤 × adj／真實收盤。
pub fn merge(adj: &Column, close: &Column, open: &Column) -> Vec<Bar> {
    use std::collections::BTreeMap;
    let map = |c: &Column| -> BTreeMap<NaiveDate, f64> {
        c.dates.iter().zip(&c.values).filter_map(|(d, v)| v.filter(|x| *x > 0.0).map(|x| (*d, x))).collect()
    };
    let (a, c, o) = (map(adj), map(close), map(open));
    a.iter()
        .filter_map(|(d, adj)| {
            let raw_close = *c.get(d)?;
            let raw_open = *o.get(d)?;
            Some(Bar { date: *d, open: raw_open * adj / raw_close, close: *adj, raw_close })
        })
        .collect()
}

#[derive(Debug, Clone, PartialEq)]
pub struct MarketReport {
    pub bars: Vec<Bar>,
    /// 三張表各自 (blob, 下載 bytes, 檔案大小)。
    pub tables: Vec<(String, u64, u64)>,
    pub quota: Option<f64>,
    pub limit_size: Option<f64>,
    pub role: Option<String>,
}

pub fn fetch_market(signer: &str, token: &Token, symbol: &str) -> Result<MarketReport, FinlabError> {
    let mut cols = Vec::new();
    let mut tables = Vec::new();
    let mut last_signed = None;
    for blob in [BLOB_ADJ_CLOSE, BLOB_CLOSE, BLOB_OPEN] {
        let f = fetch_column(signer, token, blob, symbol)?;
        tables.push((blob.to_string(), f.fetched, f.file_size));
        last_signed = Some(f.signed);
        cols.push(f.column);
    }
    let bars = merge(&cols[0], &cols[1], &cols[2]);
    if bars.is_empty() {
        return Err(FinlabError::NoData(format!("{symbol} 在三張表沒有共同的交易日")));
    }
    let s = last_signed.unwrap();
    Ok(MarketReport { bars, tables, quota: s.quota, limit_size: s.limit_size, role: s.role })
}

/// 本機行情快取。`bars` 跟 `docs\vectors\bars_0050_adj.json` 同一個鍵，兩種檔都能拿來跑模擬。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MarketCache {
    #[serde(default)]
    pub symbol: String,
    #[serde(default)]
    pub fetched_at: String,
    pub bars: Vec<Bar>,
}

pub fn save_cache(path: &Path, symbol: &str, bars: &[Bar]) -> Result<(), backup::BackupError> {
    let c = MarketCache { symbol: symbol.into(), fetched_at: backup::now_iso(), bars: bars.to_vec() };
    backup::write_atomic(path, &serde_json::to_vec(&c).expect("MarketCache 一定序列化得出來"))
}

pub fn load_bars(path: &Path) -> Result<MarketCache, backup::BackupError> {
    let bytes = std::fs::read(path).map_err(|e| backup::BackupError::Io(format!("{}：{e}", path.display())))?;
    serde_json::from_slice(&bytes).map_err(|e| backup::BackupError::Json(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(s: &str) -> NaiveDate {
        NaiveDate::parse_from_str(s, "%Y-%m-%d").unwrap()
    }

    #[test]
    fn token_is_cut_to_64_and_never_shown() {
        let raw = format!("{}#vip_m", "a".repeat(64));
        let t = Token::parse(&raw).unwrap();
        assert_eq!(t.0.len(), 64);
        assert!(!format!("{t:?}").contains("aaaa"));
        assert_eq!(t.redact(&format!("bad token {}", "a".repeat(64))), "bad token <token>");
        assert!(Token::parse("   ").is_none());
    }

    #[test]
    fn merge_keeps_common_dates_and_scales_open() {
        let col = |pairs: &[(&str, Option<f64>)]| Column {
            names: vec![],
            dates: pairs.iter().map(|p| d(p.0)).collect(),
            values: pairs.iter().map(|p| p.1).collect(),
        };
        let adj = col(&[("2026-11-25", Some(700.0)), ("2026-11-26", Some(720.0)), ("2026-11-27", Some(730.0))]);
        let close = col(&[("2026-11-25", Some(70.0)), ("2026-11-26", None), ("2026-11-27", Some(73.0))]);
        let open = col(&[("2026-11-25", Some(69.0)), ("2026-11-26", Some(71.0)), ("2026-11-27", Some(72.0))]);
        let bars = merge(&adj, &close, &open);
        assert_eq!(bars.len(), 2, "有一張表是空值的那天不算");
        assert_eq!(bars[1].date, d("2026-11-27"));
        assert!((bars[1].open - 720.0).abs() < 1e-9, "開盤 72 × 730／73");
        assert_eq!(bars[1].raw_close, 73.0);
        assert!((bars[1].open * bars[1].real_scale() - 72.0).abs() < 1e-9, "換回真實價是當天開盤");
    }
}
