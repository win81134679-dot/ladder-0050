package app.ladder.backup

import app.ladder.BackupPayload
import app.ladder.testing.newStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AutoBackupTest {
  @get:Rule val tmp = TemporaryFolder()

  private class Recording : BackupStore {
    val writes = mutableListOf<BackupPayload>()
    override fun write(payload: BackupPayload, slot: BackupSlot) {
      writes += payload
    }
    override fun read(slot: BackupSlot): BackupPayload? = writes.lastOrNull()
    override fun describe(slot: BackupSlot) = "test/${slot.fileName}"
  }

  @Test fun `連續改動停 2 秒才寫一次，寫的是最後的狀態`() = runTest {
    val store = newStore(tmp.newFolder())
    val rec = Recording()
    AutoBackup(store, rec, backgroundScope, delayMs = 2_000).start()
    runCurrent()

    store.updateSettings { it.copy(updateHour = 15) }
    advanceTimeBy(1_000)
    store.updateSettings { it.copy(updateHour = 16) }
    advanceTimeBy(1_000)
    store.updateSettings { it.copy(updateHour = 18) }
    advanceTimeBy(1_999)
    runCurrent()
    assertEquals(0, rec.writes.size)

    advanceTimeBy(2)
    runCurrent()
    assertEquals(1, rec.writes.size)
    assertEquals(18, rec.writes.single().settings.updateHour)
  }

  @Test fun `改了又改回去，內容跟上次寫的一樣就不再寫`() = runTest {
    val store = newStore(tmp.newFolder())
    val rec = Recording()
    val auto = AutoBackup(store, rec, backgroundScope, delayMs = 2_000)
    auto.start()
    runCurrent()

    store.updateSettings { it.copy(updateMinute = 30) }
    advanceTimeBy(2_001)
    runCurrent()
    store.updateSettings { it.copy(updateMinute = 45) }
    store.updateSettings { it.copy(updateMinute = 30) }
    advanceTimeBy(2_001)
    runCurrent()

    assertEquals(1, rec.writes.size)
    assertTrue(auto.status.value is BackupStatus.Written)
  }

  @Test fun `關掉自動備份後改動不寫檔`() = runTest {
    val store = newStore(tmp.newFolder())
    val rec = Recording()
    AutoBackup(store, rec, backgroundScope, delayMs = 2_000).start()
    runCurrent()

    store.updateSettings { it.copy(autoBackup = false) }
    store.updateSettings { it.copy(updateHour = 9) }
    advanceTimeBy(5_000)
    runCurrent()

    assertEquals(0, rec.writes.size)
  }

  @Test fun `寫入失敗記在狀態裡，下次改動再試`() = runTest {
    val store = newStore(tmp.newFolder())
    var fail = true
    val rec = Recording()
    val flaky = object : BackupStore by rec {
      override fun write(payload: BackupPayload, slot: BackupSlot) {
        if (fail) throw java.io.IOException("磁碟滿了") else rec.write(payload, slot)
      }
    }
    val auto = AutoBackup(store, flaky, backgroundScope, delayMs = 2_000)
    auto.start()
    runCurrent()

    store.updateSettings { it.copy(updateHour = 9) }
    advanceTimeBy(2_001)
    runCurrent()
    assertEquals("磁碟滿了", (auto.status.value as BackupStatus.Failed).message)

    fail = false
    store.updateSettings { it.copy(updateHour = 10) }
    advanceTimeBy(2_001)
    runCurrent()
    assertEquals(10, rec.writes.single().settings.updateHour)
  }
}
