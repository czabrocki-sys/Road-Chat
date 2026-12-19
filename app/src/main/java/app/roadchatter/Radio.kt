package app.roadchatter

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.BandwidthInfo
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
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** One phone in range on this channel. quality: 0 unknown, 1 low, 2 medium, 3 high. */
data class Dev(
    val id: String,
    val name: String,
    val connected: Boolean,
    val talking: Boolean,
    val quality: Int = 0
)

/**
 * The whole "radio": CB-style public channels over Nearby Connections.
 *
 * - Every phone on the same channel both advertises and discovers (P2P_CLUSTER),
 *   so anyone in range on that channel auto-connects. No accounts, no server.
 * - Each phone advertises "<display name>|<random id>"; the part before the bar is shown to others.
 * - Push-to-talk: mic audio is encoded as 16 kHz wideband Opus (24 kbps, 20 ms frames)
 *   and sent to every connected phone. Each payload is 1 type byte + the Opus packet.
 * - Each remote speaker gets their own decoder and jitter buffer, and speakers are mixed,
 *   so two people talking at once overlap cleanly (CB chaos, minus the garbling).
 */
object Radio {
    private const val RATE = 16000
    private const val FRAME = 320                 // samples per frame = 20 ms at 16 kHz
    private const val FRAME_NS = 20_000_000L
    private const val BITRATE = 24000
    private const val PREFILL = 4                 // frames buffered before a speaker starts playing (80 ms)
    private const val MAX_QUEUE = 10              // if a speaker's backlog passes this...
    private const val TRIM_TO = 5                 // ...skip ahead to this, so lag can't pile up
    private const val CONCEAL_FRAMES = 2          // frames of loss concealment before giving up
    private const val TALKING_WINDOW_MS = 600L
    private const val TYPE_AUDIO: Byte = 0
    private const val TYPE_END: Byte = 1

    private val uid: String = UUID.randomUUID().toString().take(6) // random, per launch
    private var myName = "Driver|$uid"

    // All of these are guarded by synchronized(peers).
    private val peers = HashSet<String>()              // connected endpoint ids
    private val found = HashSet<String>()              // endpoint ids currently seen by discovery
    private val rawNames = HashMap<String, String>()   // endpoint id -> "<name>|<id>"
    private val lastHeard = HashMap<String, Long>()    // endpoint id -> last audio time
    private val quality = HashMap<String, Int>()       // endpoint id -> Nearby bandwidth quality

    /** Receive-side state for one remote speaker. Guarded by synchronized(this sender). */
    private class Sender(val decoder: OpusDecoder) {
        val queue = java.util.ArrayDeque<ByteArray>()
        var playing = false
        var misses = 0
    }

    private val senders = ConcurrentHashMap<String, Sender>()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var client: ConnectionsClient
    private var player: Thread? = null
    private var recorder: Thread? = null

    @Volatile var running = false
        private set
    @Volatile private var talking = false
    @Volatile var micLocked = false // mic latched open until released
        private set
    @Volatile private var error: String? = null

    // ---- public API -------------------------------------------------------

    fun start(ctx: Context, channel: Int, displayName: String) {
        if (running) stop()
        val clean = displayName.replace("|", "").trim().take(20).ifBlank { "Driver" }
        myName = "$clean|$uid"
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
        micLocked = false
        if (::client.isInitialized) {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        }
        synchronized(peers) {
            peers.clear()
            found.clear()
            rawNames.clear()
            lastHeard.clear()
            quality.clear()
        }
        senders.clear()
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

    /** Latch the mic open (on) or release it (off). */
    fun setMicLock(on: Boolean) {
        if (!running) {
            micLocked = false
            return
        }
        micLocked = on
        setTalking(on)
    }

    fun isTalking() = talking

    fun isReceiving() = speakerName() != null

    /** Everyone transmitting right now, you first, then others by most recent. */
    fun talkers(): List<String> {
        val others = synchronized(peers) {
            val now = SystemClock.elapsedRealtime()
            lastHeard.entries
                .filter { now - it.value < TALKING_WINDOW_MS }
                .sortedByDescending { it.value }
                .mapNotNull { rawNames[it.key] }
                .distinct()
                .map { display(it) }
        }
        return (if (talking) listOf("You") else emptyList()) + others
    }

    fun peerCount(): Int = synchronized(peers) { peers.size }

    /** Everyone seen or connected on this channel, connected first, then A-Z. */
    fun devices(): List<Dev> = synchronized(peers) {
        val now = SystemClock.elapsedRealtime()
        // Group by the advertised name ("<name>|<random id>") so one phone shows up once,
        // even if Nearby hands us different endpoint ids for discovery and for the connection.
        rawNames.entries.groupBy({ it.value }, { it.key }).map { (raw, ids) ->
            Dev(
                id = raw,
                name = display(raw),
                connected = ids.any { peers.contains(it) },
                talking = ids.any { val heard = lastHeard[it]; heard != null && now - heard < TALKING_WINDOW_MS },
                quality = ids.mapNotNull { quality[it] }.maxOrNull() ?: 0
            )
        }.sortedWith(compareByDescending<Dev> { it.connected }.thenBy { it.name.lowercase() })
    }

    fun statusLine(): String {
        val err = error
        val speaker = speakerName()
        return when {
            !running -> "OFF AIR"
            err != null -> err
            talking -> "TRANSMITTING"
            speaker != null -> "RECEIVING: $speaker"
            else -> "Listening - ${peerCount()} connected"
        }
    }

    // ---- helpers ----------------------------------------------------------

    private fun display(raw: String): String = raw.substringBefore('|').ifBlank { "Unknown" }

    private fun speakerName(): String? = synchronized(peers) {
        val now = SystemClock.elapsedRealtime()
        val loudest = lastHeard.entries
            .filter { now - it.value < TALKING_WINDOW_MS }
            .maxByOrNull { it.value }
        loudest?.let { display(rawNames[it.key] ?: "") }
    }

    private fun requestTo(id: String) {
        if (!running) return
        client.requestConnection(myName, id, connectionCallback)
            .addOnFailureListener { /* already connecting or out of range; the retry below covers it */ }
    }

    // ---- Nearby callbacks -------------------------------------------------

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            synchronized(peers) { rawNames[id] = info.endpointName }
            // Public channel: accept everybody.
            client.acceptConnection(id, payloadCallback)
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            if (result.status.isSuccess) {
                synchronized(peers) { peers.add(id) }
                return
            }
            // Failed: if we're the side that initiates and they're still in range, try again shortly.
            val raw = synchronized(peers) { if (found.contains(id)) rawNames[id] else null }
            if (raw != null && myName < raw) {
                main.postDelayed({
                    val stillWanted = synchronized(peers) { found.contains(id) && !peers.contains(id) }
                    if (running && stillWanted) requestTo(id)
                }, 2500)
            }
        }

        override fun onDisconnected(id: String) {
            senders.remove(id)
            synchronized(peers) {
                peers.remove(id)
                lastHeard.remove(id)
                quality.remove(id)
                if (!found.contains(id)) rawNames.remove(id)
            }
        }

        override fun onBandwidthChanged(id: String, info: BandwidthInfo) {
            synchronized(peers) { quality[id] = info.quality }
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            val connected = synchronized(peers) {
                found.add(id)
                rawNames[id] = info.endpointName
                peers.contains(id)
            }
            // Only the phone with the smaller name initiates, so two phones
            // don't both request a connection to each other at the same time.
            if (!connected && myName < info.endpointName) requestTo(id)
        }

        override fun onEndpointLost(id: String) {
            synchronized(peers) {
                found.remove(id)
                if (!peers.contains(id)) rawNames.remove(id)
            }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            val bytes = payload.asBytes() ?: return
            if (bytes.isEmpty()) return
            val s = senders.getOrPut(id) { Sender(OpusDecoder(RATE, 1)) }

            if (bytes[0] == TYPE_END) { // they let go of the button: stop immediately, no tail
                synchronized(s) {
                    s.queue.clear()
                    s.playing = false
                    s.misses = 0
                }
                synchronized(peers) { lastHeard.remove(id) }
                return
            }

            synchronized(peers) { lastHeard[id] = SystemClock.elapsedRealtime() }
            synchronized(s) {
                s.queue.addLast(bytes.copyOfRange(1, bytes.size))
                if (s.queue.size > MAX_QUEUE) {
                    while (s.queue.size > TRIM_TO) s.queue.pollFirst() // skip ahead instead of lagging
                }
            }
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
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(minBuf, FRAME * 2 * 3))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track.play()
        senders.clear()

        player = thread(name = "rc-play") {
            val mix = IntArray(FRAME)
            val pcm = ShortArray(FRAME)
            val out = ShortArray(FRAME)
            val silence = ShortArray(FRAME)
            var idle = true
            var next = SystemClock.elapsedRealtimeNanos()
            try {
                while (running) {
                    java.util.Arrays.fill(mix, 0)
                    var active = 0

                    // Pull one 20 ms frame from every speaker who is currently playing, and mix them.
                    for (s in senders.values) {
                        var packet: ByteArray? = null
                        var conceal = false
                        synchronized(s) {
                            if (!s.playing && s.queue.size >= PREFILL) s.playing = true
                            if (s.playing) {
                                packet = s.queue.pollFirst()
                                if (packet != null) {
                                    s.misses = 0
                                } else {
                                    s.misses++
                                    if (s.misses > CONCEAL_FRAMES) s.playing = false else conceal = true
                                }
                            }
                        }
                        val p = packet
                        val n = try {
                            when {
                                p != null -> s.decoder.decode(p, 0, p.size, pcm, 0, FRAME, false)
                                conceal -> s.decoder.decode(null, 0, 0, pcm, 0, FRAME, false)
                                else -> 0
                            }
                        } catch (e: Exception) {
                            0
                        }
                        if (n > 0) {
                            for (i in 0 until minOf(n, FRAME)) mix[i] = mix[i] + pcm[i].toInt()
                            active++
                        }
                    }

                    if (active > 0) {
                        if (idle) { // small cushion so tiny timing wobbles don't click
                            track.write(silence, 0, FRAME)
                            idle = false
                        }
                        for (i in 0 until FRAME) out[i] = mix[i].coerceIn(-32768, 32767).toShort()
                        track.write(out, 0, FRAME)
                    } else {
                        idle = true
                    }

                    // Keep time ourselves: one frame every 20 ms.
                    next += FRAME_NS
                    val now = SystemClock.elapsedRealtimeNanos()
                    val wait = next - now
                    if (wait > 0) {
                        Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    } else if (wait < -100_000_000L) {
                        next = now // fell far behind; resync rather than rushing
                    }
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

            val encoder = OpusEncoder(RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP)
            encoder.setBitrate(BITRATE)
            encoder.setComplexity(5)

            rec.startRecording()
            val pcm = ShortArray(FRAME)
            val buf = ByteArray(1 + 400)
            buf[0] = TYPE_AUDIO
            try {
                while (talking && running) {
                    var got = 0
                    while (got < FRAME && talking) {
                        val n = rec.read(pcm, got, FRAME - got)
                        if (n <= 0) break
                        got += n
                    }
                    if (got < FRAME) {
                        if (talking) { // the mic died while it should be live (not a normal release)
                            error = "Microphone stopped"
                            talking = false
                            micLocked = false
                        }
                        break // released mid-frame: drop the partial frame
                    }
                    val len = try {
                        encoder.encode(pcm, 0, FRAME, buf, 1, buf.size - 1)
                    } catch (e: Exception) {
                        -1
                    }
                    if (len > 0) {
                        val targets = synchronized(peers) { peers.toList() }
                        if (targets.isNotEmpty()) {
                            client.sendPayload(targets, Payload.fromBytes(buf.copyOf(len + 1)))
                        }
                    }
                }
            } finally {
                // Tell listeners we let go, so they stop right away instead of trailing off.
                val targets = synchronized(peers) { peers.toList() }
                if (targets.isNotEmpty() && ::client.isInitialized) {
                    client.sendPayload(targets, Payload.fromBytes(byteArrayOf(TYPE_END)))
                }
                try { rec.stop() } catch (_: IllegalStateException) {}
                rec.release()
            }
        }
    }
}
