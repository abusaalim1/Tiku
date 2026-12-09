package com.tiku.app

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * REAL audio + video calls over WebRTC (org.webrtc API via Stream's maintained
 * Maven Central fork). Media is pure P2P (DTLS-SRTP) — it NEVER touches Firebase.
 *
 * Signaling rides Firestore only, and is designed to leave ZERO traces:
 *   chats/{chatId}/calls/{callId} {
 *     kind: "audio"|"video", caller, callee, state: ringing|connected|ended,
 *     offer, answer, callerCands: [String], calleeCands: [String], createdAt }
 * ICE candidates are array fields ON the call doc (no subcollection), so ending
 * a call is a single document delete that takes every trace with it atomically.
 * On end / reject / cancel / timeout BOTH clients delete the doc (idempotent),
 * and a sweep on session start removes crash residue (state=ended or >2h old).
 */

// ======================= SDP / candidate codecs =======================
fun encodeSdp(s: SessionDescription): String = s.type.canonicalForm() + "\n" + s.description

fun decodeSdp(enc: String): SessionDescription {
    val type = enc.substringBefore("\n")
    val body = enc.substringAfter("\n", "")
    return SessionDescription(SessionDescription.Type.fromCanonicalForm(type), body)
}

fun encodeCandidate(c: IceCandidate): String = "${c.sdpMid}|${c.sdpMLineIndex}|${c.sdp}"

fun decodeCandidate(enc: String): IceCandidate? {
    val parts = enc.split("|", limit = 3)
    if (parts.size < 3) return null
    return IceCandidate(parts[0], parts[1].toIntOrNull() ?: 0, parts[2])
}

// ======================= ROUND 72 (F2): codec preference ordering =======================
/**
 * ROUND 72 (F2) — the pure ordering decision behind
 * RtcSession.preferHardwareCodec(), expressed over codec NAMES so the
 * harness can unit-test it without WebRTC objects. Input: the RECEIVER
 * capability names in their original order, plus the set of codec
 * names this device can actually SEND (encode). Output: a STABLE
 * reorder — every H264 entry first (original relative order kept, so
 * duplicate H264 fmtp variants all survive in order), then every other
 * codec in its original order. Nothing is ever filtered out EXCEPT a
 * decode-only H264: an H264 that appears in the receiver list but is
 * ABSENT from the sender capabilities is DROPPED from the preference
 * list — such a phone may decode H264 (e.g. via a platform software
 * decoder) yet has no H264 encoder, and pushing it to offer H264
 * first would strand its own outgoing video. On that phone VP8
 * simply stays first, exactly as before this round.
 */
internal fun reorderCodecNames(recvNames: List<String>, senderNames: Set<String>): List<String> {
    val h264 = if ("H264" in senderNames) recvNames.filter { it == "H264" } else emptyList()
    val rest = recvNames.filter { it != "H264" }
    return h264 + rest
}

// ======================= Firestore signaling =======================
object CallSignal {
    private val db get() = FirebaseFirestore.getInstance()
    private fun callRef(chatId: String, callId: String) =
        db.collection(Schema.Chats.COLL).document(chatId).collection("calls").document(callId)

    suspend fun createCall(chatId: String, callId: String, kind: String, caller: String, callee: String, offer: SessionDescription) {
        callRef(chatId, callId).set(mapOf(
            "kind" to kind, "caller" to caller, "callee" to callee,
            "state" to "ringing", "offer" to encodeSdp(offer), "answer" to null,
            "callerCands" to emptyList<String>(), "calleeCands" to emptyList<String>(),
            "createdAt" to FieldValue.serverTimestamp(),
        )).await()
    }

    suspend fun readOffer(chatId: String, callId: String): SessionDescription? {
        val s = callRef(chatId, callId).get().await().getString("offer") ?: return null
        return decodeSdp(s)
    }

    suspend fun acceptCall(chatId: String, callId: String, answer: SessionDescription) {
        callRef(chatId, callId).update(mapOf(
            "answer" to encodeSdp(answer), "state" to "connected",
        )).await()
    }

    suspend fun markEnded(chatId: String, callId: String) {
        runCatching { callRef(chatId, callId).update("state", "ended").await() }
    }

    /**
     * ROUND 47 — camera on/off presence, one field per role on the
     * same ephemeral call doc (the Round-32 sharing pattern). A
     * disabled video track gives the receiving side NO usable signal
     * on this stack — the remote renderer just freezes on its last
     * frame — so the toggle is published explicitly: the peer's
     * listener reads the OTHER role's field and swaps its frozen
     * surface for the avatar/placeholder, Instagram-style. The field
     * stores camera ON; absent means on (every pre-47 call).
     */
    suspend fun setCameraOn(chatId: String, callId: String, role: String, on: Boolean) {
        val field = if (role == "caller") "cameraCaller" else "cameraCallee"
        runCatching { callRef(chatId, callId).update(field, on).await() }
    }

    suspend fun pushCandidate(chatId: String, callId: String, role: String, cand: IceCandidate) {
        val field = if (role == "caller") "callerCands" else "calleeCands"
        runCatching { callRef(chatId, callId).update(field, FieldValue.arrayUnion(encodeCandidate(cand))).await() }
    }

    /**
     * Delete the ENTIRE call record (the doc is the whole tree: offer, answer and
     * both candidate arrays are fields on it). Verified in code: after the delete
     * we re-read and confirm the document no longer exists (and retry once).
     */
    suspend fun deleteCallTree(chatId: String, callId: String) {
        runCatching {
            val ref = callRef(chatId, callId)
            ref.delete().await()
            val gone = runCatching { !ref.get().await().exists() }.getOrDefault(false)
            if (!gone) ref.delete().await()
        }
    }

    fun listen(chatId: String, callId: String, onDoc: (Map<String, Any?>?) -> Unit): ListenerRegistration =
        callRef(chatId, callId).addSnapshotListener { snap, _ ->
            @Suppress("UNCHECKED_CAST")
            onDoc(if (snap != null && snap.exists()) snap.data as? Map<String, Any?> else null)
        }
}

// ======================= WebRTC plumbing =======================
object RtcFactory {
    @Volatile private var ready = false
    lateinit var egl: EglBase private set
    lateinit var factory: PeerConnectionFactory private set

    @Synchronized
    fun ensure(ctx: Context) {
        if (ready) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        egl = EglBase.create()
        // No custom audio device module: the factory's default IS JavaAudioDeviceModule
        // (with the platform's echo cancellation / noise suppression).
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        ready = true
    }
}

class RtcSession(
    ctx: Context,
    val hasVideo: Boolean,
    cameraOn: Boolean,
    speakerOn: Boolean,
) {
    interface Events {
        fun onIceCandidate(c: IceCandidate)
        fun onMediaConnected()
        fun onFailed()
        fun onRemoteVideo()
    }

    var events: Events? = null

    // ROUND 72 (F1) — 1:1 video-call quality profile. Supersedes the
    // Round 68 profile (1080p capture, 4.0 Mbps cap, 500 kbps floor,
    // MAINTAIN_RESOLUTION), which optimised the wrong variable: the
    // encoder CAP was never the budget. On the owner's real links the
    // DELIVERED bitrate is set by the network and the congestion
    // controller at roughly 0.6–1.5 Mbps; at 1080p30 that is only
    // 0.010–0.024 bits/pixel — deep in macroblocking territory — and
    // MAINTAIN_RESOLUTION then collapsed the framerate to keep those
    // starved pixels, so faces went both blocky and choppy. At 720p
    // the same bits are spent 2.25× better per pixel, and BALANCED
    // degradation lets the encoder trade resolution AND framerate
    // instead of sacrificing framerate alone. The cap is lowered to
    // 2.5 Mbps (at 720p30 that is 0.090 bits/pixel — headroom above
    // any realistic need, without inviting overshoot bursts on
    // fluctuating links) and the floor to 300 kbps so a bad-path
    // moment degrades gracefully instead of queueing. No simulcast
    // (a 1:1 call has one viewer). Shipped values: 1280x720 @ 30 fps,
    // max 2.5 Mbps / min 0.3 Mbps, BALANCED.
    private companion object {
        const val CAMERA_CAPTURE_WIDTH = 1280
        const val CAMERA_CAPTURE_HEIGHT = 720
        const val CAMERA_CAPTURE_FPS = 30
        const val VIDEO_MAX_BITRATE_BPS = 2_500_000
        const val VIDEO_MIN_BITRATE_BPS = 300_000
        const val VIDEO_MAX_FRAMERATE = 30
    }

    private val appCtx = ctx.applicationContext
    private val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    /** ROUND 61: the video track's sender — kept so the quality
     *  profile (see [configureVideoSender]) can be applied at session
     *  setup and re-applied once the local description is set. */
    private var videoSender: RtpSender? = null
    /** ROUND 72 (F2): the video track's transceiver — kept so the
     *  codec preference (see [preferHardwareCodec]) can be applied
     *  once, in init, before any offer/answer exists on either role. */
    private var videoTransceiver: RtpTransceiver? = null
    /** ROUND 72 (F4): session-owned scope for the getStats logging
     *  loop (this class had no scope of its own before this round).
     *  Cancelled in [dispose]; stats are logcat-only observation and
     *  can never affect the call. */
    private val statsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var statsJob: Job? = null
    private var statsStarted = false
    private var videoCapturer: CameraVideoCapturer? = null
    private var captureHelper: SurfaceTextureHelper? = null
    /** ROUND 95: true only while the capturer is actually capturing —
     *  it starts lazily on the first camera-on and stops on
     *  camera-off, so a camera-default-OFF call never opens the
     *  camera (privacy light, battery) for a track nobody sees. */
    private var capturing = false
    /** ROUND 95: each sink + the exact track it was bound to —
     *  unbind must remove the sink from THAT track, not from
     *  whatever track is current when the view goes away (the
     *  remote track is replaced when it (re)arrives). Identity
     *  maps: a renderer is a view, equality is identity. */
    private val localSinks = java.util.IdentityHashMap<SurfaceViewRenderer, VideoTrack?>()
    private val remoteSinks = java.util.IdentityHashMap<SurfaceViewRenderer, VideoTrack?>()
    // [cameraPref] is the camera on/off the user asked for.
    private var cameraPref = cameraOn
    /** ROUND 47: the camera on/off the video track currently obeys
     *  (the user's preference). The call UI reads it to keep the
     *  self-view PiP honest: camera off must show the placeholder,
     *  never a stale frozen frame. */
    val cameraEnabled: Boolean get() = cameraPref
    var remoteVideoTrack: VideoTrack? = null
        private set
    val eglContext: EglBase.Context get() = RtcFactory.egl.eglBaseContext
    private var disposed = false

    // ROUND 7: remote candidates that arrive before the remote description
    // is set must QUEUE, not drop — addIceCandidate against a peer connection
    // with no remote description is a classic silent connect-killer. The
    // queue flushes the moment setRemoteDescription succeeds (either role).
    private val candLock = Any()
    private var remoteDescReady = false
    private val queuedRemoteCands = mutableListOf<IceCandidate>()

    private fun markRemoteDescReady() {
        val drain: List<IceCandidate>
        synchronized(candLock) {
            remoteDescReady = true
            drain = queuedRemoteCands.toList()
            queuedRemoteCands.clear()
        }
        drain.forEach { c -> runCatching { pc?.addIceCandidate(c) } }
    }

    init {
        RtcFactory.ensure(ctx)
        val iceServers = Config.ICE_SERVERS.map { cfg ->
            PeerConnection.IceServer.builder(cfg.urls).apply {
                if (cfg.username.isNotEmpty()) { setUsername(cfg.username); setPassword(cfg.credential) }
            }.createIceServer()
        }
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        pc = RtcFactory.factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) { events?.onIceCandidate(c) }
            override fun onIceCandidatesRemoved(c: Array<IceCandidate>) {}
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                when (s) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        events?.onMediaConnected()
                        // ROUND 72 (F3): the encoder provably exists
                        // now — re-apply the sender profile (idempotent;
                        // parameters are sender-local) and read it back,
                        // so the live profile is a measurement, not an
                        // intention. ROUND 72 (F4): start the getStats
                        // logging loop (first CONNECTED/COMPLETED only).
                        configureVideoSender()
                        startStatsLoop()
                    }
                    PeerConnection.IceConnectionState.FAILED -> events?.onFailed()
                    else -> {}
                }
            }
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onAddStream(stream: MediaStream) {
                stream.videoTracks.firstOrNull()?.let { vt ->
                    if (remoteVideoTrack !== vt) { remoteVideoTrack = vt; events?.onRemoteVideo() }
                }
            }
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(d: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver, streams: Array<MediaStream>) {
                (r.track() as? VideoTrack)?.let { vt ->
                    if (remoteVideoTrack !== vt) { remoteVideoTrack = vt; events?.onRemoteVideo() }
                }
            }
            override fun onTrack(t: RtpTransceiver) {}
        })
        // local audio (always)
        audioSource = RtcFactory.factory.createAudioSource(MediaConstraints())
        audioTrack = RtcFactory.factory.createAudioTrack("tiku-audio", audioSource)
        pc?.addTrack(audioTrack, listOf("tiku-stream"))
        // Local video. The video source + track exist in EVERY
        // session — an audio call starts with a blank, disabled
        // track and no capturer at all, so the negotiated video
        // m-line is already there from the offer (no renegotiation,
        // which this stack does not do). ROUND 69: this shape is
        // RETAINED deliberately after screen sharing's removal —
        // changing an audio call's offer SDP would break interop
        // with build-117 peers. Video calls are unchanged: the
        // camera capturer feeds the source from the start.
        val capturer = if (hasVideo) createCapturer(appCtx) else null
        videoCapturer = capturer
        videoSource = RtcFactory.factory.createVideoSource(capturer?.isScreencast ?: false)
        videoTrack = RtcFactory.factory.createVideoTrack("tiku-video", videoSource)
        if (capturer != null) {
            captureHelper = SurfaceTextureHelper.create("tiku-capture", eglContext)
            capturer.initialize(captureHelper, appCtx, videoSource!!.capturerObserver)
            // ROUND 72 (F1): request 720p (1280x720) at 30 fps (was
            // 1080p under Round 68 — see the profile comment above for
            // why the smaller frame spends the real bitrate better).
            // Library fact, stated honestly (the Round 68 comment here
            // claimed otherwise and was wrong): the capturer picks the
            // supported format CLOSEST to the request by |Δwidth| +
            // |Δheight| over ALL supported sizes — it does NOT cap at
            // or below the request, so on an odd camera it can pick a
            // size above the request or in a different aspect. At
            // 1280x720 that is benign: the size is a near-universal
            // front-camera format, and startCapture does not fail for
            // a lower-capability camera either way.
            // ROUND 95: capture starts ONLY if the camera starts on;
            // camera-default-OFF leaves the capturer idle until the
            // first camera-on toggle (setCameraEnabled).
            if (cameraOn) startCapturing()
            videoTrack?.setEnabled(cameraOn)
        } else {
            videoTrack?.setEnabled(false)
        }
        videoSender = pc?.addTrack(videoTrack, listOf("tiku-stream"))
        // ROUND 72 (F2): keep the video transceiver (the one whose
        // sender is the video sender just created) so the codec
        // preference can be set on it below.
        videoTransceiver = pc?.transceivers?.firstOrNull { it.sender == videoSender }
        // ROUND 72 (F2): prefer the hardware codec ONCE, here in init
        // — the session is constructed before createOffer() on the
        // caller and before setRemoteDescription/createAnswer() on
        // the callee, so this single call site lands before any
        // offer/answer exists on BOTH roles.
        preferHardwareCodec()
        configureVideoSender()
        // audio route for the call
        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speakerOn
        }
    }

    /**
     * ROUND 72 (F2) — prefer H264 by REORDERING the video
     * transceiver's codec preferences. Why: the library's default
     * offer order puts VP8 first, and VP8 ENCODE is software (libvpx)
     * on a large share of mid-tier phones — at any resolution that
     * burns CPU, drops frames and balloons the quantiser. H264 is
     * hardware-encoded on almost every phone that has it, so moving
     * encode onto the hardware block is the win (at these bitrates
     * H264 and VP8 compress comparably; the gain is hardware, not
     * maths). The list is REORDERED, never filtered: VP8 and every
     * other codec stay, so every peer — build 122 included, which
     * already advertises and decodes the same codec set — keeps a
     * common codec. The ordering decision itself is the pure
     * [reorderCodecNames] over codec names; the capability OBJECTS
     * are passed through untouched (never constructed or mutated —
     * their fmtp parameter maps ride along exactly as the factory
     * built them), mapped back stably so duplicate names (two H264
     * fmtp variants) keep all their entries in original order.
     * Best-effort: any failure leaves negotiation exactly as it was.
     */
    private fun preferHardwareCodec() {
        val transceiver = videoTransceiver ?: return
        runCatching {
            val recvCaps = RtcFactory.factory
                .getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            val senderNames = RtcFactory.factory
                .getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
                .codecs.map { it.name }.toSet()
            val orderedNames = reorderCodecNames(recvCaps.map { it.name }, senderNames)
            // Map the ordered names back to the capability objects,
            // stably: each name consumes its next unused object in
            // original order (duplicates keep their relative order).
            val remaining = recvCaps.toMutableList()
            val reordered = orderedNames.mapNotNull { name ->
                val idx = remaining.indexOfFirst { it.name == name }
                if (idx >= 0) remaining.removeAt(idx) else null
            }
            transceiver.setCodecPreferences(reordered)
            Log.i(
                "TikuCall",
                "preferHardwareCodec first=${reordered.firstOrNull()?.name} " +
                    "order=${reordered.map { it.name }}",
            )
        }.onFailure { e ->
            Log.e("TikuCall", "preferHardwareCodec failed — default codec order kept", e)
        }
    }

    /**
     * ROUND 72 (F1 + F3) — apply the 1:1 video quality profile to the
     * video sender: adaptive bitrate with a 2.5 Mbps cap (floor
     * 300 kbps so a bad-path moment degrades gracefully), framerate
     * capped at the capture rate, and BALANCED degradation — under
     * bandwidth pressure the encoder trades resolution AND framerate
     * in balance instead of collapsing framerate to defend pixels it
     * cannot afford (Round 68's MAINTAIN_RESOLUTION at 1080p; see the
     * profile comment on the constants). A single encoding only: no
     * simulcast layers are added or enabled. Applied to EVERY
     * session's video sender (a voice call's blank track included).
     *
     * ROUND 72 (F3): application is now VERIFIABLE. The library's
     * setParameters returns a boolean — before this round it was
     * discarded inside a bare runCatching, so success, a false return
     * and an exception were indistinguishable and nobody could say
     * which profile a live call actually ran. Now the result is
     * captured and logged, a false/exception logs at error level, and
     * the parameters are READ BACK from the sender and logged — the
     * readback, not the intention, is the record. Call sites: init,
     * createOffer/acceptOffer (post-local-description), the end of
     * setRemoteAnswer, and ICE CONNECTED/COMPLETED — the last two are
     * the first moments the encoder provably exists. Idempotent and
     * best-effort by design: any failure leaves the sender exactly as
     * it was and can never break call setup. Audio is not touched
     * here or anywhere in this round.
     */
    private fun configureVideoSender() {
        val sender = videoSender ?: return
        runCatching {
            val params = sender.parameters
            if (params == null) {
                Log.e("TikuCall", "configureVideoSender: sender.parameters was null — profile NOT applied")
                return@runCatching
            }
            params.degradationPreference = RtpParameters.DegradationPreference.BALANCED
            val encoding = params.encodings.firstOrNull()
            if (encoding != null) {
                encoding.active = true
                encoding.maxBitrateBps = VIDEO_MAX_BITRATE_BPS
                encoding.minBitrateBps = VIDEO_MIN_BITRATE_BPS
                encoding.maxFramerate = VIDEO_MAX_FRAMERATE
            }
            val ok = sender.setParameters(params)
            if (ok) {
                Log.i(
                    "TikuCall",
                    "configureVideoSender ok=true applied maxBitrateBps=$VIDEO_MAX_BITRATE_BPS " +
                        "minBitrateBps=$VIDEO_MIN_BITRATE_BPS maxFramerate=$VIDEO_MAX_FRAMERATE " +
                        "degradationPreference=BALANCED",
                )
            } else {
                Log.e(
                    "TikuCall",
                    "configureVideoSender ok=false — setParameters REFUSED the profile " +
                        "(intended maxBitrateBps=$VIDEO_MAX_BITRATE_BPS " +
                        "minBitrateBps=$VIDEO_MIN_BITRATE_BPS maxFramerate=$VIDEO_MAX_FRAMERATE " +
                        "degradationPreference=BALANCED)",
                )
            }
            // Read back what the sender actually holds now.
            val readback = sender.parameters
            val rbEncoding = readback?.encodings?.firstOrNull()
            Log.i(
                "TikuCall",
                "configureVideoSender readback maxBitrateBps=${rbEncoding?.maxBitrateBps} " +
                    "minBitrateBps=${rbEncoding?.minBitrateBps} " +
                    "maxFramerate=${rbEncoding?.maxFramerate} " +
                    "degradationPreference=${readback?.degradationPreference}",
            )
        }.onFailure { e ->
            Log.e("TikuCall", "configureVideoSender failed — profile application exception", e)
        }
    }

    /**
     * ROUND 72 (F4) — getStats logging loop. Started once, when ICE
     * first reaches CONNECTED/COMPLETED; every 2 s the peer
     * connection's stats are read and ONE line is logged: the selected
     * candidate-pair's local/remote candidate types (host / srflx /
     * relay — relay is how TURN use becomes visible) and its
     * available outgoing bitrate; the outbound video stream's frame
     * size / fps / quality-limitation reason / encoder implementation
     * (the last settles hardware-vs-software encode in one look); and
     * the inbound video stream's fps / frame size / packets lost.
     * Everything is runCatching-wrapped: stats are pure observation —
     * logcat only, no UI, no storage, nothing on the wire — and can
     * never crash or otherwise affect the call. The loop dies with
     * the session in [dispose].
     */
    private fun startStatsLoop() {
        if (statsStarted) return
        statsStarted = true
        statsJob = statsScope.launch {
            while (true) {
                delay(2000)
                if (disposed) break
                runCatching { collectStatsOnce() }
            }
        }
    }

    private fun collectStatsOnce() {
        val conn = pc ?: return
        runCatching {
            conn.getStats { report ->
                runCatching { logStatsLine(report) }
            }
        }
    }

    private fun logStatsLine(report: RTCStatsReport) {
        val byId = report.statsMap
        val all = byId.values
        // Selected candidate-pair: state "succeeded" or nominated.
        val pair = all.firstOrNull { st ->
            st.type == "candidate-pair" &&
                (st.members["state"] == "succeeded" || st.members["nominated"] == true)
        }
        val pairText = if (pair == null) "pair=none" else {
            val localType = (pair.members["localCandidateId"] as? String)
                ?.let { byId[it]?.members?.get("candidateType") }
            val remoteType = (pair.members["remoteCandidateId"] as? String)
                ?.let { byId[it]?.members?.get("candidateType") }
            "pair=local:$localType/remote:$remoteType " +
                "availableOutgoingBitrate=${pair.members["availableOutgoingBitrate"]}"
        }
        fun isVideo(st: org.webrtc.RTCStats): Boolean =
            st.members["kind"] == "video" || st.members["mediaType"] == "video"
        val out = all.firstOrNull { it.type == "outbound-rtp" && isVideo(it) }
        val outText = if (out == null) "out=none" else {
            "out=${out.members["frameWidth"]}x${out.members["frameHeight"]}" +
                "@${out.members["framesPerSecond"]}fps " +
                "qualityLimitationReason=${out.members["qualityLimitationReason"]} " +
                "encoderImplementation=${out.members["encoderImplementation"]}"
        }
        val inbound = all.firstOrNull { it.type == "inbound-rtp" && isVideo(it) }
        val inText = if (inbound == null) "in=none" else {
            "in=${inbound.members["frameWidth"]}x${inbound.members["frameHeight"]}" +
                "@${inbound.members["framesPerSecond"]}fps " +
                "packetsLost=${inbound.members["packetsLost"]}"
        }
        Log.i("TikuCall", "stats $pairText $outText $inText")
    }

    private fun createCapturer(context: Context): CameraVideoCapturer? {
        val enumerator = if (Camera2Enumerator.isSupported(context)) Camera2Enumerator(context)
            else Camera1Enumerator(false)
        val names = enumerator.deviceNames
        val front = names.firstOrNull { enumerator.isFrontFacing(it) } ?: names.firstOrNull()
        return front?.let { enumerator.createCapturer(it, null) }
    }

    private fun sdpObserver(
        onCreated: (SessionDescription) -> Unit,
        onDone: () -> Unit,
        onError: (String) -> Unit,
    ) = object : SdpObserver {
        override fun onCreateSuccess(s: SessionDescription) = onCreated(s)
        override fun onSetSuccess() = onDone()
        override fun onCreateFailure(e: String) = onError(e)
        override fun onSetFailure(e: String) = onError(e)
    }

    suspend fun createOffer(): SessionDescription = suspendCancellableCoroutine { cont ->
        val conn = pc ?: return@suspendCancellableCoroutine cont.resumeWithException(IllegalStateException("No peer connection"))
        conn.createOffer(sdpObserver(
            onCreated = { offer ->
                conn.setLocalDescription(sdpObserver(
                    onCreated = {},
                    onDone = {
                        // ROUND 61: re-apply the video quality profile
                        // now that the local description is set — some
                        // stacks only honour sender parameters from
                        // this point on; re-applying is idempotent.
                        configureVideoSender()
                        if (cont.isActive) cont.resume(offer)
                    },
                    onError = { e -> if (cont.isActive) cont.resumeWithException(RuntimeException(e)) },
                ), offer)
            },
            onDone = {},
            onError = { e -> if (cont.isActive) cont.resumeWithException(RuntimeException(e)) },
        ), MediaConstraints())
    }

    /** Callee side: set the caller's offer, create + set the answer, return it. */
    suspend fun acceptOffer(offer: SessionDescription): SessionDescription = suspendCancellableCoroutine { cont ->
        val conn = pc ?: return@suspendCancellableCoroutine cont.resumeWithException(IllegalStateException("No peer connection"))
        conn.setRemoteDescription(sdpObserver(
            onCreated = {},
            onDone = {
                markRemoteDescReady()
                conn.createAnswer(sdpObserver(
                    onCreated = { answer ->
                        conn.setLocalDescription(sdpObserver(
                            onCreated = {},
                            onDone = {
                                // ROUND 61: same post-description
                                // re-application as the caller side.
                                configureVideoSender()
                                if (cont.isActive) cont.resume(answer)
                            },
                            onError = { e -> if (cont.isActive) cont.resumeWithException(RuntimeException(e)) },
                        ), answer)
                    },
                    onDone = {},
                    onError = { e -> if (cont.isActive) cont.resumeWithException(RuntimeException(e)) },
                ), MediaConstraints())
            },
            onError = { e -> if (cont.isActive) cont.resumeWithException(RuntimeException(e)) },
        ), offer)
    }

    suspend fun setRemoteAnswer(answer: SessionDescription) = suspendCancellableCoroutine<Unit> { cont ->
        val conn = pc
        if (conn == null) { if (cont.isActive) cont.resume(Unit); return@suspendCancellableCoroutine }
        conn.setRemoteDescription(sdpObserver(
            onCreated = {},
            onDone = {
                markRemoteDescReady()
                // ROUND 72 (F3): the remote answer is in — the first
                // moment on the caller side where the encoder provably
                // exists. Re-apply the sender profile (idempotent) and
                // read it back, per configureVideoSender's contract.
                configureVideoSender()
                if (cont.isActive) cont.resume(Unit)
            },
            onError = { if (cont.isActive) cont.resume(Unit) }, // best-effort: ICE state drives failure anyway
        ), answer)
    }

    fun addRemoteCandidate(c: IceCandidate) {
        // ROUND 7: queue until the remote description is actually set —
        // applying a candidate earlier silently fails inside WebRTC and the
        // call then never connects even though signaling looked perfect.
        val applyNow = synchronized(candLock) {
            if (remoteDescReady) true else { queuedRemoteCands += c; false }
        }
        if (applyNow) runCatching { pc?.addIceCandidate(c) }
    }
    fun setMicEnabled(on: Boolean) { runCatching { audioTrack?.setEnabled(on) } }

    /** ROUND 95: lazy capturer start/stop, paired with the camera
     *  toggle. Idempotent; a session with no capturer (audio call)
     *  is a no-op both ways. */
    private fun startCapturing() {
        val capturer = videoCapturer ?: return
        if (capturing || disposed) return
        capturing = true
        runCatching {
            capturer.startCapture(CAMERA_CAPTURE_WIDTH, CAMERA_CAPTURE_HEIGHT, CAMERA_CAPTURE_FPS)
        }
    }

    private fun stopCapturing() {
        if (!capturing) return
        capturing = false
        runCatching { videoCapturer?.stopCapture() }
    }

    fun setCameraEnabled(on: Boolean) {
        cameraPref = on
        // ROUND 95: camera-on starts the capturer (first time, or
        // again after an off); camera-off stops it outright instead
        // of merely disabling the track while the camera keeps
        // running unseen.
        if (on) startCapturing() else stopCapturing()
        runCatching { videoTrack?.setEnabled(on) }
    }
    fun switchCamera() {
        runCatching { videoCapturer?.switchCamera(null) }
    }

    fun setSpeaker(on: Boolean) {
        @Suppress("DEPRECATION")
        runCatching { audioManager.isSpeakerphoneOn = on }
    }
    /** Local preview renderer hookup (Compose AndroidView calls these).
     *  ROUND 95: each bind records the track it bound to; unbind (and
     *  dispose) removes the sink from that recorded track. */
    fun bindLocalView(v: SurfaceViewRenderer) {
        if (localSinks.containsKey(v) && localSinks[v] === videoTrack) return
        localSinks.remove(v)?.let { old -> runCatching { old.removeSink(v) } }
        localSinks[v] = videoTrack
        runCatching { videoTrack?.addSink(v) }
    }
    fun unbindLocalView(v: SurfaceViewRenderer) {
        val bound = if (localSinks.containsKey(v)) localSinks.remove(v) else videoTrack
        runCatching { bound?.removeSink(v) }
    }
    fun bindRemoteView(v: SurfaceViewRenderer) {
        if (remoteSinks.containsKey(v) && remoteSinks[v] === remoteVideoTrack) return
        remoteSinks.remove(v)?.let { old -> runCatching { old.removeSink(v) } }
        remoteSinks[v] = remoteVideoTrack
        runCatching { remoteVideoTrack?.addSink(v) }
    }
    fun unbindRemoteView(v: SurfaceViewRenderer) {
        val bound = if (remoteSinks.containsKey(v)) remoteSinks.remove(v) else remoteVideoTrack
        runCatching { bound?.removeSink(v) }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        // ROUND 95: no callback may act after dispose — a stale
        // session's ICE/failed/remote-video events must never reach
        // the controller (they would act on whatever call is live).
        events = null
        // ROUND 72 (F4): the stats loop dies with the session.
        runCatching { statsJob?.cancel(); statsJob = null }
        runCatching { statsScope.cancel() }
        stopCapturing()
        runCatching { videoCapturer?.dispose() }
        runCatching { captureHelper?.dispose() }
        // ROUND 95: detach sinks from the tracks they were bound to,
        // close the peer connection, THEN dispose the local tracks
        // (they leaked before — only the sources were disposed),
        // and only then the sources feeding them.
        localSinks.forEach { (v, t) -> runCatching { t?.removeSink(v) } }
        remoteSinks.forEach { (v, t) -> runCatching { t?.removeSink(v) } }
        localSinks.clear(); remoteSinks.clear()
        runCatching { pc?.close() }
        runCatching { pc?.dispose() }
        runCatching { audioTrack?.dispose() }
        runCatching { videoTrack?.dispose() }
        runCatching { videoSource?.dispose() }
        runCatching { audioSource?.dispose() }
        runCatching {
            audioManager.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        }
    }
}

// ======================= Call controller (single active call) =======================
sealed interface CallUiState {
    data object Idle : CallUiState
    data class Outgoing(
        val threadId: String, val callId: String, val video: Boolean,
        val person: Person, val atMs: Long,
    ) : CallUiState
    data class Incoming(
        val threadId: String, val callId: String, val video: Boolean,
        val person: Person, val atMs: Long,
    ) : CallUiState
    data class Connected(
        val threadId: String, val callId: String, val video: Boolean,
        val person: Person, val atMs: Long,
        val muted: Boolean = false, val speakerOn: Boolean = true, val cameraOn: Boolean = true,
        /** bumped when the remote video track arrives (forces the UI to rebind sinks) */
        val tick: Int = 0,
    ) : CallUiState
    /** Round 3: a failed call is a VISIBLE state ("Call failed — <reason>"),
     *  shown before the signaling trace is deleted — never a silent hangup. */
    data class Failed(
        val threadId: String, val callId: String, val video: Boolean,
        val person: Person, val reason: String,
    ) : CallUiState
}

object CallController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + TikuEngineHandler)
    val state = MutableStateFlow<CallUiState>(CallUiState.Idle)

    private var session: RtcSession? = null
        set(value) { field = value; sessionState.value = value }
    /** Observable session handle so the call screen rebinds its renderers when
     *  the (async-created) WebRTC session lands. */
    val sessionState = MutableStateFlow<RtcSession?>(null)

    /** ROUND 8 — IG-style floating call window (PiP). True while a live call
     *  (Outgoing/Connected) is shrunk to the draggable mini window over the
     *  chat UI. Purely a UI state: the call itself keeps running untouched.
     *  Minimizing NEVER ends the call, records nothing and deletes nothing;
     *  hanging up from the mini window goes through the same hangup() path
     *  (event recorded, signaling deleted). Session lock still ends the call
     *  (endSilently), exactly as before. */
    val pipMinimized = MutableStateFlow(false)

    /** ROUND 47 — true while the PEER's camera is off (learned from
     *  their camera field on the call doc, see CallSignal.setCameraOn).
     *  The call UI and the floating window read it to swap the peer's
     *  (otherwise merely frozen) video surface for the avatar tile. */
    val remoteCameraOff = MutableStateFlow(false)

    /** My signaling role in the live call ("caller" | "callee"),
     *  captured where the session events are wired. Camera on/off
     *  writes pick their doc field by it. */
    private var myRole: String = ""

    fun minimizeCall() {
        val st = state.value
        if (st is CallUiState.Connected || st is CallUiState.Outgoing) pipMinimized.value = true
    }

    /** Tap on the floating window: back to the full call screen. */
    fun restoreCall() {
        val st = state.value
        val (tid, video) = when (st) {
            is CallUiState.Connected -> st.threadId to st.video
            is CallUiState.Outgoing -> st.threadId to st.video
            else -> return
        }
        pipMinimized.value = false
        AppState.go(Screen.Call(tid, video))
    }
    private var callDocReg: ListenerRegistration? = null
    private var ringJob: Job? = null
    /** ROUND 95: the callId whose accept() is in flight — set
     *  synchronously before the accept coroutine launches, so a
     *  double-tap (or any re-entry) can never start a second
     *  accept for the same call and leak the first session. */
    private var acceptingCallId: String? = null

    /** ROUND 95: is [callId] still the live (ringing/connected)
     *  call? Every async continuation and stale callback re-checks
     *  this after each await: hangup / lock / ring-timeout during
     *  setup must never resurrect an invisible live call, and a
     *  disposed session's callbacks must never act on the NEXT
     *  call. Failed/Idle are not active. */
    private fun isActiveCall(callId: String): Boolean = when (val st = state.value) {
        is CallUiState.Outgoing -> st.callId == callId
        is CallUiState.Incoming -> st.callId == callId
        is CallUiState.Connected -> st.callId == callId
        else -> false
    }
    private var answerApplied = false
    private var processedCallerCands = 0
    private var processedCalleeCands = 0
    val realMode get() = !Config.PREVIEW_UI_ONLY

    // ---- round 4: call-event bookkeeping ----
    /** Uid of whoever placed the current call (mine on outgoing, the peer's
     *  on incoming) — stored in the encrypted chat event so each side renders
     *  perspective-correct copy. */
    private var curCallerUid: String = ""
    /** The callId whose chat event has already been written by THIS client
     *  (both sides write the same deterministic doc; this just avoids
     *  redundant local rewrites across multiple resolution paths). */
    private var eventRecordedCallId: String? = null
    /** ROUND 7 — the offer SDP captured from the ringing snapshot itself.
     *  The watcher doc ALREADY carries the offer; caching it here means
     *  accept() never depends on re-reading a doc that later signaling
     *  updates (ICE arrayUnion writes) can disturb. Cleared on teardown. */
    private var pendingOffer: SessionDescription? = null
    private var pendingOfferCallId: String? = null

    /** ROUND 7 — ICE egress gate (caller side). The caller's PeerConnection
     *  starts gathering the instant its local description is set — inside
     *  createOffer(), BEFORE CallSignal.createCall() has written the call
     *  doc. pushCandidate() update()s that doc; an update on a doc that does
     *  not exist yet fails (NOT_FOUND) and was swallowed by runCatching —
     *  the caller's earliest candidates (often the host/srflx pair that
     *  would have connected) vanished silently. While the gate is closed,
     *  outgoing candidates buffer as deferred pushes and flush the moment
     *  the doc exists. The callee's doc provably exists (its watcher saw
     *  it), so accept() opens the gate immediately. */
    private var iceGateOpen = false
    private val iceBuffer = mutableListOf<suspend () -> Unit>()

    private fun openIceGate() {
        iceGateOpen = true
        val pending = iceBuffer.toList(); iceBuffer.clear()
        pending.forEach { push -> scope.launch { push() } }
    }

    /** The callId of the currently active/ringing call, if any — used by the
     *  incoming-call watcher to recognise re-fires for the SAME call and
     *  leave that call's signaling doc completely alone. */
    fun activeCallId(): String? = ids(state.value)?.second

    /**
     * Record the call's outcome as an encrypted event inside the chat
     * (round 4, item 3). Must be called while the call state is still
     * readable (before finish/teardown resets it). Duration derives from
     * the Connected state's connect timestamp. Preview mode appends the
     * same pill locally so the UI path is identical.
     */
    private fun recordOutcome(outcome: String) {
        val st = state.value
        val (threadId, callId) = ids(st) ?: return
        if (eventRecordedCallId == callId) return
        eventRecordedCallId = callId
        val video = when (st) {
            is CallUiState.Outgoing -> st.video
            is CallUiState.Incoming -> st.video
            is CallUiState.Connected -> st.video
            is CallUiState.Failed -> st.video
            CallUiState.Idle -> false
        }
        val durSec = if (st is CallUiState.Connected)
            ((System.currentTimeMillis() - st.atMs) / 1000).toInt().coerceAtLeast(0) else 0
        val caller = curCallerUid
        scope.launch {
            if (realMode) FirebaseEngine.recordCallEvent(threadId, callId, caller, video, outcome, durSec)
            else PreviewRepo.appendCallEvent(threadId, caller, video, outcome, durSec)
        }
    }

    private fun ids(st: CallUiState): Pair<String, String>? = when (st) {
        is CallUiState.Outgoing -> st.threadId to st.callId
        is CallUiState.Incoming -> st.threadId to st.callId
        is CallUiState.Connected -> st.threadId to st.callId
        is CallUiState.Failed -> st.threadId to st.callId
        CallUiState.Idle -> null
    }

    /** Reset for preview/test hygiene. */
    fun endSilently() {
        val st = state.value
        // round 4: locking mid-call still leaves the chat event (written
        // BEFORE FirebaseEngine.lock zeroizes the keys — it calls us first)
        if (st is CallUiState.Connected) recordOutcome("ended")
        val cur = ids(st)
        ringJob?.cancel(); ringJob = null
        callDocReg?.remove(); callDocReg = null
        session?.dispose(); session = null
        clearTransientCallState()
        runCatching { CallFeedbackManager.stopAll() }
        state.value = CallUiState.Idle
        pipMinimized.value = false
        answerApplied = false; processedCallerCands = 0; processedCalleeCands = 0
        curCallerUid = ""; eventRecordedCallId = null
        pendingOffer = null; pendingOfferCallId = null
        iceGateOpen = false; iceBuffer.clear()
        if (realMode && cur != null) {
            scope.launch { CallSignal.deleteCallTree(cur.first, cur.second) }
        }
    }

    // ---------- outgoing ----------
    fun startCall(ctx: Context, threadId: String, video: Boolean) {
        if (state.value !is CallUiState.Idle) return
        val person = AppState.thread(threadId)?.person ?: run {
            AppState.toast("Chat unavailable"); return
        }
        if (!realMode) { startFakeCall(threadId, video, person); return }
        val settings = SettingsStore.state.value
        val callId = UUID.randomUUID().toString()
        // guarded: in the Robolectric screenshot process FirebaseApp is not
        // initialized and a bare FirebaseEngine.uid would throw synchronously
        curCallerUid = runCatching { FirebaseEngine.uid }.getOrDefault("")
        eventRecordedCallId = null
        iceGateOpen = false; iceBuffer.clear()
        pipMinimized.value = false
        state.value = CallUiState.Outgoing(threadId, callId, video, person, System.currentTimeMillis())
        armRingTimeout(threadId, callId)
        scope.launch {
            // ROUND 95: hangup / lock / ring-timeout can land while
            // any await below is in flight. After EVERY await the
            // call must still be the live Outgoing one; otherwise
            // abort, dispose the half-built session and delete the
            // signaling doc — never resurrect an invisible live call
            // (doc created, peer rung, media running, UI gone).
            var s: RtcSession? = null
            fun stillOutgoing(): Boolean =
                (state.value as? CallUiState.Outgoing)?.callId == callId
            suspend fun abortStale() {
                if (session === s) session = null
                s?.dispose()
                CallSignal.deleteCallTree(threadId, callId)
            }
            try {
                val peer = AppState.thread(threadId)?.person ?: person
                // signaling lives UNDER the chat doc (rules gate it on the
                // parent's members) — the doc must exist first, AWAITED. In
                // round 2 this create raced the thread bootstrap and the rules
                // refusal was invisible (generic toast, instant teardown).
                FirebaseEngine.ensureChatDoc(threadId, peer.uid)
                if (!stillOutgoing()) { abortStale(); return@launch }
                val built = RtcSession(ctx, hasVideo = video,
                    cameraOn = settings.cameraDefaultOn, speakerOn = settings.speakerDefaultOn)
                s = built
                if (!stillOutgoing()) { abortStale(); return@launch }
                wireEvents(built, threadId, callId, role = "caller")
                session = built
                val offer = built.createOffer()
                if (!stillOutgoing()) { abortStale(); return@launch }
                CallSignal.createCall(threadId, callId, if (video) "video" else "audio",
                    FirebaseEngine.uid, peer.uid, offer)
                if (!stillOutgoing()) { abortStale(); return@launch }
                // ROUND 58: the call doc exists NOW — fire the peer's
                // FCM call push (best-effort, background, failures
                // swallowed; this is what replaced the deleted alert
                // service's closed-app ringing).
                PushSender.notifyCall(threadId, peer.uid, callId, video)
                // the call doc exists NOW — release any ICE candidates that
                // gathered while the offer was being created (see ice gate)
                openIceGate()
                attachDocListener(threadId, callId, role = "caller")
            } catch (e: Exception) {
                Log.e("TikuCall", "startCall failed for chat $threadId", e)
                // ROUND 95: a failure for a call that is already gone
                // (hung up / locked mid-setup) just cleans up its own
                // session + doc; failCall would early-return on Idle
                // and leak the session, or worse, fail the NEXT call.
                if (stillOutgoing()) failCall(threadId, FirebaseEngine.sendFailureReason(e), callId)
                else abortStale()
            }
        }
    }

    private fun startFakeCall(threadId: String, video: Boolean, person: Person) {
        val callId = "preview-call"
        curCallerUid = "me"
        eventRecordedCallId = null
        pipMinimized.value = false
        state.value = CallUiState.Outgoing(threadId, callId, video, person, System.currentTimeMillis())
        scope.launch {
            delay(1400)
            val st = state.value
            if (st is CallUiState.Outgoing && st.callId == callId) {
                state.value = CallUiState.Connected(
                    threadId, callId, video, person, System.currentTimeMillis(),
                    speakerOn = video, cameraOn = true,
                )
            }
        }
    }

    // ---------- incoming ----------
    fun onIncoming(chatId: String, callId: String, kind: String, person: Person, offerEnc: String? = null) {
        if (state.value !is CallUiState.Idle) return
        val video = kind == "video"
        curCallerUid = person.uid
        eventRecordedCallId = null
        // ROUND 7: cache the offer straight from the ringing snapshot — the
        // single most reliable copy (server-confirmed, already in hand).
        pendingOffer = offerEnc?.let { runCatching { decodeSdp(it) }.getOrNull() }
        pendingOfferCallId = if (pendingOffer != null) callId else null
        pipMinimized.value = false
        state.value = CallUiState.Incoming(chatId, callId, video, person, System.currentTimeMillis())
        armRingTimeout(chatId, callId)
        AppState.go(Screen.Call(chatId, video))
    }

    fun accept(ctx: Context) {
        val st = state.value as? CallUiState.Incoming ?: return
        if (!realMode) {
            state.value = CallUiState.Connected(st.threadId, st.callId, st.video, st.person,
                System.currentTimeMillis(), speakerOn = st.video, cameraOn = true)
            ringJob?.cancel(); ringJob = null
            return
        }
        // ROUND 95: single-flight, claimed SYNCHRONOUSLY before the
        // coroutine launches — a double-tap used to start two
        // accepts, and the first session leaked (overwritten in
        // `session`, never disposed, camera/mic live).
        if (acceptingCallId == st.callId) return
        acceptingCallId = st.callId
        val settings = SettingsStore.state.value
        scope.launch {
            var s: RtcSession? = null
            fun stillIncoming(): Boolean =
                (state.value as? CallUiState.Incoming)?.callId == st.callId
            suspend fun abortStale() {
                if (session === s) session = null
                s?.dispose()
                CallSignal.deleteCallTree(st.threadId, st.callId)
            }
            try {
                // ROUND 7: prefer the offer cached from the ringing snapshot.
                // Fallback: re-read with bounded retries instead of failing
                // on the first null — a one-shot get() raced the caller's
                // ICE-candidate writes and produced "Offer missing" on
                // receive even though the call was perfectly valid. The wait
                // also stops the moment this call resolves any other way.
                var offer = pendingOffer?.takeIf { pendingOfferCallId == st.callId }
                var attempt = 0
                while (offer == null && attempt < 15) {
                    val now = state.value
                    if (now !is CallUiState.Incoming || now.callId != st.callId) return@launch
                    offer = CallSignal.readOffer(st.threadId, st.callId)
                    if (offer == null) { attempt++; delay(400) }
                }
                val offerSdp = offer
                // ROUND 95: reject / timeout / lock during the last
                // readOffer await already resolved this call — the
                // no-answer path below (recordOutcome + finish) must
                // not run against whatever state replaced it.
                if (!stillIncoming()) return@launch
                if (offerSdp == null) {
                    // ROUND 7 (b)+(d): the offer never materialised. With the
                    // atomic createCall, a ringing doc either carries its
                    // offer or is gone entirely (the caller vanished
                    // mid-ring) — that is a NO-ANSWER, not a failure: record
                    // it as one and leave quietly. The user must never see a
                    // fake "Call failed — Offer missing" again.
                    recordOutcome("noanswer")
                    CallSignal.markEnded(st.threadId, st.callId)
                    finish(st.threadId, deleteDocs = true, quiet = true)
                } else {
                    // the callee's call doc provably exists (the watcher saw
                    // it ringing) — ICE egress needs no gate on this side.
                    iceGateOpen = true; iceBuffer.clear()
                    val built = RtcSession(ctx, hasVideo = st.video,
                        cameraOn = settings.cameraDefaultOn, speakerOn = settings.speakerDefaultOn)
                    s = built
                    // ROUND 95: re-check after every await (and after
                    // building the session) — reject/timeout mid-accept
                    // must not resurrect a Connected call nobody sees.
                    if (!stillIncoming()) { abortStale(); return@launch }
                    wireEvents(built, st.threadId, st.callId, role = "callee")
                    session = built
                    val answer = built.acceptOffer(offerSdp)
                    if (!stillIncoming()) { abortStale(); return@launch }
                    CallSignal.acceptCall(st.threadId, st.callId, answer)
                    if (!stillIncoming()) { abortStale(); return@launch }
                    attachDocListener(st.threadId, st.callId, role = "callee")
                    state.value = CallUiState.Connected(st.threadId, st.callId, st.video, st.person,
                        System.currentTimeMillis(), speakerOn = settings.speakerDefaultOn,
                        cameraOn = settings.cameraDefaultOn)
                    ringJob?.cancel(); ringJob = null
                    (state.value as? CallUiState.Connected)?.let { publishInitialCameraOff(it) }
                }
            } catch (e: Exception) {
                Log.e("TikuCall", "accept failed for call ${st.callId}", e)
                // ROUND 95: dispose the just-created session
                // REGARDLESS of state — failCall early-returns on
                // Idle (reject/timeout already tore down) and used
                // to leak it. Only a still-ringing call fails visibly.
                if (session === s) session = null
                s?.dispose()
                if (stillIncoming()) {
                    failCall(st.threadId, FirebaseEngine.sendFailureReason(e), st.callId)
                } else {
                    CallSignal.deleteCallTree(st.threadId, st.callId)
                }
            } finally {
                if (acceptingCallId == st.callId) acceptingCallId = null
            }
        }
    }

    fun reject() {
        val st = state.value as? CallUiState.Incoming ?: return
        // round 4: the decline is a chat event both sides can see (the caller
        // records the same event when its doc listener sees the end mark)
        recordOutcome("declined")
        scope.launch { CallSignal.markEnded(st.threadId, st.callId) }
        finish(st.threadId, deleteDocs = true, quiet = true)
    }

    /** Local user hangs up (from any state). */
    fun hangup() {
        val st = state.value
        val cur = ids(st) ?: return
        // round 4: connected → "ended" (+duration); still ringing out →
        // "noanswer" (the callee renders it as a missed call)
        when (st) {
            is CallUiState.Connected -> recordOutcome("ended")
            is CallUiState.Outgoing -> recordOutcome("noanswer")
            is CallUiState.Incoming -> recordOutcome("declined")
            else -> {}
        }
        scope.launch { CallSignal.markEnded(cur.first, cur.second) }
        finish(cur.first, deleteDocs = true, quiet = false)
    }

    // ---------- shared session plumbing ----------
    private fun wireEvents(s: RtcSession, threadId: String, callId: String, role: String) {
        myRole = role
        s.events = object : RtcSession.Events {
            // ROUND 95: every callback captures THIS call's id and
            // no-ops unless it is still the live call — a stale
            // session's callbacks (in flight across dispose, or from
            // a superseded attempt) must never push candidates for,
            // fail, or tick-bump whatever call replaced it.
            override fun onIceCandidate(c: IceCandidate) {
                if (!isActiveCall(callId)) return
                val push: suspend () -> Unit = { CallSignal.pushCandidate(threadId, callId, role, c) }
                scope.launch {
                    if (!isActiveCall(callId)) return@launch
                    if (iceGateOpen) push() else iceBuffer += push
                }
            }
            override fun onMediaConnected() {
                // media is flowing — if we are still "Outgoing" (caller side),
                // signaling marks connected; nothing extra needed here.
            }
            override fun onFailed() {
                scope.launch {
                    if (!isActiveCall(callId)) return@launch
                    Log.e("TikuCall", "ICE connection failed for call $callId")
                    failCall(threadId, "the connection failed", callId)
                }
            }
            override fun onRemoteVideo() {
                // tick bump forces CallScreen recomposition so it rebinds the remote sink
                val st = state.value
                if (st is CallUiState.Connected && st.callId == callId) {
                    state.value = st.copy(tick = st.tick + 1)
                }
            }
        }
    }

    private fun attachDocListener(threadId: String, callId: String, role: String) {
        callDocReg?.remove()
        callDocReg = CallSignal.listen(threadId, callId) { data ->
            val st = state.value
            val mine = ids(st)?.second == callId
            if (!mine) return@listen
            if (data == null || data["state"] == "ended") {
                // remote side ended / deleted the record. Round 4 — record
                // the chat event from MY perspective before teardown:
                // connected → the call ended; I was ringing out and the doc
                // ended → the callee declined; I was being rung and the doc
                // vanished → missed (caller cancelled / timed out / busy).
                when (st) {
                    is CallUiState.Connected -> recordOutcome("ended")
                    is CallUiState.Outgoing -> recordOutcome("declined")
                    is CallUiState.Incoming -> recordOutcome("noanswer")
                    else -> {}
                }
                if (st !is CallUiState.Idle) finish(threadId, deleteDocs = true, quiet = false, remoteEnded = true)
                return@listen
            }
            // ROUND 47: the peer's camera on/off (their role's field;
            // absent = on). No tick bump: the surfaces collect
            // remoteCameraOff directly and re-derive from it.
            val peerCameraOff = (data[if (role == "caller") "cameraCallee" else "cameraCaller"] as? Boolean) == false &&
                data.containsKey(if (role == "caller") "cameraCallee" else "cameraCaller")
            if (peerCameraOff != remoteCameraOff.value) remoteCameraOff.value = peerCameraOff
            // ROUND 95: capture THIS call's session and re-check the
            // call is still live inside the launch — a snapshot
            // queued across teardown must not apply its answer /
            // candidates to the NEXT call's session.
            val sess = session
            scope.launch {
                if (!isActiveCall(callId)) return@launch
                runCatching {
                    if (role == "caller") {
                        val ans = data["answer"] as? String
                        if (ans != null && !answerApplied) {
                            answerApplied = true
                            sess?.setRemoteAnswer(decodeSdp(ans))
                            val cur = state.value
                            if (cur is CallUiState.Outgoing && cur.callId == callId) {
                                state.value = CallUiState.Connected(
                                    cur.threadId, cur.callId, cur.video, cur.person, System.currentTimeMillis(),
                                    speakerOn = SettingsStore.state.value.speakerDefaultOn,
                                    cameraOn = SettingsStore.state.value.cameraDefaultOn,
                                )
                                ringJob?.cancel(); ringJob = null
                                (state.value as? CallUiState.Connected)?.let { publishInitialCameraOff(it) }
                            }
                        }
                        @Suppress("UNCHECKED_CAST")
                        val cands = (data["calleeCands"] as? List<String>) ?: emptyList()
                        while (processedCalleeCands < cands.size) {
                            decodeCandidate(cands[processedCalleeCands])?.let { sess?.addRemoteCandidate(it) }
                            processedCalleeCands++
                        }
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        val cands = (data["callerCands"] as? List<String>) ?: emptyList()
                        while (processedCallerCands < cands.size) {
                            decodeCandidate(cands[processedCallerCands])?.let { sess?.addRemoteCandidate(it) }
                            processedCallerCands++
                        }
                    }
                }
            }
        }
    }

    private fun armRingTimeout(threadId: String, callId: String) {
        ringJob?.cancel()
        ringJob = scope.launch {
            delay(Config.CALL_RING_TIMEOUT_MS)
            val st = state.value
            val cur = ids(st)
            if (cur != null && cur.second == callId && st !is CallUiState.Connected) {
                // round 4: ring timeout is a resolved call attempt — the
                // caller records "noanswer"; a callee whose ring timed out
                // records the same event (rendered there as a missed call)
                recordOutcome("noanswer")
                CallSignal.markEnded(threadId, callId)
                AppState.toast("No answer")
                finish(threadId, deleteDocs = true, quiet = true)
            }
        }
    }

    /**
     * Failure path (round 3): surface a plain "Call failed — <reason>" state and
     * hold it on screen briefly; ONLY THEN tear down and delete the signaling
     * trace (finish). A call must never fail silently again.
     */
    private fun failCall(threadId: String, reason: String, forCallId: String? = null) {
        val st = state.value
        if (st is CallUiState.Failed) return
        // ROUND 95: a failure reported for a call that is no longer
        // live must not fail whatever call replaced it.
        if (forCallId != null && ids(st)?.second != forCallId) return
        ids(st) ?: return
        // round 4: a call that HAD connected still leaves its "ended" event
        // even when it dies by ICE failure; a call that never connected
        // leaves none here (the peer's own resolution path records theirs)
        if (st is CallUiState.Connected) recordOutcome("ended")
        val person = when (st) {
            is CallUiState.Outgoing -> st.person
            is CallUiState.Incoming -> st.person
            is CallUiState.Connected -> st.person
            else -> AppState.thread(threadId)?.person ?: return
        }
        val video = when (st) {
            is CallUiState.Outgoing -> st.video
            is CallUiState.Incoming -> st.video
            is CallUiState.Connected -> st.video
            else -> false
        }
        val callId = ids(st)?.second ?: ""
        ringJob?.cancel(); ringJob = null
        callDocReg?.remove(); callDocReg = null
        session?.dispose(); session = null
        answerApplied = false; processedCallerCands = 0; processedCalleeCands = 0
        pendingOffer = null; pendingOfferCallId = null
        iceGateOpen = false; iceBuffer.clear()
        clearTransientCallState()
        state.value = CallUiState.Failed(threadId, callId, video, person, reason)
        // ROUND 95: only navigate when the call screen is already
        // showing and the call is not minimized — a minimized
        // (PiP) call failing must not yank the user fullscreen out
        // of the chat, and pipMinimized must not outlive the call.
        val wasMinimized = pipMinimized.value
        pipMinimized.value = false
        if (!wasMinimized && AppState.screen is Screen.Call) {
            AppState.go(Screen.Call(threadId, video))
        }
        scope.launch {
            delay(2600)
            val now = state.value
            if (now is CallUiState.Failed && now.callId == callId) {
                finish(threadId, deleteDocs = true, quiet = true)
            }
        }
    }

    /** Common teardown: dispose media, delete the signaling doc (both sides do this —
     *  idempotent), reset state, and navigate back to the chat (or Home). */
    private fun finish(threadId: String, deleteDocs: Boolean, quiet: Boolean, remoteEnded: Boolean = false) {
        val st = state.value
        val callId = ids(st)?.second
        ringJob?.cancel(); ringJob = null
        callDocReg?.remove(); callDocReg = null
        session?.dispose(); session = null
        clearTransientCallState()
        runCatching { CallFeedbackManager.stopAll() }
        state.value = CallUiState.Idle
        pipMinimized.value = false
        answerApplied = false; processedCallerCands = 0; processedCalleeCands = 0
        curCallerUid = ""; eventRecordedCallId = null
        pendingOffer = null; pendingOfferCallId = null
        iceGateOpen = false; iceBuffer.clear()
        if (deleteDocs && realMode && callId != null) {
            scope.launch { CallSignal.deleteCallTree(threadId, callId) }
        }
        if (remoteEnded && !quiet) AppState.toast("Call ended")
        if (AppState.screen is Screen.Call) {
            if (AppState.thread(threadId) != null) AppState.go(Screen.Chat(threadId))
            else AppState.go(Screen.Home)
        }
    }

    // ---------- in-call controls ----------
    fun toggleMute() {
        val st = state.value as? CallUiState.Connected ?: return
        val next = !st.muted
        session?.setMicEnabled(!next)
        state.value = st.copy(muted = next)
    }

    fun toggleSpeaker() {
        val st = state.value as? CallUiState.Connected ?: return
        val next = !st.speakerOn
        session?.setSpeaker(next)
        state.value = st.copy(speakerOn = next)
    }

    fun toggleCamera() {
        val st = state.value as? CallUiState.Connected ?: return
        val next = !st.cameraOn
        session?.setCameraEnabled(next)
        state.value = st.copy(cameraOn = next)
        // ROUND 47: publish the toggle so the peer swaps its frozen
        // surface for the avatar (and back) — see setCameraOn.
        if (realMode && myRole.isNotEmpty()) {
            scope.launch { CallSignal.setCameraOn(st.threadId, st.callId, myRole, next) }
        }
    }

    /** ROUND 47: when a call connects with the camera already off
     *  (the camera-default setting), the absent doc field would read
     *  as "on" on the peer's side — publish the off state once, at
     *  Connected entry, from both roles' connect paths. */
    private fun publishInitialCameraOff(st: CallUiState.Connected) {
        if (!realMode || st.cameraOn || myRole.isEmpty()) return
        scope.launch { CallSignal.setCameraOn(st.threadId, st.callId, myRole, false) }
    }

    fun switchCamera() { session?.switchCamera() }

    /** Call teardown bookkeeping: the peer-camera flag dies with
     *  the call (the doc itself is deleted) and the signaling role
     *  is dropped. ROUND 69: there is no share service or share
     *  state left to clear at teardown. */
    private fun clearTransientCallState() {
        remoteCameraOff.value = false
        myRole = ""
    }

    /** Access for the call screen's renderers. */
    fun currentSession(): RtcSession? = session
}
