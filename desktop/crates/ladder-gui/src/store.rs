//! 檔案放哪裡，與畫面自己的小狀態檔（不進備份：抓資料的次數、上次同步）。

use std::path::{Path, PathBuf};

use ladder_core::{backup, paths};
use serde::{Deserialize, Serialize};

use crate::schedule::FetchLog;

#[derive(Debug, Clone, PartialEq)]
pub struct Paths {
    pub app_dir: PathBuf,
    pub state: PathBuf,
    pub market: PathBuf,
    pub update_state: PathBuf,
    /// Google 登入後的 Firebase refreshToken（DPAPI 加密）。
    pub firebase_session: PathBuf,
    pub gui_state: PathBuf,
    /// 這台的同步記錄（雲端版本、dirty），不進備份。
    pub sync_state: PathBuf,
    /// 自動備份與匯入前的備份放這個資料夾。
    pub backup: PathBuf,
}

impl Paths {
    /// `--data-dir` 給了就全部放那裡（截圖、測試），否則照核心的位置（`%APPDATA%\ladder-0050`、文件\0050加減碼）。
    pub fn new(data_dir: Option<&Path>) -> Paths {
        match data_dir {
            Some(d) => Paths {
                app_dir: d.to_path_buf(),
                state: d.join("state.json"),
                market: d.join("market.json"),
                update_state: d.join("update-state.json"),
                firebase_session: d.join("firebase-session.bin"),
                gui_state: d.join("gui-state.json"),
                sync_state: d.join("sync-state.json"),
                backup: d.join("backup").join("backup.json"),
            },
            None => Paths {
                app_dir: paths::app_dir(),
                state: paths::state_file(),
                market: paths::market_cache(),
                update_state: paths::update_state(),
                firebase_session: paths::firebase_session(),
                gui_state: paths::app_dir().join("gui-state.json"),
                sync_state: paths::sync_state(),
                backup: paths::backup_file(),
            },
        }
    }

    pub fn backup_dir(&self) -> PathBuf {
        self.backup.parent().map(Path::to_path_buf).unwrap_or_else(|| self.app_dir.clone())
    }
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct GuiState {
    pub fetch_log: FetchLog,
    /// FinLab 最後一次回報的額度（MB）。
    pub quota: Option<f64>,
    pub limit_size: Option<f64>,
}

impl GuiState {
    pub fn load(path: &Path) -> GuiState {
        std::fs::read(path).ok().and_then(|b| serde_json::from_slice(&b).ok()).unwrap_or_default()
    }

    pub fn save(&self, path: &Path) -> Result<(), backup::BackupError> {
        backup::write_atomic(path, &serde_json::to_vec_pretty(self).expect("GuiState 一定序列化得出來"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn data_dir_keeps_everything_inside_it() {
        let dir = Path::new(r"C:\tmp\demo");
        let p = Paths::new(Some(dir));
        for f in [&p.state, &p.market, &p.update_state, &p.firebase_session, &p.gui_state, &p.sync_state, &p.backup] {
            assert!(f.starts_with(dir), "{}", f.display());
        }
        assert_eq!(p.backup_dir(), dir.join("backup"));
    }

    #[test]
    fn gui_state_survives_a_round_trip_and_tolerates_garbage() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("gui-state.json");
        let s = GuiState { quota: Some(143.0), limit_size: Some(5000.0), ..GuiState::default() };
        s.save(&path).unwrap();
        assert_eq!(GuiState::load(&path), s);
        std::fs::write(&path, b"not json").unwrap();
        assert_eq!(GuiState::load(&path), GuiState::default());
    }

    #[test]
    fn old_gui_state_with_the_retired_pending_buy_field_still_loads() {
        let tmp = tempfile::tempdir().unwrap();
        let path = tmp.path().join("gui-state.json");
        std::fs::write(&path, br#"{"quota":143.0,"pendingBuy":{"date":"2026-11-25","shares":123.0,"amount":11000.0}}"#).unwrap();
        assert_eq!(GuiState::load(&path).quota, Some(143.0));
    }
}
