//! ladder-admin：發行者自己用的工具，不放進安裝程式。
//!   ladder-admin keygen                      產生 keys\update-signing.key，印公鑰 hex
//!   ladder-admin pubkey                      印私鑰檔對應的公鑰 hex
//!   ladder-admin manifest --version 0.2.0 --windows dist\Ladder0050-Setup-0.2.0.exe --android dist\ladder-0050-0.2.0.apk --notes release-notes\0.2.0.json --out dist\update.json
//!   ladder-admin sign dist\update.json       寫 dist\update.sig
//!   ladder-admin verify dist\update.json dist\update.sig   用程式內建的公鑰驗

use std::path::PathBuf;

use clap::{Parser, Subcommand};
use ladder_admin as admin;
use ladder_core::{crypto, update};

#[derive(Parser)]
#[command(name = "ladder-admin", about = "0050 加減碼發行者工具（不隨程式發佈）")]
struct Cli {
    #[command(subcommand)]
    cmd: Cmd,
}

#[derive(Subcommand)]
enum Cmd {
    /// 產生發行私鑰（已存在就拒絕），印出要內建進程式的公鑰 hex。
    Keygen {
        #[arg(long)]
        out: Option<PathBuf>,
    },
    /// 印出私鑰檔對應的公鑰 hex。
    Pubkey {
        #[arg(long)]
        key: Option<PathBuf>,
    },
    /// 從安裝檔、APK 與說明產生 update.json。
    Manifest {
        #[arg(long)]
        version: String,
        #[arg(long)]
        windows: PathBuf,
        #[arg(long)]
        android: PathBuf,
        /// JSON：{"zh-TW": "…"}。
        #[arg(long)]
        notes: PathBuf,
        #[arg(long)]
        out: PathBuf,
    },
    /// 替 update.json 簽章，寫出 update.sig（預設放在 update.json 旁邊）。
    Sign {
        manifest: PathBuf,
        #[arg(long)]
        key: Option<PathBuf>,
        #[arg(long)]
        out: Option<PathBuf>,
    },
    /// 用程式內建的公鑰驗 update.json 與 update.sig。
    Verify { manifest: PathBuf, sig: PathBuf },
}

fn run(cli: Cli) -> Result<(), String> {
    match cli.cmd {
        Cmd::Keygen { out } => {
            let out = out.unwrap_or_else(admin::default_key_path);
            let public = admin::keygen(&out)?;
            println!("私鑰：{}（內容不印出；遺失或外流的後果見 keys\\README.txt）", out.display());
            println!("公鑰：{}", crypto::hex(&public));
            if update::PUBLIC_KEY.iter().any(|b| *b != 0) {
                eprintln!("注意：程式已經內建一把公鑰。這把新的要寫進 update.rs 與 UpdateChecker.kt，而且舊版程式不認它。");
            }
        }
        Cmd::Pubkey { key } => println!("{}", crypto::hex(&admin::public_of_file(&key.unwrap_or_else(admin::default_key_path))?)),
        Cmd::Manifest { version, windows, android, notes, out } => {
            let published = chrono::Local::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, false);
            let m = admin::build_manifest(&version, &windows, &android, admin::read_notes(&notes)?, published)?;
            admin::write_manifest(&m, &out)?;
            println!("{}", out.display());
        }
        Cmd::Sign { manifest, key, out } => {
            let key = key.unwrap_or_else(admin::default_key_path);
            let out = out.unwrap_or_else(|| manifest.with_file_name(update::SIGNATURE_NAME));
            admin::sign_file(&key, &manifest, &out, &update::PUBLIC_KEY)?;
            println!("{}", out.display());
        }
        Cmd::Verify { manifest, sig } => {
            let m = admin::verify_files(&manifest, &sig, &update::PUBLIC_KEY)?;
            let android = m.android.as_ref().map(|a| a.file.as_str()).unwrap_or("");
            println!("OK {} {} {}", m.version, m.windows.file, android);
        }
    }
    Ok(())
}

fn main() {
    if let Err(e) = run(Cli::parse()) {
        eprintln!("{e}");
        std::process::exit(1);
    }
}
