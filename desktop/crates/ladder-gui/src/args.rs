//! 命令列。一般用法不帶參數；`--` 開頭的是截圖與測試用。

use std::ffi::OsString;
use std::path::PathBuf;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Page {
    #[default]
    Home,
    Account,
    History,
    Settings,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ForcedTheme {
    Light,
    Dark,
}

/// 截圖用的示範資料（2026-11-27 收盤的數字），不連網。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Demo {
    Home,
    /// 首頁，今天收盤已到加碼價。
    HomeDue,
    /// 首頁，有一筆入金待買。
    HomePending,
    /// 首頁，帳戶還沒填：今天進場的試算。
    HomeEntry,
    Account,
    /// 帳戶頁開著「記一筆成交」（從首頁「我買了」進來的樣子）。
    Trade,
    /// 帳戶頁開著「記一筆成交」，已填成交價、日期是週六：看送出後預覽與週末提示。
    TradeFilled,
    /// 帳戶頁開著「入金／出金」，金額 20,000。
    Cash,
    History,
    /// 設定頁，還沒用 Google 登入。
    Settings,
    /// 設定頁，已用 Google 登入（同步區顯示帳號、登出、立即同步）。
    SettingsSignedIn,
}

impl Demo {
    pub fn page(self) -> Page {
        match self {
            Demo::Home | Demo::HomeDue | Demo::HomePending | Demo::HomeEntry => Page::Home,
            Demo::Account | Demo::Trade | Demo::TradeFilled | Demo::Cash => Page::Account,
            Demo::History => Page::History,
            Demo::Settings | Demo::SettingsSignedIn => Page::Settings,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct Args {
    /// 畫好之後把畫面存成 PNG 再結束；視窗開在螢幕外。
    pub screenshot: Option<PathBuf>,
    pub demo: Option<Demo>,
    pub theme: Option<ForcedTheme>,
    /// 截圖時主區捲到這個位置（像素，超過底部就停在底部）。
    pub scroll: Option<f32>,
    /// 設定、行情快取、備份都放這裡，不碰 `%APPDATA%` 與「文件」。
    pub data_dir: Option<PathBuf>,
}

/// `argv` 不含程式名。
pub fn parse(argv: impl IntoIterator<Item = OsString>) -> Result<Args, String> {
    let mut args = Args::default();
    let mut it = argv.into_iter();
    while let Some(raw) = it.next() {
        let flag = raw.to_string_lossy().into_owned();
        let mut value = || it.next().map(PathBuf::from).ok_or_else(|| format!("{flag} 後面要接一個值"));
        match flag.as_str() {
            "--screenshot" => args.screenshot = Some(value()?),
            "--data-dir" => args.data_dir = Some(value()?),
            "--scroll" => {
                let v = value()?.to_string_lossy().into_owned();
                args.scroll = Some(v.parse::<f32>().ok().filter(|x| x.is_finite() && *x >= 0.0).ok_or_else(|| format!("--scroll 要接像素數，不是「{v}」"))?)
            }
            "--theme" => {
                args.theme = Some(match value()?.to_string_lossy().as_ref() {
                    "light" => ForcedTheme::Light,
                    "dark" => ForcedTheme::Dark,
                    other => return Err(format!("--theme 不認得「{other}」（light／dark）")),
                })
            }
            "--demo" => {
                args.demo = Some(match value()?.to_string_lossy().as_ref() {
                    "home" => Demo::Home,
                    "home-due" => Demo::HomeDue,
                    "home-pending" => Demo::HomePending,
                    "home-entry" => Demo::HomeEntry,
                    "account" => Demo::Account,
                    "trade" => Demo::Trade,
                    "trade-filled" => Demo::TradeFilled,
                    "cash" => Demo::Cash,
                    "history" => Demo::History,
                    "settings" => Demo::Settings,
                    "settings-signed-in" => Demo::SettingsSignedIn,
                    other => return Err(format!("--demo 不認得「{other}」（home／home-due／home-pending／home-entry／account／trade／trade-filled／cash／history／settings／settings-signed-in）")),
                })
            }
            other => return Err(format!("不認得的參數 {other}")),
        }
    }
    if args.demo.is_some() && args.data_dir.is_none() {
        return Err("--demo 要搭配 --data-dir，示範資料才不會寫進正式的設定".into());
    }
    Ok(args)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(a: &[&str]) -> Result<Args, String> {
        parse(a.iter().map(OsString::from))
    }

    #[test]
    fn no_args_is_a_normal_start() {
        assert_eq!(p(&[]).unwrap(), Args::default());
    }

    #[test]
    fn screenshot_options_parse() {
        let a = p(&["--screenshot", "out.png", "--demo", "home-due", "--theme", "dark", "--data-dir", "d"]).unwrap();
        assert_eq!(a.screenshot, Some(PathBuf::from("out.png")));
        assert_eq!(a.demo, Some(Demo::HomeDue));
        assert_eq!(a.demo.unwrap().page(), Page::Home);
        assert_eq!(a.theme, Some(ForcedTheme::Dark));
        assert_eq!(a.data_dir, Some(PathBuf::from("d")));
    }

    #[test]
    fn scroll_takes_a_non_negative_number_of_pixels() {
        assert_eq!(p(&["--scroll", "900"]).unwrap().scroll, Some(900.0));
        assert!(p(&["--scroll", "-1"]).is_err());
        assert!(p(&["--scroll", "far"]).is_err());
        assert_eq!(p(&["--demo", "home-pending", "--data-dir", "d"]).unwrap().demo, Some(Demo::HomePending));
        assert_eq!(p(&["--demo", "settings-signed-in", "--data-dir", "d"]).unwrap().demo.map(Demo::page), Some(Page::Settings));
    }

    #[test]
    fn demo_without_a_data_dir_is_refused() {
        assert!(p(&["--demo", "home"]).is_err());
    }

    #[test]
    fn bad_values_are_errors() {
        assert!(p(&["--theme", "blue"]).is_err());
        assert!(p(&["--demo", "x", "--data-dir", "d"]).is_err());
        assert!(p(&["--screenshot"]).is_err());
        assert!(p(&["--bogus"]).is_err());
    }
}
