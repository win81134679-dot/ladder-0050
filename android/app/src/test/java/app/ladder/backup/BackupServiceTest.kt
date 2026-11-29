package app.ladder.backup

import app.ladder.BackupPayload
import app.ladder.Opening
import app.ladder.Position
import app.ladder.Rules
import app.ladder.store.ChangeOrigin
import app.ladder.testing.newStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupServiceTest {
  @get:Rule val tmp = TemporaryFolder()

  @Test fun `檔案備份寫到各自的檔名，同名覆寫，讀得回來`() {
    val dir = tmp.newFolder()
    val b = LocalFileBackup(DirectoryFolder(dir, "下載/0050加減碼"))
    assertNull(b.read())
    b.write(BackupPayload(exportedAt = "1"))
    b.write(BackupPayload(exportedAt = "2"))
    b.write(BackupPayload(exportedAt = "x"), BackupSlot.BEFORE_IMPORT)

    assertEquals("2", b.read()!!.exportedAt)
    assertEquals("x", b.read(BackupSlot.BEFORE_IMPORT)!!.exportedAt)
    assertEquals(setOf("backup.json", "backup.before-import.json"), dir.list()!!.toSet())
    assertEquals("下載/0050加減碼/backup.json", b.describe())
  }

  @Test fun `匯入預覽列出匯出時間、持倉、規則是否預設，不改現狀`() {
    val store = newStore(tmp.newFolder())
    val svc = BackupService(store, LocalFileBackup(DirectoryFolder(tmp.newFolder()))) { p ->
      Position(p.opening.shares + 1, 0.0, 0.0, p.opening.cash - 1, 0.0, 0.0, 0.0, 0.0, "")
    }
    val json = BackupCodec.encode(
      BackupPayload(exportedAt = "2026-11-29T23:00:00+08:00", rules = Rules(dropPct = 0.2), opening = Opening(shares = 100.0, cash = 500.0)),
    )
    val pv = svc.previewImport(json)
    assertEquals("2026-11-29T23:00:00+08:00", pv.exportedAt)
    assertEquals(101.0, pv.shares!!, 0.0)
    assertEquals(499.0, pv.cash!!, 0.0)
    assertFalse(pv.rulesAreDefault)
    assertEquals(Opening(), store.opening.value)
  }

  @Test fun `套用匯入前先把現狀寫成 before-import，再整份換掉並標 IMPORT`() {
    val store = newStore(tmp.newFolder())
    store.setOpening(Opening(shares = 7.0))
    val files = LocalFileBackup(DirectoryFolder(tmp.newFolder()))
    val svc = BackupService(store, files)
    val seen = mutableListOf<ChangeOrigin>()
    store.addOnChanged { seen += it }

    svc.applyImport(svc.previewImport(BackupCodec.encode(BackupPayload(opening = Opening(shares = 99.0)))))

    assertEquals(7.0, files.read(BackupSlot.BEFORE_IMPORT)!!.opening.shares, 0.0)
    assertEquals(99.0, store.opening.value.shares, 0.0)
    assertEquals(listOf(ChangeOrigin.IMPORT), seen)
  }

  @Test fun `before-import 寫不出來就不套用`() {
    val store = newStore(tmp.newFolder())
    store.setOpening(Opening(shares = 7.0))
    val broken = object : BackupStore {
      override fun write(payload: BackupPayload, slot: BackupSlot) = throw java.io.IOException("disk full")
      override fun read(slot: BackupSlot): BackupPayload? = null
      override fun describe(slot: BackupSlot) = "x"
    }
    val svc = BackupService(store, broken)
    val pv = svc.previewImport(BackupCodec.encode(BackupPayload(opening = Opening(shares = 99.0))))
    assertThrows(java.io.IOException::class.java) { svc.applyImport(pv) }
    assertEquals(7.0, store.opening.value.shares, 0.0)
  }

  @Test fun `格式不對的檔在預覽就擋下`() {
    val svc = BackupService(newStore(tmp.newFolder()), LocalFileBackup(DirectoryFolder(tmp.newFolder())))
    assertThrows(BackupFormatException::class.java) { svc.previewImport("""{"version":9}""") }
  }

  @Test fun `匯出的內容就是 toBackup 的編碼`() {
    val store = newStore(tmp.newFolder())
    store.updateSettings { it.copy(finlabToken = "t", includeTokenInBackup = false) }
    val svc = BackupService(store, LocalFileBackup(DirectoryFolder(File(tmp.root, "x"))))
    val out = BackupCodec.decode(svc.exportJson())
    assertEquals("", out.settings.finlabToken)
    assertTrue(out.exportedAt.isNotEmpty())
  }
}
