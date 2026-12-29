package org.fcitx.fcitx5.android.plugin.clipboard

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HttpSenderTest {

    @Before
    fun setUp() {
        HttpSender.base64Encoder = { bytes -> Base64.getEncoder().encodeToString(bytes) }
        HttpSender.sleepFn = {}
        HttpSender.onClipboardProcessed = {}
        HttpSender.configProvider = { "http://127.0.0.1:8080/clip?token=secret" to false }
        HttpSender.transport = null
    }

    @After
    fun tearDown() {
        HttpSender.transport = null
        HttpSender.configProvider = null
        HttpSender.onClipboardProcessed = null
        HttpSender.sleepFn = { Thread.sleep(it) }
    }

    @Test
    fun buildPayloadEncodesUtf8AsBase64Json() {
        assertEquals("""{"base64":"aGVsbG8="}""", HttpSender.buildPayload("hello"))
        val chinese = HttpSender.buildPayload("你好")
        val expected = Base64.getEncoder().encodeToString("你好".toByteArray(Charsets.UTF_8))
        assertEquals("""{"base64":"$expected"}""", chinese)
    }

    @Test
    fun isValidHttpUrlAcceptsOnlyHttpAndHttpsWithHost() {
        assertTrue(HttpSender.isValidHttpUrl("http://127.0.0.1:8080/clipboard"))
        assertTrue(HttpSender.isValidHttpUrl("https://example.com/hook?token=abc"))
        assertFalse(HttpSender.isValidHttpUrl(""))
        assertFalse(HttpSender.isValidHttpUrl("   "))
        assertFalse(HttpSender.isValidHttpUrl("127.0.0.1:8080/clipboard"))
        assertFalse(HttpSender.isValidHttpUrl("ftp://example.com/file"))
        assertFalse(HttpSender.isValidHttpUrl("file:///etc/passwd"))
        assertFalse(HttpSender.isValidHttpUrl("https://"))
    }

    @Test
    fun sanitizeUrlForLogStripsCredentialsAndQueryValues() {
        assertEquals(
            "https://example.com:8443/clip?***",
            HttpSender.sanitizeUrlForLog("https://alice:topsecret@example.com:8443/clip?token=abc&key=123#frag")
        )
        assertEquals(
            "http://127.0.0.1:8080/clip",
            HttpSender.sanitizeUrlForLog("http://127.0.0.1:8080/clip")
        )
        assertEquals("<invalid-url>", HttpSender.sanitizeUrlForLog("not a url"))
    }

    @Test
    fun isLoopbackHostIdentifiesLocalAddresses() {
        assertTrue(HttpSender.isLoopbackHost("127.0.0.1"))
        assertTrue(HttpSender.isLoopbackHost("127.0.0.2"))
        assertTrue(HttpSender.isLoopbackHost("localhost"))
        assertTrue(HttpSender.isLoopbackHost("::1"))
        assertTrue(HttpSender.isLoopbackHost("[::1]"))
        assertFalse(HttpSender.isLoopbackHost("192.168.1.10"))
        assertFalse(HttpSender.isLoopbackHost("example.com"))
    }

    @Test
    fun transientErrorRetriesAndSucceeds() {
        val attempts = AtomicInteger(0)
        val sleeps = CopyOnWriteArrayList<Long>()
        HttpSender.sleepFn = { sleeps.add(it) }
        HttpSender.transport = { _, _, _ ->
            when (attempts.incrementAndGet()) {
                1 -> throw IOException("network switched")
                2 -> 503
                else -> 200
            }
        }

        HttpSender.processClipboard("retry-me")

        assertEquals(3, attempts.get())
        assertEquals(HttpSender.RETRY_DELAYS_MS.toList(), sleeps)
    }

    @Test
    fun client4xxErrorDoesNotRetry() {
        val attempts = AtomicInteger(0)
        HttpSender.transport = { _, _, _ ->
            attempts.incrementAndGet()
            401
        }

        HttpSender.processClipboard("unauthorized")

        assertEquals(1, attempts.get())
    }

    @Test
    fun newerClipboardPreemptsStaleRetry() {
        val sentPayloads = CopyOnWriteArrayList<String>()
        val firstAttemptFailed = CountDownLatch(1)
        val allowRetryCheck = CountDownLatch(1)
        val finished = CountDownLatch(1)

        HttpSender.sleepFn = {
            firstAttemptFailed.countDown()
            allowRetryCheck.await(2, TimeUnit.SECONDS)
        }
        HttpSender.transport = { _, payload, _ ->
            sentPayloads.add(payload)
            if (payload == HttpSender.buildPayload("old")) {
                throw IOException("temporary error")
            }
            finished.countDown()
            200
        }

        HttpSender.enqueueClipboard("old")
        assertTrue(firstAttemptFailed.await(2, TimeUnit.SECONDS))
        HttpSender.enqueueClipboard("newest")
        allowRetryCheck.countDown()
        assertTrue(finished.await(2, TimeUnit.SECONDS))

        assertEquals(
            listOf(HttpSender.buildPayload("old"), HttpSender.buildPayload("newest")),
            sentPayloads
        )
    }

    @Test
    fun previewTruncationCapsLength() {
        assertEquals("short", PreferenceStore.truncatePreview("short", maxChars = 10))
        val truncated = PreferenceStore.truncatePreview("0123456789abcdef", maxChars = 10)
        assertEquals("0123456789…", truncated)
    }

    @Test
    fun bootBroadcastPolicySkipsWhenDisabledOrAlreadyConnected() {
        assertTrue(BootCompletedReceiver.shouldStartOnBroadcast(enabled = true, alreadyConnected = false))
        assertFalse(BootCompletedReceiver.shouldStartOnBroadcast(enabled = false, alreadyConnected = false))
        assertFalse(BootCompletedReceiver.shouldStartOnBroadcast(enabled = true, alreadyConnected = true))
    }
}
