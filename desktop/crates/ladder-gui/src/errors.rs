//! 核心的錯誤翻成畫面上一句話：先講發生什麼、再講怎麼辦。token 不會出現在這些字裡（核心已遮掉）。

use ladder_core::finlab::FinlabError;
use ladder_core::net::NetError;
use ladder_core::oauth::OAuthError;
use ladder_core::quote::QuoteError;
use ladder_core::sync::SyncError;
use ladder_core::update::UpdateError;

pub fn finlab(e: &FinlabError) -> String {
    match e {
        FinlabError::Unauthorized(_) => "token 無效：到設定重貼 FinLab token".into(),
        FinlabError::Quota(_) => "FinLab 今天的下載額度用完了，明天再試".into(),
        FinlabError::Network(n) => format!("連不上 FinLab（{}），檢查網路後再按更新", net(n)),
        FinlabError::NoData(_) => "FinLab 沒有 0050 的資料".into(),
        FinlabError::BadResponse(_) | FinlabError::Feather(_) => format!("FinLab 回的資料看不懂：{e}"),
    }
}

fn net(e: &NetError) -> String {
    match e {
        NetError::Connect(_) => "連線失敗或逾時".into(),
        other => other.to_string(),
    }
}

/// 這一版的 firebase.json 沒帶桌面 OAuth 用戶端。
pub const NO_GOOGLE_CLIENT: &str = "這版沒有設定 Google 登入";
pub const SIGN_IN_CANCELLED: &str = "已取消登入";
pub const SIGN_IN_AGAIN: &str = "請重新用 Google 登入";

pub fn sync(e: &SyncError) -> String {
    match e {
        SyncError::NotSignedIn => "請先用 Google 登入".into(),
        SyncError::SignedOut(_) => SIGN_IN_AGAIN.into(),
        SyncError::Google(OAuthError::Cancelled) => SIGN_IN_CANCELLED.into(),
        SyncError::Google(OAuthError::Denied) => "在 Google 的畫面取消了登入；要同步就再按一次「用 Google 登入」".into(),
        SyncError::Google(OAuthError::TimedOut) => "5 分鐘內沒有在瀏覽器完成登入，請再按一次「用 Google 登入」".into(),
        SyncError::Google(OAuthError::StateMismatch) => "登入回傳對不上這次的登入，請再按一次「用 Google 登入」".into(),
        SyncError::Google(OAuthError::Token(_, code)) if code == "invalid_client" => "這版的 Google 登入設定不對（OAuth 用戶端），請更新程式".into(),
        SyncError::Google(OAuthError::Network(n)) => format!("連不上 Google（{}）", net(n)),
        SyncError::Google(other) => other.to_string(),
        SyncError::Auth(code) if code.starts_with("OPERATION_NOT_ALLOWED") => "Firebase 主控台還沒開 Google 登入".into(),
        SyncError::Auth(code) if code.starts_with("INVALID_IDP_RESPONSE") => "Firebase 不接受這次的 Google 登入，請再登入一次".into(),
        SyncError::Auth(code) if code.starts_with("API_KEY_INVALID") || code.contains("API key not valid") => "Web API 金鑰不對".into(),
        SyncError::Firestore(403, _) => "Firestore 拒絕：規則還沒貼，或專案 ID 不對".into(),
        SyncError::Firestore(404, _) => "找不到 Firestore 資料庫：主控台還沒建 Cloud Firestore".into(),
        SyncError::Network(n) => format!("連不上 Firebase（{}）", net(n)),
        other => other.to_string(),
    }
}

/// 沒有內建發行公鑰的版本是自己編的開發版；使用者看到的是結果（不會自動更新），不是公鑰這個內部詞。
pub const NO_PUBLIC_KEY: &str = "這是開發版，沒有自動更新";

pub fn update(e: &UpdateError) -> String {
    match e {
        UpdateError::NoPublicKey => NO_PUBLIC_KEY.into(),
        UpdateError::Io(e) => format!("安裝檔存不了或開不了（{e}）：按「到下載頁」自己下載安裝"),
        other => other.to_string(),
    }
}

pub fn quote(e: &QuoteError) -> String {
    match e {
        QuoteError::Network(n) => format!("盤中現價抓不到（{}）", net(n)),
        other => format!("盤中現價抓不到：{other}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn errors_say_what_to_do() {
        assert_eq!(finlab(&FinlabError::Unauthorized("bad".into())), "token 無效：到設定重貼 FinLab token");
        assert!(finlab(&FinlabError::Network(NetError::Connect(12002))).contains("檢查網路"));
        assert_eq!(sync(&SyncError::Auth("OPERATION_NOT_ALLOWED".into())), "Firebase 主控台還沒開 Google 登入");
        assert_eq!(sync(&SyncError::SignedOut("TOKEN_EXPIRED".into())), "請重新用 Google 登入");
        assert_eq!(sync(&SyncError::Google(OAuthError::Cancelled)), SIGN_IN_CANCELLED);
        assert_eq!(update(&UpdateError::NoPublicKey), "這是開發版，沒有自動更新");
        assert_eq!(update(&UpdateError::Io("存取被拒。 (os error 5)".into())), "安裝檔存不了或開不了（存取被拒。 (os error 5)）：按「到下載頁」自己下載安裝");
    }
}
