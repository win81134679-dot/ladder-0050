use std::path::{Path, PathBuf};

use ladder_admin as admin;

fn tempdir() -> tempfile::TempDir {
    let base = PathBuf::from(env!("CARGO_TARGET_TMPDIR"));
    std::fs::create_dir_all(&base).unwrap();
    tempfile::tempdir_in(base).unwrap()
}

struct Signed {
    _dir: tempfile::TempDir,
    key: PathBuf,
    public: ladder_core::crypto::PublicKey,
    manifest: PathBuf,
    sig: PathBuf,
}

fn signed_release(version: &str) -> Signed {
    let dir = tempdir();
    let d = dir.path();
    let key = d.join("keys").join(admin::KEY_FILE);
    let public = admin::keygen(&key).unwrap();
    let exe = d.join(admin::windows_file(version));
    let apk = d.join(admin::android_file(version));
    std::fs::write(&exe, vec![7u8; 4096]).unwrap();
    std::fs::write(&apk, vec![9u8; 2048]).unwrap();
    let notes = [("zh-TW".to_string(), "第一版".to_string())].into();
    let m = admin::build_manifest(version, &exe, &apk, notes, "2026-11-30T12:00:00+08:00".into()).unwrap();
    let manifest = d.join("update.json");
    admin::write_manifest(&m, &manifest).unwrap();
    let sig = d.join("update.sig");
    admin::sign_file(&key, &manifest, &sig, &public).unwrap();
    Signed { _dir: dir, key, public, manifest, sig }
}

fn flip_one_byte(path: &Path, at: usize) {
    let mut b = std::fs::read(path).unwrap();
    b[at] ^= 0x01;
    std::fs::write(path, b).unwrap();
}

#[test]
fn signed_manifest_verifies_with_its_key() {
    let s = signed_release("0.2.0");
    let m = admin::verify_files(&s.manifest, &s.sig, &s.public).unwrap();
    assert_eq!(m.version, "0.2.0");
    assert_eq!(m.windows.file, "Ladder0050-Setup-0.2.0.exe");
    assert_eq!(m.windows.size, 4096);
    assert_eq!(m.android.unwrap().file, "ladder-0050-0.2.0.apk");
    assert_eq!(admin::public_of_file(&s.key).unwrap(), s.public);
}

#[test]
fn one_changed_byte_in_manifest_or_signature_fails() {
    let s = signed_release("0.2.0");
    let len = std::fs::read(&s.manifest).unwrap().len();
    flip_one_byte(&s.manifest, len / 2);
    assert!(admin::verify_files(&s.manifest, &s.sig, &s.public).unwrap_err().contains("簽章不對"));

    let s = signed_release("0.2.0");
    flip_one_byte(&s.sig, 10);
    assert!(admin::verify_files(&s.manifest, &s.sig, &s.public).is_err(), "簽章改一個 hex 字元也不能過");
}

#[test]
fn signature_from_another_key_fails_and_signing_with_the_wrong_key_is_refused() {
    let a = signed_release("0.2.0");
    let b = signed_release("0.2.0");
    assert!(admin::verify_files(&a.manifest, &a.sig, &b.public).unwrap_err().contains("簽章不對"));
    let out = a.manifest.with_file_name("other.sig");
    let err = admin::sign_file(&b.key, &a.manifest, &out, &a.public).unwrap_err();
    assert!(err.contains("不是同一對"), "{err}");
    assert!(!out.exists(), "拒絕時不留下簽章檔");
}

#[test]
fn keygen_never_overwrites_an_existing_key() {
    let s = signed_release("0.2.0");
    let before = std::fs::read(&s.key).unwrap();
    assert!(admin::keygen(&s.key).unwrap_err().contains("已存在"));
    assert_eq!(std::fs::read(&s.key).unwrap(), before);
}

#[test]
fn file_names_must_follow_the_version() {
    let dir = tempdir();
    let exe = dir.path().join("Ladder0050-Setup-0.1.0.exe");
    let apk = dir.path().join(admin::android_file("0.2.0"));
    std::fs::write(&exe, b"x").unwrap();
    std::fs::write(&apk, b"y").unwrap();
    let notes = [("zh-TW".to_string(), "x".to_string())].into();
    assert!(admin::build_manifest("0.2.0", &exe, &apk, notes, String::new()).unwrap_err().contains("Ladder0050-Setup-0.2.0.exe"));
    for bad in ["v0.2.0", "0.2", "0.2.0-rc1"] {
        assert!(admin::build_manifest(bad, &exe, &apk, Default::default(), String::new()).is_err(), "{bad}");
    }
}
