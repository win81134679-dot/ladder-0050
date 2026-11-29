package app.ladder.data

import com.github.luben.zstd.Zstd
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 一欄 double 值與對齊的日期（UTC 奈秒）；[valid] 為 false 的位置 [values] 沒有意義。 */
class Column(val dates: LongArray, val values: DoubleArray, val valid: BooleanArray) {
  init {
    require(dates.size == values.size && values.size == valid.size) {
      "欄長度不一致：dates=${dates.size} values=${values.size} valid=${valid.size}"
    }
  }

  val size: Int get() = values.size
}

/** 檔案不是這個讀取器支援的 Arrow IPC（壞檔，或用了沒實作的功能）。 */
class FeatherFormatException(message: String) : Exception(message)

class ColumnNotFoundException(val name: String, val available: List<String>) :
  Exception("找不到欄 $name；有 ${available.size} 欄")

/**
 * 只靠 Range 讀 Arrow IPC 檔（FinLab 的 feather）的一欄與 date 欄，不抓整檔。
 * 對照組：tools/arrow_range.py。
 */
object FeatherColumnReader {
  private const val MAGIC = "ARROW1"
  private const val TYPE_FLOATING_POINT = 3
  private const val TYPE_TIMESTAMP = 10
  private const val PRECISION_DOUBLE = 2
  private const val HEADER_RECORD_BATCH = 3
  private const val CODEC_LZ4_FRAME = 0
  private const val CODEC_ZSTD = 1

  fun readColumn(src: ByteSource, name: String): Column =
    try {
      read(src, name)
    } catch (e: IndexOutOfBoundsException) {
      throw FeatherFormatException("檔案結構超出範圍：${e.message}")
    } catch (e: BufferUnderflowException) {
      throw FeatherFormatException("檔案結構超出範圍")
    }

  private fun read(src: ByteSource, name: String): Column {
    val size = src.size()
    if (size < 10) throw FeatherFormatException("檔案太小：$size bytes")
    val tail = src.read(size - 10, 10)
    if (String(tail, 4, 6, Charsets.US_ASCII) != MAGIC) throw FeatherFormatException("結尾不是 ARROW1")
    val footerLen = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
    if (footerLen <= 0 || footerLen > size - 10) throw FeatherFormatException("footer 長度不合理：$footerLen")
    val footer = FlatBuf(src.read(size - 10 - footerLen, footerLen), 0)
    val root = footer.root()

    val fields = footer.vector(footer.table(root, 1) ?: throw FeatherFormatException("footer 沒有 schema"), 1)
    val fieldTables = (0 until fields.count).map { i -> fields.start + 4 * i + footer.i32(fields.start + 4 * i) }
    val names = fieldTables.map { footer.string(it, 0) ?: "" }
    val col = names.indexOf(name)
    if (col < 0) throw ColumnNotFoundException(name, names)

    val blocks = footer.vector(root, 3)
    if (blocks.count != 1) throw FeatherFormatException("只支援 1 個 record batch，檔案有 ${blocks.count} 個")
    val blockOffset = footer.i64(blocks.start)
    val metaLen = footer.i32(blocks.start + 8)

    val dateUnit = timestampUnit(footer, fieldTables[0], names[0])
    val valueField = fieldTables[col]
    val valueType = footer.u8(footer.field(valueField, 2).takeIf { it >= 0 } ?: throw FeatherFormatException("欄 $name 沒有型別"))
    if (valueType != TYPE_FLOATING_POINT) throw FeatherFormatException("欄 $name 型別碼 $valueType，只支援 double")
    val precision = footer.field(footer.table(valueField, 3) ?: throw FeatherFormatException("欄 $name 沒有型別內容"), 0)
      .let { if (it < 0) 0 else footer.u16(it) }
    if (precision != PRECISION_DOUBLE) throw FeatherFormatException("欄 $name 精度碼 $precision，只支援 double")

    val meta = src.read(blockOffset, metaLen)
    if (!(0..3).all { meta[it] == 0xFF.toByte() }) throw FeatherFormatException("batch 缺少連續標記")
    val msg = FlatBuf(meta, 8)
    val msgRoot = msg.root()
    if (msg.u8(msg.field(msgRoot, 1).takeIf { it >= 0 } ?: -1) != HEADER_RECORD_BATCH) {
      throw FeatherFormatException("block 內不是 RecordBatch")
    }
    val batch = msg.table(msgRoot, 2) ?: throw FeatherFormatException("RecordBatch 缺 header")
    val nodes = msg.vector(batch, 1)
    val buffers = msg.vector(batch, 2)
    if (nodes.count != names.size || buffers.count != 2 * names.size) {
      throw FeatherFormatException("只支援純數值欄：nodes=${nodes.count} buffers=${buffers.count} fields=${names.size}")
    }
    val codec = msg.table(batch, 3)?.let { c -> msg.field(c, 0).let { if (it < 0) CODEC_LZ4_FRAME else msg.u8(it) } }
    val body = blockOffset + metaLen

    fun buffer(i: Int): ByteArray {
      val offset = msg.i64(buffers.start + 16 * i)
      val length = msg.i64(buffers.start + 16 * i + 8)
      if (length == 0L) return ByteArray(0)
      if (length < 0 || length > Int.MAX_VALUE) throw FeatherFormatException("buffer 長度不合理：$length")
      val raw = src.read(body + offset, length.toInt())
      if (codec == null) return raw
      if (raw.size < 8) throw FeatherFormatException("壓縮 buffer 少於 8 bytes")
      val uncompressed = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getLong(0)
      if (uncompressed == -1L) return raw.copyOfRange(8, raw.size)
      if (uncompressed < 0 || uncompressed > Int.MAX_VALUE) throw FeatherFormatException("解壓後長度不合理：$uncompressed")
      return when (codec) {
        CODEC_ZSTD -> Zstd.decompress(raw.copyOfRange(8, raw.size), uncompressed.toInt())
        CODEC_LZ4_FRAME -> throw FeatherFormatException("LZ4 壓縮尚未支援")
        else -> throw FeatherFormatException("未知壓縮碼 $codec")
      }
    }

    val rows = msg.i64(nodes.start)
    if (rows < 0 || rows > Int.MAX_VALUE) throw FeatherFormatException("列數不合理：$rows")
    val n = rows.toInt()
    if (msg.i64(nodes.start + 16 * col) != rows) throw FeatherFormatException("欄 $name 的列數跟 date 欄不同")
    if (msg.i64(nodes.start + 8) != 0L) throw FeatherFormatException("date 欄含 null")

    val dateBytes = buffer(1)
    val valueBytes = buffer(2 * col + 1)
    if (dateBytes.size < n * 8 || valueBytes.size < n * 8) throw FeatherFormatException("資料 buffer 比列數短")
    val dateBuf = ByteBuffer.wrap(dateBytes).order(ByteOrder.LITTLE_ENDIAN)
    val valueBuf = ByteBuffer.wrap(valueBytes).order(ByteOrder.LITTLE_ENDIAN)
    val toNanos = dateUnit.nanosPerTick
    val dates = LongArray(n) { Math.multiplyExact(dateBuf.getLong(it * 8), toNanos) }
    val values = DoubleArray(n) { valueBuf.getDouble(it * 8) }

    val nullCount = msg.i64(nodes.start + 16 * col + 8)
    val valid = BooleanArray(n) { true }
    if (nullCount > 0) {
      val bitmap = buffer(2 * col)
      // validity buffer 長度 0 是 Arrow 對「全部有效」的另一種寫法。
      if (bitmap.isNotEmpty()) {
        if (bitmap.size * 8 < n) throw FeatherFormatException("validity bitmap 比列數短")
        for (k in 0 until n) valid[k] = (bitmap[k shr 3].toInt() shr (k and 7)) and 1 == 1
      }
    }
    return Column(dates, values, valid)
  }

  private enum class TimeUnit(val nanosPerTick: Long) {
    SECOND(1_000_000_000L), MILLI(1_000_000L), MICRO(1_000L), NANO(1L)
  }

  private fun timestampUnit(footer: FlatBuf, field: Int, fieldName: String): TimeUnit {
    val type = footer.field(field, 2)
    if (type < 0 || footer.u8(type) != TYPE_TIMESTAMP) throw FeatherFormatException("第 0 欄 $fieldName 不是 Timestamp")
    val ts = footer.table(field, 3) ?: throw FeatherFormatException("第 0 欄沒有 Timestamp 內容")
    val unit = footer.field(ts, 0).let { if (it < 0) 0 else footer.u16(it) }
    return TimeUnit.entries.getOrNull(unit) ?: throw FeatherFormatException("未知的時間單位碼 $unit")
  }

  private class Vec(val start: Int, val count: Int)

  /** 最小 flatbuffers 讀取器：欄位用 vtable 索引查，沒設的欄位回 -1。 */
  private class FlatBuf(bytes: ByteArray, private val base: Int) {
    private val b: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    fun u8(p: Int): Int = b.get(p).toInt() and 0xFF
    fun u16(p: Int): Int = b.getShort(p).toInt() and 0xFFFF
    fun i32(p: Int): Int = b.getInt(p)
    fun i64(p: Int): Long = b.getLong(p)

    fun root(): Int = base + i32(base)

    fun field(tab: Int, idx: Int): Int {
      val vt = tab - i32(tab)
      val o = 4 + idx * 2
      if (o >= u16(vt)) return -1
      val off = u16(vt + o)
      return if (off == 0) -1 else tab + off
    }

    fun table(tab: Int, idx: Int): Int? = field(tab, idx).takeIf { it >= 0 }?.let { it + i32(it) }

    fun vector(tab: Int, idx: Int): Vec {
      val p = field(tab, idx)
      if (p < 0) return Vec(0, 0)
      val v = p + i32(p)
      return Vec(v + 4, i32(v))
    }

    fun string(tab: Int, idx: Int): String? {
      val p = field(tab, idx)
      if (p < 0) return null
      val s = p + i32(p)
      val n = i32(s)
      return String(b.array(), s + 4, n, Charsets.UTF_8)
    }
  }
}
