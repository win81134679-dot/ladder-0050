// exe 的檔案圖示與版本資訊（檔案總管、工作列釘選、內容 → 詳細資料看到的）。視窗圖示在執行時另外從 assets\icon.png 設定。
// icon.ico 由 `cargo run --example make_icon` 從 Android 的啟動圖示產生；它本身也要經過這支 build.rs，所以 icon.ico 必須先存在並進版本庫。
fn main() {
    let ico = "assets/icon.ico";
    println!("cargo:rerun-if-changed={ico}");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows") {
        let mut res = winresource::WindowsResource::new();
        res.set_icon(ico);
        res.set("FileDescription", "0050 加減碼");
        res.set("ProductName", "0050 加減碼");
        res.set("OriginalFilename", "ladder-gui.exe");
        res.compile().expect("把 icon.ico 編進 exe 的資源");
    }
}
