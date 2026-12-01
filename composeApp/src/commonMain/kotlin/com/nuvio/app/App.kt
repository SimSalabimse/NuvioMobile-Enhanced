package com.nuvio.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import com.nuvio.app.core.ui.background.AppBackgroundHost
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.LocalPlatformContext
import coil3.compose.setSingletonImageLoaderFactory
import coil3.request.CachePolicy
import coil3.request.crossfade
import coil3.svg.SvgDecoder
import com.nuvio.app.core.automation.AUTOMATION_ACCESSIBILITY_ID
import com.nuvio.app.core.automation.AutomationTestMode
import com.nuvio.app.core.perf.PerformanceOptimization
import com.nuvio.app.core.perf.PerformanceSettings
import com.nuvio.app.core.perf.PosterOfflineImageFetcher
import com.nuvio.app.core.perf.addPerformanceInterceptors
import com.nuvio.app.core.perf.applyPosterMemoryCachePolicy
import com.nuvio.app.core.poster.CustomPosterFallbackInterceptor
import com.nuvio.app.core.ui.NativeProfileSwitcherController
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.uifixture.PlayerSubmitBarFixtureScreen
import com.nuvio.app.core.uifixture.UiFixture
import com.nuvio.app.core.uifixture.currentUiFixture
import com.nuvio.app.core.ui.configurePlatformImageLoader
import com.nuvio.app.core.ui.platformProvidesImageLoader
import com.nuvio.app.features.servers.plex.PlexArtworkInterceptor
import com.nuvio.app.features.servers.silo.SiloArtworkInterceptor
import com.nuvio.app.features.settings.ThemeSettingsRepository
import com.nuvio.app.navigation.AppRoute
import com.nuvio.app.navigation.TabsRoute

fun disposeRoute(route: AppRoute) {
    disposeRouteResources(route)
}

fun setPlayerParkedInPictureInPicture(parked: Boolean) {
    com.nuvio.app.core.ui.background.AppBackgroundRepository.setPlayerParked(parked)
    com.nuvio.app.features.player.MiniPlayerController.parkedInPictureInPicture = parked
}

@OptIn(ExperimentalCoilApi::class)
@Composable
@Preview
fun App(
    initialTab: AppScreenTab = AppScreenTab.Home,
    initialRoute: AppRoute = TabsRoute,
    useNativeNavigation: Boolean = false,
    useNativeTabBar: Boolean = false,
    useTabletFloatingTabBar: Boolean = false,
    ownsAppRuntime: Boolean = true,
    bypassAppGate: Boolean = false,
    onNavigate: ((AppRoute, launchSingleTop: Boolean) -> Unit)? = null,
    onGoBack: (() -> Unit)? = null,
    onReplace: ((AppRoute) -> Unit)? = null,
    onActivate: ((AppScreenTab) -> Unit)? = null,
    onAppReady: ((Boolean) -> Unit)? = null,
    onTabTitles: ((home: String, search: String, library: String, profile: String, switchProfile: String, addProfile: String) -> Unit)? = null,
    nativeProfileSwitcherController: NativeProfileSwitcherController? = null,
    appGateController: AppGateController? = null,
) {
    AppEnvironment {
        val fixture = currentUiFixture()
        if (fixture == UiFixture.PlayerSubmitBar ||
            fixture == UiFixture.PlayerSubmitBarLong ||
            fixture == UiFixture.PlayerSubmitBarFresh ||
            fixture == UiFixture.PlayerSubmitBarTouchedInvalid
        ) {
            PlayerSubmitBarFixtureScreen()
            return@AppEnvironment
        }
        if (fixture == UiFixture.Walk && com.nuvio.app.core.uifixture.UiWalkScreens.showsOverlay()) {
            com.nuvio.app.core.uifixture.UiWalkOverlay()
            return@AppEnvironment
        }
        AppGate(
            initialTab = initialTab,
            initialRoute = initialRoute,
            useNativeNavigation = useNativeNavigation,
            useNativeTabBar = useNativeTabBar,
            useTabletFloatingTabBar = useTabletFloatingTabBar,
            ownsAppRuntime = ownsAppRuntime,
            bypassAppGate = bypassAppGate,
            renderMainContent = true,
            onNavigate = onNavigate,
            onGoBack = onGoBack,
            onReplace = onReplace,
            onActivate = onActivate,
            onAppReady = onAppReady,
            onMainContentMountChanged = null,
            onMainContentVisibleChanged = null,
            onTabTitles = onTabTitles,
            nativeProfileSwitcherController = nativeProfileSwitcherController,
            appGateController = appGateController,
        )
    }
}

@OptIn(ExperimentalCoilApi::class)
@Composable
internal fun AppEnvironment(
    drawAppBackground: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (!platformProvidesImageLoader) {
        setSingletonImageLoaderFactory { context ->
            ImageLoader.Builder(context)
                .crossfade(true)
                .diskCachePolicy(CachePolicy.ENABLED)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .components {
                    add(com.nuvio.app.core.ui.AutomationImageBlock())
                    add(PosterOfflineImageFetcher.Factory())
                    add(com.nuvio.app.core.uifixture.FixturePosterFetcher.Factory())
                    add(com.nuvio.app.features.offline.OfflineArtworkInterceptor())
                    add(CustomPosterFallbackInterceptor())
                    addPerformanceInterceptors()
                    add(PlexArtworkInterceptor())
                    add(SiloArtworkInterceptor())
                    add(SvgDecoder.Factory())
                    add(
                        coil3.network.ktor3.KtorNetworkFetcherFactory(
                            cacheStrategy = { coil3.network.cachecontrol.CacheControlCacheStrategy() },
                        ),
                    )
                }
                .configurePlatformImageLoader()
                .build()
        }
    }
    val platformContext = LocalPlatformContext.current
    val performanceState by remember {
        PerformanceSettings.ensureLoaded()
        PerformanceSettings.state
    }.collectAsStateWithLifecycle()
    val posterDownsampling = performanceState[PerformanceOptimization.PosterDownsampling] ?: true
    LaunchedEffect(platformContext, posterDownsampling) {
        SingletonImageLoader.get(platformContext).applyPosterMemoryCachePolicy(posterDownsampling)
    }
    val selectedTheme by remember {
        ThemeSettingsRepository.ensureLoaded()
        ThemeSettingsRepository.selectedTheme
    }.collectAsStateWithLifecycle()
    val amoledEnabled by remember {
        ThemeSettingsRepository.amoledEnabled
    }.collectAsStateWithLifecycle()

    val customThemeColors by ThemeSettingsRepository.customThemeColors.collectAsStateWithLifecycle()

    NuvioTheme(appTheme = selectedTheme, amoled = amoledEnabled, customThemeColors = customThemeColors) {
        val themed: @Composable () -> Unit = {
            if (AutomationTestMode.isActive) {
                Box(Modifier.fillMaxSize().testTag(AUTOMATION_ACCESSIBILITY_ID)) {
                    content()
                }
            } else {
                content()
            }
        }
        if (drawAppBackground) {
            AppBackgroundHost {
                themed()
            }
        } else {
            themed()
        }
    }
}
