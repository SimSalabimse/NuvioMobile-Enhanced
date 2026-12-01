package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleChoiceTest {
    @Test
    fun sync_off_no_fit() {
        val tracks = listOf("embedded", "sidecar", "forced")
        for (track in tracks) {
            val fit = subtitleFitForSync(syncOn = false, speed = 0.96, delayMs = -400L)
            assertEquals(1.0, fit.subSpeed, track)
            assertEquals(0L, fit.subDelayMs, track)
        }
        val on = subtitleFitForSync(syncOn = true, speed = 0.96, delayMs = -400L)
        assertEquals(0.96, on.subSpeed)
        assertEquals(-400L, on.subDelayMs)
    }

    @Test
    fun restore_saved_sidecar() {
        val choice = restoredSubtitleChoice(
            savedType = PersistedSubtitleSelectionType.ADDON,
            savedSidecarId = "side-en",
            embeddedTrackIds = listOf("embedded-0"),
            availableSidecarIds = listOf("side-en"),
        )
        assertEquals("sidecar:side-en", choice)

        val firstScan = restoredSubtitleChoice(
            savedType = PersistedSubtitleSelectionType.ADDON,
            savedSidecarId = "side-en",
            embeddedTrackIds = listOf("embedded-0"),
            availableSidecarIds = emptyList(),
            addonsSettled = false,
        )
        assertEquals("waiting", firstScan)

        val settledAndMissing = restoredSubtitleChoice(
            savedType = PersistedSubtitleSelectionType.ADDON,
            savedSidecarId = "side-en",
            embeddedTrackIds = listOf("embedded-0"),
            availableSidecarIds = emptyList(),
            addonsSettled = true,
        )
        assertEquals("absent", settledAndMissing)
    }
}
