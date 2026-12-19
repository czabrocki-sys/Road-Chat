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
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.random.Random

const val DEV_RANGE = 0   // seen nearby, not connected
const val DEV_DIRECT = 1  // connected straight to this phone
const val DEV_RELAY = 2   // in our room, reached through other members' phones
const val DEV_DENIED = 3  // nearby, but the room password didn't match

/** One phone on this channel or in this room. quality: 0 unknown, 1 low, 2 medium, 3 high. */
data class Dev(
    val id: String,
    val name: String,
    val state: Int,
    val talking: Boolean,
    val quality: Int = 0
) {
    val connected: Boolean get() = state == DEV_DIRECT || state == DEV_RELAY
}

/**
 * The whole "radio". Two modes, both over Nearby Connections (no server, no internet):
 *
 * PUBLIC CHANNEL (1-40): anyone in range on the same channel connects, like a CB radio.
 *
 * PRIVATE ROOM (name + password): only phones that know the password are accepted.
 *   - Every link does a challenge-response: each side proves it knows the password by returning
 *     HMAC(key, nonce + responder id + this connection's own auth token). The password never
 *     goes over the air, and a stranger can't relay someone else's answer onto another link.
 *   - Members re-send every voice frame to the other members they're connected to (up to
 *     MAX_HOPS hops), so a convoy that is spread out beyond one phone's range still hears everyone.
 *     Each member announces who it is directly connected to; frames are only forwarded to phones
 *     the original speaker could not already reach, so a tightly grouped convoy doesn't flood.
 *
 * Wire format (every payload starts with a type byte):
 *   AUDIO/END : [type][origin uid 4][seq 2][ttl 1][opus packet...]
 *   HELLO     : [type][nonce 16]
 *   AUTH      : [type][hmac 32]
 *   ANNOUNCE  : [type][origin uid 4][seq 2][ttl 1][n 1][n x neighbor uid 4][name utf8...]
 *
 * Audio is 16 kHz wideband Opus at 24 kbps, 20 ms frames, one jitter buffer and decoder per speaker.
 */
object Radio {
    // ---- audio -------------------------------------------------------------
    private const val RATE = 16000
    private const val FRAME = 320                 // samples per frame = 20 ms at 16 kHz
    private const val FRAME_NS = 20_000_000L
    private const val BITRATE = 24000
    private const val PREFILL = 4                 // frames buffered before a speaker starts playing (80 ms)
    private const val MAX_QUEUE = 10              // if a speaker's backlog passes this...
    private const val TRIM_TO = 5                 // ...skip ahead to this, so lag can't pile up
    private const val CONCEAL_FRAMES = 2          // frames of loss concealment before giving up
    private const val TALKING_WINDOW_MS = 600L

    // ---- wire format ---------------------------------------------------------
    private const val HEADER = 8                  // type(1) origin(4) seq(2) ttl(1)
    private const val T_AUDIO: Byte = 0
    private const val T_END: Byte = 1
    private const val T_HELLO: Byte = 2
    private const val T_AUTH: Byte = 3
    private const val T_ANNOUNCE: Byte = 4

    // ---- rooms ---------------------------------------------------------------
    private const val MAX_HOPS = 3
    private const val ANNOUNCE_MS = 2000L
    private const val MEMBER_TTL_MS = 8000L
    private const val AUTH_TIMEOUT_MS = 6000L
    private const val NOTICE_MS = 6000L

    private val myUid: Int = Random.nextInt(0x1000000) // random 24-bit id, per launch
    private var myName = "Driver|${hex(myUid)}"
    private val rng = SecureRandom()

    // Everything below is guarded by synchronized(lock).
    private val lock = Any()
    private val peers = HashSet<String>()              // endpoints we trust and send audio to
    private val linked = HashSet<String>()             // connected, password check still pending (rooms)
    private val found = HashSet<String>()              // endpoints currently seen by discovery
    private val rawNames = HashMap<String, String>()   // endpoint id -> "<name>|<uid hex>"
    private val tokens = HashMap<String, ByteArray>()  // endpoint id -> this connection's auth token
    private val nonces = HashMap<String, ByteArray>()  // endpoint id -> the challenge we sent
    private val quality = HashMap<String, Int>()       // endpoint id -> Nearby bandwidth quality
    private val lastHeard = HashMap<Int, Long>()       // speaker uid -> last audio time
    private val uidNames = HashMap<Int, String>()      // speaker uid -> display name
    private val members = HashMap<Int, Member>()       // room roster learned from announcements
    private val annSeq = HashMap<Int, Int>()           // speaker uid -> last announcement number
    private val denied = HashSet<Int>()                // uids whose password check failed

    private class Member(var name: String, var lastSeen: Long, var neighbors: Set<Int>)

    /** Receive-side state for one speaker (keyed by origin uid, so relayed audio works too). */
    private class Sender(val decoder: OpusDecoder) {
        val queue = java.util.ArrayDeque<ByteArray>()
        var playing = false
        var misses = 0
        var lastSeq = -1
        @Volatile var lastRx = SystemClock.elapsedRealtime()
    }

    private val senders = ConcurrentHashMap<Int, Sender>()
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
    @Volatile private var notice: String? = null
    @Volatile private var noticeUntil = 0L
    @Volatile private var roomKey: ByteArray? = null
    @Volatile private var txSeq = 0
    private var annCounter = 0

    val inRoom: Boolean get() = roomKey != null

    // ---- public API -------------------------------------------------------

    /**
     * Go on air. With [room] and [password] set, joins that private room; otherwise joins public
     * channel [channel]. Room names are case-insensitive; passwords are case-sensitive.
     */
    fun start(ctx: Context, displayName: String, channel: Int, room: String?, password: String?) {
        if (running) stop()
        val clean = displayName.replace("|", "").trim().take(20).ifBlank { "Driver" }
        myName = "$clean|${hex(myUid)}"

        val roomId = room?.trim()?.lowercase()?.ifBlank { null }
        val key = if (roomId != null && !password.isNullOrEmpty()) deriveKey(roomId, password) else null
        roomKey = key

        client = Nearby.getConnectionsClient(ctx.applicationContext)
        running = true
        error = null
        notice = null

        // A room's service id is a hash of its name, so the name itself isn't broadcast.
        val serviceId = if (key != null && roomId != null) {
            "app.roadchatter.r." + sha256Hex("roadchatter-room:$roomId").take(16)
        } else {
            "app.roadchatter.ch$channel"
        }

        client.startAdvertising(
            myName, serviceId, connectionCallback,
            AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        ).addOnFailureListener { error = "Can't advertise: ${it.message}" }

        client.startDiscovery(
            serviceId, discoveryCallback,
            DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        ).addOnFailureListener { error = "Can't scan: ${it.message}" }

        startPlayer()

        main.removeCallbacks(announcer)
        if (key != null) main.post(announcer)
    }

    fun stop() {
        running = false
        talking = false
        micLocked = false
        main.removeCallbacks(announcer)
        if (::client.isInitialized) {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        }
        synchronized(lock) {
            peers.clear()
            linked.clear()
            found.clear()
            rawNames.clear()
            tokens.clear()
            nonces.clear()
            quality.clear()
            lastHeard.clear()
            uidNames.clear()
            members.clear()
            annSeq.clear()
            denied.clear()
        }
        senders.clear()
        roomKey = null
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
        val others = synchronized(lock) {
            val now = SystemClock.elapsedRealtime()
            lastHeard.entries
                .filter { now - it.value < TALKING_WINDOW_MS }
                .sortedByDescending { it.value }
                .map { uidNames[it.key] ?: "Unknown" }
        }
        return (if (talking) listOf("You") else emptyList()) + others
    }

    fun peerCount(): Int = synchronized(lock) { peers.size }

    /** Everyone seen, connected, or reachable through relays; connected first, then A-Z. */
    fun devices(): List<Dev> = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        fun heard(uid: Int) = lastHeard[uid]?.let { now - it < TALKING_WINDOW_MS } ?: false

        val out = LinkedHashMap<Int, Dev>()
        // Group by uid so one phone shows up once, even if Nearby hands us different endpoint ids
        // for discovery and for the connection.
        val byUid = rawNames.entries.groupBy({ uidOf(it.value) }, { it.key })
        for ((uid, ids) in byUid) {
            val raw = rawNames[ids.first()] ?: continue
            val state = when {
                ids.any { peers.contains(it) } -> DEV_DIRECT
                denied.contains(uid) -> DEV_DENIED
                else -> DEV_RANGE
            }
            out[uid] = Dev(
                id = uid.toString(),
                name = display(raw),
                state = state,
                talking = heard(uid),
                quality = ids.mapNotNull { quality[it] }.maxOrNull() ?: 0
            )
        }
        // Room members we can only reach through someone else.
        for ((uid, m) in members) {
            if (out.containsKey(uid) || now - m.lastSeen > MEMBER_TTL_MS) continue
            out[uid] = Dev(uid.toString(), m.name, DEV_RELAY, heard(uid))
        }
        out.values.sortedWith(compareByDescending<Dev> { it.connected }.thenBy { it.name.lowercase() })
    }

    fun statusLine(): String {
        val err = error
        val speaker = speakerName()
        val note = notice?.takeIf { SystemClock.elapsedRealtime() < noticeUntil }
        return when {
            !running -> "OFF AIR"
            err != null -> err
            talking -> "TRANSMITTING"
            speaker != null -> "RECEIVING: $speaker"
            note != null -> note
            roomKey != null -> "In room - ${devices().count { it.connected }} connected"
            else -> "Listening - ${peerCount()} connected"
        }
    }

    // ---- helpers ----------------------------------------------------------

    private fun hex(uid: Int) = String.format("%06x", uid)

    private fun display(raw: String): String = raw.substringBefore('|').ifBlank { "Unknown" }

    private fun uidOf(raw: String): Int = raw.substringAfterLast('|', "").toIntOrNull(16) ?: 0

    private fun setNotice(text: String) {
        notice = text
        noticeUntil = SystemClock.elapsedRealtime() + NOTICE_MS
    }

    private fun hops() = if (roomKey != null) MAX_HOPS else 0

    private fun speakerName(): String? = synchronized(lock) {
        val now = SystemClock.elapsedRealtime()
        val loudest = lastHeard.entries
            .filter { now - it.value < TALKING_WINDOW_MS }
            .maxByOrNull { it.value }
        loudest?.let { uidNames[it.key] ?: "Unknown" }
    }

    private fun requestTo(id: String) {
        if (!running) return
        client.requestConnection(myName, id, connectionCallback)
            .addOnFailureListener { /* already connecting or out of range; the retry below covers it */ }
    }

    private fun isTrusted(id: String) = synchronized(lock) { peers.contains(id) }

    private fun deriveKey(room: String, password: String): ByteArray {
        val spec = PBEKeySpec(
            password.toCharArray(), "roadchatter:$room".toByteArray(Charsets.UTF_8), 20000, 256
        )
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun putInt(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }

    private fun readInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun uidBytes(uid: Int): ByteArray = ByteArray(4).also { putInt(it, 0, uid) }

    /** True if 16-bit sequence number [a] is ahead of [b] (wrap-around safe). */
    private fun newer(a: Int, b: Int): Boolean = ((a - b) and 0xFFFF) in 1..0x7FFF

    // ---- Nearby callbacks -------------------------------------------------

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            synchronized(lock) {
                rawNames[id] = info.endpointName
                uidNames[uidOf(info.endpointName)] = display(info.endpointName)
                tokens[id] = info.rawAuthenticationToken ?: ByteArray(0)
            }
            // We accept the link either way; in a room nobody is trusted until the password check passes.
            client.acceptConnection(id, payloadCallback)
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            if (result.status.isSuccess) {
                if (roomKey == null) {
                    synchronized(lock) { peers.add(id) }
                } else {
                    synchronized(lock) { linked.add(id) }
                    sendHello(id)
                    main.postDelayed({ authTimeout(id) }, AUTH_TIMEOUT_MS)
                }
                return
            }
            // Failed: if we're the side that initiates and they're still in range, try again shortly.
            val raw = synchronized(lock) {
                if (found.contains(id) && !denied.contains(uidOf(rawNames[id] ?: ""))) rawNames[id] else null
            }
            if (raw != null && myName < raw) {
                main.postDelayed({
                    val stillWanted = synchronized(lock) {
                        found.contains(id) && !peers.contains(id) && !linked.contains(id)
                    }
                    if (running && stillWanted) requestTo(id)
                }, 2500)
            }
        }

        override fun onDisconnected(id: String) {
            synchronized(lock) {
                peers.remove(id)
                linked.remove(id)
                nonces.remove(id)
                tokens.remove(id)
                quality.remove(id)
                if (!found.contains(id)) rawNames.remove(id)
            }
        }

        override fun onBandwidthChanged(id: String, info: BandwidthInfo) {
            synchronized(lock) { quality[id] = info.quality }
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            val uid = uidOf(info.endpointName)
            val skip = synchronized(lock) {
                found.add(id)
                rawNames[id] = info.endpointName
                uidNames[uid] = display(info.endpointName)
                peers.contains(id) || linked.contains(id) || denied.contains(uid)
            }
            // Only the phone with the smaller name initiates, so two phones
            // don't both request a connection to each other at the same time.
            if (!skip && myName < info.endpointName) requestTo(id)
        }

        override fun onEndpointLost(id: String) {
            synchronized(lock) {
                found.remove(id)
                if (!peers.contains(id) && !linked.contains(id)) rawNames.remove(id)
            }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            val b = payload.asBytes() ?: return
            if (b.isEmpty()) return
            when (b[0]) {
                T_HELLO -> onHello(id, b)
                T_AUTH -> onAuth(id, b)
                T_AUDIO, T_END -> if (isTrusted(id)) onAudio(id, b)
                T_ANNOUNCE -> if (isTrusted(id)) onAnnounce(id, b)
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {}
    }

    // ---- room password check ------------------------------------------------

    private fun sendHello(id: String) {
        val nonce = ByteArray(16).also { rng.nextBytes(it) }
        synchronized(lock) { nonces[id] = nonce }
        client.sendPayload(id, Payload.fromBytes(byteArrayOf(T_HELLO) + nonce))
    }

    /** They challenged us: prove we know the password, bound to this connection and to our id. */
    private fun onHello(id: String, b: ByteArray) {
        val key = roomKey ?: return
        if (b.size != 17) return
        val token = synchronized(lock) { tokens[id] } ?: return
        val answer = hmac(key, b.copyOfRange(1, 17) + uidBytes(myUid) + token)
        client.sendPayload(id, Payload.fromBytes(byteArrayOf(T_AUTH) + answer))
    }

    /** They answered our challenge: trust them only if the answer is right. */
    private fun onAuth(id: String, b: ByteArray) {
        val key = roomKey ?: return
        if (b.size != 33) return
        val (nonce, token, raw) = synchronized(lock) { Triple(nonces[id], tokens[id], rawNames[id]) }
        if (nonce == null || token == null || raw == null) return
        val theirUid = uidOf(raw)
        val expected = hmac(key, nonce + uidBytes(theirUid) + token)
        if (MessageDigest.isEqual(expected, b.copyOfRange(1, 33))) {
            synchronized(lock) {
                linked.remove(id)
                nonces.remove(id)
                peers.add(id)
                denied.remove(theirUid)
            }
        } else {
            deny(id)
        }
    }

    private fun authTimeout(id: String) {
        val stuck = synchronized(lock) { linked.contains(id) && !peers.contains(id) }
        if (running && stuck) deny(id)
    }

    private fun deny(id: String) {
        val name = synchronized(lock) {
            val raw = rawNames[id]
            linked.remove(id)
            peers.remove(id)
            nonces.remove(id)
            if (raw != null) denied.add(uidOf(raw))
            raw?.let { display(it) } ?: "someone"
        }
        setNotice("Password mismatch with $name")
        client.disconnectFromEndpoint(id)
    }

    // ---- relay --------------------------------------------------------------

    /** Passes a frame on to room members the original speaker could not already reach. */
    private fun forward(origin: Int, b: ByteArray, from: String, originNeighbors: Set<Int>? = null) {
        if (roomKey == null) return
        val ttl = b[7].toInt() and 0xFF
        if (ttl <= 0) return
        val targets = synchronized(lock) {
            val skip = originNeighbors ?: members[origin]?.neighbors ?: emptySet()
            peers.filter { p ->
                if (p == from) return@filter false
                val uid = rawNames[p]?.let { uidOf(it) } ?: return@filter false
                uid != origin && uid !in skip
            }
        }
        if (targets.isEmpty()) return
        val copy = b.copyOf()
        copy[7] = (ttl - 1).toByte()
        client.sendPayload(targets, Payload.fromBytes(copy))
    }

    private fun onAudio(from: String, b: ByteArray) {
        if (b.size < HEADER) return
        val origin = readInt(b, 1)
        if (origin == myUid) return // our own voice coming back around
        val seq = ((b[5].toInt() and 0xFF) shl 8) or (b[6].toInt() and 0xFF)
        val now = SystemClock.elapsedRealtime()
        val s = senders.getOrPut(origin) { Sender(OpusDecoder(RATE, 1)) }

        synchronized(s) {
            // The same frame can arrive by several routes: keep the first, drop the rest.
            val fresh = s.lastSeq < 0 || now - s.lastRx > 3000 || newer(seq, s.lastSeq)
            if (!fresh) return
            s.lastSeq = seq
            s.lastRx = now
            if (b[0] == T_END) { // they let go of the button: stop right away, no tail
                s.queue.clear()
                s.playing = false
                s.misses = 0
            } else {
                s.queue.addLast(b.copyOfRange(HEADER, b.size))
                if (s.queue.size > MAX_QUEUE) {
                    while (s.queue.size > TRIM_TO) s.queue.pollFirst() // skip ahead instead of lagging
                }
            }
        }
        synchronized(lock) {
            if (b[0] == T_END) lastHeard.remove(origin) else lastHeard[origin] = now
        }
        forward(origin, b, from)
    }

    private fun onAnnounce(from: String, b: ByteArray) {
        if (roomKey == null || b.size < HEADER + 1) return
        val origin = readInt(b, 1)
        if (origin == myUid) return
        val seq = ((b[5].toInt() and 0xFF) shl 8) or (b[6].toInt() and 0xFF)
        val n = b[8].toInt() and 0xFF
        val nameStart = 9 + n * 4
        if (b.size < nameStart) return
        val neighbors = HashSet<Int>()
        for (i in 0 until n) neighbors.add(readInt(b, 9 + i * 4))
        val name = String(b, nameStart, b.size - nameStart, Charsets.UTF_8).take(20).ifBlank { "Unknown" }
        val now = SystemClock.elapsedRealtime()

        val fresh = synchronized(lock) {
            val last = annSeq[origin]
            val known = members[origin]
            val ok = last == null || known == null || now - known.lastSeen > 6000 || newer(seq, last)
            if (ok) {
                annSeq[origin] = seq
                members[origin] = Member(name, now, neighbors)
                uidNames[origin] = name
            }
            ok
        }
        if (fresh) forward(origin, b, from, neighbors)
    }

    private fun sendAnnounce() {
        if (roomKey == null) return
        val (targets, neighbors) = synchronized(lock) {
            val t = peers.toList()
            val n = peers.mapNotNull { rawNames[it]?.let { raw -> uidOf(raw) } }.distinct().take(20)
            t to n
        }
        if (targets.isEmpty()) return
        annCounter = (annCounter + 1) and 0xFFFF
        val name = display(myName).toByteArray(Charsets.UTF_8)
        val out = ByteArray(9 + neighbors.size * 4 + name.size)
        out[0] = T_ANNOUNCE
        putInt(out, 1, myUid)
        out[5] = (annCounter shr 8).toByte()
        out[6] = annCounter.toByte()
        out[7] = MAX_HOPS.toByte()
        out[8] = neighbors.size.toByte()
        neighbors.forEachIndexed { i, uid -> putInt(out, 9 + i * 4, uid) }
        System.arraycopy(name, 0, out, 9 + neighbors.size * 4, name.size)
        client.sendPayload(targets, Payload.fromBytes(out))
    }

    private val announcer = object : Runnable {
        override fun run() {
            if (!running || roomKey == null) return
            sendAnnounce()
            synchronized(lock) {
                val now = SystemClock.elapsedRealtime()
                members.entries.removeAll { now - it.value.lastSeen > MEMBER_TTL_MS }
            }
            main.postDelayed(this, ANNOUNCE_MS)
        }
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

                    // Forget speakers who have been silent for a while.
                    val nowMs = SystemClock.elapsedRealtime()
                    val it = senders.entries.iterator()
                    while (it.hasNext()) {
                        if (nowMs - it.next().value.lastRx > 15000) it.remove()
                    }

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
            val buf = ByteArray(HEADER + 400)
            buf[0] = T_AUDIO
            putInt(buf, 1, myUid)
            buf[7] = hops().toByte()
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
                        encoder.encode(pcm, 0, FRAME, buf, HEADER, buf.size - HEADER)
                    } catch (e: Exception) {
                        -1
                    }
                    if (len > 0) {
                        txSeq = (txSeq + 1) and 0xFFFF
                        buf[5] = (txSeq shr 8).toByte()
                        buf[6] = txSeq.toByte()
                        val targets = synchronized(lock) { peers.toList() }
                        if (targets.isNotEmpty()) {
                            client.sendPayload(targets, Payload.fromBytes(buf.copyOf(HEADER + len)))
                        }
                    }
                }
            } finally {
                // Tell listeners we let go, so they stop right away instead of trailing off.
                val targets = synchronized(lock) { peers.toList() }
                if (targets.isNotEmpty() && ::client.isInitialized) {
                    val end = ByteArray(HEADER)
                    end[0] = T_END
                    putInt(end, 1, myUid)
                    txSeq = (txSeq + 1) and 0xFFFF
                    end[5] = (txSeq shr 8).toByte()
                    end[6] = txSeq.toByte()
                    end[7] = hops().toByte()
                    client.sendPayload(targets, Payload.fromBytes(end))
                }
                try { rec.stop() } catch (_: IllegalStateException) {}
                rec.release()
            }
        }
    }
}
