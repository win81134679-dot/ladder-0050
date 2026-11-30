//! Firebase 同步（REST，不用 SDK）：只用 Google 帳號登入，整份備份 JSON 當一個字串存在
//! `users/<uid>/ladder/state` 的 `payload` 欄，文件的 `updateTime` 加決策表決定一輪同步做什麼。規格在 `docs\同步與更新.md`。
//! 本機只存 Firebase 的 refreshToken（DPAPI 加密，只有同一個 Windows 帳號解得開），不進備份、不進 Firestore。

use std::path::Path;

use chrono::{DateTime, SecondsFormat, Utc};

use crate::backup::{self, BackupError};
use crate::model::BackupPayload;
use crate::net::{self, NetError, Request};
use crate::oauth::{self, GoogleClient, OAuthError};

/// 會連的 Google API 根網址；測試換成本機假伺服器。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Endpoints {
    pub identity: String,
    pub securetoken: String,
    pub firestore: String,
    /// 瀏覽器開的授權頁。
    pub google_auth: String,
    /// 授權碼換 token。
    pub google_token: String,
}

impl Default for Endpoints {
    fn default() -> Endpoints {
        Endpoints {
            identity: "https://identitytoolkit.googleapis.com/v1".into(),
            securetoken: "https://securetoken.googleapis.com/v1".into(),
            firestore: "https://firestore.googleapis.com/v1".into(),
            google_auth: oauth::AUTH_ENDPOINT.into(),
            google_token: oauth::TOKEN_ENDPOINT.into(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FirebaseConfig {
    pub project_id: String,
    pub api_key: String,
}

/// 安裝程式放在 exe 旁邊的 `firebase.json`：`{"projectId","apiKey","desktopClientId","desktopClientSecret"}`，
/// `tools\build-installer.ps1` 從 google-services.json＋oauth.json 產生。
#[derive(Clone, PartialEq, Eq, Default, serde::Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct BundledFirebase {
    pub project_id: String,
    pub api_key: String,
    pub desktop_client_id: String,
    pub desktop_client_secret: String,
}

impl std::fmt::Debug for BundledFirebase {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "BundledFirebase(project={}, google={})", self.project_id, !self.desktop_client_id.is_empty())
    }
}

impl BundledFirebase {
    /// exe 旁邊沒有或看不懂就是 `None`。
    pub fn load_beside_exe() -> Option<BundledFirebase> {
        let path = std::env::current_exe().ok()?.parent()?.join("firebase.json");
        serde_json::from_slice(&std::fs::read(path).ok()?).ok()
    }

    /// 這一版有沒有設定 Google 登入（OAuth 用戶端不給使用者改，只認內建的）。
    pub fn google_client(&self) -> Option<GoogleClient> {
        let id = self.desktop_client_id.trim();
        (!id.is_empty()).then(|| GoogleClient { client_id: id.into(), client_secret: self.desktop_client_secret.trim().into() })
    }
}

impl FirebaseConfig {
    /// 專案 ID 與 API 金鑰使用者沒填就用內建的；兩個都有值才算設定好。
    pub fn resolve(s: &crate::model::AppSettings, bundled: Option<&BundledFirebase>) -> Option<FirebaseConfig> {
        let pick = |mine: &str, theirs: Option<&str>| {
            let m = mine.trim();
            if m.is_empty() { theirs.unwrap_or("").trim().to_string() } else { m.to_string() }
        };
        let c = FirebaseConfig {
            project_id: pick(&s.firebase_project_id, bundled.map(|b| b.project_id.as_str())),
            api_key: pick(&s.firebase_api_key, bundled.map(|b| b.api_key.as_str())),
        };
        (!c.project_id.is_empty() && !c.api_key.is_empty()).then_some(c)
    }
}

#[derive(Clone, PartialEq, Eq)]
pub struct Session {
    pub id_token: String,
    pub refresh_token: String,
    pub local_id: String,
    /// Unix 秒。
    pub expires_at: i64,
}

impl std::fmt::Debug for Session {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Session(uid={}, expires_at={})", self.local_id, self.expires_at)
    }
}

/// 剛用 Google 登入完：session 加上 Google 帳號的 email（只顯示用）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SignedIn {
    pub session: Session,
    pub email: String,
}

/// refreshToken 換不到 session 時，這些錯誤碼表示要重新登入（Firebase「Exchange a refresh token」文件列的）。
const SIGNED_OUT_CODES: [&str; 4] = ["TOKEN_EXPIRED", "USER_DISABLED", "USER_NOT_FOUND", "INVALID_REFRESH_TOKEN"];

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SyncError {
    Network(NetError),
    /// 這台電腦還沒用 Google 登入過（沒有存 refreshToken）。
    NotSignedIn,
    /// 存的 refreshToken 失效了（已經清掉）；附 Firebase 的錯誤碼。
    SignedOut(String),
    /// 瀏覽器那段（授權、回傳、換 token）出錯。
    Google(OAuthError),
    /// Firebase 回的錯誤碼（例如 `OPERATION_NOT_ALLOWED`：主控台沒開 Google 登入）。
    Auth(String),
    /// Firestore 拒絕（規則沒貼、token 過期…）；附 HTTP 狀態與訊息。
    Firestore(u32, String),
    BadResponse(String),
    /// 上傳時雲端文件已經被別台改過（前提條件不符）。
    Precondition,
    /// 重跑了 `MAX_ATTEMPTS` 次，雲端還是一直被別台改。
    Contended,
    Backup(BackupError),
    Secret(String),
}

impl std::fmt::Display for SyncError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            SyncError::Network(e) => write!(f, "連 Firebase 失敗：{e}"),
            SyncError::NotSignedIn => write!(f, "還沒用 Google 登入"),
            SyncError::SignedOut(code) => write!(f, "登入已失效（{code}），請重新用 Google 登入"),
            SyncError::Google(e) => write!(f, "Google 登入失敗：{e}"),
            SyncError::Auth(code) => write!(f, "Firebase 登入失敗：{code}"),
            SyncError::Firestore(s, m) => write!(f, "Firestore 拒絕（HTTP {s}）：{m}"),
            SyncError::BadResponse(m) => write!(f, "Firebase 回的資料看不懂：{m}"),
            SyncError::Precondition => write!(f, "雲端剛被別台改過"),
            SyncError::Contended => write!(f, "雲端一直被別台改動，稍後再試"),
            SyncError::Backup(e) => write!(f, "{e}"),
            SyncError::Secret(e) => write!(f, "登入資料加解密失敗：{e}"),
        }
    }
}

impl std::error::Error for SyncError {}

impl From<NetError> for SyncError {
    fn from(e: NetError) -> Self {
        SyncError::Network(e)
    }
}

impl From<OAuthError> for SyncError {
    fn from(e: OAuthError) -> Self {
        SyncError::Google(e)
    }
}

fn error_code(body: &[u8]) -> String {
    serde_json::from_slice::<serde_json::Value>(body)
        .ok()
        .and_then(|v| v.pointer("/error/message").and_then(|m| m.as_str()).map(String::from))
        .unwrap_or_else(|| String::from_utf8_lossy(body).chars().take(200).collect())
}

fn session_from(v: &serde_json::Value, now: i64, keys: [&str; 4]) -> Result<Session, SyncError> {
    let s = |k: &str| v.get(k).and_then(|x| x.as_str()).map(String::from).ok_or_else(|| SyncError::BadResponse(format!("少了 {k}")));
    let expires: i64 = s(keys[3])?.parse().map_err(|_| SyncError::BadResponse("expiresIn 不是數字".into()))?;
    Ok(Session { id_token: s(keys[0])?, refresh_token: s(keys[1])?, local_id: s(keys[2])?, expires_at: now + expires })
}

/// `accounts:signInWithIdp` 的 body。Windows 送 Google 的 access token（不受 ID token 的 audience 限制）。
pub fn idp_body(google_access_token: &str) -> serde_json::Value {
    serde_json::json!({
        "postBody": format!("access_token={}&providerId=google.com", net::urlencode(google_access_token)),
        "requestUri": "http://localhost",
        "returnIdpCredential": true,
        "returnSecureToken": true,
    })
}

pub fn parse_idp_response(status: u32, body: &[u8], now: i64) -> Result<SignedIn, SyncError> {
    if status != 200 {
        return Err(SyncError::Auth(error_code(body)));
    }
    let v: serde_json::Value = serde_json::from_slice(body).map_err(|e| SyncError::BadResponse(e.to_string()))?;
    let session = session_from(&v, now, ["idToken", "refreshToken", "localId", "expiresIn"])?;
    let email = v.get("email").and_then(|x| x.as_str()).unwrap_or("").to_string();
    Ok(SignedIn { session, email })
}

pub fn sign_in_with_idp(ep: &Endpoints, cfg: &FirebaseConfig, google_access_token: &str) -> Result<SignedIn, SyncError> {
    let url = format!("{}/accounts:signInWithIdp?key={}", ep.identity, net::urlencode(&cfg.api_key));
    let body = serde_json::to_vec(&idp_body(google_access_token)).expect("JSON 一定序列化得出來");
    let resp = net::send(&Request::new("POST", &url).body("application/json", body))?;
    parse_idp_response(resp.status, &resp.body, Utc::now().timestamp())
}

/// 整段 Google 登入：開 127.0.0.1 監聽 → `open_browser(授權網址)` → 等回傳（5 分鐘、`cancel` 可中斷）→ 換 Google token → 換 Firebase session。
pub fn google_sign_in(
    ep: &Endpoints,
    cfg: &FirebaseConfig,
    client: &GoogleClient,
    cancel: &dyn Fn() -> bool,
    open_browser: &dyn Fn(&str) -> Result<(), OAuthError>,
) -> Result<SignedIn, SyncError> {
    let pkce = oauth::Pkce::generate()?;
    let state = oauth::new_state()?;
    let lb = oauth::Loopback::bind()?;
    let redirect = lb.redirect_uri();
    open_browser(&oauth::auth_url(&ep.google_auth, &client.client_id, &redirect, &pkce.challenge, &state))?;
    let code = lb.wait(&state, oauth::WAIT, cancel)?;
    let tokens = oauth::exchange_code(&ep.google_token, client, &code, &redirect, &pkce.verifier)?;
    sign_in_with_idp(ep, cfg, &tokens.access_token)
}

pub fn refresh(ep: &Endpoints, cfg: &FirebaseConfig, refresh_token: &str) -> Result<Session, SyncError> {
    let url = format!("{}/token?key={}", ep.securetoken, net::urlencode(&cfg.api_key));
    let body = net::form(&[("grant_type", "refresh_token"), ("refresh_token", refresh_token)]);
    let resp = net::send(&Request::new("POST", &url).body("application/x-www-form-urlencoded", body))?;
    if resp.status != 200 {
        let code = error_code(&resp.body);
        return Err(if SIGNED_OUT_CODES.iter().any(|c| code.starts_with(c)) { SyncError::SignedOut(code) } else { SyncError::Auth(code) });
    }
    let v: serde_json::Value = serde_json::from_slice(&resp.body).map_err(|e| SyncError::BadResponse(e.to_string()))?;
    session_from(&v, Utc::now().timestamp(), ["id_token", "refresh_token", "user_id", "expires_in"])
}

/// 用存著的 refreshToken 換 session：沒存是 `NotSignedIn`；失效就刪掉存的那份、回 `SignedOut`；Firebase 換了新的就存新的。
pub fn resume(ep: &Endpoints, cfg: &FirebaseConfig, token_file: &Path) -> Result<Session, SyncError> {
    let stored = secret::load_refresh_token(token_file)?.ok_or(SyncError::NotSignedIn)?;
    match refresh(ep, cfg, &stored) {
        Err(e @ SyncError::SignedOut(_)) => {
            secret::forget(token_file)?;
            Err(e)
        }
        Err(e) => Err(e),
        Ok(s) => {
            if s.refresh_token != stored {
                secret::save_refresh_token(token_file, &s.refresh_token)?;
            }
            Ok(s)
        }
    }
}

fn doc_url(ep: &Endpoints, cfg: &FirebaseConfig, uid: &str) -> String {
    format!("{}/projects/{}/databases/(default)/documents/users/{}/ladder/state", ep.firestore, net::urlencode(&cfg.project_id), net::urlencode(uid))
}

pub fn timestamp(t: DateTime<Utc>) -> String {
    t.to_rfc3339_opts(SecondsFormat::Millis, true)
}

/// 雲端那一份。`update_time` 是 Firestore 伺服器記的文件版本，同步靠它判斷雲端有沒有被別台改過。
#[derive(Debug, Clone, PartialEq)]
pub struct Remote {
    pub payload: BackupPayload,
    pub updated_at: DateTime<Utc>,
    pub update_time: String,
}

/// 上傳的前提條件：雲端文件還是我讀到的那一版才寫。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Precondition {
    Absent,
    UpdateTime(String),
}

/// 給 Firestore 的那一份：一律帶 FinLab token 與富果金鑰，不看 `includeTokenInBackup`（那個只管匯出檔與自動備份檔）。
pub fn for_sync(state: &BackupPayload, exported_at: &str) -> BackupPayload {
    let mut p = state.clone();
    p.version = backup::VERSION;
    p.exported_at = exported_at.to_string();
    p
}

/// 匯入或套用雲端那份時留下這台自己的：對方的金鑰是空的就用這台的（不會被空值清掉）；登入的 Google 帳號（顯示用）一律是這台的。
pub fn keep_local_secrets(mut incoming: BackupPayload, local: &BackupPayload) -> BackupPayload {
    if incoming.settings.finlab_token.is_empty() {
        incoming.settings.finlab_token = local.settings.finlab_token.clone();
    }
    if incoming.settings.fugle_api_key.is_empty() {
        incoming.settings.fugle_api_key = local.settings.fugle_api_key.clone();
    }
    incoming.settings.firebase_email = local.settings.firebase_email.clone();
    incoming
}

/// 套用雲端那份時，這台有、雲端沒有的金鑰會被 [`keep_local_secrets`] 留下來；這時這台跟雲端不一樣，要再上傳一次，
/// 不然先貼了金鑰才登入的機器（新機器 dirty＝否，第一輪直接套用雲端）永遠不會把金鑰傳上去（2026-11-30 使用者實機：「API還不是不會同步」）。
pub fn keeps_local_secrets(incoming: &BackupPayload, local: &BackupPayload) -> bool {
    (incoming.settings.finlab_token.is_empty() && !local.settings.finlab_token.is_empty())
        || (incoming.settings.fugle_api_key.is_empty() && !local.settings.fugle_api_key.is_empty())
}

fn is_precondition_failure(status: u32, body: &[u8]) -> bool {
    let code = serde_json::from_slice::<serde_json::Value>(body).ok().and_then(|v| v.pointer("/error/status").and_then(|m| m.as_str()).map(String::from));
    status == 409 || matches!(code.as_deref(), Some("FAILED_PRECONDITION" | "ALREADY_EXISTS" | "ABORTED"))
}

/// 成功時回新的 `updateTime`（PATCH 回的是整份文件）。前提條件不符是 `SyncError::Precondition`。
pub fn push(
    ep: &Endpoints,
    cfg: &FirebaseConfig,
    s: &Session,
    payload: &BackupPayload,
    updated_at: DateTime<Utc>,
    pre: &Precondition,
) -> Result<String, SyncError> {
    let text = String::from_utf8(backup::to_json(payload)).expect("JSON 是 UTF-8");
    let body = serde_json::json!({"fields": {"payload": {"stringValue": text}, "updatedAt": {"timestampValue": timestamp(updated_at)}}});
    let cond = match pre {
        Precondition::Absent => "currentDocument.exists=false".to_string(),
        Precondition::UpdateTime(t) => format!("currentDocument.updateTime={}", net::urlencode(t)),
    };
    let url = format!("{}?updateMask.fieldPaths=payload&updateMask.fieldPaths=updatedAt&{cond}", doc_url(ep, cfg, &s.local_id));
    let req = Request::new("PATCH", &url).header("Authorization", &format!("Bearer {}", s.id_token)).body("application/json", serde_json::to_vec(&body).unwrap());
    let resp = net::send(&req)?;
    if resp.status != 200 {
        if is_precondition_failure(resp.status, &resp.body) {
            return Err(SyncError::Precondition);
        }
        return Err(SyncError::Firestore(resp.status, error_code(&resp.body)));
    }
    let v: serde_json::Value = serde_json::from_slice(&resp.body).map_err(|e| SyncError::BadResponse(e.to_string()))?;
    v.get("updateTime").and_then(|x| x.as_str()).map(String::from).ok_or_else(|| SyncError::BadResponse("寫入回應沒有 updateTime".into()))
}

/// 雲端還沒有這份文件時回 `None`。
pub fn pull(ep: &Endpoints, cfg: &FirebaseConfig, s: &Session) -> Result<Option<Remote>, SyncError> {
    let req = Request::get(&doc_url(ep, cfg, &s.local_id)).header("Authorization", &format!("Bearer {}", s.id_token));
    let resp = net::send(&req)?;
    if resp.status == 404 {
        return Ok(None);
    }
    if resp.status != 200 {
        return Err(SyncError::Firestore(resp.status, error_code(&resp.body)));
    }
    let v: serde_json::Value = serde_json::from_slice(&resp.body).map_err(|e| SyncError::BadResponse(e.to_string()))?;
    let text = v.pointer("/fields/payload/stringValue").and_then(|x| x.as_str()).ok_or_else(|| SyncError::BadResponse("沒有 payload".into()))?;
    let ts = v.pointer("/fields/updatedAt/timestampValue").and_then(|x| x.as_str()).ok_or_else(|| SyncError::BadResponse("沒有 updatedAt".into()))?;
    let update_time = v.get("updateTime").and_then(|x| x.as_str()).ok_or_else(|| SyncError::BadResponse("沒有 updateTime".into()))?.to_string();
    let updated_at = DateTime::parse_from_rfc3339(ts).map_err(|e| SyncError::BadResponse(e.to_string()))?.with_timezone(&Utc);
    let payload = backup::parse(text.as_bytes()).map_err(SyncError::Backup)?;
    Ok(Some(Remote { payload, updated_at, update_time }))
}

/// 一輪同步照決策表要做的事。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Plan {
    Upload,
    Nothing,
    /// 套用雲端那份。
    Apply,
    /// 兩邊都改過：不自動決定。
    Conflict,
}

/// 決策表（`docs\同步與更新.md`〈多裝置自動同步〉）：`remote` 是雲端文件的 updateTime（沒有文件是 `None`），`base` 是上次同步成功的那一版。
pub fn plan(remote: Option<&str>, base: Option<&str>, dirty: bool) -> Plan {
    match (remote, dirty) {
        (None, _) => Plan::Upload,
        (Some(r), true) if base == Some(r) => Plan::Upload,
        (Some(r), false) if base == Some(r) => Plan::Nothing,
        (Some(_), false) => Plan::Apply,
        (Some(_), true) => Plan::Conflict,
    }
}

/// 一輪同步最多重跑幾次（前提條件被別台搶先改掉時）。
pub const MAX_ATTEMPTS: usize = 3;

#[derive(Debug, Clone, PartialEq)]
pub enum Round {
    /// 沒事做；`base` 是現在雲端的版本。
    Nothing { base: String },
    Uploaded { base: String },
    Applied(Remote),
    Conflict(Remote),
}

/// 一輪：GET → 照決策表做；上傳被前提條件擋下就整輪重跑（最多 `MAX_ATTEMPTS` 次），不會蓋掉別台的改動。
pub fn round(
    ep: &Endpoints,
    cfg: &FirebaseConfig,
    s: &Session,
    local: &BackupPayload,
    base: Option<&str>,
    dirty: bool,
    now: DateTime<Utc>,
) -> Result<Round, SyncError> {
    for _ in 0..MAX_ATTEMPTS {
        let remote = pull(ep, cfg, s)?;
        match plan(remote.as_ref().map(|r| r.update_time.as_str()), base, dirty) {
            Plan::Nothing => return Ok(Round::Nothing { base: remote.map(|r| r.update_time).unwrap_or_default() }),
            Plan::Apply => return Ok(Round::Applied(remote.expect("Apply 只在雲端有文件時"))),
            Plan::Conflict => return Ok(Round::Conflict(remote.expect("Conflict 只在雲端有文件時"))),
            Plan::Upload => {
                let pre = match &remote {
                    None => Precondition::Absent,
                    Some(r) => Precondition::UpdateTime(r.update_time.clone()),
                };
                match push(ep, cfg, s, &for_sync(local, &local.exported_at), now, &pre) {
                    Ok(base) => return Ok(Round::Uploaded { base }),
                    Err(SyncError::Precondition) => continue,
                    Err(e) => return Err(e),
                }
            }
        }
    }
    Err(SyncError::Contended)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub enum Dir {
    ToCloud,
    FromCloud,
    NoChange,
}

impl Dir {
    pub fn label(self) -> &'static str {
        match self {
            Dir::ToCloud => "這台→雲端",
            Dir::FromCloud => "雲端→這台",
            Dir::NoChange => "沒有變動",
        }
    }
}

/// 這台的同步記錄（不進備份、不進 Firestore）：`sync-state.json`，GUI 與 ladder.exe 共用。
#[derive(Debug, Clone, Default, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SyncState {
    /// 上次這台同步成功時雲端文件的 updateTime；沒同步過是 `None`。
    pub base: Option<String>,
    /// 上次同步之後使用者有沒有改過內容；`None`＝還沒記過，看有沒有帳戶資料（`initial_dirty`）。
    pub dirty: Option<bool>,
    /// 上次同步的時間（RFC 3339）與方向。
    pub last_at: Option<String>,
    pub last_dir: Option<Dir>,
}

/// 新機器（沒期初、沒成交、沒入金出金）不算改過；已經用過、後來才登入的機器算改過。
pub fn initial_dirty(p: &BackupPayload) -> bool {
    p.opening.shares > 0.0 || p.opening.cash > 0.0 || !p.trades.is_empty() || !p.cash_moves.is_empty()
}

impl SyncState {
    pub fn load(path: &Path) -> SyncState {
        std::fs::read(path).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default()
    }

    pub fn save(&self, path: &Path) -> Result<(), BackupError> {
        backup::write_atomic(path, &serde_json::to_vec_pretty(self).expect("SyncState 一定序列化得出來"))
    }

    pub fn is_dirty(&self, p: &BackupPayload) -> bool {
        self.dirty.unwrap_or_else(|| initial_dirty(p))
    }

    pub fn mark_dirty(&mut self) {
        self.dirty = Some(true);
    }

    /// 做完一輪：記下雲端版本（空字串＝沒有新資訊，沿用舊的）、清掉 dirty。
    pub fn synced(&mut self, base: String, at: DateTime<Utc>, dir: Dir) {
        if !base.is_empty() {
            self.base = Some(base);
        }
        self.dirty = Some(false);
        self.last_at = Some(at.to_rfc3339());
        self.last_dir = Some(dir);
    }
}

pub mod secret {
    //! DPAPI（CryptProtectData，目前的 Windows 帳號）加密存 Firebase 的 refreshToken。

    use std::path::Path;

    use windows_sys::Win32::Foundation::{HLOCAL, LocalFree};
    use windows_sys::Win32::Security::Cryptography::{CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData};

    use super::SyncError;

    const ENTROPY: &[u8] = b"ladder-0050 firebase refresh token";

    /// 舊版（Email／密碼登入）存密碼的檔名；新版不讀，看到就刪。
    pub const LEGACY_PASSWORD_FILE: &str = "firebase-password.bin";

    fn blob(data: &[u8]) -> CRYPT_INTEGER_BLOB {
        CRYPT_INTEGER_BLOB { cbData: data.len() as u32, pbData: data.as_ptr() as *mut u8 }
    }

    fn take(out: CRYPT_INTEGER_BLOB) -> Vec<u8> {
        let v = unsafe { std::slice::from_raw_parts(out.pbData, out.cbData as usize) }.to_vec();
        unsafe { LocalFree(out.pbData as HLOCAL) };
        v
    }

    pub fn protect(plain: &[u8]) -> Result<Vec<u8>, SyncError> {
        let input = blob(plain);
        let entropy = blob(ENTROPY);
        let mut out = CRYPT_INTEGER_BLOB { cbData: 0, pbData: std::ptr::null_mut() };
        let ok = unsafe { CryptProtectData(&input, std::ptr::null(), &entropy, std::ptr::null(), std::ptr::null(), CRYPTPROTECT_UI_FORBIDDEN, &mut out) };
        if ok == 0 {
            return Err(SyncError::Secret(std::io::Error::last_os_error().to_string()));
        }
        Ok(take(out))
    }

    pub fn unprotect(cipher: &[u8]) -> Result<Vec<u8>, SyncError> {
        let input = blob(cipher);
        let entropy = blob(ENTROPY);
        let mut out = CRYPT_INTEGER_BLOB { cbData: 0, pbData: std::ptr::null_mut() };
        let ok = unsafe {
            CryptUnprotectData(&input, std::ptr::null_mut(), &entropy, std::ptr::null(), std::ptr::null(), CRYPTPROTECT_UI_FORBIDDEN, &mut out)
        };
        if ok == 0 {
            return Err(SyncError::Secret(std::io::Error::last_os_error().to_string()));
        }
        Ok(take(out))
    }

    pub fn save_refresh_token(path: &Path, token: &str) -> Result<(), SyncError> {
        let cipher = protect(token.as_bytes())?;
        crate::backup::write_atomic(path, &cipher).map_err(SyncError::Backup)
    }

    pub fn load_refresh_token(path: &Path) -> Result<Option<String>, SyncError> {
        let Ok(cipher) = std::fs::read(path) else { return Ok(None) };
        let plain = unprotect(&cipher)?;
        String::from_utf8(plain).map(Some).map_err(|_| SyncError::Secret("解出來不是文字".into()))
    }

    /// 登出、或 refreshToken 失效：刪掉存的那份。本來就沒有也算成功。
    pub fn forget(path: &Path) -> Result<(), SyncError> {
        match std::fs::remove_file(path) {
            Err(e) if e.kind() != std::io::ErrorKind::NotFound => Err(SyncError::Secret(format!("刪不掉 {}：{e}", path.display()))),
            _ => Ok(()),
        }
    }

    /// 舊版存的密碼檔（`app_dir\firebase-password.bin`）讀到就丟掉。
    pub fn drop_legacy_password(app_dir: &Path) -> Result<(), SyncError> {
        forget(&app_dir.join(LEGACY_PASSWORD_FILE))
    }
}

/// 雲端比本機新、要套用之前，先把本機那份留一份 `backup.before-sync.json`。
pub fn keep_before_sync(dir: &Path, local: &BackupPayload) -> Result<(), SyncError> {
    backup::save(&dir.join("backup.before-sync.json"), local).map_err(SyncError::Backup)
}
