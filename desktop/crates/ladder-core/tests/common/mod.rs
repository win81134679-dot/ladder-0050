//! 127.0.0.1 上的小 HTTP 伺服器：代替 GitHub、FinLab、Firebase，讓測試走真的 WinHTTP。
#![allow(dead_code)]

use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};

#[derive(Debug, Clone)]
pub struct Req {
    pub method: String,
    pub path: String,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl Req {
    pub fn header(&self, k: &str) -> Option<&str> {
        self.headers.iter().find(|(n, _)| n.eq_ignore_ascii_case(k)).map(|(_, v)| v.as_str())
    }
    pub fn json(&self) -> serde_json::Value {
        serde_json::from_slice(&self.body).unwrap()
    }
}

#[derive(Debug, Clone)]
pub struct Resp {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl Resp {
    pub fn new(status: u16, body: impl Into<Vec<u8>>) -> Resp {
        Resp { status, headers: vec![], body: body.into() }
    }
    pub fn json(status: u16, v: serde_json::Value) -> Resp {
        Resp::new(status, serde_json::to_vec(&v).unwrap())
    }
    /// 照 `Range: bytes=a-b`／`bytes=-n` 回 206；沒有 Range 回整份 200。
    pub fn ranged(file: &[u8], req: &Req) -> Resp {
        let Some(r) = req.header("Range").and_then(|r| r.strip_prefix("bytes=")) else { return Resp::new(200, file.to_vec()) };
        let n = file.len();
        let (a, b) = match r.split_once('-').unwrap() {
            ("", suffix) => (n.saturating_sub(suffix.parse::<usize>().unwrap()), n - 1),
            (a, "") => (a.parse().unwrap(), n - 1),
            (a, b) => (a.parse().unwrap(), b.parse::<usize>().unwrap().min(n - 1)),
        };
        Resp { status: 206, headers: vec![("Content-Range".into(), format!("bytes {a}-{b}/{n}"))], body: file[a..=b].to_vec() }
    }
}

type Handler = Box<dyn Fn(&Req) -> Option<Resp> + Send>;

pub struct Server {
    pub base: String,
    routes: Arc<Mutex<HashMap<String, Resp>>>,
    handler: Arc<Mutex<Option<Handler>>>,
    log: Arc<Mutex<Vec<Req>>>,
}

impl Server {
    pub fn start() -> Server {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://127.0.0.1:{}", listener.local_addr().unwrap().port());
        let routes: Arc<Mutex<HashMap<String, Resp>>> = Arc::default();
        let handler: Arc<Mutex<Option<Handler>>> = Arc::default();
        let log: Arc<Mutex<Vec<Req>>> = Arc::default();
        let (r, h, l) = (routes.clone(), handler.clone(), log.clone());
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let Ok(mut s) = stream else { continue };
                let Some(req) = read_request(&mut s) else { continue };
                l.lock().unwrap().push(req.clone());
                let from_handler = h.lock().unwrap().as_ref().and_then(|f| f(&req));
                let resp = from_handler
                    .or_else(|| r.lock().unwrap().get(&req.path).cloned())
                    .unwrap_or_else(|| Resp::new(404, "not found"));
                let mut head = format!("HTTP/1.1 {} X\r\nContent-Length: {}\r\nConnection: close\r\n", resp.status, resp.body.len());
                for (k, v) in &resp.headers {
                    head.push_str(&format!("{k}: {v}\r\n"));
                }
                head.push_str("\r\n");
                let _ = s.write_all(head.as_bytes());
                let _ = s.write_all(&resp.body);
            }
        });
        Server { base, routes, handler, log }
    }

    pub fn url(&self, path: &str) -> String {
        format!("{}{path}", self.base)
    }

    pub fn put(&self, path: &str, resp: Resp) {
        self.routes.lock().unwrap().insert(path.into(), resp);
    }

    pub fn redirect(&self, path: &str, to: &str) {
        self.put(path, Resp { status: 302, headers: vec![("Location".into(), self.url(to))], body: vec![] });
    }

    /// 回 `Some` 的就用它，否則照 [`put`] 的路由。
    pub fn on(&self, f: impl Fn(&Req) -> Option<Resp> + Send + 'static) {
        *self.handler.lock().unwrap() = Some(Box::new(f));
    }

    pub fn requests(&self) -> Vec<Req> {
        self.log.lock().unwrap().clone()
    }
}

fn read_request(s: &mut std::net::TcpStream) -> Option<Req> {
    let mut data = Vec::new();
    let mut buf = [0u8; 4096];
    let head_end = loop {
        if let Some(i) = data.windows(4).position(|w| w == b"\r\n\r\n") {
            break i + 4;
        }
        let n = s.read(&mut buf).ok()?;
        if n == 0 {
            return None;
        }
        data.extend_from_slice(&buf[..n]);
    };
    let head = String::from_utf8_lossy(&data[..head_end]).to_string();
    let mut lines = head.split("\r\n");
    let first = lines.next()?;
    let mut parts = first.split_whitespace();
    let method = parts.next()?.to_string();
    let path = parts.next()?.to_string();
    let headers: Vec<(String, String)> =
        lines.filter_map(|l| l.split_once(':')).map(|(k, v)| (k.trim().to_string(), v.trim().to_string())).collect();
    let len: usize = headers.iter().find(|(k, _)| k.eq_ignore_ascii_case("Content-Length")).and_then(|(_, v)| v.parse().ok()).unwrap_or(0);
    let mut body = data[head_end..].to_vec();
    while body.len() < len {
        let n = s.read(&mut buf).ok()?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&buf[..n]);
    }
    Some(Req { method, path, headers, body })
}

/// `docs\vectors\` 底下的檔。
pub fn vectors(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("..").join("..").join("docs").join("vectors").join(name)
}

/// 測試用的暫存資料夾放在 `target\tmp`，不放系統 Temp。
pub fn tempdir() -> tempfile::TempDir {
    let base = PathBuf::from(env!("CARGO_TARGET_TMPDIR"));
    std::fs::create_dir_all(&base).unwrap();
    tempfile::tempdir_in(base).unwrap()
}
