//! HTTP：Windows 內建的 WinHTTP（系統的 TLS、憑證與 Proxy 設定），不帶第三方網路套件。
//!
//! 只連白名單上的主機、只用 https；轉址自己跟（WinHTTP 的自動轉址關掉），每一跳都再對一次白名單。
//! 唯一例外是 `http://127.0.0.1`：測試用的本機假伺服器。

use windows_sys::Win32::Networking::WinHttp::{
    WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, WINHTTP_ADDREQ_FLAG_ADD, WINHTTP_FLAG_SECURE, WINHTTP_OPTION_REDIRECT_POLICY,
    WINHTTP_OPTION_REDIRECT_POLICY_NEVER, WINHTTP_QUERY_FLAG_NUMBER, WINHTTP_QUERY_RAW_HEADERS_CRLF, WINHTTP_QUERY_STATUS_CODE,
    WinHttpAddRequestHeaders, WinHttpCloseHandle, WinHttpConnect, WinHttpOpen, WinHttpOpenRequest, WinHttpQueryDataAvailable,
    WinHttpQueryHeaders, WinHttpReadData, WinHttpReceiveResponse, WinHttpSendRequest, WinHttpSetOption, WinHttpSetTimeouts,
};

pub const ALLOWED_HOSTS: [&str; 12] = [
    "asia-east2-fdata-299302.cloudfunctions.net",
    "storage.googleapis.com",
    "identitytoolkit.googleapis.com",
    "securetoken.googleapis.com",
    "firestore.googleapis.com",
    // Google 登入：授權碼換 token（授權頁 accounts.google.com 是瀏覽器開的，不經這裡）。
    "oauth2.googleapis.com",
    "api.github.com",
    "github.com",
    "objects.githubusercontent.com",
    // GitHub 2025 起把 release 附件的下載轉到這台（淨機 Sweep 實測過）。
    "release-assets.githubusercontent.com",
    // 盤中現價（quote）：富果與證交所 MIS。
    "api.fugle.tw",
    "mis.twse.com.tw",
];

const MAX_REDIRECTS: usize = 5;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum NetError {
    BadUrl(String),
    /// 不在白名單上的主機或不是 https。
    NotAllowed(String),
    /// 連不上、逾時、TLS 失敗；附 Windows 錯誤碼。
    Connect(u32),
    Status(u32),
    TooLarge(u64),
    TooManyRedirects,
    Cancelled,
    Io(String),
}

impl std::fmt::Display for NetError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            NetError::BadUrl(u) => write!(f, "網址格式不對：{u}"),
            NetError::NotAllowed(h) => write!(f, "不連這台主機：{h}"),
            NetError::Connect(code) => write!(f, "連線失敗（Windows 錯誤 {code}）"),
            NetError::Status(s) => write!(f, "HTTP {s}"),
            NetError::TooLarge(n) => write!(f, "回應超過 {n} bytes"),
            NetError::TooManyRedirects => write!(f, "轉址太多次"),
            NetError::Cancelled => write!(f, "已取消"),
            NetError::Io(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for NetError {}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Url {
    pub https: bool,
    pub host: String,
    pub port: u16,
    /// 含查詢字串，以 `/` 開頭。
    pub path: String,
}

impl Url {
    fn origin(&self) -> String {
        let scheme = if self.https { "https" } else { "http" };
        format!("{scheme}://{}:{}", self.host, self.port)
    }
}

pub fn parse_url(url: &str) -> Result<Url, NetError> {
    let bad = || NetError::BadUrl(url.to_string());
    let (https, rest) = if let Some(r) = url.strip_prefix("https://") {
        (true, r)
    } else if let Some(r) = url.strip_prefix("http://") {
        (false, r)
    } else {
        return Err(bad());
    };
    let (authority, path) = match rest.find(['/', '?']) {
        Some(i) if rest.as_bytes()[i] == b'/' => (&rest[..i], rest[i..].to_string()),
        Some(i) => (&rest[..i], format!("/{}", &rest[i..])),
        None => (rest, "/".to_string()),
    };
    if authority.is_empty() || authority.contains('@') || path.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err(bad());
    }
    let (host, port) = match authority.rsplit_once(':') {
        Some((h, p)) => (h, p.parse::<u16>().map_err(|_| bad())?),
        None => (authority, if https { 443 } else { 80 }),
    };
    if host.is_empty() || !host.chars().all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-') {
        return Err(bad());
    }
    Ok(Url { https, host: host.to_ascii_lowercase(), port, path })
}

pub fn allowed(u: &Url) -> bool {
    if u.https { ALLOWED_HOSTS.contains(&u.host.as_str()) && u.port == 443 } else { u.host == "127.0.0.1" }
}

pub fn allowed_url(url: &str) -> bool {
    parse_url(url).is_ok_and(|u| allowed(&u))
}

#[derive(Debug, Clone)]
pub struct Request {
    pub method: &'static str,
    pub url: String,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
    pub max_bytes: u64,
}

impl Request {
    pub fn new(method: &'static str, url: &str) -> Request {
        Request { method, url: url.to_string(), headers: Vec::new(), body: Vec::new(), max_bytes: 4 * 1024 * 1024 }
    }
    pub fn get(url: &str) -> Request {
        Request::new("GET", url)
    }
    pub fn header(mut self, k: &str, v: &str) -> Request {
        self.headers.push((k.to_string(), v.to_string()));
        self
    }
    pub fn body(mut self, content_type: &str, body: Vec<u8>) -> Request {
        self.headers.push(("Content-Type".into(), content_type.into()));
        self.body = body;
        self
    }
    pub fn max_bytes(mut self, n: u64) -> Request {
        self.max_bytes = n;
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Response {
    pub status: u32,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl Response {
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(name)).map(|(_, v)| v.as_str())
    }

    pub fn ok(self) -> Result<Response, NetError> {
        if (200..300).contains(&self.status) { Ok(self) } else { Err(NetError::Status(self.status)) }
    }
}

/// 送出並把整份回應讀進記憶體（任何狀態碼都回 `Ok`，由呼叫端判斷）。
pub fn send(req: &Request) -> Result<Response, NetError> {
    perform(req, &|| false, None)
}

/// 2xx 的內容一段一段交給 `sink`（回應的 `body` 是空的）；其他狀態碼照 [`send`]。
pub fn send_streaming(
    req: &Request,
    cancel: &dyn Fn() -> bool,
    sink: &mut dyn FnMut(&[u8]) -> Result<(), NetError>,
) -> Result<Response, NetError> {
    perform(req, cancel, Some(sink))
}

#[allow(clippy::type_complexity)]
fn perform(
    req: &Request,
    cancel: &dyn Fn() -> bool,
    mut sink: Option<&mut dyn FnMut(&[u8]) -> Result<(), NetError>>,
) -> Result<Response, NetError> {
    let mut url = parse_url(&req.url)?;
    for _ in 0..=MAX_REDIRECTS {
        if !allowed(&url) {
            return Err(NetError::NotAllowed(url.host.clone()));
        }
        let resp = once(req, &url, cancel, &mut sink)?;
        let redirect = matches!(resp.status, 301 | 302 | 303 | 307 | 308) && matches!(req.method, "GET" | "HEAD");
        if !redirect {
            return Ok(resp);
        }
        let loc = resp.header("Location").ok_or(NetError::Status(resp.status))?;
        url = if loc.starts_with('/') { parse_url(&format!("{}{loc}", url.origin()))? } else { parse_url(loc)? };
    }
    Err(NetError::TooManyRedirects)
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

struct Handle(*mut core::ffi::c_void);

impl Drop for Handle {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe { WinHttpCloseHandle(self.0) };
        }
    }
}

fn last_error() -> NetError {
    NetError::Connect(std::io::Error::last_os_error().raw_os_error().unwrap_or(0) as u32)
}

fn checked(h: *mut core::ffi::c_void) -> Result<Handle, NetError> {
    if h.is_null() { Err(last_error()) } else { Ok(Handle(h)) }
}

#[allow(clippy::type_complexity)]
fn once(
    req: &Request,
    u: &Url,
    cancel: &dyn Fn() -> bool,
    sink: &mut Option<&mut dyn FnMut(&[u8]) -> Result<(), NetError>>,
) -> Result<Response, NetError> {
    let agent = wide(&format!("Ladder0050/{}", env!("CARGO_PKG_VERSION")));
    unsafe {
        let session = checked(WinHttpOpen(agent.as_ptr(), WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, std::ptr::null(), std::ptr::null(), 0))?;
        WinHttpSetTimeouts(session.0, 15_000, 15_000, 30_000, 60_000);
        let host = wide(&u.host);
        let connect = checked(WinHttpConnect(session.0, host.as_ptr(), u.port, 0))?;
        let verb = wide(req.method);
        let path = wide(&u.path);
        let flags = if u.https { WINHTTP_FLAG_SECURE } else { 0 };
        let request =
            checked(WinHttpOpenRequest(connect.0, verb.as_ptr(), path.as_ptr(), std::ptr::null(), std::ptr::null(), std::ptr::null(), flags))?;
        let policy: u32 = WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
        WinHttpSetOption(request.0, WINHTTP_OPTION_REDIRECT_POLICY, (&policy as *const u32).cast(), 4);
        if !req.headers.is_empty() {
            let text: String = req.headers.iter().map(|(k, v)| format!("{k}: {v}\r\n")).collect();
            let headers = wide(&text);
            WinHttpAddRequestHeaders(request.0, headers.as_ptr(), u32::MAX, WINHTTP_ADDREQ_FLAG_ADD);
        }
        let (body_ptr, body_len) =
            if req.body.is_empty() { (std::ptr::null(), 0u32) } else { (req.body.as_ptr().cast(), req.body.len() as u32) };
        if WinHttpSendRequest(request.0, std::ptr::null(), 0, body_ptr, body_len, body_len, 0) == 0 {
            return Err(last_error());
        }
        if WinHttpReceiveResponse(request.0, std::ptr::null_mut()) == 0 {
            return Err(last_error());
        }
        let mut status = 0u32;
        let mut len = 4u32;
        if WinHttpQueryHeaders(
            request.0,
            WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
            std::ptr::null(),
            (&mut status as *mut u32).cast(),
            &mut len,
            std::ptr::null_mut(),
        ) == 0
        {
            return Err(last_error());
        }
        let headers = raw_headers(request.0);
        let stream = (200..300).contains(&status);
        let mut body = Vec::new();
        let mut total = 0u64;
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            if cancel() {
                return Err(NetError::Cancelled);
            }
            let mut avail = 0u32;
            if WinHttpQueryDataAvailable(request.0, &mut avail) == 0 {
                return Err(last_error());
            }
            if avail == 0 {
                break;
            }
            let want = (avail as usize).min(buf.len());
            let mut read = 0u32;
            if WinHttpReadData(request.0, buf.as_mut_ptr().cast(), want as u32, &mut read) == 0 {
                return Err(last_error());
            }
            if read == 0 {
                break;
            }
            total += read as u64;
            if total > req.max_bytes {
                return Err(NetError::TooLarge(req.max_bytes));
            }
            match (sink.as_mut(), stream) {
                (Some(s), true) => s(&buf[..read as usize])?,
                _ => body.extend_from_slice(&buf[..read as usize]),
            }
        }
        Ok(Response { status, headers, body })
    }
}

unsafe fn raw_headers(request: *mut core::ffi::c_void) -> Vec<(String, String)> {
    let mut len = 0u32;
    unsafe {
        WinHttpQueryHeaders(request, WINHTTP_QUERY_RAW_HEADERS_CRLF, std::ptr::null(), std::ptr::null_mut(), &mut len, std::ptr::null_mut());
    }
    if len == 0 {
        return Vec::new();
    }
    let mut buf = vec![0u16; len as usize / 2 + 1];
    let ok = unsafe {
        WinHttpQueryHeaders(request, WINHTTP_QUERY_RAW_HEADERS_CRLF, std::ptr::null(), buf.as_mut_ptr().cast(), &mut len, std::ptr::null_mut())
    };
    if ok == 0 {
        return Vec::new();
    }
    let text = String::from_utf16_lossy(&buf[..len as usize / 2]);
    text.split("\r\n").skip(1).filter_map(|l| l.split_once(':')).map(|(k, v)| (k.trim().to_string(), v.trim().to_string())).collect()
}

/// `application/x-www-form-urlencoded` 與查詢字串用的百分比編碼（UTF-8）。
pub fn urlencode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

pub fn form(pairs: &[(&str, &str)]) -> Vec<u8> {
    pairs.iter().map(|(k, v)| format!("{}={}", urlencode(k), urlencode(v))).collect::<Vec<_>>().join("&").into_bytes()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn urls() {
        let u = parse_url("https://api.github.com/repos/a/b/releases/latest").unwrap();
        assert_eq!((u.https, u.host.as_str(), u.port, u.path.as_str()), (true, "api.github.com", 443, "/repos/a/b/releases/latest"));
        let u = parse_url("http://127.0.0.1:8123/x?y=1").unwrap();
        assert_eq!((u.https, u.port, u.path.as_str()), (false, 8123, "/x?y=1"));
        assert_eq!(parse_url("https://example.com").unwrap().path, "/");
        assert_eq!(parse_url("https://example.com?a=1").unwrap().path, "/?a=1");
        for bad in ["ftp://x/y", "file:///C:/x", "https://user@host/x", "https://ho st/x", "https://:80/x", "https://h:99999/", "https://h/a b"] {
            assert!(parse_url(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn only_listed_hosts_over_https() {
        for ok in [
            "https://storage.googleapis.com/finlab_tw_stock_item/x?X-Goog-Signature=1",
            "https://asia-east2-fdata-299302.cloudfunctions.net/auth_generate_data_url",
            "https://firestore.googleapis.com/v1/projects/p/databases/(default)/documents/users/u/state",
            "https://oauth2.googleapis.com/token",
            "http://127.0.0.1:5000/api",
            "https://api.fugle.tw/marketdata/v1.0/stock/intraday/quote/0050",
            "https://mis.twse.com.tw/stock/api/getStockInfo.jsp?ex_ch=tse_0050.tw&json=1",
        ] {
            assert!(allowed_url(ok), "{ok}");
        }
        for bad in [
            "http://storage.googleapis.com/x",
            "https://evil.example/x",
            "https://storage.googleapis.com.evil.example/x",
            "https://storage.googleapis.com:8443/x",
            "http://localhost/x",
            "http://192.168.1.1/x",
        ] {
            assert!(!allowed_url(bad), "{bad}");
        }
    }

    #[test]
    fn form_encoding() {
        assert_eq!(urlencode("price#收盤價.feather"), "price%23%E6%94%B6%E7%9B%A4%E5%83%B9.feather");
        assert_eq!(String::from_utf8(form(&[("a", "b c"), ("k", "x&y=z")])).unwrap(), "a=b%20c&k=x%26y%3Dz");
    }
}
