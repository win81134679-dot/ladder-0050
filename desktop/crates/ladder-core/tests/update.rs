//! 更新流程端到端：本機假的 GitHub＋真的 WinHTTP、真的簽章驗證。

mod common;

use std::sync::atomic::AtomicBool;

use common::{Resp, Server};
use ladder_core::crypto;
use ladder_core::update::{self, InstallerInfo, Manifest, UpdateError};

struct Release {
    server: Server,
    public: crypto::PublicKey,
    installer: Vec<u8>,
}

fn info(file: String, bytes: &[u8]) -> InstallerInfo {
    InstallerInfo { file, size: bytes.len() as u64, sha256: crypto::hex(&crypto::sha256(bytes)) }
}

fn manifest(version: &str, installer: &[u8]) -> Manifest {
    Manifest {
        product: "ladder-0050".into(),
        version: version.into(),
        published: "2026-11-30".into(),
        windows: info(format!("Ladder0050-Setup-{version}.exe"), installer),
        android: Some(info(format!("ladder-0050-{version}.apk"), b"apk")),
        notes: [("zh-TW".to_string(), "加入每月入金".to_string())].into(),
    }
}

fn publish(tag: &str, version: &str) -> Release {
    let server = Server::start();
    let private = crypto::generate().unwrap();
    let public = crypto::public_of(&private);
    let installer: Vec<u8> = (0..300_000u32).map(|i| (i * 7 % 251) as u8).collect();
    let m = manifest(version, &installer);
    let json = serde_json::to_vec_pretty(&m).unwrap();
    let sig = update::sign_manifest(&json, &private).unwrap();
    let b = &server.base;
    let release = serde_json::json!({
        "tag_name": tag, "draft": false, "prerelease": false,
        "assets": [
            {"name": "update.json", "size": json.len(), "browser_download_url": format!("{b}/dl/update.json")},
            {"name": "update.sig", "size": sig.len(), "browser_download_url": format!("{b}/dl/update.sig")},
            {"name": m.windows.file, "size": installer.len(), "browser_download_url": format!("{b}/dl/installer")},
        ]
    });
    server.put("/api", Resp::json(200, release));
    server.redirect("/dl/update.json", "/files/update.json");
    server.put("/files/update.json", Resp::new(200, json));
    server.put("/dl/update.sig", Resp::new(200, sig));
    server.redirect("/dl/installer", "/files/installer");
    server.put("/files/installer", Resp::new(200, installer.clone()));
    Release { server, public, installer }
}

fn api(r: &Release) -> String {
    r.server.url("/api")
}

#[test]
fn newer_release_is_found_downloaded_and_verified() {
    let r = publish("v0.3.0", "0.3.0");
    let a = update::check(&api(&r), &r.public, "0.2.0").unwrap();
    assert!(a.newer);
    assert_eq!(a.manifest.version, "0.3.0");
    assert_eq!(a.manifest.notes_for("zh-TW"), Some("加入每月入金"));
    assert_eq!(a.manifest.android.as_ref().unwrap().file, "ladder-0050-0.3.0.apk");
    let dir = common::tempdir();
    let mut last = (0, 0);
    let path = update::download(&a, dir.path(), &AtomicBool::new(false), &mut |n, t| last = (n, t)).unwrap();
    assert_eq!(std::fs::read(&path).unwrap(), r.installer);
    assert_eq!(last, (r.installer.len() as u64, r.installer.len() as u64));
    assert_eq!(path.file_name().unwrap(), "Ladder0050-Setup-0.3.0.exe");
    assert!(!dir.path().join("Ladder0050-Setup-0.3.0.exe.part").exists());
    assert!(!update::check(&api(&r), &r.public, "0.3.0").unwrap().newer, "同版本不算更新");
}

#[test]
fn manifest_signed_by_someone_else_or_edited_is_refused() {
    let r = publish("v0.3.0", "0.3.0");
    let stranger = crypto::public_of(&crypto::generate().unwrap());
    assert_eq!(update::check(&api(&r), &stranger, "0.2.0"), Err(UpdateError::BadSignature));
    let evil = manifest("0.3.0", b"something else");
    r.server.put("/files/update.json", Resp::new(200, serde_json::to_vec_pretty(&evil).unwrap()));
    assert_eq!(update::check(&api(&r), &r.public, "0.2.0"), Err(UpdateError::BadSignature), "換掉 update.json 但沿用舊簽章");
}

#[test]
fn signature_from_another_product_prefix_is_refused() {
    let r = publish("v0.3.0", "0.3.0");
    let private = crypto::generate().unwrap();
    let json = serde_json::to_vec_pretty(&manifest("0.3.0", &r.installer)).unwrap();
    let foreign = crypto::hex(&crypto::sign_in(b"SWEEP-UPDATE\0", &private, &json).unwrap());
    r.server.put("/files/update.json", Resp::new(200, json));
    r.server.put("/dl/update.sig", Resp::new(200, foreign));
    assert_eq!(update::check(&api(&r), &crypto::public_of(&private), "0.2.0"), Err(UpdateError::BadSignature));
}

#[test]
fn tag_must_match_signed_version() {
    let r = publish("v9.9.9", "0.3.0");
    assert!(matches!(update::check(&api(&r), &r.public, "0.2.0"), Err(UpdateError::BadRelease(_))));
}

#[test]
fn missing_release_is_reported_not_a_crash() {
    let r = publish("v0.3.0", "0.3.0");
    assert_eq!(update::check(&r.server.url("/nothing-here"), &r.public, "0.2.0"), Err(UpdateError::NoRelease));
    r.server.put("/files/update.json", Resp::new(404, "gone"));
    assert!(matches!(update::check(&api(&r), &r.public, "0.2.0"), Err(UpdateError::Network(e)) if e.contains("404")));
}

#[test]
fn swapped_installer_is_refused_and_not_left_behind() {
    let r = publish("v0.3.0", "0.3.0");
    let a = update::check(&api(&r), &r.public, "0.2.0").unwrap();
    let mut swapped = r.installer.clone();
    swapped[1000] ^= 0xff;
    r.server.put("/files/installer", Resp::new(200, swapped));
    let dir = common::tempdir();
    let err = update::download(&a, dir.path(), &AtomicBool::new(false), &mut |_, _| {}).unwrap_err();
    assert!(matches!(err, UpdateError::BadDownload(_)), "{err:?}");
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0, "驗不過的檔不能留下來");
    r.server.put("/files/installer", Resp::new(200, vec![0u8; r.installer.len() + 10]));
    assert!(update::download(&a, dir.path(), &AtomicBool::new(false), &mut |_, _| {}).is_err(), "比宣稱的大就停");
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0, "下載到一半的 .part 也要清掉");
}

#[test]
fn older_release_is_never_downloaded() {
    let r = publish("v0.1.0", "0.1.0");
    let a = update::check(&api(&r), &r.public, "0.2.0").unwrap();
    assert!(!a.newer);
    let dir = common::tempdir();
    assert_eq!(update::download(&a, dir.path(), &AtomicBool::new(false), &mut |_, _| {}), Err(UpdateError::NotNewer));
    assert_eq!(update::launch_installer(&dir.path().join("x.exe"), &a), Err(UpdateError::NotNewer));
}

#[test]
fn verified_download_is_reused_and_old_installers_are_removed() {
    let r = publish("v0.3.0", "0.3.0");
    let a = update::check(&api(&r), &r.public, "0.2.0").unwrap();
    let dir = common::tempdir();
    std::fs::write(dir.path().join("Ladder0050-Setup-0.2.5.exe"), b"old").unwrap();
    let first = update::download(&a, dir.path(), &AtomicBool::new(false), &mut |_, _| {}).unwrap();
    assert!(!dir.path().join("Ladder0050-Setup-0.2.5.exe").exists(), "舊版安裝檔要清掉");
    r.server.put("/files/installer", Resp::new(200, b"server is gone".to_vec()));
    let again = update::download(&a, dir.path(), &AtomicBool::new(false), &mut |_, _| {}).unwrap();
    assert_eq!(first, again);
    assert_eq!(std::fs::read(&again).unwrap(), r.installer, "已經驗過的檔直接用，不重新下載");
}

#[test]
fn cancel_stops_the_download() {
    let r = publish("v0.3.0", "0.3.0");
    let a = update::check(&api(&r), &r.public, "0.2.0").unwrap();
    let dir = common::tempdir();
    assert_eq!(update::download(&a, dir.path(), &AtomicBool::new(true), &mut |_, _| {}).unwrap_err(), UpdateError::Cancelled);
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);
}

/// `docs\vectors\update_sample.*`：0.1.0 發佈 dry-run 的產物，ladder-admin 用真的發行私鑰簽的。
#[test]
fn release_signed_by_ladder_admin_is_accepted_with_the_builtin_key() {
    let json = std::fs::read(common::vectors("update_sample.json")).unwrap();
    let sig = std::fs::read(common::vectors("update_sample.sig")).unwrap();
    let m = update::verify_manifest(&json, &sig, &update::PUBLIC_KEY).unwrap();
    let mut tampered = json.clone();
    tampered[json.len() / 2] ^= 1;
    assert_eq!(update::verify_manifest(&tampered, &sig, &update::PUBLIC_KEY), Err(UpdateError::BadSignature), "改一個位元組就不能過");

    let server = Server::start();
    let b = &server.base;
    let android = m.android.clone().unwrap();
    let release = serde_json::json!({
        "tag_name": format!("v{}", m.version), "draft": false, "prerelease": false,
        "assets": [
            {"name": "update.json", "size": json.len(), "browser_download_url": format!("{b}/dl/update.json")},
            {"name": "update.sig", "size": sig.len(), "browser_download_url": format!("{b}/dl/update.sig")},
            {"name": m.windows.file, "size": m.windows.size, "browser_download_url": format!("{b}/dl/setup")},
            {"name": android.file, "size": android.size, "browser_download_url": format!("{b}/dl/apk")},
        ]
    });
    server.put("/api", Resp::json(200, release));
    server.put("/dl/update.json", Resp::new(200, json.clone()));
    server.put("/dl/update.sig", Resp::new(200, sig.clone()));
    let a = update::check(&server.url("/api"), &update::PUBLIC_KEY, "0.0.9").unwrap();
    assert!(a.newer);
    assert_eq!(a.manifest, m);
    assert_eq!(a.installer_url, format!("{b}/dl/setup"));
}

#[test]
fn redirect_to_a_host_off_the_list_is_not_followed() {
    let r = publish("v0.3.0", "0.3.0");
    r.server.put("/dl/update.json", Resp { status: 302, headers: vec![("Location".into(), "https://evil.example/update.json".into())], body: vec![] });
    assert!(matches!(update::check(&api(&r), &r.public, "0.2.0"), Err(UpdateError::Network(e)) if e.contains("evil.example")));
}

/// 下載資料夾在使用者的「下載」底下，看得到也可能放了別的東西：只清自己的舊安裝檔。
#[test]
fn cleanup_only_removes_our_own_installers() {
    let r = publish("v0.3.0", "0.3.0");
    let a = update::check(&api(&r), &r.public, "0.2.0").unwrap();
    let dir = common::tempdir();
    let (ours, theirs) = (["Ladder0050-Setup-0.2.5.exe", "Ladder0050-Setup-0.2.9.exe.part"], ["other-tool.exe", "movie.part", "backup.json"]);
    for name in ours.iter().chain(&theirs) {
        std::fs::write(dir.path().join(name), b"x").unwrap();
    }
    update::download(&a, dir.path(), &AtomicBool::new(false), &mut |_, _| {}).unwrap();
    for name in theirs {
        assert!(dir.path().join(name).exists(), "{name} 不是我們的檔，不能刪");
    }
    for name in ours {
        assert!(!dir.path().join(name).exists(), "{name} 是舊的安裝檔，要清掉");
    }
}

/// 0.2.6 實機：安裝版以一般權限執行，卻把安裝檔下載到 `Program Files\Ladder0050\updates`（只有系統管理員寫得進去），
/// 按「下載並安裝」回「存取被拒。 (os error 5)」。下載位置要在使用者自己的資料夾。
#[test]
fn installed_copy_downloads_to_the_users_own_folder_not_program_files() {
    let root = common::tempdir();
    let pf = root.path().join("Program Files");
    let app = pf.join("Ladder0050");
    let profile = root.path().join("Users").join("me");
    let copied = profile.join("Desktop").join("portable");
    for d in [&app, &copied] {
        std::fs::create_dir_all(d).unwrap();
    }
    let dir = update::download_dir_for(&app, &pf, &profile).expect("安裝版要有下載位置");
    assert!(dir.starts_with(&profile), "{} 要在使用者自己的資料夾底下", dir.display());
    assert!(!dir.starts_with(&pf), "{} 不能在 Program Files 底下（一般權限寫不進去）", dir.display());
    assert_eq!(update::download_dir_for(&copied, &pf, &profile), None, "不是裝在 Program Files 的（開發版、被複製走的）不自己更新");

    let r = publish("v0.3.0", "0.3.0");
    let a = update::check(&api(&r), &r.public, "0.2.0").unwrap();
    let path = update::download(&a, &dir, &AtomicBool::new(false), &mut |_, _| {}).unwrap();
    assert_eq!(path, dir.join("Ladder0050-Setup-0.3.0.exe"));
    assert_eq!(std::fs::read(&path).unwrap(), r.installer);
}
