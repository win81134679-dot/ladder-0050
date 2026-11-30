package app.ladder

import kotlinx.serialization.Serializable

/** 一天的 0050：ADJ 價（含息還原，比例正確、單位不是今天的價）與真實價。[open]／[close] 是 ADJ，[rawClose] 是當天真實收盤。 */
@Serializable
data class Bar(val date: String, val open: Double, val close: Double, val rawClose: Double = close) {
  /** 把 ADJ 價換成今天的真實價位：乘上最後一天的 rawClose/close。 */
  fun scaleTo(last: Bar): Double = last.rawClose / last.close
}

/** 每次買賣多少，跟 Python `sz`／Pine `Size` 一一對應。 */
@Serializable
enum class SizeMode { POS, EQ, CAP }

/** 崩盤保護，跟 Python `gd` 0～6／Pine `Guard` 一一對應。 */
@Serializable
enum class Guard(val gd: Int, val derisk: Boolean) {
  NONE(0, false),
  BEAR_STOP(1, false),
  BEAR_DERISK(2, true),
  FAST_STOP(3, false),
  FAST_DERISK(4, true),
  WEEKLY_DERISK(5, true),
  WEEKLY_STOP(6, false),
}

/** 策略參數。預設＝TradingView 版預設＝研究定案的那組；比例一律用 0～1 的小數。 */
@Serializable
data class Rules(
  val dropPct: Double = 0.10,
  val risePct: Double = 0.20,
  val addFrac: Double = 0.50,
  val cutFrac: Double = 0.20,
  val sizeMode: SizeMode = SizeMode.POS,
  val guard: Guard = Guard.BEAR_STOP,
  val floorWeight: Double = 0.30,
  val feeBuy: Double = 0.001425,
  val feeSell: Double = 0.002425,
  val cashRateYear: Double = 0.01,
  val refMode: RefMode = RefMode.SIGNAL_CLOSE,
  /** 券商手續費折扣（0.28＝2.8 折），只用來預估；實付以每筆 Trade 的 fee 為準。 */
  val feeDiscount: Double = 1.0,
  /** 單筆手續費下限（元），零股常見 1 元、整股 20 元。 */
  val minFee: Double = 1.0,
)

/** 每月入金的新錢怎麼分：全部進預備金／照起始比例買一部分／照現在持股比例買一部分／保護中全進預備金、否則照現在持股比例。預設由 contrib_lab.py 實測決定。 */
@Serializable
enum class ContribPolicy { ALL_CASH, SPLIT_INITIAL, KEEP_WEIGHT, GUARD_AWARE }

/** 每月定期入金：[dayOfMonth] 那天（非交易日順延）收盤後入帳，照 [policy] 的買進部分在隔天開盤成交；[amount] 0 表示沒有定期入金。金額改了只影響之後的月份。 */
@Serializable
data class Contribution(val amount: Double = 0.0, val dayOfMonth: Int = 1, val startDate: String = "", val policy: ContribPolicy = ContribPolicy.KEEP_WEIGHT)

/** 一次性的入金或出金（真實帳戶用；模擬帳戶只用 Contribution）。 */
@Serializable
data class CashMove(val date: String, val amount: Double, val note: String = "")

/** 入金那筆照分配政策要買、還沒買的部分（明天開盤的待辦）；記一筆「入金買進」就清掉。[date] 是入金日。 */
@Serializable
data class PendingBuy(val id: String, val date: String, val shares: Double, val amount: Double)

/** 模擬帳戶的起點與定期入金。 */
@Serializable
data class SimSetup(
  val startDate: String = "2008-01-01",
  val capital: Double = 50_000.0,
  val initialWeight: Double = 0.5,
  val contribution: Contribution = Contribution(),
)

/** 引擎看的真實帳戶現況（由 [Ledger] 從期初＋成交簿推導，不直接存）：[refPrice] 是真實價；[shares] 可含零股。全部 0 表示沒填，用模擬帳戶。 */
@Serializable
data class Account(val shares: Double = 0.0, val cash: Double = 0.0, val refPrice: Double = 0.0, val refDate: String = "") {
  val isSet: Boolean get() = shares > 0 || cash > 0
}

/** 開始用 App 那天的持倉：之前的成交不必一筆筆補，填總股數、平均成本、預備金即可。[refPrice] 空著就用 [date] 那天的收盤。 */
@Serializable
data class Opening(val date: String = "", val shares: Double = 0.0, val avgCost: Double = 0.0, val cash: Double = 0.0, val refPrice: Double = 0.0)

@Serializable
enum class Side { BUY, SELL }

/** 這筆成交是照哪個建議做的：加碼、減碼、入金買進、保護；MANUAL＝自己決定的，不重設參考價。 */
@Serializable
enum class TradeKind { ADD, CUT, CONTRIB_BUY, DERISK, RESTORE, MANUAL }

/** 參考價（下一個加碼／減碼價從哪算）：訊號那天的收盤（跟 TradingView 版、研究一致，預設）或我實際的成交價。 */
@Serializable
enum class RefMode { SIGNAL_CLOSE, MY_FILL_PRICE }

/**
 * 我實際的一筆成交，金額以券商對帳單為準。[fee]／[tax] 是實付金額（元），null 表示照 Rules 的費率估。
 * [signalDate]／[signalClose] 是觸發這筆的訊號日與收盤（真實價），ADD／CUT 才有；App 預填、可改。
 */
@Serializable
data class Trade(
  val id: String,
  val date: String,
  val side: Side,
  val shares: Double,
  val price: Double,
  val fee: Double? = null,
  val tax: Double? = null,
  val kind: TradeKind = TradeKind.MANUAL,
  val signalDate: String = "",
  val signalClose: Double = 0.0,
  val note: String = "",
)

/** 持倉現況：移動平均成本（含買進手續費，跟台股券商 App 的「平均成本」同算法），賣出照平均成本沖。 */
data class Position(
  val shares: Double,
  val avgCost: Double,
  val costBasis: Double,
  val cash: Double,
  val realizedPnl: Double,
  val feesPaid: Double,
  val netDeposits: Double,
  val refPrice: Double,
  val refDate: String,
) {
  fun account(): Account = Account(shares, cash, refPrice, refDate)
  fun marketValue(price: Double): Double = shares * price
  fun unrealizedPnl(price: Double): Double = shares * price - costBasis

  /** 投入本金：期初（股票成本＋預備金）加淨入金。買賣只在股票與預備金之間搬，手續費與損益記在已實現裡，所以它不變。 */
  fun invested(): Double = costBasis + cash - realizedPnl

  /** 總損益＝未實現＋已實現＝總資產−投入本金。 */
  fun totalPnl(price: Double): Double = unrealizedPnl(price) + realizedPnl

  /** 總損益占投入本金的比例；本金不是正數回 null。 */
  fun totalPnlPct(price: Double): Double? = invested().takeIf { it > 0 }?.let { totalPnl(price) / it }
}

/** DEPOSIT／WITHDRAW 是入金出金（金額進出預備金）；CONTRIB_BUY 是入金那筆照政策要買的部分。 */
enum class Action { ADD, CUT, DERISK, RESTORE, DEPOSIT, WITHDRAW, CONTRIB_BUY }

/** 一筆成交：[date] 是訊號日（收盤判斷），實際在下一個交易日開盤成交；[amount] 正＝買進金額、負＝賣出金額。 */
@Serializable
data class Fill(
  val date: String,
  val action: Action,
  val signalClose: Double,
  val amount: Double,
  val sharesDelta: Double,
  val weightBefore: Double,
  val weightAfter: Double,
  val fillDate: String,
  val fillPrice: Double,
)

/** 引擎從起點跑到最後一天的結果；[equity]／[weight] 每天一筆、跟 bars 對齊（從 start 起）。 */
data class SimResult(
  val fills: List<Fill>,
  val equity: DoubleArray,
  val weight: DoubleArray,
  val shares: Double,
  val cash: Double,
  val refPrice: Double,
  /** 最後一天進場判斷之前的參考價；最後一天若有訊號，[refPrice] 已經是那天收盤，到價偵測要用這個。 */
  val refEntering: Double = refPrice,
)

/**
 * 帳戶沒填時首頁的「今天進場」試算：投入 [invest]，目標持股 [targetWeight]（策略今天的持股 %，到價那天用成交之後的），
 * 以今天收盤 [price] 買 [shares] 股（含預估手續費 [fee] 不超過 invest × targetWeight 的最多整股數），
 * 其餘 [cashLeft] 留預備金；[weight] 是買完實際的持股 %（因整股取捨略低於目標）。
 */
data class EntryPlan(
  val invest: Double,
  val price: Double,
  val shares: Long,
  val cost: Double,
  val fee: Double,
  val cashLeft: Double,
  val weight: Double,
  val targetWeight: Double,
)

/** 保護現況，給面板與通知用。 */
data class GuardStatus(val active: Boolean, val sma200: Double?, val sma200Rising: Boolean?, val detail: String)

/** 首頁要的全部數字：下一個加碼價、減碼價、到價買賣幾股、持股前後 %。價位是真實價。 */
data class NextStep(
  val asOf: String,
  val close: Double,
  val refPrice: Double,
  val weightNow: Double,
  val equity: Double,
  val addPrice: Double,
  val addShares: Long,
  val addAmount: Double,
  val weightAfterAdd: Double,
  val cutPrice: Double,
  val cutShares: Long,
  val cutAmount: Double,
  val weightAfterCut: Double,
  val guard: GuardStatus,
  /** 今天收盤已經到價：明天開盤要做的事；沒到價是 null。 */
  val due: Fill?,
  /** 到價那天：照 [due] 成交後（以今天收盤估）的下一步，參考價換成今天收盤；畫面顯示「成交後的下次加碼／減碼」。 */
  val afterDue: NextStep? = null,
  /** 帳戶沒填時才有：今天進場的試算；此時其餘欄位都是「進場之後」的帳戶算的，[due]／[afterDue] 一律 null。 */
  val entry: EntryPlan? = null,
)

/** 年化、最大回撤、跟一直抱著比。 */
data class Performance(val cagr: Double, val maxDrawdown: Double, val holdCagr: Double, val holdMaxDrawdown: Double, val years: Double)

/** App 層的設定（不含規則與帳戶）。 */
@Serializable
data class AppSettings(
  val finlabToken: String = "",
  val fugleApiKey: String = "",
  val dailyUpdate: Boolean = true,
  val updateHour: Int = 19,
  val updateMinute: Int = 30,
  val notifyDue: Boolean = true,
  val notifyDaily: Boolean = false,
  val autoBackup: Boolean = true,
  val includeTokenInBackup: Boolean = true,
  val firebaseProjectId: String = "",
  val firebaseApiKey: String = "",
  val firebaseEmail: String = "",
  val firebaseSync: Boolean = false,
  /** 13:15／13:20 用盤中現價檢查是否已過加碼／減碼價。 */
  val notifyPreClose: Boolean = true,
  /** 尾盤預警的時間（台北，"HH:mm"），格式不對的那個略過。 */
  val preCloseTimes: List<String> = listOf("13:15", "13:20"),
  /** 啟動時檢查 GitHub 有沒有新版（24 小時內不重查）。 */
  val autoCheckUpdate: Boolean = true,
  /** 每月入金提醒：只提醒、不自動入帳。 */
  val depositReminder: Boolean = false,
  val depositReminderDay: Int = 1,
  val depositReminderAmount: Double = 0.0,
)

/** 一份完整備份＝重裝後能還原的全部狀態。[version] 升級時要寫轉換。 */
@Serializable
data class BackupPayload(
  val version: Int = 1,
  val exportedAt: String = "",
  val settings: AppSettings = AppSettings(),
  val rules: Rules = Rules(),
  val sim: SimSetup = SimSetup(),
  val opening: Opening = Opening(),
  val trades: List<Trade> = emptyList(),
  val cashMoves: List<CashMove> = emptyList(),
  val pendingBuys: List<PendingBuy> = emptyList(),
)
