package eu.kanade.tachiyomi.data.library

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class LibraryUpdateModeTest {

    @Test
    fun `full updates require charging`() {
        LibraryUpdateMode.FULL.canRun(isCharging = false) shouldBe false
        LibraryUpdateMode.FULL.canRun(isCharging = true) shouldBe true
        LibraryUpdateMode.RECENT.canRun(isCharging = false) shouldBe true
    }

    @Test
    fun `manual library refresh respects charging`() {
        LibraryUpdateMode.forManualRefresh(isCharging = false) shouldBe LibraryUpdateMode.RECENT
        LibraryUpdateMode.forManualRefresh(isCharging = true) shouldBe LibraryUpdateMode.FULL
    }

    @Test
    fun `automatic full refreshes run at most daily`() {
        LibraryUpdateMode.chargingIntervalHours(1) shouldBe 24L
        LibraryUpdateMode.chargingIntervalHours(24) shouldBe 24L
        LibraryUpdateMode.chargingIntervalHours(168) shouldBe 168L
    }
}
