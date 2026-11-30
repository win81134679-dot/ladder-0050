//! 檔案放哪裡。`LADDER_APPDIR` 可以把程式資料夾換到別處（測試與試跑用，不碰真的 `%APPDATA%`）。

use std::path::PathBuf;

/// `%APPDATA%\ladder-0050`：設定、行情快取、更新檢查狀態、加密過的 Firebase refreshToken。
pub fn app_dir() -> PathBuf {
    if let Some(d) = std::env::var_os("LADDER_APPDIR") {
        return PathBuf::from(d);
    }
    let base = std::env::var_os("APPDATA").map(PathBuf::from).unwrap_or_else(|| PathBuf::from("."));
    base.join("ladder-0050")
}

/// 程式目前的完整狀態（跟備份檔同一個形狀，含 token）。
pub fn state_file() -> PathBuf {
    app_dir().join("state.json")
}

pub fn market_cache() -> PathBuf {
    app_dir().join("market.json")
}

pub fn update_state() -> PathBuf {
    app_dir().join("update-state.json")
}

/// 這台的同步記錄（上次同步的雲端版本、有沒有改過），不進備份。
pub fn sync_state() -> PathBuf {
    app_dir().join("sync-state.json")
}

/// Google 登入後 Firebase 給的 refreshToken（DPAPI 加密）；GUI 與 ladder.exe 共用這一份。
pub fn firebase_session() -> PathBuf {
    app_dir().join("firebase-session.bin")
}

/// `%USERPROFILE%\Documents\0050加減碼\backup.json`：自動備份，換電腦時拿這份匯入。
pub fn backup_file() -> PathBuf {
    if let Some(d) = std::env::var_os("LADDER_BACKUP_DIR") {
        return PathBuf::from(d).join("backup.json");
    }
    let home = std::env::var_os("USERPROFILE").map(PathBuf::from).unwrap_or_else(|| PathBuf::from("."));
    home.join("Documents").join("0050加減碼").join("backup.json")
}
