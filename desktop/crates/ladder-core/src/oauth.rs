//! Google 登入（OAuth 2.0 installed app：loopback 回傳＋PKCE S256）。規格在 `docs\同步與更新.md`〈Firebase 同步〉第 1 步。
//! 純函式（PKCE、授權網址、回傳請求、token 回應）在上半；下半是薄殼：127.0.0.1 監聽、開瀏覽器、換 token。
//! 拿到的 Google token 只用來換 Firebase 的 session，不存。

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::time::{Duration, Instant};

use crate::crypto;
use crate::net::{self, NetError, Request};

pub const AUTH_ENDPOINT: &str = "https://accounts.google.com/o/oauth2/v2/auth";
pub const TOKEN_ENDPOINT: &str = "https://oauth2.googleapis.com/token";
pub const SCOPE: &str = "openid email profile";
/// 瀏覽器那邊多久沒回來就放棄。
pub const WAIT: Duration = Duration::from_secs(5 * 60);

/// 桌面版 OAuth 用戶端（Google 主控台的「電腦版應用程式」）。密鑰照 Google 的說法不算機密，但不印出來。
#[derive(Clone, PartialEq, Eq)]
pub struct GoogleClient {
    pub client_id: String,
    pub client_secret: String,
}

impl std::fmt::Debug for GoogleClient {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "GoogleClient({})", self.client_id)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum OAuthError {
    /// 使用者在 Google 的畫面按了取消（`error=access_denied`）。
    Denied,
    /// 回來的 `state` 跟送出去的不同：不是這次登入的回傳。
    StateMismatch,
    /// Google 回傳的其他 `error=`。
    Google(String),
    TimedOut,
    Cancelled,
    /// 換 token 被拒（`invalid_grant`、`invalid_client`…）。
    Token(u32, String),
    BadResponse(String),
    Network(NetError),
    /// 開不了監聽、開不了瀏覽器、亂數失敗。
    Local(String),
}

impl std::fmt::Display for OAuthError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            OAuthError::Denied => write!(f, "在 Google 的畫面取消了登入"),
            OAuthError::StateMismatch => write!(f, "回傳的驗證碼對不上，不是這次的登入"),
            OAuthError::Google(e) => write!(f, "Google 回傳錯誤：{e}"),
            OAuthError::TimedOut => write!(f, "5 分鐘內沒有在瀏覽器完成登入"),
            OAuthError::Cancelled => write!(f, "已取消登入"),
            OAuthError::Token(s, e) => write!(f, "Google 不給 token（HTTP {s}）：{e}"),
            OAuthError::BadResponse(m) => write!(f, "Google 回的資料看不懂：{m}"),
            OAuthError::Network(e) => write!(f, "連 Google 失敗：{e}"),
            OAuthError::Local(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for OAuthError {}

/// RFC 7636：verifier 是 43～128 個 unreserved 字元，challenge＝base64url(SHA-256(verifier))。
#[derive(Clone, PartialEq, Eq)]
pub struct Pkce {
    pub verifier: String,
    pub challenge: String,
}

impl Pkce {
    pub fn from_verifier(verifier: &str) -> Pkce {
        Pkce { verifier: verifier.to_string(), challenge: crypto::base64url(&crypto::sha256(verifier.as_bytes())) }
    }

    /// 32 bytes 亂數 → 43 字元的 verifier（跟 RFC 7636 附錄 B 同一種做法）。
    pub fn generate() -> Result<Pkce, OAuthError> {
        Ok(Pkce::from_verifier(&crypto::base64url(&crypto::random_bytes(32).map_err(OAuthError::Local)?)))
    }
}

pub fn new_state() -> Result<String, OAuthError> {
    Ok(crypto::base64url(&crypto::random_bytes(16).map_err(OAuthError::Local)?))
}

/// 瀏覽器要開的授權網址。
pub fn auth_url(endpoint: &str, client_id: &str, redirect_uri: &str, challenge: &str, state: &str) -> String {
    let q = String::from_utf8(net::form(&[
        ("client_id", client_id),
        ("redirect_uri", redirect_uri),
        ("response_type", "code"),
        ("scope", SCOPE),
        ("code_challenge", challenge),
        ("code_challenge_method", "S256"),
        ("state", state),
        ("prompt", "select_account"),
    ]))
    .expect("百分比編碼過的是 ASCII");
    format!("{endpoint}?{q}")
}

/// 瀏覽器打回 127.0.0.1 的那一個請求帶了什麼。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Callback {
    Code { code: String, state: String },
    Error { error: String, state: Option<String> },
    /// 不是登入的回傳（`/favicon.ico`、空連線、看不懂的請求）。
    Other,
}

fn percent_decode(s: &str) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'%' => {
                out.push(u8::from_str_radix(s.get(i + 1..i + 3)?, 16).ok()?);
                i += 3;
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            c => {
                out.push(c);
                i += 1;
            }
        }
    }
    String::from_utf8(out).ok()
}

/// `GET /?state=…&code=…&scope=… HTTP/1.1` → [`Callback`]。只認根路徑。
pub fn parse_request_line(line: &str) -> Callback {
    let mut parts = line.split_whitespace();
    let (Some("GET"), Some(target)) = (parts.next(), parts.next()) else { return Callback::Other };
    let (path, query) = target.split_once('?').unwrap_or((target, ""));
    if path != "/" {
        return Callback::Other;
    }
    let mut code = None;
    let mut state = None;
    let mut error = None;
    for pair in query.split('&') {
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        let Some(v) = percent_decode(v) else { return Callback::Other };
        match k {
            "code" => code = Some(v),
            "state" => state = Some(v),
            "error" => error = Some(v),
            _ => {}
        }
    }
    match (error, code, state) {
        (Some(error), _, state) => Callback::Error { error, state },
        (None, Some(code), Some(state)) => Callback::Code { code, state },
        _ => Callback::Other,
    }
}

/// 對過 `state` 才收；收下的是授權碼。`Other` 不該走到這裡。
pub fn accept(cb: &Callback, expected_state: &str) -> Result<String, OAuthError> {
    match cb {
        Callback::Code { state, .. } | Callback::Error { state: Some(state), .. } if state != expected_state => Err(OAuthError::StateMismatch),
        Callback::Error { error, .. } if error == "access_denied" => Err(OAuthError::Denied),
        Callback::Error { error, .. } => Err(OAuthError::Google(error.clone())),
        Callback::Code { code, .. } => Ok(code.clone()),
        Callback::Other => Err(OAuthError::BadResponse("不是登入的回傳".into())),
    }
}

/// 換 token 的 form body。
pub fn token_form(client: &GoogleClient, code: &str, redirect_uri: &str, verifier: &str) -> Vec<u8> {
    let mut pairs = vec![("code", code), ("client_id", client.client_id.as_str())];
    if !client.client_secret.is_empty() {
        pairs.push(("client_secret", client.client_secret.as_str()));
    }
    pairs.extend([("redirect_uri", redirect_uri), ("grant_type", "authorization_code"), ("code_verifier", verifier)]);
    net::form(&pairs)
}

/// Google 給的 token；只活到換成 Firebase session 為止。
#[derive(Clone, PartialEq, Eq)]
pub struct GoogleTokens {
    pub access_token: String,
    pub id_token: Option<String>,
}

impl std::fmt::Debug for GoogleTokens {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "GoogleTokens(…)")
    }
}

pub fn parse_token_response(status: u32, body: &[u8]) -> Result<GoogleTokens, OAuthError> {
    let v: Option<serde_json::Value> = serde_json::from_slice(body).ok();
    if status != 200 {
        let e = v.as_ref().and_then(|v| v.get("error")).and_then(|e| e.as_str()).map(String::from);
        return Err(OAuthError::Token(status, e.unwrap_or_else(|| String::from_utf8_lossy(body).chars().take(200).collect())));
    }
    let v = v.ok_or_else(|| OAuthError::BadResponse("不是 JSON".into()))?;
    let s = |k: &str| v.get(k).and_then(|x| x.as_str()).filter(|x| !x.is_empty()).map(String::from);
    Ok(GoogleTokens { access_token: s("access_token").ok_or_else(|| OAuthError::BadResponse("少了 access_token".into()))?, id_token: s("id_token") })
}

pub fn exchange_code(token_url: &str, client: &GoogleClient, code: &str, redirect_uri: &str, verifier: &str) -> Result<GoogleTokens, OAuthError> {
    let req = Request::new("POST", token_url).body("application/x-www-form-urlencoded", token_form(client, code, redirect_uri, verifier));
    let resp = net::send(&req).map_err(OAuthError::Network)?;
    parse_token_response(resp.status, &resp.body)
}

/// 只綁 127.0.0.1、埠由系統給；收到一次登入的回傳就關。
pub struct Loopback {
    listener: TcpListener,
    port: u16,
}

const PAGE_OK: &str = "登入完成，可以關掉這個分頁。";

impl Loopback {
    pub fn bind() -> Result<Loopback, OAuthError> {
        let local = |e: std::io::Error| OAuthError::Local(format!("開不了本機的登入回傳埠：{e}"));
        let listener = TcpListener::bind(("127.0.0.1", 0)).map_err(local)?;
        let port = listener.local_addr().map_err(local)?.port();
        listener.set_nonblocking(true).map_err(local)?;
        Ok(Loopback { listener, port })
    }

    pub fn redirect_uri(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }

    /// 等到登入的回傳（回一頁中文給瀏覽器）就結束並關掉監聽；`/favicon.ico` 之類的請求回 404、繼續等。
    pub fn wait(self, expected_state: &str, timeout: Duration, cancel: &dyn Fn() -> bool) -> Result<String, OAuthError> {
        let deadline = Instant::now() + timeout;
        loop {
            if cancel() {
                return Err(OAuthError::Cancelled);
            }
            if Instant::now() >= deadline {
                return Err(OAuthError::TimedOut);
            }
            match self.listener.accept() {
                Ok((stream, _)) => {
                    if let Some(r) = serve(stream, expected_state) {
                        return r;
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => std::thread::sleep(Duration::from_millis(100)),
                Err(e) => return Err(OAuthError::Local(format!("登入回傳埠出錯：{e}"))),
            }
        }
    }
}

/// 一條連線：是登入的回傳就回 `Some(結果)`。
fn serve(mut s: TcpStream, expected_state: &str) -> Option<Result<String, OAuthError>> {
    let _ = s.set_nonblocking(false);
    let _ = s.set_read_timeout(Some(Duration::from_secs(3)));
    let mut head = Vec::new();
    let mut buf = [0u8; 2048];
    while !head.windows(2).any(|w| w == b"\r\n") && head.len() < 8192 {
        match s.read(&mut buf) {
            Ok(0) | Err(_) => break,
            Ok(n) => head.extend_from_slice(&buf[..n]),
        }
    }
    let text = String::from_utf8_lossy(&head);
    let cb = parse_request_line(text.lines().next().unwrap_or(""));
    if cb == Callback::Other {
        let _ = s.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        return None;
    }
    let r = accept(&cb, expected_state);
    let message = match &r {
        Ok(_) => PAGE_OK.to_string(),
        Err(e) => format!("登入沒有完成：{e}。回到 0050 加減碼再按一次「用 Google 登入」。"),
    };
    let html = format!(
        "<!doctype html><html lang=\"zh-Hant\"><head><meta charset=\"utf-8\"><title>0050 加減碼</title></head>\
<body style=\"font-family:sans-serif;margin:3em;font-size:1.25em\"><p>{message}</p></body></html>"
    );
    let resp = format!("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{html}", html.len());
    let _ = s.write_all(resp.as_bytes());
    let _ = s.flush();
    Some(r)
}

/// 用系統預設瀏覽器開網址。
pub fn open_in_browser(url: &str) -> Result<(), OAuthError> {
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
    if !url.starts_with("https://") {
        return Err(OAuthError::Local("只開 https 網址".into()));
    }
    let wide = |s: &str| s.encode_utf16().chain(std::iter::once(0)).collect::<Vec<u16>>();
    let (verb, file) = (wide("open"), wide(url));
    let r = unsafe { ShellExecuteW(std::ptr::null_mut(), verb.as_ptr(), file.as_ptr(), std::ptr::null(), std::ptr::null(), SW_SHOWNORMAL) };
    if r as isize > 32 { Ok(()) } else { Err(OAuthError::Local(format!("開不了瀏覽器（ShellExecute {}）", r as isize))) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pkce_s256_matches_rfc7636_appendix_b() {
        let octets: [u8; 32] =
            [116, 24, 223, 180, 151, 153, 224, 37, 79, 250, 96, 125, 216, 173, 187, 186, 22, 212, 37, 77, 105, 214, 191, 240, 91, 88, 5, 88, 83, 132, 141, 121];
        let verifier = crypto::base64url(&octets);
        assert_eq!(verifier, "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk");
        assert_eq!(Pkce::from_verifier(&verifier).challenge, "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
    }

    #[test]
    fn generated_verifier_is_43_unreserved_chars_and_fresh_each_time() {
        let a = Pkce::generate().unwrap();
        assert_eq!(a.verifier.len(), 43);
        assert!(a.verifier.bytes().all(|c| c.is_ascii_alphanumeric() || b"-._~".contains(&c)));
        assert_eq!(a.challenge, Pkce::from_verifier(&a.verifier).challenge);
        assert_ne!(a.verifier, Pkce::generate().unwrap().verifier);
        assert_ne!(new_state().unwrap(), new_state().unwrap());
    }

    #[test]
    fn auth_url_carries_every_parameter_encoded() {
        let url = auth_url(AUTH_ENDPOINT, "123-abc.apps.googleusercontent.com", "http://127.0.0.1:5123", "CHAL", "st/1");
        let (base, q) = url.split_once('?').unwrap();
        assert_eq!(base, "https://accounts.google.com/o/oauth2/v2/auth");
        let pairs: Vec<&str> = q.split('&').collect();
        assert_eq!(
            pairs,
            [
                "client_id=123-abc.apps.googleusercontent.com",
                "redirect_uri=http%3A%2F%2F127.0.0.1%3A5123",
                "response_type=code",
                "scope=openid%20email%20profile",
                "code_challenge=CHAL",
                "code_challenge_method=S256",
                "state=st%2F1",
                "prompt=select_account",
            ]
        );
    }

    #[test]
    fn callback_request_lines() {
        assert_eq!(
            parse_request_line("GET /?state=abc&code=4%2F0AbCd-xyz&scope=email%20openid HTTP/1.1"),
            Callback::Code { code: "4/0AbCd-xyz".into(), state: "abc".into() }
        );
        assert_eq!(parse_request_line("GET /?error=access_denied&state=abc HTTP/1.1"), Callback::Error { error: "access_denied".into(), state: Some("abc".into()) });
        for other in ["GET /favicon.ico HTTP/1.1", "GET / HTTP/1.1", "POST /?code=x&state=y HTTP/1.1", "GET /?code=x HTTP/1.1", "GET /?code=%ZZ&state=y HTTP/1.1", ""] {
            assert_eq!(parse_request_line(other), Callback::Other, "{other}");
        }
    }

    #[test]
    fn accept_checks_state_before_anything_else() {
        let code = Callback::Code { code: "c".into(), state: "s".into() };
        assert_eq!(accept(&code, "s"), Ok("c".into()));
        assert_eq!(accept(&code, "other"), Err(OAuthError::StateMismatch));
        let denied = Callback::Error { error: "access_denied".into(), state: Some("s".into()) };
        assert_eq!(accept(&denied, "s"), Err(OAuthError::Denied));
        assert_eq!(accept(&denied, "x"), Err(OAuthError::StateMismatch));
        let other = Callback::Error { error: "server_error".into(), state: None };
        assert_eq!(accept(&other, "s"), Err(OAuthError::Google("server_error".into())));
    }

    #[test]
    fn token_form_and_responses() {
        let client = GoogleClient { client_id: "cid".into(), client_secret: "sec".into() };
        assert_eq!(
            String::from_utf8(token_form(&client, "4/0A", "http://127.0.0.1:5123", "ver")).unwrap(),
            "code=4%2F0A&client_id=cid&client_secret=sec&redirect_uri=http%3A%2F%2F127.0.0.1%3A5123&grant_type=authorization_code&code_verifier=ver"
        );
        let ok = br#"{"access_token":"ya29.x","expires_in":3599,"id_token":"eyJ.a.b","scope":"openid","token_type":"Bearer"}"#;
        let t = parse_token_response(200, ok).unwrap();
        assert_eq!((t.access_token.as_str(), t.id_token.as_deref()), ("ya29.x", Some("eyJ.a.b")));
        assert_eq!(
            parse_token_response(400, br#"{"error":"invalid_grant","error_description":"Bad Request"}"#),
            Err(OAuthError::Token(400, "invalid_grant".into()))
        );
        assert!(matches!(parse_token_response(200, br#"{"id_token":"x"}"#), Err(OAuthError::BadResponse(_))));
    }
}
