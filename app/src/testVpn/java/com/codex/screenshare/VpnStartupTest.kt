package com.codex.screenshare

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

class VpnStartupTest {
    @get:Rule val directory = TemporaryFolder()

    private val raw = "trojan://test-secret@a.example.org:443?security=tls#First"
    private val original = VpnProfiles.read(raw)
    private val fresh = VpnProfiles.read(raw.replace("a.example", "b.example"))

    @Test fun encryptedCacheSurvivesRestartAndIsBoundToSubscription() {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val file = File(directory.root, "profiles.gcm")
        fun cache(id: String = "url-one") = VpnCache(file, id) { key }
        assertNull(cache().read())
        cache().save(raw)
        assertFalse(file.readText().contains("test-secret"))
        assertEquals("a.example.org", cache().read()!!.nodes.single().host)
        assertThrows(GeneralSecurityException::class.java) { cache("url-two").read() }
        val bytes = file.readBytes()
        bytes[15] = (bytes[15].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertThrows(GeneralSecurityException::class.java) { cache().read() }
    }

    @Test fun brokenDownloadDoesNotReplaceSavedProfiles() {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        val file = File(directory.root, "profiles.gcm")
        val cache = VpnCache(file, "url") { key }
        cache.save(raw)
        assertThrows(ShareProblem::class.java) { VpnSubscription.validate("<html>failed</html>") }
        val unavailable = VpnCache(file, "url") { throw IOException("write failed") }
        assertThrows(IOException::class.java) { unavailable.save(raw.replace("a.example", "b.example")) }
        assertEquals("a.example.org", cache.read()!!.nodes.single().host)
    }

    private inner class Scenario {
        var saved: VpnProfiles.Catalog? = original
        var downloadError = false
        var used = false
        var failures = 0
        var fallbacks = 0
        val requests = mutableListOf<Boolean>()
        val attempts = mutableListOf<VpnProfiles.Catalog>()

        suspend fun start(connect: suspend () -> Unit = {}) {
            VpnStartup(100).start(
                cached = { saved },
                download = { refresh ->
                    requests.add(refresh)
                    if (downloadError) throw IOException()
                    fresh
                },
                connect = { attempts.add(it); connect() },
                failed = { failures++ },
                fallback = { fallbacks++ },
                captureUsed = { used }
            )
        }
    }

    @Test fun successFromCacheNeverContactsProvider() = runBlocking {
        val test = Scenario()
        test.start()
        delay(130)
        assertTrue(test.requests.isEmpty())
        assertEquals(listOf(original), test.attempts)
    }

    @Test fun emptyCacheLoadsImmediatelyOnlyOnce() = runBlocking {
        val test = Scenario().apply { saved = null }
        test.start()
        assertEquals(listOf(false), test.requests)
        assertEquals(listOf(fresh), test.attempts)
    }

    @Test fun stalledLaunchRefreshesOnceThenConnectsWithNewProfiles() = runBlocking {
        val test = Scenario()
        test.start { if (test.attempts.size == 1) awaitCancellation() }
        assertEquals(listOf(true), test.requests)
        assertEquals(listOf(original, fresh), test.attempts)
        assertEquals(1, test.failures)
    }

    @Test fun quickFailureWaitsUntilDeadlineAndCanUseSavedProfilesAgain() = runBlocking {
        val test = Scenario().apply { downloadError = true }
        val start = System.nanoTime()
        test.start { if (test.attempts.size == 1) throw IOException() }
        assertTrue(System.nanoTime() - start >= 90_000_000L)
        assertEquals(listOf(true), test.requests)
        assertEquals(listOf(original, original), test.attempts)
        assertEquals(1, test.fallbacks)
    }

    @Test fun stopWhileWaitingCancelsRefresh() = runBlocking {
        val test = Scenario()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { test.start { throw IOException() } }
        job.cancelAndJoin()
        delay(130)
        assertTrue(test.requests.isEmpty())
        assertEquals(1, test.attempts.size)
    }

    @Test fun consumedProjectionIsNotReused() = runBlocking {
        val test = Scenario().apply { used = true }
        val failure = runCatching { test.start { throw IOException() } }.exceptionOrNull()
        assertTrue(failure is ShareProblem)
        assertEquals(listOf(true), test.requests)
        assertEquals(1, test.attempts.size)
    }

    @Test fun repeatedFailureIsBounded() = runBlocking {
        val test = Scenario()
        val failure = runCatching { test.start { throw IOException() } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf(true), test.requests)
        assertEquals(2, test.attempts.size)
    }
}
