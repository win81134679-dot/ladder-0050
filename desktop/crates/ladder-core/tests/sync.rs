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
use ladder_core::sync::{self, Decision, Endpoints, FirebaseConfig, Session, SyncError};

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

/// 存一份文件的假 Firestore；只認 `Bearer id-u1`。
fn firestore() -> Server {
    let s = Server::start();
    let doc: Arc<Mutex<Option<serde_json::Value>>> = Arc::default();
    s.on(move |req| {
        let path = "/fs/projects/ladder-test/databases/(default)/documents/users/u1/state";
        if !req.path.starts_with(path) {
            return None;
        }
        if req.header("Authorization") != Some("Bearer id-u1") {
            return Some(Resp::json(403, serde_json::json!({"error": {"code": 403, "message": "Missing or insufficient permissions."}})));
        }
        let mut d = doc.lock().unwrap();
        match req.method.as_str() {
            "PATCH" => {
                assert_eq!(&req.path[path.len()..], "?updateMask.fieldPaths=payload&updateMask.fieldPaths=updatedAt");
                let fields = req.json()["fields"].clone();
                *d = Some(fields.clone());
                Some(Resp::json(200, serde_json::json!({"name": "x", "fields": fields})))
            }
            "GET" => Some(match d.as_ref() {
                Some(fields) => Resp::json(200, serde_json::json!({"name": "x", "fields": fields, "updateTime": "2026-11-30T01:00:00.123456Z"})),
                None => Resp::json(404, serde_json::json!({"error": {"code": 404, "message": "not found", "status": "NOT_FOUND"}})),
            }),
            _ => None,
        }
    });
    s
}

fn session(id: &str) -> Session {
    Session { id_token: id.into(), refresh_token: "rt".into(), local_id: "u1".into(), expires_at: 0 }
}

#[test]
fn push_then_pull_round_trips_the_whole_backup() {
    let s = firestore();
    let ep = endpoints(&s);
    assert_eq!(sync::pull(&ep, &cfg(), &session("id-u1")).unwrap(), None, "雲端還沒有文件");
    let mut p = BackupPayload::default();
    p.exported_at = "2026-11-30T09:00:00+08:00".into();
    p.opening.shares = 721.0;
    p.settings.finlab_token = "tok".into();
    let at = Utc.with_ymd_and_hms(2026, 11, 30, 1, 0, 0).unwrap() + chrono::Duration::milliseconds(250);
    sync::push(&ep, &cfg(), &session("id-u1"), &p, at).unwrap();
    let stored = &s.requests().iter().rev().find(|r| r.method == "PATCH").unwrap().json()["fields"];
    assert_eq!(stored["updatedAt"]["timestampValue"], "2026-11-30T01:00:00.250Z");
    let text = stored["payload"]["stringValue"].as_str().unwrap();
    assert!(text.contains("\"exportedAt\""), "整份備份 JSON 當一個字串存");
    assert!(!text.contains("\"rt\""), "refreshToken 不進 Firestore");
    let remote = sync::pull(&ep, &cfg(), &session("id-u1")).unwrap().unwrap();
    assert_eq!(remote.payload, p);
    assert_eq!(remote.updated_at, at);
}

#[test]
fn firestore_refusal_carries_status_and_message() {
    let s = firestore();
    let err = sync::pull(&endpoints(&s), &cfg(), &session("expired")).unwrap_err();
    assert_eq!(err, SyncError::Firestore(403, "Missing or insufficient permissions.".into()));
    let err = sync::push(&endpoints(&s), &cfg(), &session("expired"), &BackupPayload::default(), Utc::now()).unwrap_err();
    assert!(matches!(err, SyncError::Firestore(403, _)));
}

#[test]
fn newer_side_wins() {
    let t = |h| Some(Utc.with_ymd_and_hms(2026, 11, 30, h, 0, 0).unwrap());
    assert_eq!(sync::decide(t(1), None), Decision::Upload);
    assert_eq!(sync::decide(None, t(1)), Decision::Download);
    assert_eq!(sync::decide(t(1), t(2)), Decision::Download);
    assert_eq!(sync::decide(t(2), t(1)), Decision::Upload);
    assert_eq!(sync::decide(t(2), t(2)), Decision::Same);
    let mut p = BackupPayload::default();
    p.exported_at = "2026-11-30T09:00:00+08:00".into();
    assert_eq!(sync::local_updated(&p), t(1), "台北 9 點＝UTC 1 點");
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
