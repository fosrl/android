package net.pangolin.Pangolin.util

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.pangolin.Pangolin.PangolinApplication

/** Passes posture values on only when they differ from what the tunnel already has. */
internal class PostureReporter(
    private var last: Postures,
    private val send: suspend (Postures) -> Unit
) {
    /** Throws when sending fails; the same values are then sent again next time. */
    suspend fun report(postures: Postures) {
        if (postures == last) return
        send(postures)
        last = postures
    }
}

/**
 * Keeps the device posture that olm sends to the server with each ping current while the tunnel
 * is up. The server disconnects a device that stops meeting the organization's requirements.
 * The rest of the fingerprint can't change while connected.
 */
class FingerprintManager(
    private val context: Context,
    private val socketManager: SocketManager,
    private val collector: AndroidFingerprintCollector
) : PangolinApplication.StandbyListener {
    private val tag = "FingerprintManager"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** True in standby. Leaving it checks again at once. */
    private val paused = MutableStateFlow(false)

    /** [initial] is the posture the tunnel was started with. */
    fun start(initial: Postures) {
        job?.cancel()
        paused.value = false
        (context.applicationContext as? PangolinApplication)?.registerStandbyListener(this)

        val reporter = PostureReporter(initial) { socketManager.updateMetadata(it) }
        job = scope.launch {
            while (isActive) {
                delay(CHECK_INTERVAL_MS)
                paused.first { !it }
                try {
                    reporter.report(collector.gatherPostureChecks())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(tag, "Failed to report the device posture", e)
                }
            }
        }
    }

    fun stop() {
        (context.applicationContext as? PangolinApplication)?.unregisterStandbyListener(this)
        job?.cancel()
        job = null
    }

    override fun onEnterStandby() {
        paused.value = true
    }

    override fun onExitStandby() {
        paused.value = false
    }

    private companion object {
        const val CHECK_INTERVAL_MS = 60_000L
    }
}
