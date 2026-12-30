package net.pangolin.Pangolin

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.pangolin.Pangolin.util.OlmError
import net.pangolin.Pangolin.util.PostureReporter
import net.pangolin.Pangolin.util.Postures
import net.pangolin.Pangolin.util.UpdateMetadataRequest
import net.pangolin.Pangolin.util.toMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PostureReportTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun checksThatCouldNotBeReadAreLeftOut() {
        val postures = Postures(diskEncrypted = false)
        assertEquals(mapOf("diskEncrypted" to false), postures.toMap())
        assertEquals(
            """{"postures":{"diskEncrypted":false}}""",
            json.encodeToString(UpdateMetadataRequest(postures))
        )
    }

    @Test
    fun onlyChangesAreSentAndAFailedSendIsRepeated() = runBlocking {
        val sent = mutableListOf<Postures>()
        var failing = true
        val reporter = PostureReporter(Postures(diskEncrypted = true)) {
            if (failing) throw IOException("socket closed")
            sent += it
        }
        reporter.report(Postures(diskEncrypted = true))
        val changed = Postures(diskEncrypted = false)
        runCatching { reporter.report(changed) }
        failing = false
        reporter.report(changed)
        reporter.report(changed)
        assertEquals(listOf(changed), sent)
    }

    @Test
    fun failedChecksAreReadFromTheError() {
        val error = json.decodeFromString<OlmError>(
            """{"code":"ORG_ACCESS_POLICY_DEVICE_POSTURE","message":"m","checks":[{"id":"osVersion","label":"Android version","status":"fail","message":"Update."}]}"""
        )
        assertEquals("osVersion", error.checks?.single()?.id)
        assertNull(json.decodeFromString<OlmError>("""{"code":"A","message":"m"}""").checks)
    }
}
