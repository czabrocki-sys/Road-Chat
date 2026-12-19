package app.roadchatter

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The whole "radio": CB-style public channels over Nearby Connections.
 *
 * - Every phone on the same channel both advertises and discovers (P2P_CLUSTER),
 *   so anyone in range on that channel auto-connects. No accounts, no server.
 * - Push-to-talk: while talking, mic audio is G.711 mu-law encoded (8 kHz, 64 kbps)
 *   and sent in 40 ms frames to every connected phone.
 * - Several people talking at once just get interleaved (that's the CB chaos).
 */
object Radio {
    private const val RATE = 8000
    private const val FRAME = 320 // samples per frame = 40 ms at 8 kHz
    private const val MAX_QUEUED_FRAMES = 10 // cap playback lag at ~0.4 s

    private val myName: String = UUID.randomUUID().toString().take(8) // random, per launch
    private val peers = HashSet<String>()
    private val playQueue = LinkedBlockingQueue<ByteArray>()

    private lateinit var client: ConnectionsClient
    private var player: Thread? = null
    private var recorder: Thread? = null

    @Volatile var running = false
        private set
    @Volatile private var talking = false
    @Volatile private var lastRx = 0L
    @Volatile private var error: String? = null

    // ---- public API -------------------------------------------------------

    fun start(ctx: Context, channel: Int) {
        if (running) stop()
        client = Nearby.getConnectionsClient(ctx.applicationContext)
        running = true
        error = null
        val serviceId = "app.roadchatter.ch$channel"

        client.startAdvertising(
            myName, serviceId, connectionCallback,
            AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        ).addOnFailureListener { error = "Can't advertise: ${it.message}" }

        client.startDiscovery(
            serviceId, discoveryCallback,
            DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        ).addOnFailureListener { error = "Can't scan: ${it.message}" }

        startPlayer()
    }

    fun stop() {
        running = false
        talking = false
        if (::client.isInitialized) {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        }
        synchronized(peers) { peers.clear() }
        playQueue.clear()
        player?.interrupt()
    }

    fun setTalking(on: Boolean) {
        if (!running) return
        if (on && !talking) {
            talking = true
            startRecorder()
        } else if (!on) {
            talking = false
        }
    }

    fun isTalking() = talking

    fun isReceiving() = SystemClock.elapsedRealtime() - lastRx < 600

    fun peerCount(): Int = synchronized(peers) { peers.size }

    fun statusLine(): String {
        val err = error
        return when {
            !running -> "OFF AIR"
            err != null -> err
            talking -> "TRANSMITTING"
            isReceiving() -> "RECEIVING"
            else -> "Listening - ${peerCount()} nearby"
        }
    }

    // ---- Nearby callbacks -------------------------------------------------

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            // Public channel: accept everybody.
            client.acceptConnection(id, payloadCallback)
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            if (result.status.isSuccess) synchronized(peers) { peers.add(id) }
        }

        override fun onDisconnected(id: String) {
            synchronized(peers) { peers.remove(id) }
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            // Only the phone with the smaller name initiates, so two phones
            // don't both request a connection to each other at the same time.
            val known = synchronized(peers) { peers.contains(id) }
            if (!known && myName < info.endpointName) {
                client.requestConnection(myName, id, connectionCallback)
                    .addOnFailureListener { /* already connecting or out of range; retry on next sighting */ }
            }
        }

        override fun onEndpointLost(id: String) {}
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            lastRx = SystemClock.elapsedRealtime()
            while (playQueue.size >= MAX_QUEUED_FRAMES) playQueue.poll()
            playQueue.offer(bytes)
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {}
    }

    // ---- audio ------------------------------------------------------------

    private fun startPlayer() {
        val minBuf = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, FRAME * 2 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        playQueue.clear()

        player = thread(name = "rc-play") {
            try {
                while (running) {
                    val frame = playQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    val pcm = ShortArray(frame.size) { ulawToLinear(frame[it]) }
                    track.write(pcm, 0, pcm.size)
                }
            } catch (_: InterruptedException) {
                // stop() was called
            } finally {
                try { track.stop() } catch (_: IllegalStateException) {}
                track.release()
            }
        }
    }

    private fun startRecorder() {
        val previous = recorder
        recorder = thread(name = "rc-rec") {
            // If the user taps PTT very quickly, let the last mic session finish first.
            previous?.join(400)

            val minBuf = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, // echo/noise suppression where available
                    RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, FRAME * 2 * 4)
                )
            } catch (e: SecurityException) {
                error = "Microphone permission missing"
                talking = false
                return@thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                error = "Microphone unavailable"
                talking = false
                rec.release()
                return@thread
            }

            rec.startRecording()
            val pcm = ShortArray(FRAME)
            try {
                while (talking && running) {
                    var got = 0
                    while (got < FRAME && talking) {
                        val n = rec.read(pcm, got, FRAME - got)
                        if (n <= 0) break
                        got += n
                    }
                    if (got < FRAME) break // released mid-frame: drop the partial frame
                    val out = ByteArray(FRAME) { linearToUlaw(pcm[it].toInt()) }
                    val targets = synchronized(peers) { peers.toList() }
                    if (targets.isNotEmpty()) {
                        client.sendPayload(targets, Payload.fromBytes(out))
                    }
                }
            } finally {
                try { rec.stop() } catch (_: IllegalStateException) {}
                rec.release()
            }
        }
    }

    // ---- G.711 mu-law codec (tiny, no dependencies) ------------------------

    private const val BIAS = 0x84
    private const val CLIP = 32635

    private fun linearToUlaw(sample: Int): Byte {
        var s = sample
        val sign = if (s < 0) { s = -s; 0x80 } else 0
        if (s > CLIP) s = CLIP
        s += BIAS
        var exponent = 7
        var mask = 0x4000
        while (exponent > 0 && (s and mask) == 0) {
            exponent--
            mask = mask shr 1
        }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        return (sign or (exponent shl 4) or mantissa).inv().toByte()
    }

    private fun ulawToLinear(b: Byte): Short {
        val u = b.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exponent = (u shr 4) and 0x07
        val mantissa = u and 0x0F
        val magnitude = (((mantissa shl 3) + BIAS) shl exponent) - BIAS
        return (if (sign != 0) -magnitude else magnitude).toShort()
    }
}
