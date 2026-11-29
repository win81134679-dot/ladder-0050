//! 盤中現價：有富果金鑰就問富果，沒有金鑰或富果失敗（含 429 限流）就退到證交所 MIS（不用金鑰）。
//! 只拿來顯示「現在價、距加碼／減碼價」與尾盤預警；正式訊號一律用 FinLab 的收盤。
//! 呼叫端負責節流（開程式、手動按、尾盤兩個時間點各問一次），這裡不輪詢。

use chrono::{DateTime, FixedOffset, NaiveDate, NaiveTime, TimeZone};

use crate::net::{self, NetError, Request};

/// 富果 `GET {fugle}/{代號}`，header `X-API-KEY`；證交所 `GET {twse}?ex_ch=tse_{代號}.tw&json=1`。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Endpoints {
    pub fugle: String,
    pub twse: String,
}

impl Default for Endpoints {
    fn default() -> Endpoints {
        Endpoints {
            fugle: "https://api.fugle.tw/marketdata/v1.0/stock/intraday/quote".into(),
            twse: "https://mis.twse.com.tw/stock/api/getStockInfo.jsp".into(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Source {
    Fugle,
    Twse,
}

impl Source {
    pub fn label(self) -> &'static str {
        match self {
            Source::Fugle => "富果",
            Source::Twse => "證交所",
        }
    }
}

/// 價格是哪一種：成交價；證交所這一刻沒有成交時的最佳委買價；連委買都沒有時的昨收。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PriceKind {
    Trade,
    Bid,
    PrevClose,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Quote {
    pub price: f64,
    pub kind: PriceKind,
    pub source: Source,
    /// 台北時間。
    pub date: NaiveDate,
    pub time: NaiveTime,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum QuoteError {
    Network(NetError),
    /// 富果 429。
    RateLimited,
    /// 富果 401／403：金鑰不對。
    BadKey,
    Status(u32),
    BadResponse(String),
}

impl std::fmt::Display for QuoteError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            QuoteError::Network(e) => write!(f, "連線失敗：{e}"),
            QuoteError::RateLimited => write!(f, "富果暫時限流"),
            QuoteError::BadKey => write!(f, "富果金鑰不對"),
            QuoteError::Status(s) => write!(f, "HTTP {s}"),
            QuoteError::BadResponse(m) => write!(f, "回的資料看不懂：{m}"),
        }
    }
}

impl std::error::Error for QuoteError {}

impl From<NetError> for QuoteError {
    fn from(e: NetError) -> Self {
        QuoteError::Network(e)
    }
}

fn taipei() -> FixedOffset {
    FixedOffset::east_opt(8 * 3600).expect("+08:00 是合法時區")
}

fn bad(m: &str) -> QuoteError {
    QuoteError::BadResponse(m.into())
}

/// 富果回應：`lastTrade.price`（不含試撮）優先，沒有就用 `lastPrice`；時間是微秒 epoch。
pub fn parse_fugle(body: &[u8]) -> Result<Quote, QuoteError> {
    let v: serde_json::Value = serde_json::from_slice(body).map_err(|e| QuoteError::BadResponse(e.to_string()))?;
    let num = |p: &str| v.pointer(p).and_then(|x| x.as_f64()).filter(|x| *x > 0.0);
    let (price, micros) = match (num("/lastTrade/price"), v.pointer("/lastTrade/time").and_then(|x| x.as_i64())) {
        (Some(p), Some(t)) => (p, t),
        _ => (num("/lastPrice").ok_or_else(|| bad("沒有成交價"))?, v.get("lastUpdated").and_then(|x| x.as_i64()).ok_or_else(|| bad("沒有時間"))?),
    };
    let at: DateTime<FixedOffset> = taipei().timestamp_micros(micros).single().ok_or_else(|| bad("時間不對"))?;
    Ok(Quote { price, kind: PriceKind::Trade, source: Source::Fugle, date: at.date_naive(), time: at.time() })
}

/// 證交所 MIS：`msgArray[0].z` 是最近成交價，這一刻沒成交時是 `-`，改用委買第一檔 `b`（`95.1_95.05_…_`），再沒有就用昨收 `y`。
pub fn parse_twse(body: &[u8]) -> Result<Quote, QuoteError> {
    let v: serde_json::Value = serde_json::from_slice(body).map_err(|e| QuoteError::BadResponse(e.to_string()))?;
    let m = v.pointer("/msgArray/0").ok_or_else(|| bad("msgArray 是空的"))?;
    let field = |k: &str| m.get(k).and_then(|x| x.as_str()).unwrap_or("");
    let positive = |s: &str| s.parse::<f64>().ok().filter(|x| *x > 0.0);
    let (price, kind) = if let Some(p) = positive(field("z")) {
        (p, PriceKind::Trade)
    } else if let Some(p) = field("b").split('_').next().and_then(positive) {
        (p, PriceKind::Bid)
    } else {
        (positive(field("y")).ok_or_else(|| bad("沒有成交價、委買價或昨收"))?, PriceKind::PrevClose)
    };
    let date = NaiveDate::parse_from_str(field("d"), "%Y%m%d").map_err(|_| bad("日期不對"))?;
    let time = NaiveTime::parse_from_str(field("t"), "%H:%M:%S").map_err(|_| bad("時間不對"))?;
    Ok(Quote { price, kind, source: Source::Twse, date, time })
}

fn fugle(ep: &Endpoints, key: &str, symbol: &str) -> Result<Quote, QuoteError> {
    let url = format!("{}/{}", ep.fugle, net::urlencode(symbol));
    let resp = net::send(&Request::get(&url).header("X-API-KEY", key).max_bytes(256 * 1024))?;
    match resp.status {
        200 => parse_fugle(&resp.body),
        429 => Err(QuoteError::RateLimited),
        401 | 403 => Err(QuoteError::BadKey),
        s => Err(QuoteError::Status(s)),
    }
}

fn twse(ep: &Endpoints, symbol: &str) -> Result<Quote, QuoteError> {
    let url = format!("{}?ex_ch=tse_{}.tw&json=1", ep.twse, net::urlencode(symbol));
    let resp = net::send(&Request::get(&url).max_bytes(256 * 1024))?;
    if resp.status != 200 {
        return Err(QuoteError::Status(resp.status));
    }
    parse_twse(&resp.body)
}

/// 富果金鑰空白就只問證交所。富果失敗不管原因都退到證交所；兩邊都失敗時回證交所的錯。
pub fn fetch(ep: &Endpoints, fugle_key: &str, symbol: &str) -> Result<Quote, QuoteError> {
    let key = fugle_key.trim();
    if !key.is_empty()
        && let Ok(q) = fugle(ep, key, symbol)
    {
        return Ok(q);
    }
    twse(ep, symbol)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn t(s: &str) -> NaiveTime {
        NaiveTime::parse_from_str(s, "%H:%M:%S").unwrap()
    }

    #[test]
    fn fugle_prefers_the_last_real_trade_and_converts_to_taipei_time() {
        let body = br#"{"date":"2026-11-27","symbol":"0050","lastPrice":91.85,"lastUpdated":1795757600000000,
            "lastTrade":{"bid":91.75,"ask":91.8,"price":91.8,"size":3,"time":1795756320000000,"serial":1},
            "lastTrial":{"price":91.85,"time":1795757600000000},"isClose":false}"#;
        let q = parse_fugle(body).unwrap();
        assert_eq!((q.price, q.kind, q.source), (91.8, PriceKind::Trade, Source::Fugle), "試撮價不算");
        assert_eq!(q.date, NaiveDate::from_ymd_opt(2026, 11, 27).unwrap());
        assert_eq!(q.time, t("13:12:00"));
    }

    #[test]
    fn fugle_without_a_trade_falls_back_to_last_price() {
        let q = parse_fugle(br#"{"lastPrice":92.4,"lastUpdated":1795757600000000}"#).unwrap();
        assert_eq!(q.price, 92.4);
        assert!(parse_fugle(br#"{"referencePrice":92.4}"#).is_err());
    }

    #[test]
    fn twse_uses_trade_then_best_bid_then_previous_close() {
        let mk = |z: &str, b: &str, y: &str| format!(r#"{{"msgArray":[{{"c":"0050","z":"{z}","b":"{b}","y":"{y}","d":"20261127","t":"13:12:05"}}],"rtcode":"0000"}}"#);
        let q = parse_twse(mk("91.80", "91.75_91.70_", "92.40").as_bytes()).unwrap();
        assert_eq!((q.price, q.kind, q.source, q.time), (91.8, PriceKind::Trade, Source::Twse, t("13:12:05")));
        let q = parse_twse(mk("-", "91.75_91.70_", "92.40").as_bytes()).unwrap();
        assert_eq!((q.price, q.kind), (91.75, PriceKind::Bid));
        let q = parse_twse(mk("-", "-", "92.40").as_bytes()).unwrap();
        assert_eq!((q.price, q.kind), (92.4, PriceKind::PrevClose));
        assert!(parse_twse(mk("-", "-", "-").as_bytes()).is_err());
        assert!(parse_twse(br#"{"msgArray":[],"rtcode":"0000"}"#).is_err());
    }
}
