//! Firebase 同步對本機假伺服器：Google 登入（假瀏覽器打 127.0.0.1 回傳）、signInWithIdp、換 token 與失效、
//! 寫讀 Firestore 文件、錯誤，加上 DPAPI 存 refreshToken。

mod common;

use std::io::{Read, Write};
use std::net::TcpStream;
use std::sync::{Arc, Mutex};

use chrono::{TimeZone, Utc};
use common::{Resp, Server};
use ladder_core::model::BackupPayload;
use ladder_core::oauth::{self, GoogleClient, OAuthError};
use ladder_core::sync::{self, Endpoints, FirebaseConfig, Plan, Precondition, Round, Session, SyncError};

fn cfg() -> FirebaseConfig {
    FirebaseConfig { project_id: "ladder-test".into(), api_key: "KEY123".into() }
}

fn client() -> GoogleClient {
    GoogleClient { client_id: "cid.apps.googleusercontent.com".into(), client_secret: "sec".into() }
}

fn endpoints(s: &Server) -> Endpoints {
    Endpoints {
        identity: s.url("/id"),
        securetoken: s.url("/st"),
        firestore: s.url("/fs"),
        google_auth: "https://accounts.google.com/o/oauth2/v2/auth".into(),
        google_token: s.url("/google/token"),
    }
}

fn idp_ok(uid: &str) -> Resp {
    Resp::json(
        200,
        serde_json::json!({"federatedId": "https://accounts.google.com/1", "providerId": "google.com", "localId": uid, "email": "me@gmail.com",
            "idToken": format!("id-{uid}"), "refreshToken": "rt-1", "expiresIn": "3600", "oauthAccessToken": "ya29.x"}),
    )
}

fn auth_err(code: &str) -> Resp {
    Resp::json(400, serde_json::json!({"error": {"code": 400, "message": code, "errors": [{"message": code}]}}))
}

fn query(url: &str) -> Vec<(String, String)> {
    let q = url.split_once('?').unwrap().1;
    q.split('&').map(|p| p.split_once('=').unwrap()).map(|(k, v)| (k.to_string(), v.to_string())).collect()
}

fn get<'a>(pairs: &'a [(String, String)], k: &str) -> &'a str {
    &pairs.iter().find(|(n, _)| n == k).unwrap_or_else(|| panic!("少了 {k}")).1
}

/// 假瀏覽器：照授權網址的 redirect_uri 先打一次 favicon，再打 `?<回傳>&state=<原樣>`；回傳收到的頁面。
type Pages = Arc<Mutex<Vec<String>>>;

fn browser(callback: &'static str) -> (impl Fn(&str) -> Result<(), OAuthError>, Pages) {
    let pages: Pages = Arc::default();
    let out = pages.clone();
    let open = move |url: &str| {
        let q = query(url);
        let port = get(&q, "redirect_uri").rsplit("%3A").next().unwrap().to_string();
        let state = get(&q, "state").to_string();
        let pages = out.clone();
        std::thread::spawn(move || {
            for path in ["/favicon.ico".to_string(), format!("/?{callback}&state={state}&scope=email%20openid")] {
                let mut s = TcpStream::connect(format!("127.0.0.1:{port}")).unwrap();
                s.write_all(format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").as_bytes()).unwrap();
                let mut page = String::new();
                let _ = s.read_to_string(&mut page);
                pages.lock().unwrap().push(page);
            }
        });
        Ok(())
    };
    (open, pages)
}

fn wait_pages(pages: &Pages, n: usize) -> Vec<String> {
    for _ in 0..200 {
        if pages.lock().unwrap().len() >= n {
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
    pages.lock().unwrap().clone()
}

#[test]
fn google_sign_in_runs_pkce_through_the_loopback_and_ends_with_a_firebase_session() {
    let s = Server::start();
    s.put("/google/token", Resp::json(200, serde_json::json!({"access_token": "ya29.access/1", "id_token": "eyJ.a.b", "expires_in": 3599, "token_type": "Bearer"})));
    s.put("/id/accounts:signInWithIdp?key=KEY123", idp_ok("u1"));
    let (open, pages) = browser("code=4%2F0AbC");
    let signed = sync::google_sign_in(&endpoints(&s), &cfg(), &client(), &|| false, &open).unwrap();
    assert_eq!((signed.session.local_id.as_str(), signed.session.refresh_token.as_str(), signed.email.as_str()), ("u1", "rt-1", "me@gmail.com"));

    let pages = wait_pages(&pages, 2);
    assert!(pages[0].starts_with("HTTP/1.1 404"), "favicon 不算登入的回傳");
    assert!(pages[1].starts_with("HTTP/1.1 200") && pages[1].contains("登入完成，可以關掉這個分頁"), "{}", pages[1]);

    let reqs = s.requests();
    let token = reqs.iter().find(|r| r.path == "/google/token").unwrap();
    let form: Vec<(String, String)> = query(&format!("?{}", String::from_utf8(token.body.clone()).unwrap()));
    assert_eq!(get(&form, "code"), "4%2F0AbC", "授權碼原樣（解碼後再編碼）送去換 token");
    assert_eq!((get(&form, "grant_type"), get(&form, "client_id"), get(&form, "client_secret")), ("authorization_code", "cid.apps.googleusercontent.com", "sec"));
    assert!(get(&form, "redirect_uri").starts_with("http%3A%2F%2F127.0.0.1%3A"), "只用 127.0.0.1");
    let verifier = get(&form, "code_verifier");
    assert_eq!(verifier.len(), 43);

    let idp = reqs.iter().find(|r| r.path.starts_with("/id/accounts:signInWithIdp")).unwrap();
    assert_eq!(
        idp.json(),
        serde_json::json!({"postBody": "access_token=ya29.access%2F1&providerId=google.com", "requestUri": "http://localhost", "returnIdpCredential": true, "returnSecureToken": true})
    );
    assert_eq!(reqs.len(), 2, "只打 token 與 signInWithIdp 兩個");
}

#[test]
fn the_authorization_url_commits_to_the_verifier_that_is_later_exchanged() {
    let s = Server::start();
    let seen_url: Arc<Mutex<String>> = Arc::default();
    s.put("/google/token", Resp::json(200, serde_json::json!({"access_token": "a"})));
    s.put("/id/accounts:signInWithIdp?key=KEY123", idp_ok("u1"));
    let (inner, _pages) = browser("code=c");
    let keep = seen_url.clone();
    let open = move |url: &str| {
        *keep.lock().unwrap() = url.to_string();
        inner(url)
    };
    sync::google_sign_in(&endpoints(&s), &cfg(), &client(), &|| false, &open).unwrap();
    let url = seen_url.lock().unwrap().clone();
    let q = query(&url);
    assert!(url.starts_with("https://accounts.google.com/o/oauth2/v2/auth?"));
    assert_eq!((get(&q, "response_type"), get(&q, "code_challenge_method"), get(&q, "scope")), ("code", "S256", "openid%20email%20profile"));
    let body = String::from_utf8(s.requests().iter().find(|r| r.path == "/google/token").unwrap().body.clone()).unwrap();
    let verifier = get(&query(&format!("?{body}")), "code_verifier").to_string();
    assert_eq!(get(&q, "code_challenge"), oauth::Pkce::from_verifier(&verifier).challenge);
}

#[test]
fn declining_in_the_browser_stops_before_any_token_request() {
    let s = Server::start();
    let (open, pages) = browser("error=access_denied");
    let err = sync::google_sign_in(&endpoints(&s), &cfg(), &client(), &|| false, &open).unwrap_err();
    assert_eq!(err, SyncError::Google(OAuthError::Denied));
    assert!(wait_pages(&pages, 2)[1].contains("登入沒有完成"));
    assert!(s.requests().is_empty());
}

#[test]
fn cancelling_while_waiting_for_the_browser_gives_up_without_network() {
    let s = Server::start();
    let err = sync::google_sign_in(&endpoints(&s), &cfg(), &client(), &|| true, &|_: &str| Ok(())).unwrap_err();
    assert_eq!(err, SyncError::Google(OAuthError::Cancelled));
    assert!(s.requests().is_empty());
}

#[test]
fn firebase_refusing_the_google_credential_reports_its_code() {
    let s = Server::start();
    s.put("/id/accounts:signInWithIdp?key=KEY123", auth_err("OPERATION_NOT_ALLOWED"));
    assert_eq!(sync::sign_in_with_idp(&endpoints(&s), &cfg(), "ya29").unwrap_err(), SyncError::Auth("OPERATION_NOT_ALLOWED".into()));
}

fn securetoken_ok(rt: &str) -> Resp {
    Resp::json(200, serde_json::json!({"expires_in": "3600", "token_type": "Bearer", "refresh_token": rt, "id_token": "id-2", "user_id": "u1", "project_id": "1"}))
}

#[test]
fn refresh_token_exchange_uses_form_and_snake_case() {
    let s = Server::start();
    s.put("/st/token?key=KEY123", securetoken_ok("rt-2"));
    let session = sync::refresh(&endpoints(&s), &cfg(), "rt-1").unwrap();
    assert_eq!((session.id_token.as_str(), session.refresh_token.as_str(), session.local_id.as_str()), ("id-2", "rt-2", "u1"));
    let req = &s.requests()[0];
    assert_eq!(String::from_utf8(req.body.clone()).unwrap(), "grant_type=refresh_token&refresh_token=rt-1");
    assert_eq!(req.header("Content-Type"), Some("application/x-www-form-urlencoded"));
}

#[test]
fn a_dead_refresh_token_means_signed_out_other_errors_do_not() {
    for code in ["TOKEN_EXPIRED", "USER_DISABLED", "USER_NOT_FOUND", "INVALID_REFRESH_TOKEN"] {
        let s = Server::start();
        s.put("/st/token?key=KEY123", auth_err(code));
        assert_eq!(sync::refresh(&endpoints(&s), &cfg(), "rt").unwrap_err(), SyncError::SignedOut(code.into()));
    }
    let s = Server::start();
    s.put("/st/token?key=KEY123", auth_err("PROJECT_NUMBER_MISMATCH"));
    assert_eq!(sync::refresh(&endpoints(&s), &cfg(), "rt").unwrap_err(), SyncError::Auth("PROJECT_NUMBER_MISMATCH".into()));
}

#[test]
fn resume_uses_the_stored_token_keeps_a_rotated_one_and_forgets_a_dead_one() {
    let dir = common::tempdir();
    let file = dir.path().join("firebase-session.bin");
    let s = Server::start();
    assert_eq!(sync::resume(&endpoints(&s), &cfg(), &file).unwrap_err(), SyncError::NotSignedIn);
    assert!(s.requests().is_empty(), "沒登入過不連網");

    sync::secret::save_refresh_token(&file, "rt-1").unwrap();
    s.put("/st/token?key=KEY123", securetoken_ok("rt-2"));
    assert_eq!(sync::resume(&endpoints(&s), &cfg(), &file).unwrap().local_id, "u1");
    assert_eq!(sync::secret::load_refresh_token(&file).unwrap().as_deref(), Some("rt-2"), "Firebase 換了新的就存新的");

    s.put("/st/token?key=KEY123", auth_err("TOKEN_EXPIRED"));
    assert_eq!(sync::resume(&endpoints(&s), &cfg(), &file).unwrap_err(), SyncError::SignedOut("TOKEN_EXPIRED".into()));
    assert!(!file.exists(), "失效的 refreshToken 清掉");
}

#[test]
fn a_network_failure_keeps_the_stored_token() {
    let dir = common::tempdir();
    let file = dir.path().join("firebase-session.bin");
    sync::secret::save_refresh_token(&file, "rt-1").unwrap();
    let s = Server::start();
    s.put("/st/token?key=KEY123", Resp::json(503, serde_json::json!({"error": {"code": 503, "message": "UNAVAILABLE"}})));
    assert_eq!(sync::resume(&endpoints(&s), &cfg(), &file).unwrap_err(), SyncError::Auth("UNAVAILABLE".into()));
    assert!(file.exists(), "暫時的錯誤不算登出");
}

const DOC_PATH: &str = "users/u1/ladder/state";
const DOCS_ROOT: &str = "/fs/projects/ladder-test/databases/(default)/documents/";

struct Doc {
    fields: serde_json::Value,
    version: u32,
}

fn stamp(version: u32) -> String {
    format!("2026-11-30T01:00:00.{version:06}Z")
}

fn pct_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            out.push(u8::from_str_radix(&s[i + 1..i + 3], 16).unwrap());
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    String::from_utf8(out).unwrap()
}

fn fs_error(code: u16, status: &str) -> Resp {
    Resp::json(code, serde_json::json!({"error": {"code": code, "message": status, "status": status}}))
}

/// 照真的 Firestore 規則的假伺服器：奇數段路徑是集合（GET 回 200 `{}`、寫入 400）、文件有 createTime／updateTime、
/// PATCH 認 currentDocument.exists／updateTime（不符回 400 FAILED_PRECONDITION／409 ALREADY_EXISTS）、回應是整份文件；
/// 而且每一次寫入都必須帶前提條件。只認 `Bearer id-u1`。
struct Fs {
    server: Server,
    doc: Arc<Mutex<Option<Doc>>>,
    /// 接下來 N 次 PATCH 之前，先有「別台」寫一次（模擬同時改）。
    race: Arc<Mutex<u32>>,
    /// 前提條件一律不符（模擬雲端一直被改）。
    always_conflict: Arc<Mutex<bool>>,
}

impl Fs {
    fn new() -> Fs {
        let server = Server::start();
        let doc: Arc<Mutex<Option<Doc>>> = Arc::default();
        let race: Arc<Mutex<u32>> = Arc::default();
        let always_conflict: Arc<Mutex<bool>> = Arc::default();
        let (d, r, a) = (doc.clone(), race.clone(), always_conflict.clone());
        server.on(move |req| {
            let (path, query) = req.path.split_once('?').unwrap_or((req.path.as_str(), ""));
            let rel = path.strip_prefix(DOCS_ROOT)?;
            if req.header("Authorization") != Some("Bearer id-u1") {
                return Some(Resp::json(403, serde_json::json!({"error": {"code": 403, "message": "Missing or insufficient permissions."}})));
            }
            let is_collection = rel.split('/').count() % 2 == 1;
            let mut d = d.lock().unwrap();
            match req.method.as_str() {
                "GET" if is_collection => Some(Resp::json(200, serde_json::json!({}))),
                "GET" if rel != DOC_PATH => Some(fs_error(404, "NOT_FOUND")),
                "GET" => Some(match d.as_ref() {
                    Some(doc) => Resp::json(
                        200,
                        serde_json::json!({"name": rel, "fields": doc.fields, "createTime": stamp(1), "updateTime": stamp(doc.version)}),
                    ),
                    None => fs_error(404, "NOT_FOUND"),
                }),
                "PATCH" if is_collection => Some(fs_error(400, "INVALID_ARGUMENT")),
                "PATCH" => {
                    let q: Vec<(String, String)> = query.split('&').filter_map(|p| p.split_once('=')).map(|(k, v)| (k.to_string(), pct_decode(v))).collect();
                    let get = |k: &str| q.iter().find(|(n, _)| n == k).map(|(_, v)| v.clone());
                    assert!(get("currentDocument.exists").is_some() || get("currentDocument.updateTime").is_some(), "每次上傳都要帶前提條件：{query}");
                    {
                        let mut left = r.lock().unwrap();
                        if *left > 0 {
                            *left -= 1;
                            let version = d.as_ref().map(|x| x.version + 1).unwrap_or(1);
                            let fields = serde_json::json!({"payload": {"stringValue": "{\"version\":1}"}, "updatedAt": {"timestampValue": "2026-11-30T00:00:00Z"}});
                            *d = Some(Doc { fields, version });
                        }
                    }
                    if *a.lock().unwrap() {
                        return Some(fs_error(400, "FAILED_PRECONDITION"));
                    }
                    if get("currentDocument.exists").as_deref() == Some("false") && d.is_some() {
                        return Some(fs_error(409, "ALREADY_EXISTS"));
                    }
                    if let Some(want) = get("currentDocument.updateTime")
                        && d.as_ref().map(|x| stamp(x.version)) != Some(want)
                    {
                        return Some(fs_error(400, "FAILED_PRECONDITION"));
                    }
                    assert_eq!(get("updateMask.fieldPaths").as_deref(), Some("payload"));
                    let fields = req.json()["fields"].clone();
                    let version = d.as_ref().map(|x| x.version + 1).unwrap_or(1);
                    *d = Some(Doc { fields: fields.clone(), version });
                    Some(Resp::json(200, serde_json::json!({"name": rel, "fields": fields, "createTime": stamp(1), "updateTime": stamp(version)})))
                }
                _ => None,
            }
        });
        Fs { server, doc, race, always_conflict }
    }

    fn ep(&self) -> Endpoints {
        endpoints(&self.server)
    }

    /// 別台寫了這份備份（略過前提條件）。回新的 updateTime。
    fn write_from_elsewhere(&self, p: &BackupPayload) -> String {
        let text = String::from_utf8(ladder_core::backup::to_json(p)).unwrap();
        let mut d = self.doc.lock().unwrap();
        let version = d.as_ref().map(|x| x.version + 1).unwrap_or(1);
        *d = Some(Doc { fields: serde_json::json!({"payload": {"stringValue": text}, "updatedAt": {"timestampValue": "2026-11-30T00:00:00Z"}}), version });
        stamp(version)
    }

    fn stored_text(&self) -> Option<String> {
        self.doc.lock().unwrap().as_ref().map(|d| d.fields["payload"]["stringValue"].as_str().unwrap().to_string())
    }

    fn calls(&self, method: &str) -> Vec<common::Req> {
        self.server.requests().into_iter().filter(|r| r.method == method).collect()
    }
}

fn session(id: &str) -> Session {
    Session { id_token: id.into(), refresh_token: "rt".into(), local_id: "u1".into(), expires_at: 0 }
}

fn payload(shares: f64) -> BackupPayload {
    let mut p = BackupPayload::default();
    p.exported_at = "2026-11-30T09:00:00+08:00".into();
    p.opening.shares = shares;
    p
}

fn now() -> chrono::DateTime<Utc> {
    Utc.with_ymd_and_hms(2026, 11, 30, 1, 0, 0).unwrap() + chrono::Duration::milliseconds(250)
}

fn run(fs: &Fs, local: &BackupPayload, base: Option<&str>, dirty: bool) -> Result<Round, SyncError> {
    sync::round(&fs.ep(), &cfg(), &session("id-u1"), local, base, dirty, now())
}

#[test]
fn push_then_pull_round_trips_the_whole_backup_with_preconditions() {
    let fs = Fs::new();
    let ep = fs.ep();
    assert_eq!(sync::pull(&ep, &cfg(), &session("id-u1")).unwrap(), None, "雲端還沒有文件（真的文件路徑 GET 是 404）");
    let mut p = payload(721.0);
    p.settings.finlab_token = "tok".into();
    let t1 = sync::push(&ep, &cfg(), &session("id-u1"), &p, now(), &Precondition::Absent).unwrap();
    assert_eq!(t1, stamp(1), "回應是文件，帶新的 updateTime");
    let patch = &fs.calls("PATCH")[0];
    assert!(patch.path.contains("currentDocument.exists=false"), "{}", patch.path);
    let stored = &patch.json()["fields"];
    assert_eq!(stored["updatedAt"]["timestampValue"], "2026-11-30T01:00:00.250Z");
    let text = stored["payload"]["stringValue"].as_str().unwrap();
    assert!(text.contains("\"exportedAt\""), "整份備份 JSON 當一個字串存");
    assert!(!text.contains("\"rt\""), "refreshToken 不進 Firestore");
    let remote = sync::pull(&ep, &cfg(), &session("id-u1")).unwrap().unwrap();
    assert_eq!((remote.payload, remote.update_time.as_str()), (p.clone(), t1.as_str()));
    let t2 = sync::push(&ep, &cfg(), &session("id-u1"), &p, now(), &Precondition::UpdateTime(t1.clone())).unwrap();
    assert_ne!(t1, t2);
    assert!(fs.calls("PATCH")[1].path.contains("currentDocument.updateTime=2026-11-30T01%3A00%3A00.000001Z"), "updateTime 要編碼進網址");
}

#[test]
fn a_stale_precondition_is_reported_not_overwritten() {
    let fs = Fs::new();
    let ep = fs.ep();
    let t1 = fs.write_from_elsewhere(&payload(1.0));
    let err = sync::push(&ep, &cfg(), &session("id-u1"), &payload(2.0), now(), &Precondition::Absent).unwrap_err();
    assert_eq!(err, SyncError::Precondition, "文件已存在卻說要新建：409");
    fs.write_from_elsewhere(&payload(3.0));
    let err = sync::push(&ep, &cfg(), &session("id-u1"), &payload(2.0), now(), &Precondition::UpdateTime(t1)).unwrap_err();
    assert_eq!(err, SyncError::Precondition, "版本不符：400 FAILED_PRECONDITION");
    assert!(fs.stored_text().unwrap().contains("\"shares\": 3.0"), "別台的內容沒被蓋掉");
}

#[test]
fn firestore_refusal_carries_status_and_message() {
    let fs = Fs::new();
    let err = sync::pull(&fs.ep(), &cfg(), &session("expired")).unwrap_err();
    assert_eq!(err, SyncError::Firestore(403, "Missing or insufficient permissions.".into()));
    let err = sync::push(&fs.ep(), &cfg(), &session("expired"), &BackupPayload::default(), Utc::now(), &Precondition::Absent).unwrap_err();
    assert!(matches!(err, SyncError::Firestore(403, _)));
}

#[test]
fn the_fake_enforces_even_segment_paths_like_real_firestore() {
    let fs = Fs::new();
    let url = |rel: &str| format!("{}{}{rel}", fs.server.base, DOCS_ROOT);
    let auth = |r: ladder_core::net::Request| r.header("Authorization", "Bearer id-u1");
    let get = ladder_core::net::send(&auth(ladder_core::net::Request::get(&url("users/u1/state")))).unwrap();
    assert_eq!((get.status, get.body.as_slice()), (200, &b"{}"[..]), "奇數段是集合：200 空");
    let patch = ladder_core::net::send(
        &auth(ladder_core::net::Request::new("PATCH", &format!("{}?currentDocument.exists=false", url("users/u1/state")))).body("application/json", b"{}".to_vec()),
    )
    .unwrap();
    assert_eq!(patch.status, 400);
}

#[test]
fn decision_table_every_row() {
    use Plan::*;
    // (雲端 updateTime, syncBase, dirty) → 做什麼
    let cases = [
        (None, None, false, Upload),
        (None, None, true, Upload),
        (None, Some("a"), false, Upload),
        (None, Some("a"), true, Upload),
        (Some("a"), Some("a"), false, Nothing),
        (Some("a"), Some("a"), true, Upload),
        (Some("b"), Some("a"), false, Apply),
        (Some("b"), Some("a"), true, Conflict),
        (Some("a"), None, false, Apply),
        (Some("a"), None, true, Conflict),
    ];
    for (remote, base, dirty, want) in cases {
        assert_eq!(sync::plan(remote, base, dirty), want, "雲端 {remote:?}／base {base:?}／dirty {dirty}");
    }
}

#[test]
fn round_with_no_cloud_document_uploads_it_new() {
    let fs = Fs::new();
    let got = run(&fs, &payload(5.0), None, false).unwrap();
    assert_eq!(got, Round::Uploaded { base: stamp(1) });
    assert!(fs.calls("PATCH")[0].path.contains("currentDocument.exists=false"));
    assert!(fs.stored_text().unwrap().contains("\"shares\": 5.0"));
}

#[test]
fn round_same_version_and_clean_does_nothing() {
    let fs = Fs::new();
    let t = fs.write_from_elsewhere(&payload(1.0));
    assert_eq!(run(&fs, &payload(9.0), Some(&t), false).unwrap(), Round::Nothing { base: t });
    assert!(fs.calls("PATCH").is_empty(), "什麼都不做就不寫");
}

#[test]
fn round_same_version_and_dirty_uploads_against_the_version_it_read() {
    let fs = Fs::new();
    let t = fs.write_from_elsewhere(&payload(1.0));
    let got = run(&fs, &payload(9.0), Some(&t), true).unwrap();
    assert_eq!(got, Round::Uploaded { base: stamp(2) });
    assert!(fs.calls("PATCH")[0].path.contains("currentDocument.updateTime=2026-11-30T01%3A00%3A00.000001Z"));
    assert!(fs.stored_text().unwrap().contains("\"shares\": 9.0"));
}

#[test]
fn round_cloud_changed_and_local_clean_applies_the_cloud_copy() {
    for base in [Some("old"), None] {
        let fs = Fs::new();
        let t = fs.write_from_elsewhere(&payload(7.0));
        match run(&fs, &payload(9.0), base, false).unwrap() {
            Round::Applied(r) => assert_eq!((r.payload.opening.shares, r.update_time), (7.0, t)),
            other => panic!("{other:?}"),
        }
        assert!(fs.calls("PATCH").is_empty(), "套用雲端不寫雲端");
    }
}

#[test]
fn round_both_changed_is_left_for_the_user_and_nothing_is_written() {
    for base in [Some("old"), None] {
        let fs = Fs::new();
        let t = fs.write_from_elsewhere(&payload(7.0));
        match run(&fs, &payload(9.0), base, true).unwrap() {
            Round::Conflict(r) => assert_eq!((r.payload.opening.shares, r.update_time), (7.0, t)),
            other => panic!("{other:?}"),
        }
        assert!(fs.calls("PATCH").is_empty());
        assert!(fs.stored_text().unwrap().contains("\"shares\": 7.0"), "雲端沒被蓋掉");
    }
}

#[test]
fn a_precondition_failure_reruns_the_round_and_never_overwrites_the_other_device() {
    let fs = Fs::new();
    let t = fs.write_from_elsewhere(&payload(1.0));
    *fs.race.lock().unwrap() = 1;
    match run(&fs, &payload(9.0), Some(&t), true).unwrap() {
        Round::Conflict(r) => assert_ne!(r.update_time, t, "重跑讀到別台剛寫的版本，變成兩邊都改過"),
        other => panic!("{other:?}"),
    }
    assert_eq!((fs.calls("GET").len(), fs.calls("PATCH").len()), (2, 1), "先 GET、上傳被擋、整輪重跑再 GET");
    assert!(!fs.stored_text().unwrap().contains("\"shares\": 9.0"));

    let fs = Fs::new();
    *fs.race.lock().unwrap() = 1;
    let got = run(&fs, &payload(9.0), None, false).unwrap();
    assert!(matches!(got, Round::Applied(_)), "新建被別台搶先：重跑後套用別台那份，{got:?}");
}

#[test]
fn rerun_gives_up_after_three_rounds() {
    let fs = Fs::new();
    let t = fs.write_from_elsewhere(&payload(1.0));
    *fs.always_conflict.lock().unwrap() = true;
    assert_eq!(run(&fs, &payload(9.0), Some(&t), true).unwrap_err(), SyncError::Contended);
    assert_eq!((fs.calls("GET").len(), fs.calls("PATCH").len()), (sync::MAX_ATTEMPTS, sync::MAX_ATTEMPTS));
    assert_eq!(sync::MAX_ATTEMPTS, 3);
}

#[test]
fn what_goes_to_the_cloud_always_carries_the_api_keys_even_when_the_backup_file_would_not() {
    let fs = Fs::new();
    let mut local = payload(5.0);
    local.settings.finlab_token = "FAKE-FINLAB-TOKEN".into();
    local.settings.fugle_api_key = "FAKE-FUGLE-KEY".into();
    local.settings.include_token_in_backup = false;
    assert!(ladder_core::backup::for_export(&local, "x").settings.finlab_token.is_empty(), "匯出檔照開關拿掉 token");
    run(&fs, &local, None, true).unwrap();
    let cloud = ladder_core::backup::parse(fs.stored_text().unwrap().as_bytes()).unwrap();
    assert_eq!((cloud.settings.finlab_token.as_str(), cloud.settings.fugle_api_key.as_str()), ("FAKE-FINLAB-TOKEN", "FAKE-FUGLE-KEY"));
    assert!(!fs.stored_text().unwrap().contains("refresh"), "refreshToken 不上傳");
}

#[test]
fn applying_the_cloud_copy_keeps_local_keys_when_the_cloud_ones_are_empty_and_takes_non_empty_ones() {
    let mut local = payload(1.0);
    local.settings.finlab_token = "FAKE-LOCAL-FINLAB".into();
    local.settings.fugle_api_key = "FAKE-LOCAL-FUGLE".into();
    local.settings.firebase_email = "me@gmail.com".into();
    let mut cloud = payload(2.0);
    cloud.settings.firebase_email = "other@gmail.com".into();
    let merged = sync::keep_local_secrets(cloud.clone(), &local);
    assert_eq!(
        (merged.settings.finlab_token.as_str(), merged.settings.fugle_api_key.as_str(), merged.settings.firebase_email.as_str(), merged.opening.shares),
        ("FAKE-LOCAL-FINLAB", "FAKE-LOCAL-FUGLE", "me@gmail.com", 2.0),
        "雲端金鑰空的：保留這台的"
    );
    cloud.settings.finlab_token = "FAKE-CLOUD-FINLAB".into();
    cloud.settings.fugle_api_key = "FAKE-CLOUD-FUGLE".into();
    let merged = sync::keep_local_secrets(cloud, &local);
    assert_eq!((merged.settings.finlab_token.as_str(), merged.settings.fugle_api_key.as_str()), ("FAKE-CLOUD-FINLAB", "FAKE-CLOUD-FUGLE"), "雲端有金鑰就用雲端的");
}

#[test]
fn sync_state_derives_the_first_dirty_from_whether_the_machine_has_data() {
    let fresh = BackupPayload::default();
    let mut used = BackupPayload::default();
    used.trades.push(ladder_core::model::Trade {
        id: "t".into(),
        date: chrono::NaiveDate::from_ymd_opt(2026, 11, 21).unwrap(),
        side: ladder_core::model::Side::Buy,
        shares: 1.0,
        price: 1.0,
        fee: None,
        tax: None,
        kind: ladder_core::model::TradeKind::Manual,
        signal_date: None,
        signal_close: 0.0,
        note: String::new(),
    });
    let mut deposit_only = BackupPayload::default();
    deposit_only.cash_moves.push(ladder_core::model::CashMove { date: chrono::NaiveDate::from_ymd_opt(2026, 11, 25).unwrap(), amount: 1.0, note: String::new() });
    let mut opened = BackupPayload::default();
    opened.opening.cash = 10.0;
    let s = sync::SyncState::default();
    assert!(!s.is_dirty(&fresh), "新機器（連設定都沒碰）不算改過");
    for p in [&used, &deposit_only, &opened] {
        assert!(s.is_dirty(p), "已經用過、後來才登入的機器算改過");
    }
    let known = sync::SyncState { dirty: Some(false), ..Default::default() };
    assert!(!known.is_dirty(&used), "記過的值優先");
}

#[test]
fn sync_state_persists_and_a_finished_round_clears_dirty_and_keeps_the_base() {
    let dir = common::tempdir();
    let path = dir.path().join("sync-state.json");
    assert_eq!(sync::SyncState::load(&path), sync::SyncState::default());
    let mut s = sync::SyncState::default();
    s.mark_dirty();
    s.synced("v1".into(), now(), sync::Dir::ToCloud);
    s.save(&path).unwrap();
    let back = sync::SyncState::load(&path);
    assert_eq!((back.base.as_deref(), back.dirty, back.last_dir), (Some("v1"), Some(false), Some(sync::Dir::ToCloud)));
    let mut again = back;
    again.synced(String::new(), now(), sync::Dir::NoChange);
    assert_eq!(again.base.as_deref(), Some("v1"), "沒有新版本資訊就沿用舊的");
    std::fs::write(&path, b"garbage").unwrap();
    assert_eq!(sync::SyncState::load(&path), sync::SyncState::default());
}

#[test]
fn settings_without_project_fall_back_to_the_bundled_firebase_json() {
    let mut st = ladder_core::model::AppSettings::default();
    assert_eq!(FirebaseConfig::resolve(&st, None), None);
    let bundled: sync::BundledFirebase =
        serde_json::from_str(r#"{"projectId":"p","apiKey":"k","desktopClientId":" cid ","desktopClientSecret":"sec"}"#).unwrap();
    let c = FirebaseConfig::resolve(&st, Some(&bundled)).unwrap();
    assert_eq!((c.project_id.as_str(), c.api_key.as_str()), ("p", "k"));
    assert_eq!(bundled.google_client(), Some(GoogleClient { client_id: "cid".into(), client_secret: "sec".into() }));
    assert!(!format!("{bundled:?}").contains("sec"), "Debug 不印密鑰");
    st.firebase_project_id = "mine".into();
    st.firebase_api_key = "mykey".into();
    assert_eq!(FirebaseConfig::resolve(&st, Some(&bundled)).unwrap().project_id, "mine", "使用者填的優先");
}

#[test]
fn an_old_firebase_json_without_the_desktop_client_has_no_google_sign_in() {
    let old: sync::BundledFirebase = serde_json::from_str(r#"{"projectId":"p","apiKey":"k"}"#).unwrap();
    assert_eq!(old.google_client(), None);
    assert!(FirebaseConfig::resolve(&ladder_core::model::AppSettings::default(), Some(&old)).is_some(), "專案設定照用");
}

#[test]
fn refresh_token_is_stored_encrypted_reads_back_and_can_be_forgotten() {
    let dir = common::tempdir();
    let path = dir.path().join("firebase-session.bin");
    assert_eq!(sync::secret::load_refresh_token(&path).unwrap(), None);
    sync::secret::save_refresh_token(&path, "AMf-refresh-123").unwrap();
    let raw = std::fs::read(&path).unwrap();
    assert!(!raw.windows(11).any(|w| w == b"refresh-123"), "檔案裡不能看得到明文");
    assert_eq!(sync::secret::load_refresh_token(&path).unwrap().as_deref(), Some("AMf-refresh-123"));
    let mut tampered = raw.clone();
    let mid = tampered.len() / 2;
    tampered[mid] ^= 0xff;
    std::fs::write(&path, tampered).unwrap();
    assert!(matches!(sync::secret::load_refresh_token(&path), Err(SyncError::Secret(_))));
    sync::secret::forget(&path).unwrap();
    assert!(!path.exists());
    sync::secret::forget(&path).unwrap();
}

#[test]
fn the_old_password_file_and_password_fields_are_dropped() {
    let dir = common::tempdir();
    let legacy = dir.path().join(sync::secret::LEGACY_PASSWORD_FILE);
    std::fs::write(&legacy, b"old cipher").unwrap();
    sync::secret::drop_legacy_password(dir.path()).unwrap();
    assert!(!legacy.exists());
    let old = br#"{"version":1,"settings":{"firebaseEmail":"me@gmail.com","firebasePassword":"pw","firebaseSync":true}}"#;
    let p = ladder_core::backup::parse(old).unwrap();
    assert_eq!(p.settings.firebase_email, "me@gmail.com");
    let written = String::from_utf8(ladder_core::backup::to_json(&p)).unwrap();
    assert!(!written.contains("Password") && !written.contains("\"pw\""), "{written}");
}
