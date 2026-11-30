package app.ladder.watchlink

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 手機首頁「現在看到的」縮短版，經 Data Layer 的 [WatchCodec.PATH] 推到手錶。數字的格式化在手機做好（萬、U+2212、不換行空格），
 * 手錶只排版；原始數值一起附上給錶面小格用。規格在 docs/手錶.md。
 */
@Serializable
data class WatchSummary(
  val v: Int = WatchCodec.VERSION,
  /** 手機產生這份的時間（ISO instant）。比對「內容有沒有變」時不算它。 */
  val generatedAt: String,
  /** 收盤資料日期 YYYY-MM-DD。 */
  val asOf: String,
  val close: Double,
  /** 「92.40」 */
  val closeText: String,
  /** 「11-27 收盤」 */
  val asOfText: String,
  val live: Live?,
  val holdings: Holdings,
  val add: Level,
  val cut: Level,
  val due: Due?,
  val guard: GuardLine?,
  val entry: Entry?,
)

/**
 * 今天的價；[text]＝盤中「盤中 91.80（富果 13:12）」，收盤後到 FinLab 出今天那根之前「今天收盤 92.10（富果）」（[closing]＝true，
 * 手錶的「距盤中價」改寫「距今天收盤」）。[closing] 是 0.2.6 加的，舊版手機不送就是 false。
 */
@Serializable
data class Live(val price: Double, val source: String, val at: String, val text: String, val closing: Boolean = false)

/**
 * 持股環：[basisText] 跟手機環下那行一樣（「依盤中 91.80（富果 13:12）」／「依 11-27 收盤」），[basisShort] 是手錶用的短版。
 * [isEntryPlan]＝帳戶沒填，這是今天進場的試算。
 * [pnlPctText]「+6.2%」＝未實現損益占成本，手錶環中央的大字（環的弧線仍是持股），持股 % 改寫在環下「持股 69%」、不再顯示金額那行（0.2.11，使用者「字對調 圓圈不動 圓圈是+-?% 未實現損益」）；null（進場試算、舊版手機）時中央照舊是持股 %。
 * [pnl]／[pnlText]「未實現損益 +6,858 元」（0.2.12 起完整金額＋元，之前是「+1.2 萬」）：持股市值−平均成本×股數，用 [basisText] 那個價；進場試算時 null（0.2.7 加的時是總損益＋%，0.2.8 起照使用者改成未實現損益、不寫 %；舊版手機不送）。
 */
@Serializable
data class Holdings(
  val weight: Double,
  val stockValue: Double,
  val cash: Double,
  val equity: Double,
  val weightText: String,
  val equityText: String,
  val basisText: String,
  val basisShort: String,
  val isEntryPlan: Boolean,
  val pnl: Double? = null,
  val pnlText: String? = null,
  val pnlPctText: String? = null,
)

/**
 * 下次加碼／減碼：[boundText]「76.00 以下」、[distCloseText]「−17.7%」（距收盤）、[distLiveText] 距盤中價（有盤中價才有）、
 * [actionText]「買 721 股」或「保護中：到價也不買」這類一句話；[weightText]「持股 69% → 82%」只在到價真的會成交時有。
 */
@Serializable
data class Level(
  val title: String,
  val price: Double,
  val priceText: String,
  val boundText: String,
  val distClose: Double,
  val distCloseText: String,
  val distLive: Double?,
  val distLiveText: String?,
  val shares: Long,
  val actionText: String,
  val weightAfter: Double,
  val weightText: String?,
  val blocked: Boolean,
)

/** 顏色的意思：加碼紅、減碼綠、保護淡紫（跟手機的到價外環同一套）。 */
@Serializable
enum class Tone { ADD, CUT, GUARD }

/** 今天收盤到價：[title]「今天到加碼價」、[actionText]「週二 12-01 開盤買 721 股」、[fillDate] 下個交易日。 */
@Serializable
data class Due(val title: String, val tone: Tone, val shares: Long, val fillDate: String, val actionText: String, val weightText: String)

/** 保護卡第一行，[active]＝觸發中。 */
@Serializable
data class GuardLine(val text: String, val active: Boolean)

/** 帳戶沒填時的今天進場試算：[title]「今天進場（投入 5 萬）」、[actionText]「週一 12-01 開盤買 371 股（約 3.4 萬）」。 */
@Serializable
data class Entry(val title: String, val shares: Long, val amount: Double, val invest: Double, val actionText: String)

sealed interface Decoded {
  data class Ok(val summary: WatchSummary) : Decoded
  /** 手機的 App 比手錶新，格式看不懂。 */
  data class TooNew(val version: Int) : Decoded
  data class Corrupt(val reason: String) : Decoded
}

object WatchCodec {
  const val PATH = "/ladder/summary"
  const val VERSION = 1

  private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun encode(s: WatchSummary): ByteArray = json.encodeToString(WatchSummary.serializer(), s).toByteArray(Charsets.UTF_8)

  fun decode(bytes: ByteArray): Decoded {
    val text = bytes.toString(Charsets.UTF_8)
    return try {
      val v = json.parseToJsonElement(text).jsonObject["v"]?.jsonPrimitive?.int ?: return Decoded.Corrupt("沒有 v")
      if (v > VERSION) return Decoded.TooNew(v)
      Decoded.Ok(json.decodeFromString(WatchSummary.serializer(), text))
    } catch (e: IllegalArgumentException) {
      Decoded.Corrupt(e.message ?: "格式不對")
    }
  }
}

/** 「內容沒變」＝除了產生時間以外每個欄位都一樣；一樣就不必再寫一次 Data Layer。 */
fun WatchSummary.sameContent(other: WatchSummary): Boolean = copy(generatedAt = "") == other.copy(generatedAt = "")
