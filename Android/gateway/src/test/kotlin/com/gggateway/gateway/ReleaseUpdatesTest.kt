package com.gggateway.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ReleaseUpdatesTest {
    private fun release(version: String) =
        ReleaseUpdate(version, "https://dl.example/GGGateway-Android-v$version.apk", 3L)

    @Test fun selectsHighestPublishedAndroidVersionWithAnUploadedApk() {
        val body = """
            [
              {"tag_name":"ios-v2.0.0","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-iOS-v2.0.0.ipa","state":"uploaded","size":3}]},
              {"tag_name":"android-v0.12.0","draft":false,"prerelease":false,"assets":[]},
              {"tag_name":"android-v0.13.0","draft":true,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.13.0.apk","state":"uploaded","size":3}]},
              {"tag_name":"android-v0.14.0","draft":false,"prerelease":true,"assets":[{"name":"GGGateway-Android-v0.14.0.apk","state":"uploaded","size":3}]},
              {"tag_name":"android-v0.11.0","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.11.0.apk","state":"starter","size":0}]},
              {"tag_name":"android-v0.10.0","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.10.0.apk","state":"uploaded","size":3,"browser_download_url":"https://dl.example/GGGateway-Android-v0.10.0.apk"}]},
              {"tag_name":"android-v0.9.9","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.9.9.apk","state":"uploaded","size":3}]}
            ]
        """.trimIndent()
        val installed = assertNotNull(AppReleaseVersion.parse("0.9.0"))
        assertEquals("0.10.0", ReleaseUpdates.newestVersion(body, installed).text)
        val newest = assertNotNull(ReleaseUpdates.newestRelease(body, installed))
        assertEquals("0.10.0", newest.version)
        assertEquals("https://dl.example/GGGateway-Android-v0.10.0.apk", newest.apkUrl)
        assertEquals(3L, newest.size)
        assertNull(ReleaseUpdates.create("example/GGGateway", "0.9.0-dev"))
        assertEquals("https://github.com/example/GGGateway", ReleaseUpdates.repositoryUrl("example/GGGateway"))
    }

    @Test fun atomFeedFallbackFindsLatestPublishedAndroidRelease() {
        val feed = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Release notes from huixingqiao</title>
              <entry>
                <id>tag:github.com,2008:Repository/1/android-v0.2.0</id>
                <updated>2026-12-23T02:43:30Z</updated>
                <link rel="alternate" type="text/html" href="https://github.com/example/GGGateway/releases/tag/android-v0.2.0"/>
                <title>汇星桥 v0.2.0</title>
              </entry>
              <entry>
                <id>tag:github.com,2008:Repository/1/android-v0.1.0</id>
                <updated>2026-12-22T12:00:00Z</updated>
                <title>汇星桥 v0.1.0</title>
              </entry>
              <entry>
                <id>tag:github.com,2008:Repository/1/ios-v9.0.0</id>
                <updated>2026-12-22T12:00:00Z</updated>
                <title>iOS</title>
              </entry>
            </feed>
        """.trimIndent()
        val installed = assertNotNull(AppReleaseVersion.parse("0.1.0"))
        val newest = assertNotNull(ReleaseUpdates.newestAtomRelease(feed, installed))
        assertEquals("0.2.0", newest.version)
        assertEquals("", newest.apkUrl)
        val source = assertNotNull(ReleaseUpdates.create("example/GGGateway", "0.1.0"))
        assertEquals("https://github.com/example/GGGateway/releases/download/android-v0.2.0/GGGateway-Android-v0.2.0.apk", source.apkDownloadUrl("0.2.0"))
        assertNull(ReleaseUpdates.newestAtomRelease(feed, assertNotNull(AppReleaseVersion.parse("0.2.0"))))
    }

    @Test fun sessionIgnoreRepromptsOnNewerVersionOrAppRestart() = runBlocking {
        val store = InMemoryUpdateStore()
        val source = assertNotNull(ReleaseUpdates.create("example/GGGateway", "0.1.0"))
        var clock = 1_000_000L
        var remoteVersion = "0.2.0"

        val coordinator = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = { release(remoteVersion) },
        )

        coordinator.check()
        assertEquals("0.2.0", coordinator.activePrompt.value?.version)

        // Ignore for this app session: resuming within or after 24h with same 0.2.0 must not re-prompt.
        coordinator.ignoreForSession("0.2.0")
        assertNull(coordinator.activePrompt.value)

        clock += 60_000L
        coordinator.check()
        assertNull(coordinator.activePrompt.value)

        clock += 25 * 3600_000L
        coordinator.check()
        assertNull(coordinator.activePrompt.value)

        // Detecting an even newer version in the same session prompts again.
        remoteVersion = "0.2.1"
        clock += 25 * 3600_000L
        coordinator.check()
        assertEquals("0.2.1", coordinator.activePrompt.value?.version)
        coordinator.ignoreForSession("0.2.1")
        assertNull(coordinator.activePrompt.value)

        // Restarting the app (new coordinator instance) re-prompts even inside the 24h check window.
        clock += 120_000L
        val restarted = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = {
                assertFailsWith<IllegalStateException> { throw IllegalStateException("Unexpected network call") }
                release(remoteVersion)
            },
        )
        restarted.check()
        assertEquals("0.2.1", restarted.activePrompt.value?.version)
    }

    @Test fun skipVersionRequiresStrictlyNewerReleaseAndRespectsAutoCheckToggle() = runBlocking {
        val store = InMemoryUpdateStore()
        val source = assertNotNull(ReleaseUpdates.create("example/GGGateway", "0.1.0"))
        var clock = 5_000_000L
        var remoteVersion = "0.2.0"

        val coordinator = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = { release(remoteVersion) },
        )

        coordinator.check()
        assertEquals("0.2.0", coordinator.activePrompt.value?.version)

        coordinator.skip("0.2.0")
        assertNull(coordinator.activePrompt.value)
        assertEquals(
            ReleaseUpdateCoordinator.Status.Available(
                version = "0.2.0",
                url = "https://github.com/example/GGGateway/releases/tag/android-v0.2.0",
                apkUrl = release("0.2.0").apkUrl,
                size = release("0.2.0").size,
                skipped = true,
            ),
            coordinator.status.value,
        )

        // Neither restart nor manual check re-prompts while version <= 0.2.0.
        clock += 300_000L
        val restarted = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = { release(remoteVersion) },
        )
        restarted.check()
        assertNull(restarted.activePrompt.value)
        restarted.check(manual = true)
        assertNull(restarted.activePrompt.value)

        // Disabling auto-check suppresses automatic checks even when 0.3.0 is out, until manually checked.
        restarted.setAutoCheckEnabled(false)
        remoteVersion = "0.3.0"
        clock += 25 * 3600_000L
        restarted.check()
        assertNull(restarted.activePrompt.value)

        restarted.check(manual = true)
        assertEquals("0.3.0", restarted.activePrompt.value?.version)
    }

    @Test fun manualFailurePreservesAvailableLinkAndResetDropsInFlightCheck() = runBlocking {
        val store = InMemoryUpdateStore()
        val source = assertNotNull(ReleaseUpdates.create("example/GGGateway", "0.1.0"))
        var shouldFail = false

        val coordinator = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { 10_000_000L },
            fetchLatest = {
                if (shouldFail) throw java.io.IOException("network error")
                release("0.2.0")
            },
        )

        coordinator.check()
        coordinator.ignoreForSession("0.2.0")
        shouldFail = true
        coordinator.check(manual = true)
        assertEquals(
            ReleaseUpdateCoordinator.Status.Available(
                version = "0.2.0",
                url = "https://github.com/example/GGGateway/releases/tag/android-v0.2.0",
                apkUrl = release("0.2.0").apkUrl,
                size = release("0.2.0").size,
                skipped = false,
                checkFailed = true,
            ),
            coordinator.status.value,
        )

        // Resetting while a check is suspended must discard the stale result.
        val gate = CompletableDeferred<ReleaseUpdate?>()
        val racing = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { 99_000_000L },
            fetchLatest = { gate.await() },
        )
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            racing.check(manual = true)
        }
        assertEquals(ReleaseUpdateCoordinator.Status.Checking, racing.status.value)

        racing.resetPreferences()
        assertEquals(ReleaseUpdateCoordinator.Status.Idle, racing.status.value)

        gate.complete(release("0.2.0"))
        job.join()
        assertEquals(ReleaseUpdateCoordinator.Status.Idle, racing.status.value)
        assertNull(racing.activePrompt.value)
        assertNull(store.getCachedVersion("example/GGGateway"))
    }

    private class InMemoryUpdateStore : UpdatePreferenceStore {
        private var autoCheck: Boolean? = null
        private val checkTimes = mutableMapOf<String, Long>()
        private val cachedVersions = mutableMapOf<String, String>()
        private val cachedApkUrls = mutableMapOf<String, String>()
        private val cachedApkSizes = mutableMapOf<String, Long>()
        private val skippedVersions = mutableMapOf<String, String>()

        override fun getAutoCheck(defaultValue: Boolean): Boolean = autoCheck ?: defaultValue
        override fun setAutoCheck(enabled: Boolean) { autoCheck = enabled }
        override fun getLastCheckMillis(repository: String): Long = checkTimes[repository] ?: 0L
        override fun setLastCheckMillis(repository: String, millis: Long) { checkTimes[repository] = millis }
        override fun getCachedVersion(repository: String): String? = cachedVersions[repository]
        override fun setCachedVersion(repository: String, version: String) { cachedVersions[repository] = version }
        override fun getCachedApkUrl(repository: String): String? = cachedApkUrls[repository]
        override fun setCachedApkUrl(repository: String, url: String) { cachedApkUrls[repository] = url }
        override fun getCachedApkSize(repository: String): Long = cachedApkSizes[repository] ?: 0L
        override fun setCachedApkSize(repository: String, size: Long) { cachedApkSizes[repository] = size }
        override fun getSkippedVersion(repository: String): String? = skippedVersions[repository]
        override fun setSkippedVersion(repository: String, version: String) { skippedVersions[repository] = version }
        override fun clear() {
            autoCheck = null
            checkTimes.clear()
            cachedVersions.clear()
            cachedApkUrls.clear()
            cachedApkSizes.clear()
            skippedVersions.clear()
        }
    }
}
