package app.ladder.backup

import app.ladder.BackupPayload
import java.io.File
import java.io.IOException

/** 同一個資料夾裡的三個檔：主備份、匯入前的現狀、雲端套用前的現狀。 */
enum class BackupSlot(val fileName: String) {
  MAIN("backup.json"),
  BEFORE_IMPORT("backup.before-import.json"),
  BEFORE_SYNC("backup.before-sync.json"),
}

/** 備份放哪裡。v1 只有 [LocalFileBackup]；Firebase 是另外的同步，不是這個介面。 */
interface BackupStore {
  /** 寫完整份才取代舊檔；同名覆寫。 */
  fun write(payload: BackupPayload, slot: BackupSlot = BackupSlot.MAIN)

  /** 沒有這個檔回 null；檔壞了丟 [BackupFormatException]。 */
  fun read(slot: BackupSlot = BackupSlot.MAIN): BackupPayload?

  /** 給人看的位置，例如「下載/0050加減碼/backup.json」。 */
  fun describe(slot: BackupSlot = BackupSlot.MAIN): String
}

/** 一個可以照名字讀寫整個檔的資料夾。 */
interface DocumentFolder {
  val location: String

  /** 先寫到暫存、寫完才換上 [name]。 */
  fun write(name: String, bytes: ByteArray)

  fun read(name: String): ByteArray?
}

class LocalFileBackup(private val folder: DocumentFolder) : BackupStore {
  override fun write(payload: BackupPayload, slot: BackupSlot) =
    folder.write(slot.fileName, BackupCodec.encode(payload).toByteArray(Charsets.UTF_8))

  override fun read(slot: BackupSlot): BackupPayload? =
    folder.read(slot.fileName)?.let { BackupCodec.decode(it.toString(Charsets.UTF_8)) }

  override fun describe(slot: BackupSlot): String = "${folder.location}/${slot.fileName}"
}

/** 一般檔案系統的資料夾（測試用；Windows 版同規格）。 */
class DirectoryFolder(private val dir: File, override val location: String = dir.path) : DocumentFolder {
  override fun write(name: String, bytes: ByteArray) {
    dir.mkdirs()
    val tmp = File(dir, "$name.tmp")
    tmp.writeBytes(bytes)
    val target = File(dir, name)
    if (!tmp.renameTo(target)) {
      target.delete()
      if (!tmp.renameTo(target)) throw IOException("無法換上 ${target.path}")
    }
  }

  override fun read(name: String): ByteArray? = File(dir, name).takeIf { it.isFile }?.readBytes()
}
