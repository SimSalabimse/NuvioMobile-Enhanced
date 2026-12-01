package com.nuvio.app.features.player.skip

import com.nuvio.app.features.analysis.SegmentGuess
import com.nuvio.app.features.analysis.SkipLearning
import com.nuvio.app.features.player.CHAPTER_SKIP_PROVIDER
import com.nuvio.app.features.player.ON_DEVICE_SKIP_PROVIDER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SkipSourceLabelTest {
    @Test fun yourMark() = assertEquals("Your mark", skipSourceLabel(SkipLearning.PROVIDER))
    @Test fun importedWithoutTheLedgerIsNotYourMark() = assertEquals(null, skipSourceLabel(SkipLearning.PROVIDER_IMPORTED))
    @Test fun theIntroDb() = assertEquals("TheIntroDB", skipSourceLabel(TheIntroDb.PROVIDER))
    @Test fun onDevice() = assertEquals("Detected", skipSourceLabel(ON_DEVICE_SKIP_PROVIDER))
    @Test fun chapters() = assertEquals("Detected", skipSourceLabel(CHAPTER_SKIP_PROVIDER))
    @Test fun introDb() = assertEquals("IntroDB", skipSourceLabel("introdb"))
    @Test fun aniSkip() = assertEquals("AniSkip", skipSourceLabel("aniskip"))
    @Test fun animeSkip() = assertEquals("Anime-Skip", skipSourceLabel("animeskip"))
    @Test fun guess() = assertEquals("Guess", skipSourceLabel(SegmentGuess.PROVIDER))
    @Test fun postCreditsHeuristicIsNotAGuess() = assertNull(skipSourceLabel("heuristic"))
    @Test fun unknownAndMissing() {
        assertNull(skipSourceLabel("something-else"))
        assertNull(skipSourceLabel(null))
    }
}
