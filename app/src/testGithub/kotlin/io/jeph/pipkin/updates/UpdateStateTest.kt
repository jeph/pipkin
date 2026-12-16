package io.jeph.pipkin.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateStateTest {
  @Test
  fun manualChecksUnlockAtOneMinuteAndRecoverFromAClockRollback() {
    val started = 100_000L
    assertEquals(160_000L, nextManualCheck(started, started + 59_999))
    assertEquals(0L, nextManualCheck(started, started + 60_000))
    assertEquals(0L, nextManualCheck(started, started - 1))
  }

  @Test
  fun automaticDownloadNeedsBothOptInsAndAnOutstandingRelease() {
    val pending = UpdateState(
      installed = "0.0.1",
      checks = true,
      downloads = true,
      checked = null,
      nextCheck = 0,
      release = GitHubRelease(2, 100, "a".repeat(64), ""),
      ready = false,
      announce = false,
    )
    assertTrue(pending.downloadPending)
    assertFalse(pending.copy(checks = false).downloadPending)
    assertFalse(pending.copy(downloads = false).downloadPending)
    assertFalse(pending.copy(release = null).downloadPending)
    assertFalse(pending.copy(ready = true).downloadPending)
  }
}
