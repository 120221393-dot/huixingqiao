package com.gggateway.app

import android.content.Context
import android.content.SharedPreferences
import com.gggateway.gateway.ReleaseUpdateCoordinator
import com.gggateway.gateway.ReleaseUpdates
import com.gggateway.gateway.UpdatePreferenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AppUpdateChecker(context: Context, private val scope: CoroutineScope) {
    private val defaultRepository = context.getString(R.string.gg_release_repository).trim()
    private val rawVersion = context.installedPackageInfo().versionName.orEmpty()
    private val prefs = context.getSharedPreferences("gggateway-updates", Context.MODE_PRIVATE)
    private val store = SharedPreferencesUpdateStore(prefs)

    private val mutableRepository = MutableStateFlow(prefs.getString("repository", null) ?: defaultRepository)

    private var coordinator = buildCoordinator(mutableRepository.value)
    private var collectJob: Job? = null

    private val mutableAutoCheck = MutableStateFlow(coordinator.autoCheckEnabled.value)
    private val mutablePrompt = MutableStateFlow<ReleaseUpdateCoordinator.Prompt?>(coordinator.activePrompt.value)
    private val mutableStatus = MutableStateFlow<ReleaseUpdateCoordinator.Status>(coordinator.status.value)

    val repository: StateFlow<String> = mutableRepository.asStateFlow()
    val repositoryUrl: String? get() = coordinator.repositoryUrl
    val isEnabled: Boolean get() = coordinator.isEnabled
    val autoCheckEnabled: StateFlow<Boolean> = mutableAutoCheck.asStateFlow()
    val activePrompt: StateFlow<ReleaseUpdateCoordinator.Prompt?> = mutablePrompt.asStateFlow()
    val status: StateFlow<ReleaseUpdateCoordinator.Status> = mutableStatus.asStateFlow()

    init { startCollecting() }

    private fun buildCoordinator(repository: String) = ReleaseUpdateCoordinator(
        source = ReleaseUpdates.create(repository, rawVersion),
        repositoryUrl = ReleaseUpdates.repositoryUrl(repository),
        store = store,
    )

    private fun startCollecting() {
        collectJob?.cancel()
        collectJob = scope.launch {
            launch { coordinator.autoCheckEnabled.collect { mutableAutoCheck.value = it } }
            launch { coordinator.activePrompt.collect { mutablePrompt.value = it } }
            launch { coordinator.status.collect { mutableStatus.value = it } }
        }
    }

    fun setRepository(repository: String) {
        val trimmed = repository.trim()
        if (trimmed.isBlank()) prefs.edit().remove("repository").apply()
        else prefs.edit().putString("repository", trimmed).apply()
        val resolved = trimmed.ifBlank { defaultRepository }
        if (resolved == mutableRepository.value) return
        mutableRepository.value = resolved
        coordinator = buildCoordinator(resolved)
        mutableAutoCheck.value = coordinator.autoCheckEnabled.value
        mutablePrompt.value = coordinator.activePrompt.value
        mutableStatus.value = coordinator.status.value
        startCollecting()
    }

    fun setAutoCheckEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.Main.immediate) {
            if (coordinator.setAutoCheckEnabled(enabled)) {
                coordinator.check(manual = false)
            }
        }
    }

    fun check(manual: Boolean = false) {
        scope.launch(Dispatchers.Main.immediate) {
            coordinator.check(manual = manual)
        }
    }

    fun ignoreForSession(version: String) {
        scope.launch(Dispatchers.Main.immediate) {
            coordinator.ignoreForSession(version)
        }
    }

    fun skip(version: String) {
        scope.launch(Dispatchers.Main.immediate) {
            coordinator.skip(version)
        }
    }

    fun resetPreferences() {
        scope.launch(Dispatchers.Main.immediate) {
            coordinator.resetPreferences()
        }
    }

    private class SharedPreferencesUpdateStore(private val prefs: SharedPreferences) : UpdatePreferenceStore {
        override fun getAutoCheck(defaultValue: Boolean): Boolean = prefs.getBoolean("auto_check", defaultValue)
        override fun setAutoCheck(enabled: Boolean) = prefs.edit().putBoolean("auto_check", enabled).apply()
        override fun getLastCheckMillis(repository: String): Long = prefs.getLong("checked.$repository", 0L)
        override fun setLastCheckMillis(repository: String, millis: Long) = prefs.edit().putLong("checked.$repository", millis).apply()
        override fun getCachedVersion(repository: String): String? = prefs.getString("version.$repository", null)
        override fun setCachedVersion(repository: String, version: String) = prefs.edit().putString("version.$repository", version).apply()
        override fun getCachedApkUrl(repository: String): String? = prefs.getString("apkurl.$repository", null)
        override fun setCachedApkUrl(repository: String, url: String) = prefs.edit().putString("apkurl.$repository", url).apply()
        override fun getCachedApkSize(repository: String): Long = prefs.getLong("apksize.$repository", 0L)
        override fun setCachedApkSize(repository: String, size: Long) = prefs.edit().putLong("apksize.$repository", size).apply()
        override fun getSkippedVersion(repository: String): String? = prefs.getString("skipped.$repository", null)
        override fun setSkippedVersion(repository: String, version: String) = prefs.edit().putString("skipped.$repository", version).apply()
        override fun clear() = prefs.edit().clear().apply()
    }
}
