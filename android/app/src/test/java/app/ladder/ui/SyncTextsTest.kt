package app.ladder.ui

import app.ladder.store.SyncDirection
import app.ladder.store.SyncState
import app.ladder.sync.SyncError
import app.ladder.sync.SyncOutcome
import app.ladder.sync.SyncStatus
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncTextsTest {
  private val at = Instant.parse("2026-11-30T09:00:00Z")
  private val hhmm: (Instant) -> String = { "07:59" }

  private fun line(
    on: Boolean = true,
    state: SyncState = SyncState(lastSyncAt = at.toString(), lastDirection = SyncDirection.DOWN),
    status: SyncStatus = SyncStatus.Done(SyncOutcome.UpToDate, at),
    conflict: Boolean = false,
  ) = Texts.syncLine(on, state, status, conflict, hhmm)

  @Test fun `狀態列照規格寫：雲端到這台、這台到雲端`() {
    assertEquals("自動同步中，上次 07:59（雲端→這台）", line().text)
    assertEquals("自動同步中，上次 07:59（這台→雲端）", line(state = SyncState(lastSyncAt = at.toString(), lastDirection = SyncDirection.UP)).text)
    assertFalse(line().error)
  }

  @Test fun `兩邊都改過優先顯示，不當成錯誤`() {
    val l = line(conflict = true, status = SyncStatus.Failed(SyncError.Network("x"), at))
    assertEquals("這台跟雲端都改過，選一份", l.text)
    assertFalse(l.error)
  }

  @Test fun `失敗：自動同步失敗＋原因＋會再試；登入失效只寫請重新登入`() {
    val net = line(status = SyncStatus.Failed(SyncError.Network("x"), at))
    assertEquals("自動同步失敗：連不上網路，會再試", net.text)
    assertTrue(net.error)
    assertEquals("請重新用 Google 登入", line(status = SyncStatus.Failed(SyncError.SignInRequired, at)).text)
    assertEquals("自動同步失敗：雲端一直被別台改動，會再試", line(status = SyncStatus.Failed(SyncError.Contended, at)).text)
    assertEquals("已取消登入", line(status = SyncStatus.Failed(SyncError.GoogleCancelled, at)).text)
  }

  @Test fun `還沒搬過資料與同步關閉`() {
    assertEquals("自動同步中，還沒搬過資料", line(state = SyncState()).text)
    assertEquals("同步已關閉", line(on = false).text)
  }

  @Test fun `說明文字跟畫面規格一字不差，token 開關的說明改了`() {
    assertEquals(
      "登入同一個 Google 帳號的手機與電腦會自動同步同一份資料：打開 App、每 5 分鐘、你改了東西之後都會同步。兩台在同步之前都改過時，不會自動蓋掉，會請你選一份。",
      Texts.SYNC_EXPLAIN,
    )
    assertEquals("只管匯出檔與自動備份檔；Google 同步一律會帶金鑰", Texts.TOKEN_BACKUP_NOTE)
  }
}
