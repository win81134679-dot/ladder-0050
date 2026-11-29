package app.ladder.testing

import app.ladder.Action
import app.ladder.Fill
import app.ladder.GuardStatus
import app.ladder.NextStep
import app.ladder.store.SecretBox
import app.ladder.store.Store
import java.io.File
import java.time.Instant

/** 可逆但不是明文的假加密：每個位元組 xor 0x5A，前面加標記，打開時檢查標記。 */
class FakeBox : SecretBox {
  override fun seal(plain: ByteArray): ByteArray = MAGIC + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()

  override fun open(sealed: ByteArray): ByteArray {
    require(sealed.size >= MAGIC.size && sealed.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "not sealed by FakeBox" }
    return sealed.copyOfRange(MAGIC.size, sealed.size).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
  }

  private companion object {
    val MAGIC = byteArrayOf(9, 9, 9)
  }
}

/** 換機還原後 Keystore 金鑰不在：什麼都打不開。 */
class LockedBox : SecretBox {
  override fun seal(plain: ByteArray): ByteArray = plain
  override fun open(sealed: ByteArray): ByteArray = throw IllegalStateException("key gone")
}

class MutableClock(var now: Instant = Instant.parse("2026-11-30T09:00:00Z")) : () -> Instant {
  override fun invoke(): Instant = now
  fun advance(seconds: Long) {
    now = now.plusSeconds(seconds)
  }
}

fun newStore(dir: File, clock: () -> Instant = MutableClock(), box: SecretBox = FakeBox()) = Store(dir, box, clock)

fun step(
  close: Double = 92.40,
  addPrice: Double = 76.00,
  addShares: Long = 721,
  addAmount: Double = 55_000.0,
  cutPrice: Double = 101.35,
  cutShares: Long = 519,
  cutAmount: Double = 53_000.0,
  guardActive: Boolean = false,
  due: Fill? = null,
  weightNow: Double = 0.69,
) = NextStep(
  asOf = "2026-11-27",
  close = close,
  refPrice = 84.45,
  weightNow = weightNow,
  equity = 171_000.0,
  addPrice = addPrice,
  addShares = addShares,
  addAmount = addAmount,
  weightAfterAdd = 0.82,
  cutPrice = cutPrice,
  cutShares = cutShares,
  cutAmount = cutAmount,
  weightAfterCut = 0.56,
  guard = GuardStatus(guardActive, 88.12, true, ""),
  due = due,
)

fun dueFill(action: Action, amount: Double, shares: Double, before: Double = 0.69, after: Double = 0.82) =
  Fill("2026-11-27", action, 76.0, amount, shares, before, after, "", 0.0)
