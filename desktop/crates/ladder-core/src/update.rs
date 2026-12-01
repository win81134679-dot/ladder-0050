//! 更新：讀公開 GitHub repo 的最新 release（做法照淨機 Sweep 的 `update.rs`）。
//!
//! 每個 release 附 `update.json`（版本、Windows 安裝檔與 APK 的大小與 SHA-256、更新說明）與
//! `update.sig`（發行者私鑰對 `update.json` 原始位元組的簽章，hex，前綴 `LADDER-UPDATE\0`）。
//! 只信簽章對得上內建公鑰的 `update.json`；tag 要跟裡面的版本一致；不降級；安裝檔大小與 SHA-256 都對才用。

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use crate::crypto::{self, PrivateKey, PublicKey};
use crate::net::{self, NetError, Request};

pub const REPO: &str = "win81134679-dot/ladder-0050";
pub const MANIFEST_NAME: &str = "update.json";
pub const SIGNATURE_NAME: &str = "update.sig";
pub const PRODUCT: &str = "ladder-0050";
/// 使用者「下載」底下放更新安裝檔的資料夾（跟自動備份的 `文件\0050加減碼` 同名）。
pub const DOWNLOAD_FOLDER: &str = "0050加減碼";
/// 安裝檔檔名的開頭（`installer\ladder.iss` 的 `OutputBaseFilename`）。
const INSTALLER_PREFIX: &str = "Ladder0050-Setup-";
/// 發行公鑰（X‖Y），私鑰是專案根的 `keys\update-signing.key`（`ladder-admin keygen` 2026-11-30 產生）。
/// Android `UpdateKeys.PUBLIC_KEY_HEX` 是同一把；全 0 的公鑰一律回 [`UpdateError::NoPublicKey`]。
pub const PUBLIC_KEY: PublicKey = [
    0xa7, 0xcf, 0x12, 0x17, 0x84, 0x30, 0xd3, 0x04, 0x32, 0x09, 0xb9, 0xa1, 0x62, 0x64, 0x10, 0x3b,
    0xc0, 0xd9, 0xf1, 0x52, 0x0e, 0xce, 0x2d, 0x2d, 0x87, 0x91, 0x30, 0x10, 0xb6, 0xfd, 0x8d, 0xae,
    0xf9, 0x9f, 0xe0, 0xf3, 0xc3, 0x86, 0xad, 0xce, 0x91, 0x5a, 0x39, 0x82, 0x58, 0x5d, 0xf3, 0xa6,
    0xec, 0x0a, 0x8c, 0x02, 0x73, 0x1b, 0x93, 0x2f, 0xb9, 0xb1, 0xb5, 0x08, 0x38, 0xfc, 0x23, 0x69,
];
const MAX_INSTALLER: u64 = 256 * 1024 * 1024;
const MAX_SMALL: u64 = 1024 * 1024;
const DAY_SECS: i64 = 24 * 3600;

pub fn github_api() -> String {
    format!("https://api.github.com/repos/{REPO}/releases/latest")
}

/// 給人看的下載頁（不能自動安裝時開這個）。
pub fn releases_page() -> String {
    format!("https://github.com/{REPO}/releases/latest")
}

/// release 的附件只准在 GitHub 自己的主機（另有本機測試伺服器例外，見 `net`）。
pub fn allowed_url(url: &str) -> bool {
    const HOSTS: [&str; 4] = ["api.github.com", "github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com"];
    match net::parse_url(url) {
        Ok(u) if u.https => HOSTS.contains(&u.host.as_str()),
        Ok(u) => u.host == "127.0.0.1",
        Err(_) => false,
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct InstallerInfo {
    pub file: String,
    pub size: u64,
    pub sha256: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Manifest {
    pub product: String,
    pub version: String,
    #[serde(default)]
    pub published: String,
    pub windows: InstallerInfo,
    #[serde(default)]
    pub android: Option<InstallerInfo>,
    /// 語言碼 → 更新說明。
    #[serde(default)]
    pub notes: BTreeMap<String, String>,
}

impl Manifest {
    pub fn notes_for(&self, lang: &str) -> Option<&str> {
        self.notes.get(lang).or_else(|| self.notes.get("en")).or_else(|| self.notes.values().next()).map(String::as_str)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UpdateError {
    /// 程式還沒內建發行公鑰。
    NoPublicKey,
    Network(String),
    /// GitHub 上沒有任何 release（repo 不存在或還沒發）。
    NoRelease,
    /// release 的資料看不懂、少了檔案、版本對不起來。
    BadRelease(String),
    /// `update.json` 的簽章不對：不是我們發的或被改過。
    BadSignature,
    /// 下載的安裝檔大小或 SHA-256 不對。
    BadDownload(String),
    /// GitHub 限流（沒登入每個 IP 每小時 60 次）。
    RateLimited,
    /// 比目前的版本舊或一樣：不裝。
    NotNewer,
    Cancelled,
    Io(String),
}

impl std::fmt::Display for UpdateError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            UpdateError::NoPublicKey => write!(f, "這個版本還沒內建發行公鑰，無法驗證更新"),
            UpdateError::Network(e) => write!(f, "連線失敗：{e}"),
            UpdateError::NoRelease => write!(f, "GitHub 上還沒有任何發行版"),
            UpdateError::BadRelease(e) => write!(f, "發行版資料不對：{e}"),
            UpdateError::BadSignature => write!(f, "update.json 的簽章不對（不是官方發的或被改過）"),
            UpdateError::BadDownload(e) => write!(f, "下載的檔案不對：{e}"),
            UpdateError::RateLimited => write!(f, "GitHub 暫時限流，請稍後再試"),
            UpdateError::NotNewer => write!(f, "沒有比目前更新的版本"),
            UpdateError::Cancelled => write!(f, "已取消"),
            UpdateError::Io(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for UpdateError {}

impl From<NetError> for UpdateError {
    fn from(e: NetError) -> Self {
        match e {
            NetError::Cancelled => UpdateError::Cancelled,
            NetError::Status(403 | 429) => UpdateError::RateLimited,
            other => UpdateError::Network(other.to_string()),
        }
    }
}

/// `0.2.0`、`v0.2.0` → [0,2,0]。
pub fn parse_version(s: &str) -> Option<[u32; 3]> {
    let s = s.trim().trim_start_matches('v');
    let parts: Vec<u32> = s.split('.').map(|p| p.parse().ok()).collect::<Option<_>>()?;
    match parts.as_slice() {
        [a, b, c] => Some([*a, *b, *c]),
        [a, b] => Some([*a, *b, 0]),
        _ => None,
    }
}

pub fn is_newer(candidate: &str, current: &str) -> bool {
    matches!((parse_version(candidate), parse_version(current)), (Some(a), Some(b)) if a > b)
}

/// 安裝檔名只能是單純的檔名，免得被導去寫到別的地方。
pub fn safe_installer_name(name: &str) -> bool {
    name.len() <= 100
        && name.to_ascii_lowercase().ends_with(".exe")
        && !name.starts_with('.')
        && name.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
}

/// 發行工具用：替 `update.json` 的原始位元組簽章，回傳 `update.sig` 的內容。
pub fn sign_manifest(bytes: &[u8], private: &PrivateKey) -> Result<String, String> {
    Ok(crypto::hex(&crypto::sign_in(crypto::DOMAIN_UPDATE, private, bytes)?))
}

pub fn verify_manifest(bytes: &[u8], sig_text: &[u8], public: &PublicKey) -> Result<Manifest, UpdateError> {
    if public.iter().all(|b| *b == 0) {
        return Err(UpdateError::NoPublicKey);
    }
    let sig = std::str::from_utf8(sig_text).ok().and_then(crypto::unhex).ok_or(UpdateError::BadSignature)?;
    if !crypto::verify_in(crypto::DOMAIN_UPDATE, public, bytes, &sig) {
        return Err(UpdateError::BadSignature);
    }
    let m: Manifest = serde_json::from_slice(bytes).map_err(|e| UpdateError::BadRelease(e.to_string()))?;
    if m.product != PRODUCT || parse_version(&m.version).is_none() || !safe_installer_name(&m.windows.file) || m.windows.sha256.len() != 64 {
        return Err(UpdateError::BadRelease("update.json 的欄位不對".into()));
    }
    Ok(m)
}

#[derive(Debug, Deserialize)]
struct GhAsset {
    name: String,
    size: u64,
    browser_download_url: String,
}

#[derive(Debug, Deserialize)]
struct GhRelease {
    tag_name: String,
    #[serde(default)]
    draft: bool,
    #[serde(default)]
    prerelease: bool,
    assets: Vec<GhAsset>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Available {
    pub manifest: Manifest,
    pub installer_url: String,
    /// 比目前的版本新。
    pub newer: bool,
}

fn get_small(url: &str, accept: &str) -> Result<Vec<u8>, UpdateError> {
    let resp = net::send(&Request::get(url).header("Accept", accept).max_bytes(MAX_SMALL))?;
    match resp.status {
        200 => Ok(resp.body),
        s => Err(UpdateError::from(NetError::Status(s))),
    }
}

/// 讀最新 release、驗 `update.json`。`api` 平常是 [`github_api`]，測試指到本機的假伺服器。
pub fn check(api: &str, public: &PublicKey, current_version: &str) -> Result<Available, UpdateError> {
    if public.iter().all(|b| *b == 0) {
        return Err(UpdateError::NoPublicKey);
    }
    if !allowed_url(api) {
        return Err(UpdateError::BadRelease(format!("不連這個網址：{api}")));
    }
    let body = match get_small(api, "application/vnd.github+json") {
        Err(UpdateError::Network(e)) if e == NetError::Status(404).to_string() => return Err(UpdateError::NoRelease),
        other => other?,
    };
    let rel: GhRelease = serde_json::from_slice(&body).map_err(|e| UpdateError::BadRelease(e.to_string()))?;
    if rel.draft || rel.prerelease {
        return Err(UpdateError::BadRelease("最新的是草稿或預覽版".into()));
    }
    if let Some(bad) = rel.assets.iter().find(|a| !allowed_url(&a.browser_download_url)) {
        return Err(UpdateError::BadRelease(format!("不連這個網址：{}", bad.browser_download_url)));
    }
    let asset = |name: &str| rel.assets.iter().find(|a| a.name == name);
    let man = asset(MANIFEST_NAME).ok_or_else(|| UpdateError::BadRelease(format!("沒有 {MANIFEST_NAME}")))?;
    let sig = asset(SIGNATURE_NAME).ok_or_else(|| UpdateError::BadRelease(format!("沒有 {SIGNATURE_NAME}")))?;
    let man_bytes = get_small(&man.browser_download_url, "application/octet-stream")?;
    let sig_bytes = get_small(&sig.browser_download_url, "application/octet-stream")?;
    let manifest = verify_manifest(&man_bytes, &sig_bytes, public)?;
    if parse_version(&rel.tag_name) != parse_version(&manifest.version) {
        return Err(UpdateError::BadRelease(format!("tag {} 跟 update.json 的 {} 不一致", rel.tag_name, manifest.version)));
    }
    let inst = asset(&manifest.windows.file).ok_or_else(|| UpdateError::BadRelease(format!("沒有 {}", manifest.windows.file)))?;
    if inst.size != manifest.windows.size {
        return Err(UpdateError::BadRelease("安裝檔大小跟 update.json 不一致".into()));
    }
    let newer = is_newer(&manifest.version, current_version);
    Ok(Available { manifest, installer_url: inst.browser_download_url.clone(), newer })
}

/// 下載到 `dir`（平常是 [`download_dir`]）。先寫 `.part`，大小與 SHA-256 都對才改名。
pub fn download(available: &Available, dir: &Path, cancel: &AtomicBool, progress: &mut dyn FnMut(u64, u64)) -> Result<PathBuf, UpdateError> {
    let info = &available.manifest.windows;
    if !available.newer {
        return Err(UpdateError::NotNewer);
    }
    if !safe_installer_name(&info.file) || info.size > MAX_INSTALLER {
        return Err(UpdateError::BadRelease("安裝檔名稱或大小不對".into()));
    }
    std::fs::create_dir_all(dir).map_err(|e| UpdateError::Io(e.to_string()))?;
    if real_dir(dir).is_none() {
        return Err(UpdateError::Io(format!("{} 經過連結或路徑不尋常", dir.display())));
    }
    let final_path = dir.join(&info.file);
    if verify_file(&final_path, info).is_ok() {
        remove_others(dir, &info.file);
        return Ok(final_path);
    }
    let part = dir.join(format!("{}.part", info.file));
    let result = (|| {
        use std::io::Write;
        let mut file = std::fs::File::create(&part).map_err(|e| UpdateError::Io(e.to_string()))?;
        let total = info.size;
        let mut done = 0u64;
        let req = Request::get(&available.installer_url).header("Accept", "application/octet-stream").max_bytes(info.size);
        let resp = net::send_streaming(&req, &|| cancel.load(Ordering::Relaxed), &mut |chunk| {
            file.write_all(chunk).map_err(|e| NetError::Io(e.to_string()))?;
            done += chunk.len() as u64;
            progress(done, total);
            Ok(())
        })?;
        if resp.status != 200 {
            return Err(UpdateError::from(NetError::Status(resp.status)));
        }
        drop(file);
        verify_file(&part, info)
    })();
    if let Err(e) = result {
        let _ = std::fs::remove_file(&part);
        return Err(e);
    }
    let _ = std::fs::remove_file(&final_path);
    std::fs::rename(&part, &final_path).map_err(|e| UpdateError::Io(e.to_string()))?;
    remove_others(dir, &info.file);
    Ok(final_path)
}

/// 下載資料夾只留這一版的安裝檔。資料夾在使用者的「下載」底下，只刪自己的（`Ladder0050-Setup-*.exe` 與它的 `.part`）。
fn remove_others(dir: &Path, keep: &str) {
    let ours = |n: &str| n.starts_with(INSTALLER_PREFIX) && safe_installer_name(n.strip_suffix(".part").unwrap_or(n));
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for e in entries.flatten() {
        let name = e.file_name();
        let is_file = e.file_type().is_ok_and(|t| t.is_file());
        if is_file && name.to_str().is_some_and(|n| n != keep && ours(n)) {
            let _ = std::fs::remove_file(e.path());
        }
    }
}

pub fn verify_file(path: &Path, info: &InstallerInfo) -> Result<(), UpdateError> {
    let bytes = std::fs::read(path).map_err(|e| UpdateError::Io(e.to_string()))?;
    verify_bytes(&bytes, info)
}

fn verify_bytes(bytes: &[u8], info: &InstallerInfo) -> Result<(), UpdateError> {
    if bytes.len() as u64 != info.size {
        return Err(UpdateError::BadDownload(format!("大小 {} ≠ {}", bytes.len(), info.size)));
    }
    if !crypto::hex(&crypto::sha256(bytes)).eq_ignore_ascii_case(&info.sha256) {
        return Err(UpdateError::BadDownload("SHA-256 不對".into()));
    }
    Ok(())
}

fn normalize(p: &Path) -> String {
    let s = p.to_string_lossy().replace('/', "\\");
    let s = s.strip_prefix(r"\\?\").unwrap_or(&s);
    s.trim_end_matches('\\').to_lowercase()
}

/// 路徑上沒有 junction、symlink 或短檔名：字面路徑跟檔案系統解析出來的真實路徑一樣。回傳真實路徑。
fn real_dir(dir: &Path) -> Option<PathBuf> {
    let real = std::fs::canonicalize(dir).ok()?;
    (normalize(&real) == normalize(dir)).then_some(real)
}

/// 再驗一次就交給安裝程式（Inno Setup 靜默安裝）。呼叫端之後要馬上結束程式。
/// 驗的時候用「只准別人讀」的方式開著檔，直到安裝程式啟動後才放開：驗完到執行之間沒人換得掉它。
pub fn launch_installer(path: &Path, available: &Available) -> Result<(), UpdateError> {
    use std::io::Read;
    use std::os::windows::fs::OpenOptionsExt;
    const FILE_SHARE_READ: u32 = 1;
    if !available.newer {
        return Err(UpdateError::NotNewer);
    }
    let mut held = std::fs::OpenOptions::new().read(true).share_mode(FILE_SHARE_READ).open(path).map_err(|e| UpdateError::Io(e.to_string()))?;
    let mut bytes = Vec::new();
    held.read_to_end(&mut bytes).map_err(|e| UpdateError::Io(e.to_string()))?;
    verify_bytes(&bytes, &available.manifest.windows)?;
    let r = shell_open(path, "/SILENT /SUPPRESSMSGBOXES /NORESTART").map_err(UpdateError::Io);
    drop(held);
    r
}

fn shell_open(file: &Path, args: &str) -> Result<(), String> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
    let wide = |s: &str| s.encode_utf16().chain(std::iter::once(0)).collect::<Vec<u16>>();
    let path: Vec<u16> = file.as_os_str().encode_wide().chain(std::iter::once(0)).collect();
    let (verb, params) = (wide("open"), wide(args));
    let r = unsafe { ShellExecuteW(std::ptr::null_mut(), verb.as_ptr(), path.as_ptr(), params.as_ptr(), std::ptr::null(), SW_SHOWNORMAL) };
    if r as isize > 32 { Ok(()) } else { Err(format!("ShellExecute 失敗（{}）", r as isize)) }
}

/// 自動更新的下載資料夾：使用者自己的 `下載\0050加減碼`。只有裝在 Program Files 底下的安裝版才給；
/// 開發版或被複製到別處時回 `None`，前端改成開下載頁。
pub fn download_dir() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    download_dir_for(exe.parent()?, Path::new(&std::env::var_os("ProgramFiles")?), Path::new(&std::env::var_os("USERPROFILE")?))
}

/// [`download_dir`] 的規則，路徑由呼叫端給。
///
/// 程式以一般權限執行（安裝檔 `[Run]` 的 `runasoriginaluser`），寫不進 Program Files：0.2.12 以前下載到程式資料夾的
/// `updates\`，實機按「下載並安裝」回「存取被拒」。放使用者自己的資料夾就夠：安裝檔執行前由 [`launch_installer`]
/// 開著檔重驗大小與 SHA-256，換不掉。不放 AppData／Temp：防毒對「執行剛落地在那裡的 exe」特別敏感。
pub fn download_dir_for(exe_dir: &Path, program_files: &Path, profile: &Path) -> Option<PathBuf> {
    let dir = real_dir(exe_dir)?;
    let pf = std::fs::canonicalize(program_files).ok()?;
    normalize(&dir).starts_with(&format!("{}\\", normalize(&pf))).then(|| profile.join("Downloads").join(DOWNLOAD_FOLDER))
}

/// 上次檢查的結果，自動檢查 24 小時最多一次。
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct State {
    /// Unix 秒。
    pub last_check: Option<i64>,
    pub latest: Option<Manifest>,
}

impl State {
    pub fn load(path: &Path) -> State {
        std::fs::read(path).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default()
    }

    pub fn save(&self, path: &Path) -> Result<(), crate::backup::BackupError> {
        crate::backup::write_atomic(path, &serde_json::to_vec_pretty(self).expect("State 一定序列化得出來"))
    }

    /// 上次超過一天，或時鐘被調回去。
    pub fn due(&self, now: DateTime<Utc>) -> bool {
        match self.last_check {
            None => true,
            Some(t) => now.timestamp() - t >= DAY_SECS || t > now.timestamp(),
        }
    }

    pub fn record(&mut self, now: DateTime<Utc>, manifest: &Manifest) {
        self.last_check = Some(now.timestamp());
        // 被導回舊的 release 時，不把看過的最新版本蓋回去。
        if self.latest.as_ref().is_none_or(|old| !is_newer(&old.version, &manifest.version)) {
            self.latest = Some(manifest.clone());
        }
    }

    /// 失敗也算查過，免得網路壞掉時每次開都重試。
    pub fn record_attempt(&mut self, now: DateTime<Utc>) {
        self.last_check = Some(now.timestamp());
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Duration;

    #[test]
    fn versions() {
        assert!(is_newer("0.2.0", "0.1.9"));
        assert!(is_newer("v1.0", "0.9.9"));
        assert!(!is_newer("0.2.0", "0.2.0"));
        assert!(is_newer("0.10.0", "0.9.0"), "數字比，不是字串比");
        assert!(!is_newer("garbage", "0.1.0"));
        assert!(!is_newer("0.2.0-beta", "0.1.0"));
    }

    #[test]
    fn assets_only_from_github() {
        assert!(allowed_url("https://github.com/win81134679-dot/ladder-0050/releases/download/v0.2.0/update.json"));
        assert!(allowed_url("https://release-assets.githubusercontent.com/x"));
        for bad in ["http://github.com/x", "https://storage.googleapis.com/x", "https://github.com.evil.example/x"] {
            assert!(!allowed_url(bad), "{bad}");
        }
    }

    #[test]
    fn installer_names() {
        assert!(safe_installer_name("Ladder0050-Setup-0.2.0.exe"));
        for bad in ["..\\evil.exe", "a/b.exe", "x.exe.bat", ".exe", "setup.msi", "加減碼.exe", "C:evil.exe", ""] {
            assert!(!safe_installer_name(bad), "{bad}");
        }
    }

    #[test]
    fn unset_public_key_refuses_everything() {
        assert_eq!(check(&github_api(), &[0u8; 64], "0.1.0"), Err(UpdateError::NoPublicKey));
        assert_eq!(verify_manifest(b"{}", b"00", &[0u8; 64]), Err(UpdateError::NoPublicKey));
    }

    #[test]
    fn builtin_public_key_is_set_and_matches_android() {
        assert!(PUBLIC_KEY.iter().any(|b| *b != 0));
        let kt = include_str!("../../../../android/app/src/main/java/app/ladder/update/UpdateChecker.kt");
        assert!(kt.contains(&format!("PUBLIC_KEY_HEX = \"{}\"", crypto::hex(&PUBLIC_KEY))), "兩個平台內建的公鑰要是同一把");
    }

    #[test]
    fn checks_are_daily() {
        let now = Utc::now();
        let mut s = State::default();
        assert!(s.due(now));
        let m = Manifest {
            product: PRODUCT.into(),
            version: "0.2.0".into(),
            published: "2026-11-29".into(),
            windows: InstallerInfo { file: "Ladder0050-Setup-0.2.0.exe".into(), size: 1, sha256: "0".repeat(64) },
            android: None,
            notes: BTreeMap::new(),
        };
        s.record(now, &m);
        assert!(!s.due(now + Duration::hours(23)));
        assert!(s.due(now + Duration::hours(24)));
        assert!(s.due(now - Duration::hours(1)), "時鐘倒退也要能再查");
        let mut older = m.clone();
        older.version = "0.1.0".into();
        s.record(now, &older);
        assert_eq!(s.latest.unwrap().version, "0.2.0", "看過的最新版本不被舊版蓋掉");
    }
}
