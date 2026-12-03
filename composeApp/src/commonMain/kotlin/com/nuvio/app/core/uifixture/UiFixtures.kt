package com.nuvio.app.core.uifixture

import com.nuvio.app.navigation.AppRoute
import com.nuvio.app.navigation.DetailRoute
import com.nuvio.app.navigation.DownloadShowRoute
import com.nuvio.app.navigation.DownloadsRoute

/**
 * Debug-only screenshot states. Release never reads the launch argument or the
 * connectivity file: [decideUiFixture] returns before the reader runs.
 *
 * Launch with `-NuvioUiFixture <name>` or the environment variable
 * [UI_FIXTURE_ENVIRONMENT]. A sibling file [UI_FIXTURE_CONNECTIVITY_FILE] in
 * Documents (`online` / `offline`) drives the real connectivity watcher.
 */
enum class UiFixture(
    val wireName: String,
    val startsOnline: Boolean,
) {
    HomeOnline("home-online", startsOnline = true),
    HomeOffline("home-offline", startsOnline = false),
    /** First home hero is a 2:3 poster. [HomeOnline] stays the wide banner. */
    HomeTall("home-tall", startsOnline = true),
    DetailsOnline("details-online", startsOnline = true),
    DetailsOffline("details-offline", startsOnline = false),
    DetailsMovieOffline("details-movie-offline", startsOnline = false),
    /** Details hero uses the 2:3 poster. [DetailsOnline] stays the wide background. */
    DetailsTall("details-tall", startsOnline = true),
    Downloads("downloads", startsOnline = true),
    DownloadsSeason("downloads-season", startsOnline = true),
    /**
     * The finished episode is the bundled colour-bars clip on the real private player route.
     * Analysis, download transfers, and account writes stay off.
     */
    DownloadsPlay("downloads-play", startsOnline = true),
    /** Home continue-watching uses the same clip and returns to Home. */
    HomePlay("home-play", startsOnline = true),
    LongTitles("long-titles", startsOnline = true),
    SmartDownloads("smart-downloads", startsOnline = true),
    PlayerSubmitBar("player-submit-bar", startsOnline = true),
    PlayerSubmitBarLong("player-submit-bar-long", startsOnline = true),
    PlayerSubmitBarFresh("player-submit-bar-fresh", startsOnline = true),
    PlayerSubmitBarTouchedInvalid("player-submit-bar-touched-invalid", startsOnline = true),
    SeasonOverview("season-overview", startsOnline = true),
    SeasonOverviewLong("season-overview-long", startsOnline = true),
    SeasonPoster("season-poster", startsOnline = true),
    /**
     * Episode 1 plays from a remote URL. Debug builds hand the engine the
     * bundled clip instead, so tapping the next-episode card into the
     * downloaded episode 2 is not a local-to-local handoff.
     */
    NextEpisodeDownload("next-episode-download", startsOnline = true),
    /**
     * Carrier for the UI walk. The screen id lives on [UiFixtureRequest.walkId]
     * and is registered in `UiWalkScreens`, so another fixture can be appended
     * above this entry without editing that list.
     */
    Walk("walk", startsOnline = true),
    ;

    fun launchRoute(): AppRoute? = when (this) {
        HomeOnline, HomeOffline, HomeTall, HomePlay, LongTitles, PlayerSubmitBar, PlayerSubmitBarLong,
        PlayerSubmitBarFresh, PlayerSubmitBarTouchedInvalid, NextEpisodeDownload,
        -> null
        DetailsOnline, DetailsOffline, DetailsTall, SmartDownloads, SeasonOverview, SeasonOverviewLong, SeasonPoster -> DetailRoute(
            type = UiFixtureCatalog.SERIES_TYPE,
            id = UiFixtureCatalog.SERIES_ID,
            title = UiFixtureCatalog.SERIES_TITLE,
        )
        DetailsMovieOffline -> DetailRoute(
            type = UiFixtureCatalog.MOVIE_TYPE,
            id = UiFixtureCatalog.MOVIE_ID,
            title = UiFixtureCatalog.MOVIE_TITLE,
        )
        Downloads -> DownloadsRoute()
        DownloadsSeason, DownloadsPlay -> DownloadShowRoute(
            showId = UiFixtureCatalog.DOWNLOADS_SEASON_SHOW_ID,
            title = UiFixtureCatalog.LONG_TITLE,
        )
        Walk -> UiWalkScreens.route()
    }

    companion object {
        fun fromWireName(raw: String?): UiFixture? {
            val name = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireName == name }
        }
    }
}

const val UI_FIXTURE_ARGUMENT = "-NuvioUiFixture"
const val UI_FIXTURE_ENVIRONMENT = "NUVIO_UI_FIXTURE"
const val UI_FIXTURE_CONNECTIVITY_FILE = "nuvio-ui-connectivity.txt"
const val UI_FIXTURE_ACTION_FILE = "nuvio-ui-action.txt"
const val UI_FIXTURE_CONNECTIVITY_POLL_MS = 300L

data class UiFixtureDecision(
    val fixture: UiFixture?,
    val widthDp: Int? = null,
    val walkId: String? = null,
) {
    val status: String
        get() = fixture?.wireName ?: "disabled"
}

/** Landscape widths the submit-bar fixture can pin with a `@dp` suffix. */
internal const val PlayerSubmitBarDefaultWidthDp = 844
internal const val PlayerSubmitBarLongDefaultWidthDp = 667

internal fun UiFixture.acceptsWidthSuffix(): Boolean =
    this == UiFixture.PlayerSubmitBar || this == UiFixture.PlayerSubmitBarLong

internal fun UiFixture.resolvedSubmitBarWidthDp(suffix: Int?): Int? = when (this) {
    UiFixture.PlayerSubmitBar -> suffix ?: PlayerSubmitBarDefaultWidthDp
    UiFixture.PlayerSubmitBarLong -> suffix ?: PlayerSubmitBarLongDefaultWidthDp
    else -> null
}

/**
 * Release gate. When [isDebugBinary] is false the [readRaw] lambda is not called,
 * so a release binary does not touch process arguments or the environment.
 */
fun decideUiFixture(isDebugBinary: Boolean, readRaw: () -> String?): UiFixtureDecision {
    if (!isDebugBinary) return UiFixtureDecision(null)
    val request = parseUiFixtureRequest(readRaw()) ?: return UiFixtureDecision(null)
    return UiFixtureDecision(request.fixture, request.widthDp, request.walkId)
}

data class UiFixtureRequest(
    val fixture: UiFixture,
    val widthDp: Int?,
    val walkId: String? = null,
)

/**
 * A bare name, `-NuvioUiFixture <name>`, or `NUVIO_UI_FIXTURE=<name>`.
 * `player-submit-bar@667` is [UiFixture.PlayerSubmitBar] at 667 dp.
 */
fun parseUiFixtureLaunch(raw: String?): UiFixture? = parseUiFixtureRequest(raw)?.fixture

fun parseUiFixtureRequest(raw: String?): UiFixtureRequest? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val value = when {
        text.startsWith("$UI_FIXTURE_ARGUMENT ") -> text.substringAfter(' ').trim()
        text.startsWith("$UI_FIXTURE_ARGUMENT=") -> text.substringAfter('=').trim()
        text.startsWith("$UI_FIXTURE_ENVIRONMENT=") -> text.substringAfter('=').trim()
        else -> text
    }.substringBefore('\n').trim()
    val (name, width) = splitUiFixtureWidth(value)
    val fixture = UiFixture.fromWireName(name)
    if (fixture == null) {
        if (width != null) return null
        val walkId = UiWalkScreens.idForWireName(name) ?: return null
        return UiFixtureRequest(UiFixture.Walk, null, walkId)
    }
    if (width != null && !fixture.acceptsWidthSuffix()) return null
    return UiFixtureRequest(fixture, width)
}

private fun splitUiFixtureWidth(value: String): Pair<String, Int?> {
    val at = value.lastIndexOf('@')
    if (at <= 0) return value to null
    val width = value.substring(at + 1).toIntOrNull()
    if (width == null || width !in 1..4_000) return value to null
    return value.substring(0, at) to width
}

/**
 * Environment wins when it is non-blank, otherwise the `-NuvioUiFixture` argument.
 * Unknown names are ignored.
 */
fun parseUiFixtureArguments(arguments: List<String>, environmentValue: String?): UiFixture? {
    parseUiFixtureLaunch(environmentValue)?.let { return it }
    val flag = arguments.indexOf(UI_FIXTURE_ARGUMENT)
    if (flag >= 0) return parseUiFixtureLaunch(arguments.getOrNull(flag + 1))
    val inline = arguments.firstOrNull { argument ->
        argument.startsWith("$UI_FIXTURE_ARGUMENT=")
    }
    return parseUiFixtureLaunch(inline)
}

/** `dismiss` in [UI_FIXTURE_ACTION_FILE]. Anything else is ignored. */
fun parseFixtureAction(raw: String?): String? {
    val word = raw?.trim()?.lowercase()?.substringBefore('\n')?.trim().orEmpty()
    return word.takeIf { it == "dismiss" }
}

/** Words the connectivity file and the script agree on. Null means "leave it". */
fun parseConnectivityWord(raw: String?): Boolean? {
    val word = raw?.trim()?.lowercase()?.substringBefore('\n')?.trim().orEmpty()
    return when (word) {
        "online", "on", "true", "yes", "1" -> true
        "offline", "off", "false", "no", "0" -> false
        else -> null
    }
}

object UiFixtureSession {
    var pendingRoute: AppRoute? = null
    var submitBarWidthDp: Int? = null
    var walkId: String? = null
    /** Tests only. Production leaves this null and reads the launch argument. */
    var testFixture: UiFixture? = null
}

/** The bundled clip fixtures. They do not analyse, download, or write an account. */
internal fun UiFixture?.playsBundledClip(): Boolean =
    this == UiFixture.DownloadsPlay || this == UiFixture.HomePlay || this == UiFixture.NextEpisodeDownload

/** Elapsed time on the real player. The visible text moves while the clip plays. */
internal const val PLAYER_ELAPSED_TAG = "player-elapsed"

/** The next-episode card. The simulator taps this after episode 1 ends. */
internal const val NEXT_EPISODE_CARD_TAG = "next-episode-card"

/** The play badge on that card. It is the hittable control that starts the next episode. */
internal const val NEXT_EPISODE_PLAY_TAG = "next-episode-play"

/** `player-episode-1`, then `player-episode-2` after the card is tapped. */
internal const val PLAYER_EPISODE_TAG_PREFIX = "player-episode-"

/**
 * The debug next-episode fixture keeps [UiFixtureCatalog.NEXT_EPISODE_STREAM_URL]
 * as the player URL, so the downloaded episode is not a local handoff.
 * The engine plays the bundled clip under that URL.
 */
internal fun fixtureEnginePlaybackUrl(activeUrl: String): String {
    if (currentUiFixture() != UiFixture.NextEpisodeDownload) return activeUrl
    if (activeUrl != UiFixtureCatalog.NEXT_EPISODE_STREAM_URL) return activeUrl
    return UiFixtureCatalog.layoutClipFileUrl()
}

expect fun activeUiFixture(): UiFixture?

/**
 * The simulator cannot press the Compose next-episode control. The fixture
 * button on iOS calls this, which runs the same play action as the card.
 */
internal expect fun bindUiFixturePlayNext(play: (() -> Unit)?)

internal expect fun startConnectivityFixturePoller()

/** Launch argument the beta smoke UI test passes. A normal launch never includes it. */
const val UI_TEST_SKIP_ONBOARDING_ARGUMENT = "-uiTestSkipOnboarding"

/**
 * True only for a debug binary launched with [UI_TEST_SKIP_ONBOARDING_ARGUMENT].
 * A release binary does not call [readArguments].
 */
fun skipsOnboardingForLaunch(isDebugBinary: Boolean, readArguments: () -> List<String>): Boolean {
    if (!isDebugBinary) return false
    return readArguments().any { it == UI_TEST_SKIP_ONBOARDING_ARGUMENT }
}

expect fun uiTestSkipsOnboarding(): Boolean

private val capturedFixture: UiFixture? by lazy { activeUiFixture() }

fun currentUiFixture(): UiFixture? = UiFixtureSession.testFixture ?: capturedFixture

fun uiFixturesActive(): Boolean = currentUiFixture() != null
