//! 備份檔 `backup.json`：跟 Android 同一個形狀（`docs\同步與更新.md`）。
//! 讀：缺的欄位用預設、多的欄位忽略、`version` 比自己新就拒絕；寫：先寫暫存檔再改名。

use std::path::Path;

use chrono::{DateTime, FixedOffset, SecondsFormat};

use crate::model::BackupPayload;

pub const VERSION: i32 = 1;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BackupError {
    Io(String),
    Json(String),
    /// 備份是比這個程式新的版本做的。
    TooNew(i64),
}

impl std::fmt::Display for BackupError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            BackupError::Io(e) => write!(f, "讀寫備份檔失敗：{e}"),
            BackupError::Json(e) => write!(f, "備份檔內容看不懂：{e}"),
            BackupError::TooNew(v) => write!(f, "這份備份是新版程式做的（格式 {v}，這個程式只認得到 {VERSION}），請先更新程式"),
        }
    }
}

impl std::error::Error for BackupError {}

pub fn parse(bytes: &[u8]) -> Result<BackupPayload, BackupError> {
    let value: serde_json::Value = serde_json::from_slice(bytes).map_err(|e| BackupError::Json(e.to_string()))?;
    // 先看版本：新版的格式可能根本解不進舊的結構，那時要說「請更新」而不是「看不懂」。
    if let Some(v) = value.get("version").and_then(|v| v.as_i64())
        && v > VERSION as i64
    {
        return Err(BackupError::TooNew(v));
    }
    serde_json::from_value(value).map_err(|e| BackupError::Json(e.to_string()))
}

pub fn to_json(p: &BackupPayload) -> Vec<u8> {
    serde_json::to_vec_pretty(p).expect("BackupPayload 一定序列化得出來")
}

/// 寫到同一個資料夾的暫存檔再改名：寫到一半當掉時，舊的那份還在。
pub fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), BackupError> {
    let io = |e: std::io::Error| BackupError::Io(e.to_string());
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).map_err(io)?;
    }
    let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
    let tmp = path.with_file_name(format!("{name}.tmp"));
    std::fs::write(&tmp, bytes).map_err(io)?;
    std::fs::rename(&tmp, path).map_err(io)
}

pub fn load(path: &Path) -> Result<BackupPayload, BackupError> {
    let bytes = std::fs::read(path).map_err(|e| BackupError::Io(format!("{}：{e}", path.display())))?;
    parse(&bytes)
}

pub fn save(path: &Path, p: &BackupPayload) -> Result<(), BackupError> {
    write_atomic(path, &to_json(p))
}

pub fn now_iso() -> String {
    let now: DateTime<FixedOffset> = chrono::Local::now().fixed_offset();
    now.to_rfc3339_opts(SecondsFormat::Secs, false)
}

/// 給檔案或雲端的那一份：蓋上匯出時間，使用者關掉「備份含 token」時拿掉 FinLab token。
pub fn for_export(state: &BackupPayload, exported_at: &str) -> BackupPayload {
    let mut p = state.clone();
    p.version = VERSION;
    p.exported_at = exported_at.to_string();
    if !p.settings.include_token_in_backup {
        p.settings.finlab_token.clear();
    }
    p
}

/// 程式自己的狀態檔；不存在就是全新安裝，用預設值。
pub fn load_state(path: &Path) -> Result<BackupPayload, BackupError> {
    if !path.exists() {
        return Ok(BackupPayload::default());
    }
    load(path)
}
