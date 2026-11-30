//! 資料形狀：跟 Android 的 `Model.kt` 同名同義，JSON 互通（欄位 camelCase、enum 大寫字串、日期 `YYYY-MM-DD`）。

use chrono::NaiveDate;
use serde::{Deserialize, Serialize};

/// 一天的 0050：`open`／`close` 是 ADJ 價（含息還原，比例對、單位不是今天的價），`raw_close` 是當天真實收盤。
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", from = "BarWire")]
pub struct Bar {
    pub date: NaiveDate,
    pub open: f64,
    pub close: f64,
    pub raw_close: f64,
}

/// Kotlin 的 `rawClose` 預設等於 `close`；serde 的預設值拿不到同一筆的別的欄位，所以先讀成這個再轉。
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct BarWire {
    date: NaiveDate,
    open: f64,
    close: f64,
    raw_close: Option<f64>,
}

impl From<BarWire> for Bar {
    fn from(w: BarWire) -> Bar {
        Bar { date: w.date, open: w.open, close: w.close, raw_close: w.raw_close.unwrap_or(w.close) }
    }
}

impl Bar {
    /// ADJ 價乘上它就是今天的真實價位。
    pub fn real_scale(&self) -> f64 {
        self.raw_close / self.close
    }
}

/// 每次買賣多少，跟 Python `sz`／Pine `Size` 一一對應。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum SizeMode {
    /// 加碼用預備金的 %、減碼賣股票的 %。
    #[default]
    Pos,
    /// 總資產的 %。
    Eq,
    /// 起始資金的固定 %。
    Cap,
}

/// 崩盤保護，跟 Python `gd` 0～6／Pine `Guard` 一一對應。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Guard {
    None,
    #[default]
    BearStop,
    BearDerisk,
    FastStop,
    FastDerisk,
    WeeklyDerisk,
    WeeklyStop,
}

impl Guard {
    pub fn gd(self) -> u8 {
        match self {
            Guard::None => 0,
            Guard::BearStop => 1,
            Guard::BearDerisk => 2,
            Guard::FastStop => 3,
            Guard::FastDerisk => 4,
            Guard::WeeklyDerisk => 5,
            Guard::WeeklyStop => 6,
        }
    }

    /// 保護開始時降持股、結束時買回；不是的話只停止加碼。
    pub fn derisk(self) -> bool {
        matches!(self, Guard::BearDerisk | Guard::FastDerisk | Guard::WeeklyDerisk)
    }

    pub fn label(self) -> &'static str {
        match self {
            Guard::None => "不保護",
            Guard::BearStop => "空頭（SMA200 下且下彎）停止加碼",
            Guard::BearDerisk => "空頭時降到保底持股",
            Guard::FastStop => "20 日內跌 15% 後 60 天停止加碼",
            Guard::FastDerisk => "20 日內跌 15% 後 60 天降到保底持股",
            Guard::WeeklyDerisk => "跌破週 SMA52 降到保底持股",
            Guard::WeeklyStop => "跌破週 SMA52 停止加碼",
        }
    }
}

/// 策略參數。預設＝TradingView 版預設＝研究定案的那組；比例一律 0～1 的小數。
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Rules {
    pub drop_pct: f64,
    pub rise_pct: f64,
    pub add_frac: f64,
    pub cut_frac: f64,
    pub size_mode: SizeMode,
    pub guard: Guard,
    pub floor_weight: f64,
    pub fee_buy: f64,
    pub fee_sell: f64,
    pub cash_rate_year: f64,
    pub ref_mode: RefMode,
    /// 券商手續費折扣（0.28＝2.8 折），只用來預估；實付以每筆 [`Trade`] 的 `fee` 為準。
    pub fee_discount: f64,
    /// 單筆手續費下限（元），零股常見 1 元、整股 20 元。
    pub min_fee: f64,
}

/// 參考價（下一個加碼／減碼價從哪算）：訊號那天的收盤（跟 TradingView 版、研究一致，預設）或我實際的成交價。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RefMode {
    #[default]
    SignalClose,
    MyFillPrice,
}

impl Default for Rules {
    fn default() -> Rules {
        Rules {
            drop_pct: 0.10,
            rise_pct: 0.20,
            add_frac: 0.50,
            cut_frac: 0.20,
            size_mode: SizeMode::Pos,
            guard: Guard::BearStop,
            floor_weight: 0.30,
            fee_buy: 0.001425,
            fee_sell: 0.002425,
            cash_rate_year: 0.01,
            ref_mode: RefMode::SignalClose,
            fee_discount: 1.0,
            min_fee: 1.0,
        }
    }
}

/// 每月入金的新錢怎麼分：全部進預備金／照起始比例買一部分／照現在持股比例買一部分／保護中全進預備金、否則照現在持股比例。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum ContribPolicy {
    AllCash,
    SplitInitial,
    #[default]
    KeepWeight,
    GuardAware,
}

/// 每月定期入金：`day_of_month` 那天（非交易日順延）收盤後入帳，買進部分隔天開盤成交；`amount` 0＝沒有定期入金。
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Contribution {
    pub amount: f64,
    pub day_of_month: i32,
    #[serde(with = "date_or_empty")]
    pub start_date: Option<NaiveDate>,
    pub policy: ContribPolicy,
}

impl Default for Contribution {
    fn default() -> Contribution {
        Contribution { amount: 0.0, day_of_month: 1, start_date: None, policy: ContribPolicy::KeepWeight }
    }
}

/// 一次性的入金（正）或出金（負），真實帳戶用；模擬帳戶只用 [`Contribution`]。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CashMove {
    pub date: NaiveDate,
    pub amount: f64,
    #[serde(default)]
    pub note: String,
}

/// 入金那筆照政策要買的部分：明天開盤的待辦，成交後記成「入金買進」就清掉。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingBuy {
    pub id: String,
    pub date: NaiveDate,
    pub shares: f64,
    pub amount: f64,
}

/// 模擬帳戶的起點與定期入金。
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct SimSetup {
    pub start_date: NaiveDate,
    pub capital: f64,
    pub initial_weight: f64,
    pub contribution: Contribution,
}

impl Default for SimSetup {
    fn default() -> SimSetup {
        SimSetup {
            start_date: NaiveDate::from_ymd_opt(2008, 1, 1).unwrap(),
            capital: 50_000.0,
            initial_weight: 0.5,
            contribution: Contribution::default(),
        }
    }
}

/// 開始用 App 那天的持倉：之前的成交不必一筆筆補，填總股數、平均成本、預備金即可。`ref_price` 0＝用 `date` 那天的收盤。
#[derive(Debug, Clone, Copy, PartialEq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Opening {
    #[serde(with = "date_or_empty")]
    pub date: Option<NaiveDate>,
    pub shares: f64,
    pub avg_cost: f64,
    pub cash: f64,
    pub ref_price: f64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Side {
    Buy,
    Sell,
}

/// 這筆成交是照哪個建議做的；`Manual`＝自己決定的，不重設參考價。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum TradeKind {
    Add,
    Cut,
    ContribBuy,
    Derisk,
    Restore,
    #[default]
    Manual,
}

/// 我實際的一筆成交，金額以券商對帳單為準。`fee`／`tax` 是實付金額（元），`None`＝照 [`Rules`] 的費率估。
/// `signal_date`／`signal_close` 是觸發這筆的訊號日與收盤（真實價），加碼／減碼才有。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Trade {
    pub id: String,
    pub date: NaiveDate,
    pub side: Side,
    pub shares: f64,
    pub price: f64,
    #[serde(default)]
    pub fee: Option<f64>,
    #[serde(default)]
    pub tax: Option<f64>,
    #[serde(default)]
    pub kind: TradeKind,
    #[serde(with = "date_or_empty", default)]
    pub signal_date: Option<NaiveDate>,
    #[serde(default)]
    pub signal_close: f64,
    #[serde(default)]
    pub note: String,
}

/// 引擎看的真實帳戶現況（之後由 Ledger 從期初＋成交簿推導，不直接存）：`ref_price` 是真實價；`shares` 可含零股。
/// 股數與預備金都是 0 表示沒填，用模擬帳戶。
#[derive(Debug, Clone, Copy, PartialEq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Account {
    pub shares: f64,
    pub cash: f64,
    pub ref_price: f64,
    #[serde(with = "date_or_empty")]
    pub ref_date: Option<NaiveDate>,
}

impl Account {
    pub fn is_set(&self) -> bool {
        self.shares > 0.0 || self.cash > 0.0
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Action {
    Add,
    Cut,
    Derisk,
    Restore,
    /// 入金出金（金額進出預備金）。
    Deposit,
    Withdraw,
    /// 入金那筆照政策要買的部分。
    ContribBuy,
}

impl Action {
    pub fn label(self) -> &'static str {
        match self {
            Action::Add => "加碼",
            Action::Cut => "減碼",
            Action::Derisk => "保護：降持股",
            Action::Restore => "保護結束：買回",
            Action::Deposit => "入金",
            Action::Withdraw => "出金",
            Action::ContribBuy => "入金買進",
        }
    }
}

/// 一筆成交：`date` 是訊號日（收盤判斷），下一個交易日開盤成交；`amount` 正＝買進金額、負＝賣出金額。
/// 還沒成交的（最後一天的訊號、首頁的「明天要做」）`fill_date` 是 `None`、`fill_price` 是用訊號日收盤估的。
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Fill {
    pub date: NaiveDate,
    pub action: Action,
    pub signal_close: f64,
    pub amount: f64,
    pub shares_delta: f64,
    pub weight_before: f64,
    pub weight_after: f64,
    #[serde(with = "date_or_empty", default)]
    pub fill_date: Option<NaiveDate>,
    #[serde(default)]
    pub fill_price: f64,
}

/// 引擎從起點跑到最後一天的結果。`equity`／`weight` 每天一筆，`equity[i]` 對應 `bars[start + i]`。價位都是 ADJ。
#[derive(Debug, Clone, PartialEq)]
pub struct SimResult {
    pub start: usize,
    /// 照訊號日排；最後一天收盤出的訊號還沒成交，`fill_date` 是 `None`。入金當天就入帳，`fill_date` 是入金日。
    pub fills: Vec<Fill>,
    pub equity: Vec<f64>,
    pub weight: Vec<f64>,
    pub shares: f64,
    pub cash: f64,
    pub ref_price: f64,
    /// 最後一天保護是否生效。
    pub guard_active: bool,
}

impl SimResult {
    /// 明天開盤才會成交的。
    pub fn pending(&self) -> impl Iterator<Item = &Fill> {
        self.fills.iter().filter(|f| f.fill_date.is_none())
    }
}

/// 保護現況，給面板與通知用。`sma200` 是真實價位。
#[derive(Debug, Clone, PartialEq)]
pub struct GuardStatus {
    pub active: bool,
    pub sma200: Option<f64>,
    pub sma200_rising: Option<bool>,
    pub detail: String,
}

/// 帳戶還沒填時首頁的「今天進場」試算：投入 `capital`，照策略今天的持股 `target_weight` 在收盤 `price` 買 `shares` 股（整股數、可零股）。
/// `weight` 是買完實際的持股 %（手續費從投入金額扣掉，所以略低於 `target_weight`）。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct EntryPlan {
    pub capital: f64,
    pub price: f64,
    pub target_weight: f64,
    pub shares: i64,
    /// 股數 × 收盤，不含手續費。
    pub cost: f64,
    /// 預估手續費，跟「記一筆成交」表單同一套估法。
    pub fee: f64,
    pub cash_left: f64,
    pub weight: f64,
}

/// 首頁要的全部數字。價位是真實價；`add_shares`／`cut_shares` 四捨五入到整股，`due.shares_delta` 是連續值（含手續費）。
#[derive(Debug, Clone, PartialEq)]
pub struct NextStep {
    pub as_of: NaiveDate,
    pub close: f64,
    pub ref_price: f64,
    /// 用的是使用者填的帳戶（否則是「今天進場」的試算，見 `entry`）。
    pub uses_account: bool,
    pub shares: f64,
    pub cash: f64,
    pub weight_now: f64,
    pub equity: f64,
    pub add_price: f64,
    pub add_shares: i64,
    pub add_amount: f64,
    pub weight_after_add: f64,
    pub cut_price: f64,
    pub cut_shares: i64,
    pub cut_amount: f64,
    pub weight_after_cut: f64,
    pub guard: GuardStatus,
    /// 今天收盤已經到價：明天開盤要做的事；沒到價是 `None`。
    pub due: Option<Fill>,
    /// 到價那天：照 `due` 成交後（以今天收盤估）的下一步，參考價換成今天收盤；畫面顯示「成交後的下次加碼／減碼」。
    pub after_due: Option<Box<NextStep>>,
    /// 帳戶沒填時才有：`shares`／`cash`／`weight_now` 與下次加碼、減碼都是進場之後的帳戶。
    pub entry: Option<EntryPlan>,
}

/// 年化、最大回撤（負數），跟一直抱著比。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Performance {
    pub cagr: f64,
    pub max_drawdown: f64,
    pub hold_cagr: f64,
    pub hold_max_drawdown: f64,
    pub years: f64,
}

/// App 層的設定（不含規則與帳戶）。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AppSettings {
    pub finlab_token: String,
    pub daily_update: bool,
    pub update_hour: i32,
    pub update_minute: i32,
    pub notify_due: bool,
    pub notify_daily: bool,
    pub auto_backup: bool,
    pub include_token_in_backup: bool,
    pub firebase_project_id: String,
    pub firebase_api_key: String,
    pub firebase_email: String,
    pub firebase_sync: bool,
    pub fugle_api_key: String,
    pub notify_pre_close: bool,
    /// 尾盤預警時間（台北，"HH:mm"）。
    pub pre_close_times: Vec<String>,
    pub auto_check_update: bool,
    /// 每月入金提醒：只存設定，通知由手機發。
    pub deposit_reminder: bool,
    pub deposit_reminder_day: i32,
    pub deposit_reminder_amount: f64,
}

impl Default for AppSettings {
    fn default() -> AppSettings {
        AppSettings {
            finlab_token: String::new(),
            daily_update: true,
            update_hour: 19,
            update_minute: 30,
            notify_due: true,
            notify_daily: false,
            auto_backup: true,
            include_token_in_backup: true,
            firebase_project_id: String::new(),
            firebase_api_key: String::new(),
            firebase_email: String::new(),
            firebase_sync: false,
            fugle_api_key: String::new(),
            notify_pre_close: true,
            pre_close_times: vec!["13:15".into(), "13:20".into()],
            auto_check_update: true,
            deposit_reminder: false,
            deposit_reminder_day: 1,
            deposit_reminder_amount: 0.0,
        }
    }
}

/// 一份完整備份＝重裝後能還原的全部狀態。`version` 升級時要寫轉換。
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct BackupPayload {
    pub version: i32,
    /// ISO8601 帶時區。
    pub exported_at: String,
    pub settings: AppSettings,
    pub rules: Rules,
    pub sim: SimSetup,
    pub opening: Opening,
    pub trades: Vec<Trade>,
    pub cash_moves: Vec<CashMove>,
    pub pending_buys: Vec<PendingBuy>,
}

impl Default for BackupPayload {
    fn default() -> BackupPayload {
        BackupPayload {
            version: crate::backup::VERSION,
            exported_at: String::new(),
            settings: AppSettings::default(),
            rules: Rules::default(),
            sim: SimSetup::default(),
            opening: Opening::default(),
            trades: Vec::new(),
            cash_moves: Vec::new(),
            pending_buys: Vec::new(),
        }
    }
}

/// Kotlin 端用空字串表示「沒有日期」。
mod date_or_empty {
    use chrono::NaiveDate;
    use serde::{Deserialize, Deserializer, Serializer};

    pub fn serialize<S: Serializer>(d: &Option<NaiveDate>, s: S) -> Result<S::Ok, S::Error> {
        match d {
            Some(d) => s.serialize_str(&d.format("%Y-%m-%d").to_string()),
            None => s.serialize_str(""),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<NaiveDate>, D::Error> {
        let s = Option::<String>::deserialize(d)?.unwrap_or_default();
        if s.is_empty() {
            return Ok(None);
        }
        NaiveDate::parse_from_str(&s, "%Y-%m-%d").map(Some).map_err(serde::de::Error::custom)
    }
}
