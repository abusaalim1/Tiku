package com.tiku.app

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ROUND 95 — presence exit path.
 *
 * The bug: with App lock OFF (the owner's daily mode) nothing ever
 * wrote online=false on close — onStop doesn't lock, onDestroy is
 * best-effort — and the heartbeat job in the engine's process scope
 * kept stamping hbAt every tick while the cached process lived, so
 * the peer saw "Active now" for 10–17 minutes after the app was
 * closed. The heartbeat was doing exactly what ROUND 88 asked
 * (minimize must not flip offline); what was missing is a REAL exit
 * signal that is not a minimize.
 *
 * [PresenceExitService] is that signal: a plain started service
 * (no foreground notification, nothing in the shade) whose
 * onTaskRemoved fires when the user swipes the app away from
 * Recents / closes all — and does NOT fire on minimize, Home, or
 * app-switch, so the ROUND 88 minimize-stays-online order survives
 * untouched. It is started from FirebaseEngine.setPresence(true),
 * which only ever runs in the foreground (resume / unlock /
 * onboarding), so the background-start restriction never applies.
 *
 * On task removal the service calls
 * FirebaseEngine.markOfflineOnExit(), which cancels the heartbeat
 * (so a surviving process can never re-assert online=true) and
 * writes online=false twice: the normal Firestore SDK update, and
 * a synchronous REST PATCH via [PresenceExitRest] — the SDK write
 * is queued in-process and can die with the process before it
 * lands; the REST call is a plain blocking HTTP request on a
 * background thread with short timeouts, fired while the system
 * still gives the service a moment to run. Either landing is
 * enough; both write the same fields.
 */
class PresenceExitService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        START_NOT_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swipe-away / close-all: a real exit, not a minimize.
        runCatching { FirebaseEngine.markOfflineOnExit() }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        fun start(ctx: Context) {
            runCatching {
                ctx.startService(Intent(ctx, PresenceExitService::class.java))
            }
        }
    }
}

/**
 * ROUND 95 — the synchronous half of the exit write: one Firestore
 * REST PATCH of users/{uid} carrying online=false (and lastSeen
 * when the toggle is on; when it is off, lastSeen is in the update
 * mask but absent from the body, which deletes the field — exactly
 * the SDK path's semantics). Authenticated with the signed-in
 * user's own ID token, cached by the engine on every heartbeat
 * tick so it is fresh at exit time. Blocking; call off the main
 * thread only. Best-effort: any failure is swallowed — the SDK
 * write and the reader's staleness window are the backstops.
 */
object PresenceExitRest {
    private const val PROJECT = "tiku-chat"

    fun writeOffline(uid: String, idToken: String, lastSeenOn: Boolean) {
        if (uid.isBlank() || idToken.isBlank()) return
        runCatching {
            val mask = "updateMask.fieldPaths=online&updateMask.fieldPaths=lastSeen"
            val url = URL(
                "https://firestore.googleapis.com/v1/projects/$PROJECT" +
                    "/databases/(default)/documents/users/$uid?$mask"
            )
            val fields = StringBuilder("""{"fields":{"online":{"booleanValue":false}""")
            if (lastSeenOn) {
                val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .format(Date())
                fields.append(""","lastSeen":{"timestampValue":"$ts"}""")
            }
            fields.append("}}")
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "PATCH"
                conn.connectTimeout = 4_000
                conn.readTimeout = 4_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $idToken")
                conn.outputStream.use {
                    it.write(fields.toString().toByteArray(Charsets.UTF_8))
                }
                conn.responseCode // drain; verdict ignored by design
            } finally {
                conn.disconnect()
            }
        }
    }
}
