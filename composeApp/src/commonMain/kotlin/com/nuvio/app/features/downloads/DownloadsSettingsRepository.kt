package com.nuvio.app.features.downloads

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Device-level download preferences. Not synced across profiles/devices: whether the
 * current device is fine using mobile data for downloads, and where downloads are saved,
 * are inherently per-device facts, not per-profile ones.
 */
object DownloadsSettingsRepository {
    private const val PREFERRED_RESOLUTION_KEY = "preferred_download_resolution"
    private const val LEGACY_DOWNLOADS_KEY = "legacy_ios_downloads"
    private val _allowMobileDataDownloads = MutableStateFlow(false)
    val allowMobileDataDownloads: StateFlow<Boolean> = _allowMobileDataDownloads.asStateFlow()

    private val _showDownloadButton = MutableStateFlow(true)
    val showDownloadButton: StateFlow<Boolean> = _showDownloadButton.asStateFlow()

    private val _deleteWhenFinished = MutableStateFlow(false)
    val deleteWhenFinished: StateFlow<Boolean> = _deleteWhenFinished.asStateFlow()

    private val _switchToDownloadWhileWatching = MutableStateFlow(true)
    val switchToDownloadWhileWatching: StateFlow<Boolean> = _switchToDownloadWhileWatching.asStateFlow()

    private val _downloadLocationUri = MutableStateFlow<String?>(null)
    val downloadLocationUri: StateFlow<String?> = _downloadLocationUri.asStateFlow()

    private val _preferredResolution = MutableStateFlow(DownloadPreferredResolution.DEFAULT)
    val preferredResolution: StateFlow<DownloadPreferredResolution> = _preferredResolution.asStateFlow()

    private val _concurrencyLimits = MutableStateFlow(
        DownloadConcurrencyLimit.entries.associateWith { it.defaultValue },
    )
    val concurrencyLimits: StateFlow<Map<DownloadConcurrencyLimit, Int>> = _concurrencyLimits.asStateFlow()

    private val _legacyDownloads = MutableStateFlow(false)
    val legacyDownloads: StateFlow<Boolean> = _legacyDownloads.asStateFlow()

    private var hasLoaded = false

    fun ensureLoaded() {
        if (hasLoaded) return
        hasLoaded = true
        _allowMobileDataDownloads.value = DownloadsSettingsStorage.loadAllowMobileDataDownloads() ?: false
        _showDownloadButton.value = DownloadsSettingsStorage.loadShowDownloadButton() ?: true
        _deleteWhenFinished.value = DownloadsSettingsStorage.loadDeleteWhenFinished() ?: false
        _switchToDownloadWhileWatching.value = DownloadsSettingsStorage.loadSwitchToDownloadWhileWatching() ?: true
        _downloadLocationUri.value = DownloadsStorage.getDownloadLocationUri()
        _preferredResolution.value = DownloadPreferredResolution.fromStorage(
            DownloadsSettingsStorage.loadString(PREFERRED_RESOLUTION_KEY),
        )
        _concurrencyLimits.value = DownloadConcurrencyLimit.entries.associateWith { limit ->
            DownloadsSettingsStorage.loadInt(limit.storageKey)?.let(limit::clamp) ?: limit.defaultValue
        }
        _legacyDownloads.value = DownloadsSettingsStorage.loadString(LEGACY_DOWNLOADS_KEY) == "true"
    }

    fun setLegacyDownloads(enabled: Boolean) {
        ensureLoaded()
        if (_legacyDownloads.value == enabled) return
        _legacyDownloads.value = enabled
        DownloadsSettingsStorage.saveString(LEGACY_DOWNLOADS_KEY, enabled.toString())
    }

    fun setPreferredResolution(resolution: DownloadPreferredResolution) {
        ensureLoaded()
        if (_preferredResolution.value == resolution) return
        _preferredResolution.value = resolution
        DownloadsSettingsStorage.saveString(PREFERRED_RESOLUTION_KEY, resolution.name)
    }

    fun concurrencyLimit(limit: DownloadConcurrencyLimit): Int {
        ensureLoaded()
        return _concurrencyLimits.value.getValue(limit)
    }

    fun setConcurrencyLimit(limit: DownloadConcurrencyLimit, count: Int) {
        ensureLoaded()
        val clamped = limit.clamp(count)
        if (_concurrencyLimits.value[limit] == clamped) return
        _concurrencyLimits.value = _concurrencyLimits.value + (limit to clamped)
        DownloadsSettingsStorage.saveInt(limit.storageKey, clamped)
    }

    fun setAllowMobileDataDownloads(enabled: Boolean) {
        ensureLoaded()
        if (_allowMobileDataDownloads.value == enabled) return
        _allowMobileDataDownloads.value = enabled
        DownloadsSettingsStorage.saveAllowMobileDataDownloads(enabled)
    }

    fun setShowDownloadButton(enabled: Boolean) {
        ensureLoaded()
        if (_showDownloadButton.value == enabled) return
        _showDownloadButton.value = enabled
        DownloadsSettingsStorage.saveShowDownloadButton(enabled)
    }

    /**
     * The stored value. [deleteWhenFinished] stays false until [ensureLoaded] runs, which only the
     * settings screen and the details page did, so playing a download straight from Downloads
     * after a launch read "off" and never deleted the file.
     */
    fun isDeleteWhenFinishedEnabled(): Boolean {
        ensureLoaded()
        return _deleteWhenFinished.value
    }

    fun setDeleteWhenFinished(enabled: Boolean) {
        ensureLoaded()
        if (_deleteWhenFinished.value == enabled) return
        _deleteWhenFinished.value = enabled
        DownloadsSettingsStorage.saveDeleteWhenFinished(enabled)
    }

    /** On by default: the player moves from the stream to the finished file of the same item. */
    fun isSwitchToDownloadWhileWatchingEnabled(): Boolean {
        ensureLoaded()
        return _switchToDownloadWhileWatching.value
    }

    fun setSwitchToDownloadWhileWatching(enabled: Boolean) {
        ensureLoaded()
        if (_switchToDownloadWhileWatching.value == enabled) return
        _switchToDownloadWhileWatching.value = enabled
        DownloadsSettingsStorage.saveSwitchToDownloadWhileWatching(enabled)
    }

    internal fun clearLocalState() {
        hasLoaded = false
        _allowMobileDataDownloads.value = false
        _showDownloadButton.value = true
        _deleteWhenFinished.value = false
        _switchToDownloadWhileWatching.value = true
        _downloadLocationUri.value = null
    }

    fun setDownloadLocationUri(uri: String?) {
        ensureLoaded()
        _downloadLocationUri.value = uri
        DownloadsStorage.setDownloadLocationUri(uri)
    }

    // No-op: called from DownloadsRepository.onProfileChanged() for symmetry with the other
    // per-profile repositories it resets, but these settings are device-level (see class doc)
    // and already loaded once for the whole process lifetime, so there's nothing to reload.
    fun onProfileChanged() = Unit
}
