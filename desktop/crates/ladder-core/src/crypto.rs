//! 簽章、雜湊與亂數：Windows 內建的 CNG（bcrypt.dll）ECDSA P-256＋SHA-256＋系統亂數，不帶第三方密碼學套件。
//! 更新資訊用它簽；程式裡只放公鑰，私鑰只在發行者電腦的 `keys\`。Google 登入的 PKCE 也用這裡的 SHA-256 與亂數。

use sha2::{Digest, Sha256};
use windows_sys::Win32::Foundation::NTSTATUS;
use windows_sys::Win32::Security::Cryptography::{
    BCRYPT_ECCPRIVATE_BLOB, BCRYPT_ECCPUBLIC_BLOB, BCRYPT_ECDSA_P256_ALG_HANDLE, BCRYPT_ECDSA_PRIVATE_P256_MAGIC,
    BCRYPT_ECDSA_PUBLIC_P256_MAGIC, BCRYPT_KEY_HANDLE, BCRYPT_USE_SYSTEM_PREFERRED_RNG, BCryptDestroyKey, BCryptExportKey,
    BCryptFinalizeKeyPair, BCryptGenRandom, BCryptGenerateKeyPair, BCryptImportKeyPair, BCryptSignHash, BCryptVerifySignature,
};

/// 公鑰：X‖Y。
pub type PublicKey = [u8; 64];
/// 私鑰：X‖Y‖d（CNG 的 ECCPRIVATEBLOB 去掉 8 bytes 檔頭）。
pub type PrivateKey = [u8; 96];
/// 簽章：r‖s。
pub type Signature = [u8; 64];

/// 簽章前加上用途前綴：別的程式（淨機 Sweep 用的是同一種演算法）的簽章不可能被拿來當這裡的更新資訊簽章。
pub const DOMAIN_UPDATE: &[u8] = b"LADDER-UPDATE\0";

const COORD: u32 = 32;

pub fn sha256(data: &[u8]) -> [u8; 32] {
    Sha256::digest(data).into()
}

struct Key(BCRYPT_KEY_HANDLE);

impl Drop for Key {
    fn drop(&mut self) {
        unsafe { BCryptDestroyKey(self.0) };
    }
}

fn ok(status: NTSTATUS, what: &str) -> Result<(), String> {
    if status >= 0 { Ok(()) } else { Err(format!("{what} 失敗（NTSTATUS 0x{:08X}）", status as u32)) }
}

fn blob(magic: u32, part: &[u8]) -> Vec<u8> {
    let mut b = Vec::with_capacity(8 + part.len());
    b.extend(magic.to_le_bytes());
    b.extend(COORD.to_le_bytes());
    b.extend_from_slice(part);
    b
}

fn import(kind: windows_sys::core::PCWSTR, blob: &[u8]) -> Result<Key, String> {
    let mut h: BCRYPT_KEY_HANDLE = std::ptr::null_mut();
    let st = unsafe {
        BCryptImportKeyPair(BCRYPT_ECDSA_P256_ALG_HANDLE, std::ptr::null_mut(), kind, &mut h, blob.as_ptr(), blob.len() as u32, 0)
    };
    ok(st, "匯入金鑰")?;
    Ok(Key(h))
}

/// 產生一把新的私鑰。只給發行工具與測試用。
pub fn generate() -> Result<PrivateKey, String> {
    let mut h: BCRYPT_KEY_HANDLE = std::ptr::null_mut();
    ok(unsafe { BCryptGenerateKeyPair(BCRYPT_ECDSA_P256_ALG_HANDLE, &mut h, 256, 0) }, "產生金鑰")?;
    let key = Key(h);
    ok(unsafe { BCryptFinalizeKeyPair(key.0, 0) }, "產生金鑰")?;
    let mut out = [0u8; 8 + 96];
    let mut len = 0u32;
    let st = unsafe { BCryptExportKey(key.0, std::ptr::null_mut(), BCRYPT_ECCPRIVATE_BLOB, out.as_mut_ptr(), out.len() as u32, &mut len, 0) };
    ok(st, "匯出金鑰")?;
    if len as usize != out.len() {
        return Err(format!("匯出的私鑰長度不對（{len}）"));
    }
    let mut private = [0u8; 96];
    private.copy_from_slice(&out[8..]);
    Ok(private)
}

pub fn public_of(private: &PrivateKey) -> PublicKey {
    let mut p = [0u8; 64];
    p.copy_from_slice(&private[..64]);
    p
}

pub fn sign(private: &PrivateKey, message: &[u8]) -> Result<Signature, String> {
    let key = import(BCRYPT_ECCPRIVATE_BLOB, &blob(BCRYPT_ECDSA_PRIVATE_P256_MAGIC, private))?;
    let hash = sha256(message);
    let mut sig = [0u8; 64];
    let mut len = 0u32;
    let st = unsafe {
        BCryptSignHash(key.0, std::ptr::null(), hash.as_ptr(), hash.len() as u32, sig.as_mut_ptr(), sig.len() as u32, &mut len, 0)
    };
    ok(st, "簽章")?;
    if len != 64 {
        return Err(format!("簽章長度不對（{len}）"));
    }
    Ok(sig)
}

pub fn sign_in(domain: &[u8], private: &PrivateKey, message: &[u8]) -> Result<Signature, String> {
    sign(private, &[domain, message].concat())
}

pub fn verify_in(domain: &[u8], public: &PublicKey, message: &[u8], signature: &[u8]) -> bool {
    verify(public, &[domain, message].concat(), signature)
}

/// 簽章不對、長度不對、公鑰壞掉一律 false。
pub fn verify(public: &PublicKey, message: &[u8], signature: &[u8]) -> bool {
    if signature.len() != 64 {
        return false;
    }
    let Ok(key) = import(BCRYPT_ECCPUBLIC_BLOB, &blob(BCRYPT_ECDSA_PUBLIC_P256_MAGIC, public)) else {
        return false;
    };
    let hash = sha256(message);
    let st = unsafe {
        BCryptVerifySignature(key.0, std::ptr::null(), hash.as_ptr(), hash.len() as u32, signature.as_ptr(), signature.len() as u32, 0)
    };
    st == 0
}

/// 系統的密碼學等級亂數（BCryptGenRandom）。
pub fn random_bytes(n: usize) -> Result<Vec<u8>, String> {
    let mut buf = vec![0u8; n];
    ok(unsafe { BCryptGenRandom(std::ptr::null_mut(), buf.as_mut_ptr(), n as u32, BCRYPT_USE_SYSTEM_PREFERRED_RNG) }, "產生亂數")?;
    Ok(buf)
}

/// RFC 4648 §5 的 base64url，不補 `=`（PKCE 與 JWT 用的那種）。
pub fn base64url(bytes: &[u8]) -> String {
    const ABC: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let n = chunk.iter().enumerate().fold(0u32, |acc, (i, b)| acc | (*b as u32) << (16 - 8 * i));
        for i in 0..=chunk.len() {
            out.push(ABC[(n >> (18 - 6 * i) & 63) as usize] as char);
        }
    }
    out
}

pub fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn unhex(text: &str) -> Option<Vec<u8>> {
    let t = text.trim();
    if !t.len().is_multiple_of(2) {
        return None;
    }
    (0..t.len()).step_by(2).map(|i| u8::from_str_radix(t.get(i..i + 2)?, 16).ok()).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sign_then_verify_and_reject_tampering() {
        let private = generate().unwrap();
        let public = public_of(&private);
        let sig = sign_in(DOMAIN_UPDATE, &private, b"hello").unwrap();
        assert!(verify_in(DOMAIN_UPDATE, &public, b"hello", &sig));
        assert!(!verify_in(DOMAIN_UPDATE, &public, b"hellO", &sig), "內容改一個字就不能過");
        assert!(!verify(&public, b"hello", &sig), "沒有前綴的簽章不能互通");
        let mut bad = sig;
        bad[10] ^= 1;
        assert!(!verify_in(DOMAIN_UPDATE, &public, b"hello", &bad));
        assert!(!verify_in(DOMAIN_UPDATE, &[0u8; 64], b"hello", &sig), "壞掉的公鑰回 false，不 panic");
    }

    #[test]
    fn base64url_matches_rfc4648_vectors_without_padding() {
        for (plain, want) in [("", ""), ("f", "Zg"), ("fo", "Zm8"), ("foo", "Zm9v"), ("foob", "Zm9vYg"), ("fooba", "Zm9vYmE"), ("foobar", "Zm9vYmFy")] {
            assert_eq!(base64url(plain.as_bytes()), want, "{plain}");
        }
        assert_eq!(base64url(&[0xfb, 0xff, 0xbf]), "-_-_", "62、63 用 - 與 _");
    }

    #[test]
    fn random_bytes_differ_between_calls() {
        let a = random_bytes(32).unwrap();
        assert_eq!(a.len(), 32);
        assert_ne!(a, random_bytes(32).unwrap());
    }

    #[test]
    fn hex_round_trip() {
        let data: Vec<u8> = (0..20).map(|i| (i * 37 + 11) as u8).collect();
        assert_eq!(unhex(&hex(&data)).unwrap(), data);
        assert!(unhex("abc").is_none());
    }
}
