package app.ladder.backup

import app.ladder.BackupPayload
import app.ladder.Position
import app.ladder.Rules
import app.ladder.store.ChangeOrigin
import app.ladder.store.Store

/**
 * 匯入前給使用者看的摘要。[shares]／[cash] 是這份備份推導出的真實帳戶持倉，
 * 算不出來（還沒有行情資料、成交簿有誤）時是 null，畫面改顯示期初與筆數。
 */
data class ImportPreview(
  val payload: BackupPayload,
  val exportedAt: String,
  val shares: Double?,
  val cash: Double?,
  val openingShares: Double,
  val openingCash: Double,
  val tradeCount: Int,
  val cashMoveCount: Int,
  val rulesAreDefault: Boolean,
  val hasFinlabToken: Boolean,
)

/** 手動匯出／匯入。[positionOf] 由 App 接到 `Ledger.position`＋快取的行情。 */
class BackupService(
  private val store: Store,
  private val backup: BackupStore,
  private val positionOf: (BackupPayload) -> Position? = { null },
) {
  /** 「立即匯出…」寫到使用者選的位置（SAF）用的整份內容。 */
  fun exportJson(): String = BackupCodec.encode(store.toBackup())

  /** 檔案格式不對丟 [BackupFormatException]（reason 可分 NOT_JSON／TOO_NEW／INVALID）。 */
  fun previewImport(json: String): ImportPreview {
    val p = BackupCodec.decode(json)
    val pos = runCatching { positionOf(p) }.getOrNull()
    return ImportPreview(
      payload = p,
      exportedAt = p.exportedAt,
      shares = pos?.shares,
      cash = pos?.cash,
      openingShares = p.opening.shares,
      openingCash = p.opening.cash,
      tradeCount = p.trades.size,
      cashMoveCount = p.cashMoves.size,
      rulesAreDefault = p.rules == Rules(),
      hasFinlabToken = p.settings.finlabToken.isNotBlank(),
    )
  }

  /** 先把現狀寫成 backup.before-import.json（寫不出來就不套用、往上丟），再整份套用。 */
  fun applyImport(preview: ImportPreview) {
    backup.write(store.toBackup(), BackupSlot.BEFORE_IMPORT)
    store.applyBackup(preview.payload, ChangeOrigin.IMPORT)
  }
}
