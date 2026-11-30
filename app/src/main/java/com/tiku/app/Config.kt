package com.tiku.app

object Config {
    /**
     * false = REAL mode (this shipped build): Firebase Auth + Firestore
     * with the E2EE engine live (Firebase Storage is NOT used — media lives as
     * Firestore chunks). Real mode starts EMPTY — new users see the
     * design's "Search a username to start a chat" empty state.
     * true = preview/demo mode: every screen runs against an in-memory store
     * seeded with the prototype's sample data (UI testing only). Demo data is
     * NEVER presented as real/live outside preview mode.
     */
    const val PREVIEW_UI_ONLY = false

    /**
     * Firebase Console > Authentication > Sign-in method > Google > Web SDK
     * configuration > Web client ID (oauth_client type 3 inside the owner's final
     * google-services.json, project tiku-chat).
     */
    const val WEB_CLIENT_ID = "258621285053-dm6i7dck4iosn7mhh0hk0frfjn6tmdgj.apps.googleusercontent.com"

    /**
     * ROUND 9 — THE OWNER ACCOUNT. The signed-in Firebase Auth account whose
     * email equals this constant is the app's owner: only for that account do
     * the Owner-section extras exist (opt-in notifications on his phone, an
     * optional Tik password lock). Identity is the EMAIL — never a uid (uids
     * change whenever an account is recreated; the email is stable). Every
     * other account gets build-35 behaviour exactly: mandatory gate, zero
     * notifications, all zero-trace laws. The single check lives in
     * [OwnerState]; nothing else may compare against this constant.
     */
    const val OWNER_EMAIL = "taiwanserverforff123@gmail.com"

    /**
     * ROUND 91 — the owner account's Firebase Auth uid, the pair of
     * [OWNER_EMAIL]. Used ONLY by the push-recipient gate
     * ([PushGate]): push payloads and chat membership are expressed
     * in uids, so the gate compares uids. Signed-in identity remains
     * the EMAIL via [OwnerState] — this constant never identifies
     * the signed-in user, only the one allowed push receiver.
     *
     * ROUND 92 — the value R91 shipped here was a STALE uid (an
     * earlier, long-deleted registration of the owner's), so the
     * gate matched nobody real and the owner's own pushes were all
     * blocked — his token registration was healthy the whole time.
     * This value is verified against Firebase Auth itself (account
     * lookup by [OWNER_EMAIL]) and against usernames/abu_saalim,
     * which agree: this is the owner account's live uid.
     */
    const val OWNER_UID = "HuUsGhSYL8abzEgo4iscSrxz1oJ3"

    /**
     * ROUND 79 (WS-5): ATIKA's account — the owner's wife (identity
     * settled by the owner 2026-11-24: rejabulkorim008@gmail.com,
     * username slvyy_011). Matched by EMAIL for the AI wife
     * treatment ([OwnerState.isAtika] — the owner-info refusal never
     * applies to her questions about Abu Saalim; see GeminiClient's
     * fact block), and by USERNAME where a chat partner must be
     * recognised as her (the companion's @mention context). Like
     * [OWNER_EMAIL], identity is the email — never a uid.
     */
    const val ATIKA_EMAIL = "rejabulkorim008@gmail.com"
    const val ATIKA_USERNAME = "slvyy_011"

    /**
     * WebRTC ICE servers (real P2P calls). STUN for NAT discovery; Open Relay
     * Project free TURN as fallback. Swappable without code changes elsewhere.
     */
    val ICE_SERVERS = listOf(
        IceServerCfg(listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")),
        IceServerCfg(
            listOf(
                "turn:openrelay.metered.ca:80",
                "turn:openrelay.metered.ca:443",
                "turns:openrelay.metered.ca:443?transport=tcp",
            ),
            username = "openrelayproject",
            credential = "openrelayproject",
        ),
    )

    /** Ringing timeout: unanswered calls delete themselves after this long. */
    const val CALL_RING_TIMEOUT_MS = 40_000L

    /**
     * ROUND 58 — the tiku-notify Worker's push endpoint (FCM switch).
     * After a message/call write lands in Firestore, the sender POSTs
     * here with its Firebase ID token; the Worker verifies it, checks
     * chat membership, and forwards a data-only FCM push to the peer's
     * stored token. The payload carries the message's existing
     * ciphertext only — the Worker never sees plaintext (see
     * PushSender / TikuFcmService in FcmNotify.kt).
     */
    const val NOTIFY_URL = "https://tiku-notify.tiku-notify-abu.workers.dev/notify"

    /**
     * ROUND 81 — the push endpoint's new PRIMARY host: a Vercel
     * serverless function riding the download-page deployment. It is
     * a behaviour clone of the Worker (same validation, same payload)
     * except it reads the receiver's token from the Realtime
     * Database mirror ([PUSH_TOKENS_RTDB_BASE] — a separate quota
     * pool from Firestore) and only falls back to ONE Firestore read
     * on a store miss; the Worker's per-push Firestore membership
     * read is dropped. [PushSender] POSTs here FIRST and falls back
     * to [NOTIFY_URL] (the Worker, untouched) on any failure — the
     * payload bytes are identical on both paths.
     */
    const val NOTIFY_URL_VERCEL = "https://tiku-study.vercel.app/api/notify"

    /**
     * ROUND 81 — Realtime Database base for the FCM-token mirror:
     * [FcmTokenSync] writes `pushTokens/{myUid}` (the plain token as
     * a JSON string) here via REST alongside the Firestore field, so
     * the Vercel notify function can find the token with ZERO
     * Firestore reads. Rules: each uid writes only its own node;
     * reads are server-side only (the function's service account).
     */
    const val PUSH_TOKENS_RTDB_BASE = "https://tiku-chat-default-rtdb.firebaseio.com"
}

/** One ICE server entry (STUN or TURN). */
data class IceServerCfg(
    val urls: List<String>,
    val username: String = "",
    val credential: String = "",
)
