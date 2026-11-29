//! 0050 加減碼的核心（Windows 版）：引擎、FinLab 資料、備份檔、Firebase 同步、更新檢查。沒有 GUI。
//! 跟 Android 版各寫一份、不共用程式；兩邊都要過 `docs\vectors\` 與 `docs\同步與更新.md`。

pub mod backup;
pub mod crypto;
pub mod engine;
pub mod feather;
pub mod finlab;
pub mod indicators;
pub mod ledger;
pub mod model;
pub mod net;
pub mod oauth;
pub mod paths;
pub mod quote;
pub mod sync;
pub mod update;
