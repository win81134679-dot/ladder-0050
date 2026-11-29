//! 從 Android 的啟動圖示產生 `assets\icon.ico`（exe 的檔案圖示）與 `assets\icon.png`（視窗圖示，64×64）。
//! Android 那張換了之後重跑：`cargo run --example make_icon`

use std::io::Cursor;
use std::path::Path;

use image::imageops::FilterType;

/// 原圖是 192×192，不放大，所以沒有 256。
const SIZES: [u32; 8] = [16, 20, 24, 32, 48, 64, 128, 192];

fn png(img: &image::RgbaImage, size: u32) -> Vec<u8> {
    let scaled = if img.width() == size { img.clone() } else { image::imageops::resize(img, size, size, FilterType::Lanczos3) };
    let mut buf = Cursor::new(Vec::new());
    scaled.write_to(&mut buf, image::ImageFormat::Png).expect("PNG 編碼");
    buf.into_inner()
}

fn main() {
    let here = Path::new(env!("CARGO_MANIFEST_DIR"));
    let src = here.join("../../../android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png");
    let img = image::open(&src).unwrap_or_else(|e| panic!("讀 {}：{e}", src.display())).to_rgba8();
    assert_eq!(img.width(), img.height(), "啟動圖示要是正方形");
    let images: Vec<(u32, Vec<u8>)> = SIZES.iter().filter(|&&s| s <= img.width()).map(|&s| (s, png(&img, s))).collect();
    let mut ico = Vec::new();
    ico.extend(0u16.to_le_bytes());
    ico.extend(1u16.to_le_bytes());
    ico.extend((images.len() as u16).to_le_bytes());
    let mut offset = 6 + 16 * images.len() as u32;
    for (size, data) in &images {
        let side = if *size >= 256 { 0 } else { *size as u8 };
        ico.extend([side, side, 0, 0]);
        ico.extend(1u16.to_le_bytes());
        ico.extend(32u16.to_le_bytes());
        ico.extend((data.len() as u32).to_le_bytes());
        ico.extend(offset.to_le_bytes());
        offset += data.len() as u32;
    }
    for (_, data) in &images {
        ico.extend(data);
    }
    let assets = here.join("assets");
    std::fs::create_dir_all(&assets).expect("建立 assets 資料夾");
    std::fs::write(assets.join("icon.ico"), &ico).expect("寫 icon.ico");
    std::fs::write(assets.join("icon.png"), png(&img, 64)).expect("寫 icon.png");
    println!("{}（{} bytes，{} 種尺寸）", assets.join("icon.ico").display(), ico.len(), images.len());
}
