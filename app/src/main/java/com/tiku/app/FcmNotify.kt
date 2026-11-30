package com.tiku.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * ROUND 58 — FCM PUSH (the TikuAlertService replacement).
 *
 * The old system (Rounds 29–52) kept a foreground service + watchdog
 * alive for the whole unlocked session just so Firestore listeners
 * could judge new messages in-process and post alerts locally. That
 * service, its standing shade banner, its battery-exemption flow and
 * the in-process delta judge (the old OwnerNotify, deleted with it)
 * are GONE. Push now rides Firebase Cloud Messaging through the
 * tiku-notify Worker (see Config.NOTIFY_URL):
 *
 *  - SEND: after a message/call write lands in Firestore, the sender
 *    fires a best-effort POST to the Worker ([PushSender]) carrying
 *    only the message's EXISTING ciphertext for text — the Worker
 *    verifies the sender's ID token, checks chat membership, reads
 *    the receiver's stored token and forwards a data-only FCM push.
 *  - RECEIVE: [TikuFcmService] gets the data payload, gates it
 *    (ROUND 63: signed-in + local identity + the user's own
 *    Notifications preference — [OwnerPrefs.notifyOn], DEFAULT ON
 *    for every user, owner included; off = show nothing. Round 62's
 *    frozen always-on switch is reversed),
 *    decrypts text ON-DEVICE with the same engine machinery the old
 *    service bootstrap used (loadLocalIdentity + the conversation
 *    key + Crypto.decrypt — see FirebaseEngine.decryptForNotify),
 *    and posts the notification itself ([PushAlerts]).
 *  - TOKEN: the device's FCM token is stored on the user's own doc
 *    as the additive `fcmToken` field ([FcmTokenSync]) — old builds
 *    ignore it; the message schema is untouched.
 *
 * E2EE invariant: nothing here ever sees or moves plaintext off the
 * device — the push payload carries the message's stored ct/iv only,
 * and neither plaintext nor ciphertext is ever logged.
 */

/**
 * The notification POSTING half — channel management + the message
 * and incoming-call notifications. The builders/channels below are
 * the ones the deleted OwnerNotify judge posted through (same channel
 * ids, same ids-per-chat scheme), MOVED here, not duplicated: the
 * FCM service is now their only caller.
 */
object PushAlerts {
    /** Intent extra (a message alert's chat id) on the notification
     *  tap: MainActivity reads it and opens that exact chat. */
    const val EXTRA_CHAT_THREAD = "tiku_chat_thread"

    /** Intent extra (a ringing call's chat id) on the call-alert tap:
     *  MainActivity reads it on delivery and re-runs the engine start,
     *  whose fresh call-watcher snapshot hands the still-ringing call
     *  to the in-app ringing flow. (Same extra string the deleted
     *  TikuAlertService carried — the tap contract is unchanged.) */
    const val EXTRA_CALL_THREAD = "tiku_call_thread"

    /** Message alerts: the Round-49 HIGH-importance channel (heads-up
     *  like WhatsApp/Instagram; a channel's importance is immutable,
     *  which is why the id carries the v2 suffix from that round). */
    private const val CHANNEL_ID = "tiku_reminders_v2"

    /** Incoming-call alerts: the Round-52 SILENT channel (popup only,
     *  no ringtone ever — the owner's explicit order). The pre-52
     *  channel carried the default sound and is deleted at ensure
     *  time below, exactly as the old code did. */
    private const val CALL_CHANNEL_ID = "tiku_call_alerts_v2"
    private const val LEGACY_CALL_CHANNEL_ID = "tiku_call_alerts"

    private const val PERM_PREF = "tiku_push"
    private const val KEY_PERM_ASKED = "perm_asked"
    private const val RC_POST_NOTIFICATIONS = 0x5801

    /** Chats / calls with an alert currently standing on the shade in
     *  THIS process — cleared when the app comes to the foreground
     *  (opening the app means he has seen them). In-memory on purpose,
     *  exactly like the old judge's standing set. */
    private val standingThreads = mutableSetOf<String>()
    private val standingRings = mutableMapOf<String, String>() // callId -> threadId

    private fun messageNotifId(threadId: String): Int = (threadId.hashCode() and 0x3FFF) + 0x4000
    private fun ringNotifId(callId: String): Int = (callId.hashCode() and 0x3FFF) + 0xC000

    private fun canPost(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** ROUND 68 (Worker E) — notification branding is the NEW ghost logo:
     *  the status-bar small icon MUST be monochrome (alpha-only), so it
     *  is the white ghost silhouette derived from the new mark
     *  (R.drawable.ic_stat_tiku); the large icon is the full new rose-tile
     *  logo (R.drawable.tiku_logo). The old orbit-T appears nowhere here —
     *  the previous builders used the generic system chat glyph. */
    private fun largeIcon(ctx: Context) =
        runCatching { BitmapFactory.decodeResource(ctx.resources, R.drawable.tiku_logo) }
            .getOrNull()

    /** ROUND 58: both alert channels are created at APP START
     *  (TikuApp.onCreate) instead of lazily at first post, so a push
     *  landing in a cold FCM-only process always finds them ready.
     *  Creating a channel the user can see in system settings is the
     *  only trace; nothing is posted here. */
    fun ensureChannels(ctx: Context) {
        runCatching {
            val nm = ctx.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            ensureMessageChannel(nm)
            ensureCallChannel(nm)
        }
    }

    private fun ensureMessageChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "Reminders", NotificationManager.IMPORTANCE_HIGH)
        ch.enableVibration(true)
        nm.createNotificationChannel(ch)
    }

    private fun ensureCallChannel(nm: NotificationManager) {
        // Pre-52 migration: the old channel carried the default
        // ringtone and channels are immutable — retire it so no stale
        // standing alert can ever sound through it again.
        runCatching { nm.deleteNotificationChannel(LEGACY_CALL_CHANNEL_ID) }
        if (nm.getNotificationChannel(CALL_CHANNEL_ID) != null) return
        val ch = NotificationChannel(CALL_CHANNEL_ID, "Reminders", NotificationManager.IMPORTANCE_HIGH)
        // NO sound — the call alert is a visual popup only.
        ch.setSound(null, null)
        ch.enableVibration(true)
        nm.createNotificationChannel(ch)
    }

    /** Post (or replace) the ONE live message alert for [threadId] —
     *  a burst replaces, never stacks (same per-chat id scheme the old
     *  judge used). Grouping choice: simple per-chat replace, no
     *  MessagingStyle accumulation — one alert per chat, latest
     *  message wins, exactly the old system's shade behaviour. */
    fun postMessage(ctx: Context, threadId: String, title: String, body: String) {
        runCatching {
            if (!canPost(ctx)) return // OS permission not granted (yet) — stay silent
            val c = ctx.applicationContext
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureMessageChannel(nm)
            val intent = Intent(c, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_CHAT_THREAD, threadId)
            }
            val pi = PendingIntent.getActivity(
                c, threadId.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = Notification.Builder(c, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_tiku)
                .setLargeIcon(largeIcon(c))
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setPriority(Notification.PRIORITY_HIGH)
                .setAutoCancel(true)
                // A re-post under the same id updates content silently —
                // it must never buzz or peek a second time.
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
            synchronized(standingThreads) { standingThreads += threadId }
            nm.notify(messageNotifId(threadId), notif)
        }
    }

    /** The incoming-call presentation the old alert pipeline posted
     *  (Round 29, silent since Round 52): a HIGH-importance call
     *  notification that self-dismisses at the ring timeout; tapping
     *  it brings the app forward carrying the ringing chat's id, and
     *  the in-app ringing flow takes over from there. */
    fun postRing(ctx: Context, threadId: String, callId: String, video: Boolean, callerName: String) {
        runCatching {
            if (!canPost(ctx)) return
            val c = ctx.applicationContext
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureCallChannel(nm)
            val intent = Intent(c, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_CALL_THREAD, threadId)
            }
            val pi = PendingIntent.getActivity(
                c, callId.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val name = callerName.takeIf { it.isNotBlank() } ?: "Tiku"
            val notif = Notification.Builder(c, CALL_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_tiku)
                .setLargeIcon(largeIcon(c))
                .setContentTitle(name)
                .setContentText(if (video) "Incoming video call" else "Incoming voice call")
                .setCategory(Notification.CATEGORY_CALL)
                .setPriority(Notification.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                // The caller gives up at the ring timeout; the alert
                // must not outlive the call it announces.
                .setTimeoutAfter(Config.CALL_RING_TIMEOUT_MS)
                .build()
            synchronized(standingRings) { standingRings[callId] = threadId }
            nm.notify(ringNotifId(callId), notif)
        }
    }

    /** Opening the app means he has seen the standing alerts: cancel
     *  the ones this process posted. Called from MainActivity.onResume
     *  (the old judge's foreground clear, kept). */
    fun clearStanding(ctx: Context) {
        runCatching {
            val nm = ctx.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager ?: return
            synchronized(standingThreads) {
                for (tid in standingThreads) runCatching { nm.cancel(messageNotifId(tid)) }
                standingThreads.clear()
            }
            synchronized(standingRings) {
                for (callId in standingRings.keys) runCatching { nm.cancel(ringNotifId(callId)) }
                standingRings.clear()
            }
        }
    }

    /** Clear anything of ours still on the shade. (ROUND 63: the
     *  Notifications switch gates NEW displays in TikuFcmService;
     *  this stays for callers that need a full clear.) */
    fun cancelAll(ctx: Context) {
        runCatching {
            (ctx.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager)?.cancelAll()
        }
    }

    /** Android 13+ runtime permission, asked ONCE from the unlock /
     *  resume path. ROUND 62/63 (KEPT by the Round-63 correction):
     *  the ask fires for EVERY signed-in user at first unlock — the
     *  in-app Notifications preference defaults ON, and without the
     *  OS permission Android shows nothing regardless of it. The
     *  Settings Notifications row's "Permission needed — tap"
     *  subtitle remains the honest surface for a missing permission,
     *  and turning the switch ON re-fires the request. A denial is
     *  remembered: the system dialog is never re-nagged from here. */
    fun maybeRequestPermission(activity: Activity) {
        runCatching {
            if (Build.VERSION.SDK_INT < 33) return
            if (Config.PREVIEW_UI_ONLY) return
            if (ContextCompat.checkSelfPermission(
                    activity, android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            ) return
            val prefs = activity.getSharedPreferences(PERM_PREF, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_PERM_ASKED, false)) return
            prefs.edit().putBoolean(KEY_PERM_ASKED, true).apply()
            activity.requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), RC_POST_NOTIFICATIONS)
        }
    }
}

/**
 * The FCM token's lifecycle. The token lives on the user's OWN doc as
 * `users/{uid}.fcmToken` (additive field, merge write; the deployed
 * rules already allow a user to write their own doc). Token success
 * NEVER gates messaging or unlock: every entry point is
 * fire-and-forget and runCatching-wrapped.
 */
object FcmTokenSync {
    /** ROUND 61: whether this device's fcmToken is actually present
     *  on the signed-in user's own doc — null = not checked yet,
     *  true = verified there by a read-back, false = checked and
     *  missing/failed. Read by the Settings ▸ Notifications status
     *  subtitle (Home.kt); written only by [save]'s verify read and
     *  [refreshTokenPresence]. */
    var tokenPresent by mutableStateOf<Boolean?>(null)

    /** ROUND 61: set when a store+verify cycle did not land. The
     *  NEXT unlock's [register] is then the single retry (register
     *  runs at every unlock anyway — the flag is what makes that
     *  run a *retry* of a known-missing token, and it is consumed
     *  at the start of that run so exactly one retry is ever
     *  scheduled; if the retry also fails the flag simply sets
     *  again for the unlock after). No loops, no polling, ever. */
    @Volatile private var retryAtNextUnlock = false

    /** Fetch this device's current token and store it. Runs at
     *  EVERY unlock (ChatSession.unlockFlow — where the old alert
     *  service used to start; ROUND 61: re-running every time is
     *  the point — a token rotated while the app was locked must
     *  be re-stored, not just the first one), when a Settings
     *  toggle turns notifications ON, and via [save] after
     *  onNewToken. */
    fun register(ctx: Context) {
        if (Config.PREVIEW_UI_ONLY) return
        retryAtNextUnlock = false // this run IS the scheduled retry, if one was pending
        runCatching {
            FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token -> if (!token.isNullOrBlank()) save(token) }
                .addOnFailureListener { retryAtNextUnlock = true }
        }.onFailure { retryAtNextUnlock = true }
    }

    /** Store [token] on the signed-in user's own doc (also the
     *  onNewToken path), then VERIFY it landed with exactly one
     *  read-back of the own doc (ROUND 61: a merge write that
     *  silently failed — offline, rules, task loss — used to leave
     *  the Worker answering "no_token" forever while the app
     *  believed it was registered). A missing/failed verify arms
     *  the one-retry-at-next-unlock flag. No-op while signed out —
     *  the next unlock's [register] stores the then-current token. */
    fun save(token: String) {
        runCatching {
            val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
            // ROUND 81: mirror the token to the Realtime Database
            // store the Vercel notify function reads FIRST (zero
            // Firestore reads on a hit). Fired independently of the
            // Firestore write below — a failed mirror never blocks
            // it or any UI, and vice versa.
            mirrorTokenToRtdb(uid, token)
            val ref = FirebaseFirestore.getInstance().collection(Schema.Users.COLL).document(uid)
            ref.set(mapOf("fcmToken" to token), SetOptions.merge())
                .addOnSuccessListener {
                    ref.get().addOnSuccessListener { snap ->
                        val landed = snap.getString("fcmToken") == token
                        tokenPresent = landed
                        if (!landed) retryAtNextUnlock = true
                    }.addOnFailureListener {
                        tokenPresent = false
                        retryAtNextUnlock = true
                    }
                }
                .addOnFailureListener {
                    tokenPresent = false
                    retryAtNextUnlock = true
                }
        }.onFailure {
            tokenPresent = false
            retryAtNextUnlock = true
        }
    }

    /** ROUND 81: the RTDB mirror's IO scope (fire-and-forget, like
     *  everything else in this object). */
    private val mirrorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** ROUND 81: PUT the plain token as a JSON string to
     *  `pushTokens/{uid}` in the Realtime Database, authenticated
     *  with the signed-in user's own Firebase ID token (the RTDB
     *  rules allow each uid to write only its own node). No
     *  firebase-database SDK dependency exists in this app, so the
     *  mirror rides the RTDB REST API. STRICTLY best-effort: any
     *  failure (token fetch, network, rules) is swallowed — the
     *  Firestore field above remains the fallback the notify paths
     *  read on a store miss. */
    private fun mirrorTokenToRtdb(uid: String, token: String) {
        runCatching {
            val user = FirebaseAuth.getInstance().currentUser ?: return
            user.getIdToken(false)
                .addOnSuccessListener { result ->
                    val idToken = result.token
                    if (idToken.isNullOrBlank()) return@addOnSuccessListener
                    mirrorScope.launch {
                        runCatching {
                            val url = URL(
                                "${Config.PUSH_TOKENS_RTDB_BASE}/pushTokens/$uid.json?auth=$idToken"
                            )
                            val conn = url.openConnection() as HttpURLConnection
                            try {
                                conn.requestMethod = "PUT"
                                conn.connectTimeout = 10_000
                                conn.readTimeout = 10_000
                                conn.doOutput = true
                                conn.setRequestProperty("Content-Type", "application/json")
                                conn.outputStream.use {
                                    it.write(JSONObject.quote(token).toByteArray(Charsets.UTF_8))
                                }
                                conn.responseCode // drain the call; verdict ignored by design
                            } finally {
                                conn.disconnect()
                            }
                        }
                    }
                }
        }
    }

    /** ROUND 81: sign-out counterpart of [mirrorTokenToRtdb] —
     *  DELETE `pushTokens/{uid}` best-effort, fired under the
     *  still-live auth session exactly like the Firestore field
     *  delete in [clearOnSignOut]. If the delete is lost, the
     *  notify function's dead-token cleanup removes the node on
     *  its next send attempt. */
    private fun deleteRtdbMirror(uid: String) {
        runCatching {
            val user = FirebaseAuth.getInstance().currentUser ?: return
            user.getIdToken(false)
                .addOnSuccessListener { result ->
                    val idToken = result.token
                    if (idToken.isNullOrBlank()) return@addOnSuccessListener
                    mirrorScope.launch {
                        runCatching {
                            val url = URL(
                                "${Config.PUSH_TOKENS_RTDB_BASE}/pushTokens/$uid.json?auth=$idToken"
                            )
                            val conn = url.openConnection() as HttpURLConnection
                            try {
                                conn.requestMethod = "DELETE"
                                conn.connectTimeout = 10_000
                                conn.readTimeout = 10_000
                                conn.responseCode // drain; verdict ignored by design
                            } finally {
                                conn.disconnect()
                            }
                        }
                    }
                }
        }
    }

    /** ROUND 61: one read of the own doc to refresh [tokenPresent]
     *  (the Settings screen calls this when it composes, so its
     *  status subtitle can say "Push ready" without waiting for a
     *  register cycle). Read-only; never writes. */
    fun refreshTokenPresence() {
        if (Config.PREVIEW_UI_ONLY) return
        runCatching {
            val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
            FirebaseFirestore.getInstance().collection(Schema.Users.COLL).document(uid)
                .get().addOnSuccessListener { snap ->
                    tokenPresent = !snap.getString("fcmToken").isNullOrBlank()
                }
        }
    }

    /** Sign-out cleanup (mirrors the engine's other sign-out state
     *  clearing): delete this device's token AND the stored field.
     *  Both operations are FIRED synchronously — not awaited — so they
     *  are enqueued under the still-live auth session before
     *  FirebaseEngine.signOut calls auth.signOut(). Best-effort: if
     *  the field delete is lost (offline), the Worker's
     *  token_cleaned path removes a dead token on its next send. */
    fun clearOnSignOut() {
        runCatching {
            val auth = FirebaseAuth.getInstance()
            val uid = auth.currentUser?.uid
            if (uid != null) {
                runCatching {
                    FirebaseFirestore.getInstance().collection(Schema.Users.COLL).document(uid)
                        .update("fcmToken", FieldValue.delete())
                }
                // ROUND 81: the RTDB mirror node goes too (best-effort).
                runCatching { deleteRtdbMirror(uid) }
            }
            runCatching { FirebaseMessaging.getInstance().deleteToken() }
        }
    }
}

/**
 * ROUND 91 — THE PUSH-RECIPIENT GATE (owner order 2026-11-30).
 * Push notifications go to the OWNER's devices ONLY — no other
 * account ever receives a push, message or call. The receiver of
 * every push is a chat member identified by uid, so the gate is a
 * single pure comparison against [Config.OWNER_UID]; [PushSender]
 * consults it before ANY POST (both endpoint legs ride behind the
 * same [PushSender.post], so one gate covers both), and the owed
 * queue consults it before any retry: a parked entry whose
 * receiver is not the owner is DROPPED, never delivered. The
 * serverless function enforces the same rule on its side
 * (api/notify.js), so even a pre-R91 build cannot push a non-owner.
 * The owner's own receive path (this file's [TikuFcmService] /
 * [PushAlerts]) is untouched — only the recipient scope changed.
 */
object PushGate {

    /** What the owed drain must do with one parked entry. */
    enum class OwedAction { SEND, DROP }

    /** True only when [receiverUid] is the owner's uid. */
    fun mayPushTo(receiverUid: String): Boolean =
        receiverUid.isNotBlank() && receiverUid == Config.OWNER_UID

    /** A parked owed entry is retried only for the owner; every
     *  other receiver's entry is dropped at the drain, undelivered. */
    fun owedAction(receiverUid: String): OwedAction =
        if (mayPushTo(receiverUid)) OwedAction.SEND else OwedAction.DROP
}

/**
 * The client trigger: after a message write (or a call placement)
 * succeeds in Firestore, tell the Worker to push the peer. STRICTLY
 * fire-and-forget — a background coroutine, one retry with a short
 * backoff (a forced ID-token refresh when the Worker answered 401),
 * and every failure swallowed: message sending must never block or
 * fail because a push could not be sent. Firestore stays the source
 * of truth; a dropped push is recovered on the peer's next sync.
 */
object PushSender {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** ROUND 80 (WS-Q2): [send]'s "not attempted" sentinel — the
     *  signed-out early return. It is NOT a failure verdict: nothing
     *  was POSTed, so nothing can be owed. */
    private const val NOT_ATTEMPTED = -2

    /** ROUND 80 (WS-Q2): msgIds with an owed-drain retry currently
     *  in flight — a second drain trigger must never double-POST
     *  the same owed push. Guarded by synchronizing on itself. */
    private val owedInFlight = mutableSetOf<String>()

    /** [type] is the Worker's vocabulary: text / photo / video /
     *  voice / ai_text. [ct]/[iv] ride ONLY for the text types and are
     *  the message's own stored ciphertext — nothing else is sent. */
    fun notifyMessage(chatId: String, peerUid: String, msgId: String, type: String,
                      ct: String? = null, iv: String? = null) {
        if (Config.PREVIEW_UI_ONLY) return
        if (peerUid.isBlank() || chatId.isBlank() || msgId.isBlank()) return
        // ROUND 91: pushes go to the owner ONLY — a non-owner
        // receiver means no POST on either leg and nothing owed.
        if (!PushGate.mayPushTo(peerUid)) return
        scope.launch {
            val code = send(peerUid, chatId, msgId, type, ct, iv)
            // ROUND 80 (WS-Q2): a MESSAGE push that finished with a
            // real non-2xx verdict (the Worker unreachable, or its
            // Firestore reads dying on the burned read quota) is
            // OWED: the message is safe in Firestore, only its
            // notification is missing. Park it on the OutboxStore
            // rails; the engine's drains retry it for up to
            // OWED_MAX_AGE_MS. The NOT_ATTEMPTED sentinel (signed
            // out — nothing was POSTed) never owes.
            if (code != NOT_ATTEMPTED && code !in 200..299) {
                OutboxStore.enqueueOwed(
                    OutboxStore.OwedNotify(
                        msgId = msgId, chatId = chatId, peerUid = peerUid,
                        type = type, ct = ct, iv = iv,
                        queuedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /** An outgoing call was placed (its call doc exists): push the
     *  peer a ringing alert. The call id doubles as the msgId the
     *  Worker requires (dedupe/grouping on the receiving device).
     *  ROUND 80 (WS-Q2): call pushes NEVER owe — a ring delivered
     *  hours later is wrong, so notifyCall ignores [send]'s verdict. */
    fun notifyCall(chatId: String, peerUid: String, callId: String, video: Boolean) {
        if (Config.PREVIEW_UI_ONLY) return
        if (peerUid.isBlank() || chatId.isBlank() || callId.isBlank()) return
        // ROUND 91: call pushes are pushes — the owner-only gate
        // covers them exactly like message pushes.
        if (!PushGate.mayPushTo(peerUid)) return
        scope.launch { send(peerUid, chatId, callId, if (video) "video_call" else "call", null, null) }
    }

    /** ROUND 80 (WS-Q2) — one owed-notify retry, launched by the
     *  engine's drain (FirebaseEngine.drainOwedNotifies). Runs the
     *  same attempt core as a live send, marked as owed: success
     *  (2xx) clears the entry; ANY other outcome simply leaves the
     *  existing entry in place for the next drain — it is never
     *  re-enqueued, so queuedAtMs (and therefore the 6-hour age
     *  limit) is never refreshed by a retry. Re-entry is guarded
     *  per msgId: a drain that fires while this retry is still in
     *  flight skips the entry. */
    fun retryOwed(entry: OutboxStore.OwedNotify) {
        if (Config.PREVIEW_UI_ONLY) return
        // ROUND 91: a parked entry for a non-owner receiver (parked
        // by this build before the gate, or by any older build) is
        // DROPPED here — removed from the queue, never delivered.
        if (PushGate.owedAction(entry.peerUid) == PushGate.OwedAction.DROP) {
            OutboxStore.removeOwed(entry.msgId)
            return
        }
        synchronized(owedInFlight) {
            if (!owedInFlight.add(entry.msgId)) return
        }
        scope.launch {
            try {
                val code = send(entry.peerUid, entry.chatId, entry.msgId, entry.type, entry.ct, entry.iv)
                if (code in 200..299) OutboxStore.removeOwed(entry.msgId)
            } finally {
                synchronized(owedInFlight) { owedInFlight.remove(entry.msgId) }
            }
        }
    }

    /** The POST-with-retries core. ROUND 80 (WS-Q2): returns the
     *  final HTTP status — 200..299 = success, any other code = the
     *  Worker/transport verdict as before (-1 transport), and
     *  [NOT_ATTEMPTED] when the signed-out early return meant no
     *  attempt was made at all. Every retry, delay, log line and
     *  the payload itself are exactly as they were; only the
     *  verdict now reaches the caller. */
    private suspend fun send(receiverId: String, chatId: String, msgId: String,
                             type: String, ct: String?, iv: String?): Int {
        var finalCode = NOT_ATTEMPTED
        // ROUND 63 (push audit): the result is captured so a thrown
        // send (transport, token task, JSON) is logged instead of
        // swallowed whole. The signed-out early return inside stays
        // silent by design — that is not a failed attempt.
        val result = runCatching {
            val user = FirebaseAuth.getInstance().currentUser ?: return@runCatching
            // ROUND 80 (WS-Q2): past the signed-out return, an
            // attempt IS being made — the provisional verdict is a
            // plain failure (-1), so a throw anywhere below (logged
            // by the onFailure at the end) still reports as a failed
            // attempt rather than "not attempted". A completed POST
            // sequence overwrites this with its real final code.
            finalCode = -1
            val senderName = FirebaseEngine.myPerson.name
                .takeIf { it.isNotBlank() && it != "You" }
                ?: AppState.myUsername.takeIf { it.isNotBlank() }
                ?: "Tiku"
            val body = JSONObject().apply {
                put("receiverId", receiverId)
                put("chatId", chatId)
                put("msgId", msgId)
                put("senderName", senderName.take(60))
                put("type", type)
                if ((type == "text" || type == "ai_text") && !ct.isNullOrBlank() && !iv.isNullOrBlank()) {
                    put("ct", ct)
                    put("iv", iv)
                }
            }
            // ROUND 61: the ID token fetch is its own step with its
            // own single retry. The Round-58 shape folded the fetch
            // into the POST attempt, where a null token hit a `?: return`
            // that abandoned the send entirely and a thrown fetch was
            // retried with the SAME cached-token call that had just
            // failed. Now: getIdToken(false) throwing or returning
            // null retries ONCE with getIdToken(true) before giving up.
            var idToken = fetchIdToken(user, forceRefresh = false)
            if (idToken.isNullOrBlank()) {
                idToken = fetchIdToken(user, forceRefresh = true)
            }
            if (idToken.isNullOrBlank()) {
                // ROUND 63 (push audit): a push attempt that dies here
                // must at least be VISIBLE in logcat — previously this
                // return (and every failure below) was completely
                // silent, which is how the chain stayed unproven.
                Log.w("TikuPush", "push skipped for chat $chatId: no ID token after forced-refresh retry")
                // ROUND 80 (WS-Q2): the attempt WAS made (a live
                // send whose token fetch failed after the forced
                // refresh) — its verdict is a plain failure (-1,
                // like transport), NOT the NOT_ATTEMPTED sentinel,
                // which is reserved for the signed-out return above.
                finalCode = -1
                return@runCatching
            }
            var code = runCatching { post(idToken, body) }.getOrDefault(-1)
            var retried = false
            if (code == 401) {
                // 401 = the ID token went stale between Firestore
                // and here: the one POST retry carries a fresh one.
                retried = true
                delay(1_200)
                val fresh = fetchIdToken(user, forceRefresh = true)
                if (!fresh.isNullOrBlank()) {
                    idToken = fresh
                    code = runCatching { post(fresh, body) }.getOrDefault(-1)
                }
            }
            // ROUND 79 (WS-N2): any OTHER failure — a non-2xx verdict
            // (including the Worker's 502 while the Firestore read
            // quota is burned; the Worker now retries its own reads,
            // so a second POST a moment later often lands) or a
            // transport failure (-1) — also earns exactly ONE retry
            // instead of dropping the push outright. Bounded: at most
            // two POSTs per send in total (the 401 retry above counts
            // as the one). Fire-and-forget either way; the message
            // itself is already safe in Firestore.
            if (code !in 200..299 && !retried) {
                delay(1_500)
                code = runCatching { post(idToken, body) }.getOrDefault(-1)
            }
            // ROUND 63 (push audit): the Worker's verdict is logged
            // (status only — never the body, which is drained unread
            // in post()). A non-2xx no longer vanishes without a trace.
            if (code !in 200..299) {
                Log.w("TikuPush", "push POST for chat $chatId answered HTTP $code")
            }
            // ROUND 80 (WS-Q2): hand the final verdict to the caller
            // (see the function's doc). Assigned here, at the end of
            // a completed POST sequence; the signed-out return above
            // never reaches this line and keeps NOT_ATTEMPTED.
            finalCode = code
        }
        result.onFailure { Log.w("TikuPush", "push send failed for chat $chatId", it) }
        return finalCode
    }

    /** ROUND 61: one ID-token fetch; null on ANY failure (thrown
     *  task or empty token) so the caller can apply its single
     *  forced-refresh retry. */
    private suspend fun fetchIdToken(
        user: com.google.firebase.auth.FirebaseUser, forceRefresh: Boolean,
    ): String? = runCatching { user.getIdToken(forceRefresh).await().token }.getOrNull()

    /** ROUND 81: one logical POST = the Vercel endpoint FIRST
     *  ([Config.NOTIFY_URL_VERCEL]); on ANY failure (non-2xx verdict
     *  or transport) the SAME payload bytes go to the Cloudflare
     *  Worker ([Config.NOTIFY_URL], untouched) as the fallback leg.
     *  The returned verdict is the fallback's when it produced one,
     *  otherwise the primary's — so the R80 owed-notify queue wraps
     *  BOTH attempts: an entry is owed only when this function as a
     *  whole finishes non-2xx, i.e. both paths failed. The retry
     *  logic in [send] (401 forced-refresh, one extra attempt) is
     *  unchanged and applies to this combined attempt. */
    private fun post(idToken: String, body: JSONObject): Int {
        val primary = runCatching { postTo(Config.NOTIFY_URL_VERCEL, idToken, body) }
            .getOrDefault(-1)
        if (primary in 200..299) return primary
        // ROUND 92: a 403 from the primary is its owner-only gate's
        // DEFINITIVE verdict (receiver_not_owner) — not a failure.
        // Falling back to the Worker (which carries no gate) would
        // route around the recipient scope the owner ordered, so a
        // 403 ends the attempt exactly like a success does.
        if (primary == 403) return primary
        val fallback = runCatching { postTo(Config.NOTIFY_URL, idToken, body) }
            .getOrDefault(-1)
        return if (fallback != -1) fallback else primary
    }

    /** One POST to one endpoint; returns the HTTP status (or -1 via
     *  the caller's runCatching on any transport failure). The
     *  response body is drained, never logged — it carries no user
     *  content, and the discipline costs nothing. */
    private fun postTo(url: String, idToken: String, body: JSONObject): Int {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $idToken")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }
            }
            code
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * The receiving half. Data-only pushes from the Worker land here —
 * including in a cold process started by FCM alone, where no session
 * was ever unlocked in-process: the persisted Firebase Auth session
 * and the device-Keystore-wrapped local identity are what identify
 * this phone's account (the exact cold bootstrap the deleted alert
 * service performed). Display gate (ROUND 63 — owner correction
 * 2026-11-09, superseding Round 62's frozen always-on):
 *
 *  1. signed out, or no local identity on this device → show nothing;
 *  2. the user's Notifications preference OFF ([OwnerPrefs.notifyOn]
 *     — the real Settings switch, DEFAULT ON for every user, the
 *     owner included) → show nothing, exactly like muting everything;
 *  3. otherwise → show (WhatsApp-style: on out of the box, under the
 *     user's own control).
 *
 * A muted chat never pushes (same rule the old judge enforced, when
 * the thread is loaded in this process). The exact chat open in the
 * foreground suppresses its own alert. Calls present through
 * [PushAlerts.postRing] — the same incoming-call notification the old
 * service triggered — never as a plain message notification.
 */
class TikuFcmService : FirebaseMessagingService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        FcmTokenSync.save(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        if (data.isEmpty()) return
        // Decryption may need a peer-key fetch: run it on the service
        // scope. (NOTE: goAsync() is a BroadcastReceiver API and does
        // not exist on a Service — CI caught that here on the first
        // R58 run. The FCM-woken process lives for the short IO work
        // below; worst case a push is dropped and Firestore sync on
        // next open still delivers the message.)
        serviceScope.launch {
            try {
                handle(data)
            } catch (e: Exception) {
                // The push path can never crash the process; a failed
                // push simply shows nothing (Firestore still holds
                // the message for the next sync). ROUND 63: it is at
                // least LOGGED — an invisible catch hid every receiver
                // failure behind total silence.
                Log.e("TikuPush", "push handle failed", e)
            }
        }
    }

    private suspend fun handle(data: Map<String, String>) {
        if (Config.PREVIEW_UI_ONLY) return
        val ctx = applicationContext
        FirebaseEngine.appCtx = ctx
        if (!FirebaseEngine.signedIn) return
        // The cold bootstrap: device-wrapped identity, NO journal
        // password (it is never available here, and never needed).
        // ROUND 63: guarded — securePrefs/deviceUnwrap failures must
        // degrade to "no identity" (show nothing, this time), never
        // throw past this point into the caller's catch-all.
        if (!runCatching { FirebaseEngine.loadLocalIdentity(ctx) }.getOrDefault(false)) return
        // ROUND 63: the user's own Notifications preference gates
        // display for EVERY user, the owner included (reversing
        // Round 62's frozen always-on). TikuApp.onCreate already ran
        // OwnerPrefs.init in this process; the re-init here makes a
        // cold FCM-only process read the persisted switch value for
        // certain. OFF = show nothing at all — messages and call
        // rings alike, exactly like muting everything. The gates
        // below (open-chat suppression, per-chat mute) are unchanged.
        runCatching { OwnerPrefs.init(ctx) }
        if (!OwnerPrefs.notifyOn) return

        val chatId = data["chatId"]?.takeIf { it.isNotBlank() } ?: return
        val type = data["type"]?.takeIf { it.isNotBlank() } ?: "text"
        val senderName = data["senderName"]?.takeIf { it.isNotBlank() } ?: "Tiku"

        // Suppression: he is looking at this exact chat right now.
        if (ChatSession.foreground && FirebaseEngine.isChatOpen(chatId)) return
        // Muted chats never push (when the thread state is loaded in
        // this process; a cold process has no thread list and the
        // push shows — the pre-Round-58 judge could not run cold at
        // all, so this is strictly more coverage, never less).
        if (runCatching { AppState.thread(chatId)?.muted }.getOrNull() == true) return

        when (type) {
            "call", "video_call" -> PushAlerts.postRing(
                ctx, chatId, data["msgId"]?.takeIf { it.isNotBlank() } ?: chatId,
                video = type == "video_call", callerName = senderName,
            )
            else -> {
                // ROUND 63 (push audit — the always-show guarantee):
                // decryptForNotify already returns null on ANY failure
                // and the generic line takes over; the runCatching here
                // is belt-and-braces so NO failure anywhere in the
                // decrypt path (key state, malformed payload, peer
                // lookup) can ever drop the notification entirely — a
                // valid push for a member chat always surfaces at
                // least "New message". The only intentional
                // suppressions are the gates above: signed-out / no
                // identity, the preference gate, open-chat, per-chat
                // mute (plus the OS permission check inside postMessage).
                //
                // ROUND 79 (WS-N2 — SPEED, the owner's "instantly"
                // order): the first post now happens from the payload
                // data ALONE — no key derivation, no fetch. The old
                // order decrypted BEFORE posting, and on a cold
                // FCM-woken process the conversation-key derivation
                // misses both in-memory caches and fetches the peer's
                // public key from Firestore (convKey → fetchPerson):
                // with the read quota burned that read stalls/retries
                // inside the SDK and the notification waited on it.
                // Now the generic body posts immediately, and when the
                // decrypt lands the SAME per-chat notification id is
                // re-posted with the real body — a replace, never a
                // second alert (postMessage's id scheme +
                // setOnlyAlertOnce). Appearance and behaviour are
                // unchanged; only the wait is gone.
                PushAlerts.postMessage(ctx, chatId, senderName, genericBody(type))
                if (type == "text" || type == "ai_text") {
                    val body = runCatching { decryptedBody(chatId, type, data) }.getOrNull()
                    if (body != null) {
                        PushAlerts.postMessage(ctx, chatId, senderName, body)
                    }
                }
            }
        }
    }

    /** Text types: decrypt the payload's ct/iv with the conversation
     *  key — the engine's own derivation (ECDH + HKDF over the local
     *  identity and the peer's public key). Null on ANY failure
     *  (missing fields, key not ready, retired-key ciphertext): the
     *  caller falls back to the generic line, never to silence. */
    private suspend fun decryptedBody(chatId: String, type: String, data: Map<String, String>): String? {
        if (type != "text" && type != "ai_text") return null
        val ct = data["ct"]?.takeIf { it.isNotBlank() } ?: return null
        val iv = data["iv"]?.takeIf { it.isNotBlank() } ?: return null
        val peerUid = peerUidOf(chatId) ?: return null
        return FirebaseEngine.decryptForNotify(chatId, peerUid, ct, iv)
            ?.replace(Regex("\\s+"), " ")?.trim()?.take(140)
            ?.takeIf { it.isNotBlank() }
    }

    private fun genericBody(type: String): String = when (type) {
        "photo" -> "Sent you a photo"
        "video" -> "Sent you a video"
        "voice" -> "Sent you a voice message"
        else -> "New message"
    }

    /** The peer is the chat id's other member: chat ids are the
     *  sorted uid pair joined with "_" (FirebaseEngine.chatIdFor)
     *  and uids never contain "_". */
    private fun peerUidOf(chatId: String): String? {
        val me = FirebaseEngine.myUid()
        if (me.isBlank()) return null
        return chatId.split("_").firstOrNull { it.isNotBlank() && it != me }
    }
}
