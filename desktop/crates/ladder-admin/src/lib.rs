//! 發行者工具的本體（`main.rs` 只是參數外殼）。不放進安裝程式：私鑰只在發行者電腦的 `keys\`。
//! 簽章用的是 `ladder-core::crypto`（Windows CNG），跟程式驗章是同一份實作。

use std::collections::BTreeMap;
use std::io::Write;
use std::path::{Path, PathBuf};

use ladder_core::crypto::{self, PrivateKey, PublicKey};
use ladder_core::update::{self, InstallerInfo, Manifest};

pub const KEY_FILE: &str = "update-signing.key";

/// 專案根的 `keys\update-signing.key`。這支工具不發佈，路徑編進去沒關係。
pub fn default_key_path() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join(r"..\..\..\keys").join(KEY_FILE)
}

pub fn windows_file(version: &str) -> String {
    format!("Ladder0050-Setup-{version}.exe")
}

pub fn android_file(version: &str) -> String {
    format!("ladder-0050-{version}.apk")
}

/// 產生一把新私鑰寫到 `out`（hex 文字）。檔案已存在就拒絕：發佈過的鑰匙被蓋掉，已安裝的程式再也收不到更新。
pub fn keygen(out: &Path) -> Result<PublicKey, String> {
    if out.exists() {
        return Err(format!("{} 已存在，不蓋掉（換了鑰匙，已安裝的程式就再也收不到更新）", out.display()));
    }
    if let Some(dir) = out.parent() {
        std::fs::create_dir_all(dir).map_err(|e| format!("建不了 {}：{e}", dir.display()))?;
    }
    let private = crypto::generate()?;
    let mut f = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(out)
        .map_err(|e| format!("寫不了 {}：{e}", out.display()))?;
    writeln!(f, "{}", crypto::hex(&private)).map_err(|e| e.to_string())?;
    f.sync_all().map_err(|e| e.to_string())?;
    Ok(crypto::public_of(&private))
}

pub fn read_private(path: &Path) -> Result<PrivateKey, String> {
    let text = std::fs::read_to_string(path).map_err(|e| format!("讀不到私鑰 {}：{e}", path.display()))?;
    let bytes = crypto::unhex(&text).ok_or_else(|| format!("{} 不是 hex", path.display()))?;
    bytes.try_into().map_err(|_| format!("{} 長度不對（要 96 bytes）", path.display()))
}

pub fn public_of_file(path: &Path) -> Result<PublicKey, String> {
    Ok(crypto::public_of(&read_private(path)?))
}

/// 版本號只收 `x.y.z`（不帶 v）：tag 是 `v<版本>`，安裝檔名也照它取。
fn check_version(version: &str) -> Result<(), String> {
    let three = version.split('.').count() == 3 && version.split('.').all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()));
    if three { Ok(()) } else { Err(format!("版本號要寫成 x.y.z：{version}")) }
}

fn info(path: &Path, expected_name: &str) -> Result<InstallerInfo, String> {
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
    if name != expected_name {
        return Err(format!("檔名要是 {expected_name}（程式照這個名字找 release 附件）：{}", path.display()));
    }
    let bytes = std::fs::read(path).map_err(|e| format!("讀不到 {}：{e}", path.display()))?;
    Ok(InstallerInfo { file: name.to_string(), size: bytes.len() as u64, sha256: crypto::hex(&crypto::sha256(&bytes)) })
}

/// notes 檔：`{"zh-TW": "…", …}`，一定要有繁中。
pub fn read_notes(path: &Path) -> Result<BTreeMap<String, String>, String> {
    let bytes = std::fs::read(path).map_err(|e| format!("讀不到 {}：{e}", path.display()))?;
    let notes: BTreeMap<String, String> = serde_json::from_slice(&bytes).map_err(|e| format!("{} 要是 {{\"zh-TW\": \"…\"}}：{e}", path.display()))?;
    if notes.get("zh-TW").is_none_or(|s| s.trim().is_empty()) {
        return Err(format!("{} 沒有 zh-TW 的說明", path.display()));
    }
    Ok(notes)
}

pub fn build_manifest(version: &str, windows: &Path, android: &Path, notes: BTreeMap<String, String>, published: String) -> Result<Manifest, String> {
    check_version(version)?;
    Ok(Manifest {
        product: update::PRODUCT.into(),
        version: version.into(),
        published,
        windows: info(windows, &windows_file(version))?,
        android: Some(info(android, &android_file(version))?),
        notes,
    })
}

pub fn write_manifest(m: &Manifest, out: &Path) -> Result<(), String> {
    let json = serde_json::to_vec_pretty(m).map_err(|e| e.to_string())?;
    std::fs::write(out, json).map_err(|e| format!("寫不了 {}：{e}", out.display()))
}

/// 替 `manifest` 的原始位元組簽章寫到 `out`。私鑰要跟 `expected`（平常是程式內建的公鑰）同一對，簽完先自己驗一次。
pub fn sign_file(key: &Path, manifest: &Path, out: &Path, expected: &PublicKey) -> Result<(), String> {
    let private = read_private(key)?;
    if &crypto::public_of(&private) != expected {
        return Err(format!("{} 跟程式內建的公鑰不是同一對：這樣簽的 update.json 已安裝的程式不認", key.display()));
    }
    let bytes = std::fs::read(manifest).map_err(|e| format!("讀不到 {}：{e}", manifest.display()))?;
    let sig = update::sign_manifest(&bytes, &private)?;
    update::verify_manifest(&bytes, sig.as_bytes(), expected).map_err(|e| format!("簽完自己驗不過：{e}"))?;
    std::fs::write(out, sig).map_err(|e| format!("寫不了 {}：{e}", out.display()))
}

/// 用 `public` 驗 `update.json`＋`update.sig`，再檢查兩個平台的檔名都照版本號取。
pub fn verify_files(manifest: &Path, sig: &Path, public: &PublicKey) -> Result<Manifest, String> {
    let bytes = std::fs::read(manifest).map_err(|e| format!("讀不到 {}：{e}", manifest.display()))?;
    let sig = std::fs::read(sig).map_err(|e| format!("讀不到 {}：{e}", sig.display()))?;
    let m = update::verify_manifest(&bytes, &sig, public).map_err(|e| e.to_string())?;
    if m.windows.file != windows_file(&m.version) {
        return Err(format!("Windows 安裝檔名 {} 跟版本 {} 對不起來", m.windows.file, m.version));
    }
    match &m.android {
        Some(a) if a.file == android_file(&m.version) && a.sha256.len() == 64 => Ok(m),
        Some(a) => Err(format!("APK 檔名 {} 跟版本 {} 對不起來", a.file, m.version)),
        None => Err("update.json 沒有 android".into()),
    }
}
