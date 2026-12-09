package com.tiku.app

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.SecretKey

/**
 * REAL-mode engine: Firebase Auth + Firestore (Spark plan — no Firebase Storage;
 * media rides inside Firestore via MediaStore chunks). Server holds ciphertext only.
 *   users/{uid} {username, displayName, photoData, publicKey, keyBackup{salt,iv,ct}, online, lastSeen}
 *   usernames/{username} -> {uid}
 *   chats/{chatId} {members:[uidA, uidB], typing:{uid:epochMs} (round 22 — was {uid:bool}), clearedBefore:{uid:ms}, updatedAt,
 *       nicknames:{uid:nickname} (round 6 — IG semantics: key = the nickname OWNER's uid,
 *       written by either member, rendered by both),
 *       themeAccent/themeWallpaper (round 10 — per-chat theme indices),
 *       receiptsOff:[uid] (round 10 — members who muted their read receipts here),
 *       pinnedMsgs:[msgId] (round 10 — pinned messages, max 3)}
 *   chats/{chatId}/messages/{id} {senderId, kind, ct, iv, ts, rqCt, rqIv, reaction:{uid:emoji},
 *       starredBy:[], deletedFor:[], seenBy:[], durationMs, amps, mediaChunks}
 *   chats/{chatId}/messages/{id}/chunks/{i} {d: base64 chunk of ciphertext}
 *   chats/{chatId}/calls/{callId} {kind, caller, callee, state, offer, answer,
 *       callerCands, calleeCands, createdAt} (WebRTC signaling only — deleted in
 *       full the moment a call resolves; see Rtc.kt)
 *   chats/{chatId}/gamestate/{msgId} {json, by, updatedAt} (round 41 — the
 *       shared board state of one /babeg game message; see listenGameState)
 *   chats/{chatId}/watchparty/{sessionId} {url, videoId, kind, hostUid,
 *       state, positionSeconds, updatedAt, joined{uid:bool}, hostLeft,
 *       inviteMsgId} (round 87 — one Watch Together session per invite
 *       message; sessionId == invite message id; see listenWatchParty)
 *   moments/{uid}/items/{itemId} {quote, ts}
 */
/** ROUND 93 — the emoji message effects (the old `fx` kinds "gift" /
 *  "fire" / "confetti" / "hearts", the Round-25 centre-stage shows and
 *  the Round-66/68 single-emoji shows) are REMOVED on the owner's
 *  order. This build never writes an `fx` field and never renders one:
 *  the value is still parsed in decryptDoc purely so the model stays
 *  schema-compatible with docs older builds wrote (additive law) —
 *  an fx-carrying message renders as a plain message everywhere. */

/**
 * ROUND 77 (WS-B) — THE SEEN GATE, as a pure function. A chat may be
 * read-marked (seenBy writes + the local read watermark) ONLY while it
 * is ACTUALLY being viewed: the process is foregrounded, the session
 * is unlocked, the chat is in the engine's open set, AND it is the
 * app's current destination ([Screen.Chat] for exactly this id —
 * ChatDetails / Call / Home / the facade over the same thread do NOT
 * count). Composition is deliberately NOT an input: screens in this
 * app stay composed under the shell while invisible (Home sits
 * composed under every overlay), so "composed" can never prove
 * "seen". Pure + top-level so the harness can pin the whole truth
 * table without a Firebase session (ScreenshotsTest shot94).
 */
internal fun seenGatePasses(
    foreground: Boolean,
    unlocked: Boolean,
    screen: Screen?,
    chatId: String,
    openIds: Set<String>,
): Boolean =
    foreground && unlocked && chatId in openIds &&
        (screen as? Screen.Chat)?.threadId == chatId

/**
 * ROUND 79 (WS-1) — the by-id union the closed-chat rebuild
 * ([FirebaseEngine.applyPreviewSnapshot]) applies: [pending] locals
 * whose doc id is already in [base] are dropped (the landed /
 * in-window copy wins), the rest join the list, and the whole list
 * is re-sorted by tsMs. Pure + top-level so the harness can pin the
 * merge contract directly (the Firestore-driven rebuild itself
 * cannot run headless). The open-chat rebuild
 * ([FirebaseEngine.applyCacheToThread]) keeps its own tail
 * semantics but selects its pending entries through the same
 * [OutboxStore.selectPending] rule.
 */
internal fun mergePendingById(
    base: List<TikuMessage>,
    pending: List<TikuMessage>,
): List<TikuMessage> {
    if (pending.isEmpty()) return base
    val have = base.mapTo(HashSet()) { it.id }
    val extra = pending.filter { it.id !in have }
    if (extra.isEmpty()) return base
    return (base + extra).sortedBy { it.tsMs }
}

object FirebaseEngine : ChatRepo {
    lateinit var appCtx: Context

    private val auth get() = FirebaseAuth.getInstance()
    private val db get() = FirebaseFirestore.getInstance()
    // runCatching for the same reason as signedInEmail below: UI code reads
    // these during composition, and the screenshot harness composes in a
    // process where no FirebaseApp is initialized — there they must read as
    // signed-out defaults instead of throwing. On a real device FirebaseApp
    // is always initialized before any UI composes, so behaviour is identical.
    val uid: String get() = runCatching { auth.currentUser?.uid ?: "" }.getOrDefault("")
    val signedIn: Boolean get() = runCatching { auth.currentUser != null }.getOrDefault(false)

    /** The signed-in account's email ("" when signed out). ROUND 9: owner
     *  identity keys off THIS — never the uid. runCatching because the
     *  screenshot harness composes owner-gated UI in a process where no
     *  FirebaseApp is initialized. */
    val signedInEmail: String
        get() = runCatching { auth.currentUser?.email ?: "" }.getOrDefault("")

    /**
     * The session's established my-uid (round 4, item 2): the live Auth uid,
     * falling back to the uid the on-device identity was created for
     * (`idk_uid` in the secure prefs). Bubble side (mine vs theirs) is ALWAYS
     * derived as `senderId == myUid()` — on the listener path, the history
     * path and after a restore — never from a local optimistic flag. The
     * fallback covers the window where a snapshot lands before Firebase Auth
     * has finished restoring its persisted user (auth uid momentarily "").
     */
    fun myUid(): String {
        uid.takeIf { it.isNotEmpty() }?.let { return it }
        return if (::appCtx.isInitialized) localIdentityUid(appCtx) else ""
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + TikuEngineHandler)

    /** ROUND 78 (WS-3): message ids whose delivery coroutine is live
     *  right now — including one parked indefinitely inside
     *  ensureChatDoc's await on a dead network (when connectivity
     *  returns, that await completes on its own; a second launch would
     *  only double the push). Marked synchronously at every staging /
     *  drain site BEFORE the delivery launches, cleared by the deliver
     *  funnels at every exit. See OutboxStore. */
    private val outboxInFlight =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** ROUND 78 (WS-3): the connectivity callback that re-drains the
     *  outbox the moment a network returns (registered in [start],
     *  removed in [stop]). */
    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /** True while this process's listeners are attached (set by
     *  [start], cleared by [stop] — lock and sign-out both run through
     *  stop). ROUND 58: with the alert foreground service deleted, the
     *  engine lives only inside an unlocked in-app session again —
     *  closed-app alerts are FCM's job now (FcmNotify.kt), and the
     *  Round-29/49 service-session + listener-keepalive machinery
     *  (serviceSession, lastAlertActivityAt, alertKeepaliveCheck) is
     *  removed with the service it existed for. */
    @Volatile var listenersActive: Boolean = false
        private set

    private fun sessionLive(): Boolean = ChatSession.unlocked

    // ---------- identity ----------
    private var myPrivBytes: ByteArray? = null
    private val convKeyCache = mutableMapOf<String, SecretKey>()
    private val profileCache = mutableMapOf<String, Person>()
    private val publicKeyCache = mutableMapOf<String, String>()
    var myPerson: Person = Person(name = "You")

    private fun securePrefs(ctx: Context) =
        ctx.getSharedPreferences("tiku_secure", Context.MODE_PRIVATE)

    fun chatIdFor(a: String, b: String) = listOf(a, b).sorted().joinToString("_")

    // ================= AUTH =================
    suspend fun googleSignIn(activity: Activity): Result<Unit> {
        return try {
        val nonce = UUID.randomUUID().toString()
        val option = GetSignInWithGoogleOption.Builder(Config.WEB_CLIENT_ID).setNonce(nonce).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val result = CredentialManager.create(activity).getCredential(activity, request)
        val cred = result.credential as? CustomCredential
            ?: return Result.failure(IllegalStateException("Not a Google credential"))
        if (cred.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
            return Result.failure(IllegalStateException("Wrong credential type"))
        val idToken = GoogleIdTokenCredential.createFrom(cred.data).idToken
        auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
        Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun isReturningUser(): Boolean {
        if (uid.isEmpty()) return false
        val snap = db.collection(Schema.Users.COLL).document(uid).get().await()
        if (!snap.exists()) return false
        // ROUND 18: a BARE doc is not a restorable journal. A doc can exist
        // with no key material — setup died after the doc landed but before
        // the backup did, or a start-fresh retired the material and the
        // re-setup never finished. Routing such an account to Restore
        // dead-ends on "no backup was found for this account" with no way
        // forward (the Atika re-register trap). Only a doc carrying key
        // material counts as returning — the exact same test
        // finishNewUser's hard guard applies, so router and setup can
        // never disagree: no key material -> fresh onboarding, where the
        // set() simply completes the half-written doc.
        return snap.get("keyBackup") != null ||
            !snap.getString("publicKey").isNullOrEmpty()
    }

    /**
     * Tri-state returning-user check (round 5): null = the check itself failed
     * (offline / server error). Routers must treat null as UNKNOWN and never
     * as "new user" — routing a returning user into fresh setup is exactly
     * how a journal gets orphaned, so the create path is entered only on a
     * definite false.
     */
    suspend fun returningUserCheck(): Boolean? =
        runCatching { isReturningUser() }.getOrNull()

    /**
     * Thrown by finishNewUser when the account ALREADY has a cloud journal:
     * fresh setup would overwrite publicKey/keyBackup with a new keypair and
     * orphan every existing conversation permanently (round 5 hard guard).
     * The UI routes this to the Restore screen instead of an error toast.
     */
    class ExistingJournalException : IllegalStateException(
        "This account already has a journal — restore it with your password instead of starting over.")

    suspend fun backupBlob(): Map<String, String>? {
        if (uid.isEmpty()) return null
        val snap = db.collection(Schema.Users.COLL).document(uid).get().await()
        @Suppress("UNCHECKED_CAST")
        return snap.get("keyBackup") as? Map<String, String>
    }

    // ================= ROUND 51: RECOVERY KEY =================
    // A second wrap of the SAME private key, under a high-entropy
    // recovery code the user keeps (see Crypto.generateRecoveryCode).
    // The blob rides the user doc as the ADDITIVE sibling field
    // `keyRecovery` — builds without this round simply never read it,
    // and accounts created before it simply don't have it (the reset
    // flows say so in one plain line). The code itself is NEVER
    // stored, logged or sent anywhere: it exists in RAM between its
    // one-time display and the user's own keeping, nowhere else.

    /** The recovery blob on my user doc, or null when this account
     *  has none (pre-recovery-key accounts). Throws on fetch failure —
     *  callers that must tell "none" from "couldn't check" catch it. */
    suspend fun recoveryBlob(): Map<String, String>? {
        if (uid.isEmpty()) return null
        val snap = db.collection(Schema.Users.COLL).document(uid).get().await()
        @Suppress("UNCHECKED_CAST")
        return snap.get("keyRecovery") as? Map<String, String>
    }

    /** Tri-state: true/false = the doc was read; null = the read
     *  itself failed (offline) — the UI must not claim "no recovery
     *  key" on a guess. */
    suspend fun hasRecoveryKey(): Boolean? =
        runCatching { recoveryBlob() != null }.getOrNull()

    /**
     * Create (or rotate) MY recovery key: wrap the EXISTING local
     * identity under a fresh code and replace the `keyRecovery` blob —
     * rotation therefore retires the previous code the moment the new
     * blob lands. Returns the code for its ONE display; the caller
     * shows it and drops it. Only callable while unlocked (the local
     * identity must be loadable); the key itself never changes.
     */
    suspend fun createRecoveryKey(ctx: Context): Result<String> {
        return try {
            if (myPrivBytes == null) loadLocalIdentity(ctx)
            val priv = myPrivBytes ?: return Result.failure(
                IllegalStateException("No journal key found on this phone."))
            val code = Crypto.generateRecoveryCode()
            val blob = Crypto.recoveryWrap(priv, code)
            db.collection(Schema.Users.COLL).document(uid).update("keyRecovery", blob).await()
            Result.success(code)
        } catch (e: Exception) { Result.failure(e) }
    }

    /** Recovery-restore outcomes — distinct for the same reason as
     *  [RestoreResult]: a wrong code must never be confused with a
     *  missing blob or a network failure. */
    sealed interface RecoveryResult {
        /** [cloudUpdated] false = the journal is restored on THIS
         *  phone but the cloud password backup still wraps under the
         *  old password (the update failed, e.g. offline) — it heals
         *  on the next successful change/reset. */
        data class Ok(val cloudUpdated: Boolean) : RecoveryResult
        data object WrongCode : RecoveryResult
        data object NoRecovery : RecoveryResult
        data class Unavailable(val why: String) : RecoveryResult
    }

    /**
     * THE "reset ≠ lose chats" path (ROUND 51): unwrap the SAME
     * private key with the recovery code, install it locally exactly
     * like [restoreFromBackup], then re-wrap the cloud password
     * backup under the NEW journal password the user just chose.
     * Nothing is written anywhere before the code has actually opened
     * the blob — a wrong code changes nothing, and the keypair,
     * publicKey and every chat survive untouched by construction.
     * Callers must already have authenticated the account's Google
     * sign-in for this uid (the same gate Mode R/F apply).
     */
    suspend fun restoreWithRecoveryKey(ctx: Context, rawCode: String, newPassword: String): RecoveryResult {
        val blob = try {
            recoveryBlob()
        } catch (e: Exception) {
            Log.e("TikuGate", "recovery restore: blob fetch failed", e)
            return RecoveryResult.Unavailable(sendFailureReason(e))
        } ?: return RecoveryResult.NoRecovery
        val priv = try {
            Crypto.recoveryUnwrap(blob, rawCode)
        } catch (e: Exception) {
            return RecoveryResult.WrongCode
        }
        return try {
            Crypto.privateKeyFromPkcs8(priv) // validates the key material
            myPrivBytes = priv
            val (iv, ct) = Crypto.deviceWrap(priv)
            securePrefs(ctx).edit().putString("idk_iv", iv).putString("idk_ct", ct)
                .putString("idk_uid", uid)
                .putString("pw_hash", Crypto.passwordHash(newPassword)).apply()
            val cloudOk = runCatching {
                db.collection(Schema.Users.COLL).document(uid)
                    .update("keyBackup", Crypto.backupWrap(priv, newPassword)).await()
            }.isSuccess
            RecoveryResult.Ok(cloudOk)
        } catch (e: Exception) {
            Log.e("TikuGate", "recovery restore: local save failed", e)
            RecoveryResult.Unavailable("the recovery key opened your journal but it couldn't be saved on this phone")
        }
    }

    /** Load the local device-wrapped identity; false when this is a new device. */
    fun loadLocalIdentity(ctx: Context): Boolean {
        val sp = securePrefs(ctx)
        val iv = sp.getString("idk_iv", null); val ct = sp.getString("idk_ct", null)
        if (iv == null || ct == null) return false
        return try {
            myPrivBytes = Crypto.deviceUnwrap(iv, ct)
            true
        } catch (e: Exception) { false }
    }

    /** Restore outcomes — kept distinct so the UI never reports an internal
     *  failure (no backup, server refusal, offline) as a wrong password. */
    sealed interface RestoreResult {
        data object Ok : RestoreResult
        data object WrongPassword : RestoreResult
        data class Unavailable(val why: String) : RestoreResult
    }

    /**
     * Restore identity from the password-wrapped backup. A genuinely wrong
     * password -> [RestoreResult.WrongPassword] (recovery without it is
     * impossible, by design); a missing backup or a failed fetch ->
     * [RestoreResult.Unavailable] with the plain reason (owner Bug 0).
     */
    suspend fun restoreFromBackup(ctx: Context, password: String): RestoreResult {
        val blob = try {
            backupBlob()
        } catch (e: Exception) {
            Log.e("TikuGate", "restore: backup fetch failed", e)
            return RestoreResult.Unavailable(sendFailureReason(e))
        } ?: return RestoreResult.Unavailable("no backup was found for this account")
        val priv = try {
            Crypto.backupUnwrap(blob, password)
        } catch (e: Exception) {
            return RestoreResult.WrongPassword
        }
        return try {
            Crypto.privateKeyFromPkcs8(priv) // validates the key material
            myPrivBytes = priv
            val (iv, ct) = Crypto.deviceWrap(priv)
            securePrefs(ctx).edit().putString("idk_iv", iv).putString("idk_ct", ct)
                .putString("idk_uid", uid)
                .putString("pw_hash", Crypto.passwordHash(password)).apply()
            RestoreResult.Ok
        } catch (e: Exception) {
            Log.e("TikuGate", "restore: local save failed", e)
            RestoreResult.Unavailable("the backup opened but couldn't be saved on this phone")
        }
    }

    /** True when this device holds a Keystore-wrapped identity — the
     *  precondition for the Google-gated password reset (owner Bug 0). */
    fun hasLocalIdentity(ctx: Context): Boolean {
        val sp = securePrefs(ctx)
        return sp.getString("idk_iv", null) != null && sp.getString("idk_ct", null) != null
    }

    /** The uid the local identity was created for ("" for pre-round-3 installs). */
    fun localIdentityUid(ctx: Context): String =
        securePrefs(ctx).getString("idk_uid", "") ?: ""

    /**
     * RESCUE PATH (owner Bug 0): re-wrap the EXISTING local identity under a
     * new password and re-upload the cloud backup. The caller (reset screen)
     * must already have re-authenticated the SAME Google account and checked
     * the uid against this identity. The local key is device-Keystore wrapped
     * — password-independent — so history survives the reset intact.
     * Returns the cloud-backup update success as the value.
     */
    suspend fun resetBackupPassword(ctx: Context, newPassword: String): Result<Boolean> {
        return try {
            if (myPrivBytes == null) loadLocalIdentity(ctx)
            val priv = myPrivBytes ?: return Result.failure(
                IllegalStateException("No journal key found on this phone."))
            val blob = Crypto.backupWrap(priv, newPassword)
            val hash = Crypto.passwordHash(newPassword)
            securePrefs(ctx).edit().putString("pw_hash", hash)
                .putString("idk_uid", uid).apply()
            // self-verify the just-saved verifier before claiming success
            val stored = securePrefs(ctx).getString("pw_hash", null)
            if (stored != hash || !Crypto.passwordVerify(newPassword, hash)) {
                return Result.failure(
                    IllegalStateException("Couldn't save the new password on this phone."))
            }
            val cloudOk = runCatching {
                db.collection(Schema.Users.COLL).document(uid).update("keyBackup", blob).await()
            }.isSuccess
            Result.success(cloudOk)
        } catch (e: Exception) { Result.failure(e) }
    }

    /**
     * ROUND 10 — START FRESH AFTER KEY LOSS (forgot-password parity, Mode F).
     * The caller has ALREADY re-authenticated the same Google account and
     * bound it to this uid (ResetPasswordScreen stage 0). This phone holds
     * no local identity and the journal password is gone, so the cloud
     * keyBackup can never be opened again — the only way forward is to
     * retire it: delete keyBackup + publicKey from MY OWN user doc (the
     * users rule allows exactly this write), wipe every local remnant
     * (device-wrapped identity keys, password verifier, in-RAM key
     * material), and let the caller route into the normal fresh-journal
     * onboarding, where finishNewUser creates a brand-new keypair +
     * password + backup. The account and username survive untouched;
     * existing chats stay on the server as ciphertext that no key can
     * ever open again — the reset screen says so before this ever runs.
     * ROUND 50: the reset screen additionally gates its button behind
     * an unticked-by-default confirmation checkbox ("I understand:
     * start fresh — my old chats will never open again, on any phone")
     * — after the owner's build-84 key loss, a single tap on a
     * warning screen was judged too easy a way through this door.
     */
    suspend fun startFreshAfterKeyLoss(ctx: Context): Result<Unit> {
        return try {
            if (uid.isEmpty()) return Result.failure(IllegalStateException("Not signed in."))
            db.collection(Schema.Users.COLL).document(uid).update(mapOf(
                "keyBackup" to FieldValue.delete(),
                "publicKey" to FieldValue.delete(),
                // ROUND 51: the recovery wrap of the retired key goes
                // too (finishNewUser's set() would overwrite it anyway;
                // deleting keeps "retired" true at every instant).
                "keyRecovery" to FieldValue.delete(),
            )).await()
            securePrefs(ctx).edit()
                .remove("idk_iv").remove("idk_ct").remove("idk_uid").remove("pw_hash")
                .apply()
            runCatching { myPrivBytes?.fill(0) }
            myPrivBytes = null
            convKeyCache.clear()
            Log.d("TikuGate", "start-fresh after key loss completed for uid $uid")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e("TikuGate", "startFreshAfterKeyLoss failed", e)
            Result.failure(e)
        }
    }

    /** New user: generate identity, claim username, write user doc + backup. */
    suspend fun finishNewUser(ctx: Context, password: String, username: String, avatarBytes: ByteArray?): Result<Unit> {
        return try {
            if (password.isEmpty()) {
                return Result.failure(IllegalStateException(
                    "Setup password missing — go back and set your password again."))
            }
            // ROUND 5 HARD GUARD: if this account already has a journal in
            // the cloud (a user doc carrying a public key / key backup), fresh
            // setup is IMPOSSIBLE — the set() below would overwrite keyBackup
            // and publicKey with a brand-new keypair, and every existing chat
            // would become undecryptable forever. Fail closed: even a FAILED
            // fetch aborts setup (the outer catch turns it into a failure),
            // never an overwrite on a guess.
            val existingDoc = db.collection(Schema.Users.COLL).document(uid).get().await()
            if (existingDoc.exists()) {
                val hasBackup = existingDoc.get("keyBackup") != null
                val hasPubKey = !existingDoc.getString("publicKey").isNullOrEmpty()
                if (hasBackup || hasPubKey) throw ExistingJournalException()
            }
            val u = username.lowercase()
            db.runTransaction { tx ->
                val claimRef = db.collection(Schema.Users.USERNAME_CLAIM).document(u)
                val claim = tx.get(claimRef)
                if (claim.exists()) {
                    // My OWN claim must never dead-end me (round 5): an earlier
                    // setup may have claimed the name and stopped before the
                    // user doc landed. Only someone ELSE's claim is "taken".
                    if (claim.getString("uid") != uid)
                        throw IllegalStateException("@$u is taken")
                } else {
                    tx.set(claimRef, mapOf("uid" to uid, "at" to FieldValue.serverTimestamp()))
                }
            }.await()
            val kp = Crypto.generateIdentity()
            val priv = kp.private.encoded
            myPrivBytes = priv
            val blob = Crypto.backupWrap(priv, password)
            // ROUND 51: every NEW journal also gets a recovery wrap of
            // the SAME key from birth — a forgotten password must never
            // again be a death sentence for the chats. The code is
            // stashed for its one-time display only AFTER the doc
            // (carrying the blob) has actually landed.
            val recCode = Crypto.generateRecoveryCode()
            val recBlob = Crypto.recoveryWrap(priv, recCode)
            val (iv, ct) = Crypto.deviceWrap(priv)
            val sp = securePrefs(ctx)
            // BUG-0 GUARD: the create-password step already saved + self-verified
            // a verifier for THIS password. Never silently overwrite it with a
            // hash of a different string — if the handed-over password doesn't
            // match the saved verifier, setup stops loudly instead of bricking
            // the account behind a "wrong password" the user never chose.
            val priorHash = sp.getString("pw_hash", null)
            if (priorHash != null && Crypto.hashWellFormed(priorHash) &&
                !Crypto.passwordVerify(password, priorHash)) {
                return Result.failure(IllegalStateException(
                    "Setup password mismatch — go back and set your password again."))
            }
            val newHash = Crypto.passwordHash(password)
            sp.edit().putString("idk_iv", iv).putString("idk_ct", ct)
                .putString("idk_uid", uid)
                .putString("pw_hash", newHash).apply()
            if (sp.getString("pw_hash", null) != newHash ||
                !Crypto.passwordVerify(password, newHash)) {
                return Result.failure(IllegalStateException(
                    "Couldn't save your password on this phone — please try again."))
            }
            val photoData = avatarBytes?.let {
                BitmapFactory.decodeByteArray(it, 0, it.size)?.let { b -> MediaStore.compressAvatar(b) }
            } ?: ""
            myPerson = Person(uid = uid, name = u, username = u,
                photoBitmap = photoData.takeIf { it.isNotEmpty() }?.let { MediaStore.decodeBitmap(it) })
            db.collection(Schema.Users.COLL).document(uid).set(mapOf(
                "username" to u, "displayName" to u, "photoData" to photoData,
                "publicKey" to Crypto.publicKeyB64(kp), "keyBackup" to blob,
                // ROUND 51: additive sibling — old builds ignore it.
                "keyRecovery" to recBlob,
                "online" to true, "lastSeen" to FieldValue.serverTimestamp(),
                // ROUND 88: new accounts get a heartbeat stamp from birth.
                "hbAt" to FieldValue.serverTimestamp(),
                // round 4: live username search fields (prefix + token queries)
                "usernameNorm" to SearchNorm.norm(u),
                "nameTokens" to SearchNorm.tokens(u, u),
            )).await()
            AppState.pendingRecoveryCode = recCode
            Result.success(Unit)
        } catch (e: Exception) { Result.failure(e) }
    }

    /** True only when the name is claimed by SOMEONE ELSE. My own claim must
     *  never read as "taken" to me (round 5: the same-uid re-claim dead-end —
     *  the setup screen showed the owner his own username as unavailable). */
    suspend fun usernameTaken(u: String): Boolean {
        val claim = db.collection(Schema.Users.USERNAME_CLAIM).document(u.lowercase()).get().await()
        return claim.exists() && claim.getString("uid") != uid
    }

    /**
     * ROUND 8 — CHANGE USERNAME (Me ▸ Edit profile). One transaction:
     * claim `usernames/{new}`, update the user doc (username + displayName,
     * which doubles as the profile name exactly like signup, plus the live
     * search fields), and free `usernames/{old}` — the rules allow deleting
     * ONLY your own claim, so a name held by anyone else fails the whole
     * transaction cleanly with "@x is taken" and nothing changes. Chats key
     * on uid everywhere (chat ids, members, message senders), so a rename
     * cannot break a single conversation.
     */
    suspend fun changeUsername(newRaw: String): Result<Unit> {
        val new = newRaw.lowercase().trim()
        if (new.length < 3) return Result.failure(IllegalStateException("At least 3 characters."))
        if (!new.all { it.isLetterOrDigit() || it == '.' || it == '_' })
            return Result.failure(IllegalStateException("Letters, numbers, dots and underscores only."))
        val me = uid
        if (me.isEmpty()) return Result.failure(IllegalStateException("Not signed in."))
        return try {
            db.runTransaction { tx ->
                val newClaimRef = db.collection(Schema.Users.USERNAME_CLAIM).document(new)
                val claim = tx.get(newClaimRef)
                if (claim.exists() && claim.getString("uid") != me)
                    throw IllegalStateException("@$new is taken")
                val userRef = db.collection(Schema.Users.COLL).document(me)
                val current = tx.get(userRef).getString("username").orEmpty()
                if (current == new) return@runTransaction Unit
                if (!claim.exists()) {
                    tx.set(newClaimRef, mapOf("uid" to me, "at" to FieldValue.serverTimestamp()))
                }
                tx.update(userRef, mapOf(
                    "username" to new,
                    "displayName" to new,
                    "usernameNorm" to SearchNorm.norm(new),
                    "nameTokens" to SearchNorm.tokens(new, new),
                ))
                if (current.isNotEmpty()) {
                    tx.delete(db.collection(Schema.Users.USERNAME_CLAIM).document(current))
                }
                Unit
            }.await()
            myPerson = myPerson.copy(username = new, name = new)
            AppState.myUsername = new
            Log.d("TikuProfile", "username changed to @$new")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e("TikuProfile", "changeUsername to @$new failed", e)
            Result.failure(e)
        }
    }

    /** ROUND 8 — CHANGE PROFILE PHOTO (Me ▸ Edit profile): the same
     *  photoData pipeline as signup (compressAvatar → base64 on the user
     *  doc), so every peer surface picks it up through the normal profile
     *  fetch. */
    suspend fun updateProfilePhoto(bmp: Bitmap): Result<Unit> {
        return try {
            if (uid.isEmpty()) throw IllegalStateException("Not signed in.")
            val data = MediaStore.compressAvatar(bmp)
            db.collection(Schema.Users.COLL).document(uid).update("photoData", data).await()
            val decoded = MediaStore.decodeBitmap(data)
            myPerson = myPerson.copy(photoBitmap = decoded)
            AppState.myAvatar = decoded
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e("TikuProfile", "updateProfilePhoto failed", e)
            Result.failure(e)
        }
    }

    suspend fun loadMyProfile() {
        if (uid.isEmpty()) return
        runCatching {
            val snap = db.collection(Schema.Users.COLL).document(uid).get().await()
            val photoData = snap.getString("photoData").orEmpty()
            myPerson = Person(
                uid = uid,
                name = snap.getString("displayName").orEmpty(),
                username = snap.getString("username").orEmpty(),
                photoBitmap = photoData.takeIf { it.isNotEmpty() }?.let { MediaStore.decodeBitmap(it) },
            )
            AppState.myUsername = myPerson.username
            AppState.myAvatar = myPerson.photoBitmap
            // ROUND 4 SELF-HEAL: accounts created before live search have no
            // usernameNorm/nameTokens on their doc, so prefix/token queries
            // can't find them. The owner write is rule-allowed (users/{uid}
            // write = own uid), so top the fields up on sign-in if missing.
            val uname = snap.getString("username").orEmpty()
            if (uname.isNotEmpty() && snap.getString("usernameNorm") == null) {
                scope.launch {
                    runCatching {
                        db.collection(Schema.Users.COLL).document(uid).update(mapOf(
                            "usernameNorm" to SearchNorm.norm(uname),
                            "nameTokens" to SearchNorm.tokens(uname, snap.getString("displayName").orEmpty()),
                        )).await()
                        Log.d("TikuSearch", "self-healed search fields for @$uname")
                    }
                }
            }
        }
    }

    suspend fun lookupPerson(username: String): Person? {
        val claim = db.collection(Schema.Users.USERNAME_CLAIM).document(username.lowercase()).get().await()
        val peerUid = claim.getString("uid") ?: return null
        if (peerUid == uid) return null
        return fetchPerson(peerUid)
    }

    /** Build a Person from a users/{uid} snapshot (shared by fetch + search);
     *  keeps the profile and public-key caches in sync, like fetchPerson. */
    private fun personFromDoc(doc: com.google.firebase.firestore.DocumentSnapshot): Person {
        val peerUid = doc.id
        val photoData = doc.getString("photoData").orEmpty()
        val p = Person(
            uid = peerUid,
            name = doc.getString("displayName").orEmpty().ifEmpty { doc.getString("username").orEmpty() },
            username = doc.getString("username").orEmpty(),
            emoji = "🙂",
            colorArgb = avatarColorFor(peerUid),
            photoBitmap = photoData.takeIf { it.isNotEmpty() }?.let { MediaStore.decodeBitmap(it) },
            online = doc.getBoolean("online") == true,
            lastSeenMs = doc.getTimestamp("lastSeen")?.toDate()?.time ?: 0L,
            hbAtMs = doc.getTimestamp("hbAt")?.toDate()?.time ?: 0L,
        )
        doc.getString("publicKey")?.let { if (it.isNotEmpty()) publicKeyCache[peerUid] = it }
        profileCache[peerUid] = p
        return p
    }

    /**
     * LIVE USERNAME SEARCH (round 4, item 4). Two Firestore queries, merged +
     * deduped, self excluded:
     *  1. prefix range on usernameNorm — "abu" finds abu, abu_saalim, … and
     *     the normalized full form makes "abu saalim" / "ABU_SAALIM" hit
     *     abu_saalim exactly (norm strips spaces/underscores/case).
     *  2. array-contains on nameTokens for each typed word-part — "saalim"
     *     alone finds abu_saalim by its name token.
     * Exact-normalized matches rank first, then prefix hits, then token-only
     * hits. Empty normalized query returns NOTHING (never a user dump).
     * Rules: users docs are readable by any signed-in user — no rules change.
     */
    suspend fun searchPeople(raw: String): List<Person> {
        val q = SearchNorm.norm(raw)
        if (q.isEmpty() || uid.isEmpty()) return emptyList()
        val byId = LinkedHashMap<String, Person>()
        runCatching {
            val snap = db.collection(Schema.Users.COLL)
                .whereGreaterThanOrEqualTo("usernameNorm", q)
                .whereLessThanOrEqualTo("usernameNorm", q + "\uf8ff")
                .limit(12).get().await()
            snap.documents.forEach { d -> if (d.id != uid) byId[d.id] = personFromDoc(d) }
        }.onFailure { Log.e("TikuSearch", "prefix query failed for '$raw'", it) }
        val parts = raw.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }
        for (part in parts) {
            runCatching {
                val snap = db.collection(Schema.Users.COLL)
                    .whereArrayContains("nameTokens", part)
                    .limit(12).get().await()
                snap.documents.forEach { d -> if (d.id != uid && d.id !in byId) byId[d.id] = personFromDoc(d) }
            }.onFailure { Log.e("TikuSearch", "token query failed for part '$part'", it) }
        }
        return byId.values.sortedWith(
            compareByDescending<Person> { SearchNorm.norm(it.username) == q }
                .thenBy { it.username },
        ).take(15)
    }

    private suspend fun fetchPerson(peerUid: String): Person {
        profileCache[peerUid]?.let { return it }
        val snap = db.collection(Schema.Users.COLL).document(peerUid).get().await()
        val photoData = snap.getString("photoData").orEmpty()
        val p = Person(
            uid = peerUid,
            name = snap.getString("displayName").orEmpty().ifEmpty { snap.getString("username").orEmpty() },
            username = snap.getString("username").orEmpty(),
            emoji = "🙂",
            colorArgb = avatarColorFor(peerUid),
            photoBitmap = photoData.takeIf { it.isNotEmpty() }?.let { MediaStore.decodeBitmap(it) },
            online = snap.getBoolean("online") == true,
            lastSeenMs = snap.getTimestamp("lastSeen")?.toDate()?.time ?: 0L,
            hbAtMs = snap.getTimestamp("hbAt")?.toDate()?.time ?: 0L,
        )
        snap.getString("publicKey")?.let { if (it.isNotEmpty()) publicKeyCache[peerUid] = it }
        profileCache[peerUid] = p
        return p
    }

    private fun avatarColorFor(peerUid: String): Int {
        val palette = listOf(0xFFB95B72, 0xFFB07A5C, 0xFF7D6FA8, 0xFF4F8F7E, 0xFF5B86B8, 0xFF9A6B8A)
        return palette[(peerUid.hashCode() and Int.MAX_VALUE) % palette.size].toInt()
    }

    private suspend fun convKey(chatId: String, peerUid: String): SecretKey {
        convKeyCache[chatId]?.let { return it }
        val priv = myPrivBytes ?: throw IllegalStateException("Identity not loaded")
        val peerPub = publicKeyCache[peerUid] ?: run {
            fetchPerson(peerUid); publicKeyCache[peerUid]
        } ?: throw IllegalStateException("Peer public key missing")
        // ROUND 95: myUid(), never raw auth uid — auth can momentarily
        // be "" while restoring, and a key derived with an empty salt
        // half encrypts sends the peer can NEVER decrypt. Refuse to
        // derive/cache instead (callers treat the throw as not-ready).
        val me = myUid()
        if (me.isEmpty()) throw IllegalStateException("Identity uid not ready")
        val key = Crypto.conversationKey(priv, peerPub, me, peerUid)
        convKeyCache[chatId] = key
        return key
    }

    /**
     * Non-throwing conversation-key derivation. The v1 crash: this derivation ran
     * unguarded inside the messages snapshot listener on a handler-less Main scope —
     * the first failure (peer key not cached yet for a brand-new searched chat, a
     * transient fetch error, undecryptable key material) killed the whole process.
     * Callers must treat null as "keys not ready yet", never as fatal.
     */
    private suspend fun convKeyOrNull(chatId: String, peerUid: String): SecretKey? =
        runCatching { convKey(chatId, peerUid) }.getOrNull()

    /** ROUND 58 — true while [chatId]'s chat screen is open in this
     *  process (the build-90 open-chat set the preview/open listeners
     *  already key on). TikuFcmService reads it for push suppression:
     *  a push for the exact chat he is looking at never posts. */
    fun isChatOpen(chatId: String): Boolean = openChatIds.contains(chatId)

    /** ROUND 58 — the FCM service's decrypt path: the SAME machinery
     *  the deleted alert service's cold bootstrap used — the caller
     *  ([TikuFcmService]) loads the device-wrapped identity via
     *  [loadLocalIdentity] (which fills myPrivBytes; no journal
     *  password is involved), then this derives the conversation key
     *  through [convKeyOrNull] (ECDH + HKDF, peer public key fetched
     *  and cached exactly as the in-app paths do) and opens the
     *  payload with Crypto.decryptText. Null on ANY failure — missing
     *  identity, peer key not ready, retired-key ciphertext — and the
     *  caller falls back to a generic notification body. There is no
     *  second crypto path: this is the one derivation every read in
     *  the app uses. */
    suspend fun decryptForNotify(chatId: String, peerUid: String, ct: String, iv: String): String? =
        runCatching {
            val key = convKeyOrNull(chatId, peerUid) ?: return null
            Crypto.decryptText(key, iv, ct)
        }.getOrNull()

    // ================= LISTENERS =================
    private var threadsReg: ListenerRegistration? = null
    /** Round 5: bounded re-attach attempts when a threads snapshot had to skip
     *  chats whose peer profile fetch failed transiently (see start()). */
    private var threadsRetryCount = 0
    /** Round 6: bounded re-attach attempts after a threads-listener ERROR
     *  (see start() — an errored listener is dead and must never blank state). */
    private var threadsErrorRetries = 0
    private var msgsReg: ListenerRegistration? = null
    private val callsRegs = mutableMapOf<String, ListenerRegistration>()
    /** Round 6: per-chat lightweight preview listeners (bug 3, second layer):
     *  keep every unopened chat's last messages + unread count live so the
     *  chat list shows a real preview/badge without the chat ever being opened. */
    private val previewRegs = mutableMapOf<String, ListenerRegistration>()
    private var readPrefs: android.content.SharedPreferences? = null
    private val openChatIds = mutableSetOf<String>()
    /** ROUND 20: per-chat unread count captured at open time (see
     *  ChatThread.unreadAtOpen). openThread writes it BEFORE markRead can
     *  zero the badge; the threads listener's from-scratch rebuild reads
     *  it back from here so a snapshot landing mid-open can never wipe
     *  the value the chat screen is about to pin its divider from. */
    private val unreadAtOpenCache = mutableMapOf<String, Int>()

    // ================= ROUND 8 — INCREMENTAL MESSAGES + PAGINATION =========
    // The old attachMessages loaded the chat's ENTIRE history (no limit) and
    // re-decrypted EVERY doc on EVERY snapshot — including re-downloading
    // every image's chunks and every voice file, plus extra chat-doc reads
    // for typing/clear watermarks. On a long chat that is the crash + jank
    // the owner reported, and the receive-path latency of item 7a.
    // Now: the live listener covers only the newest [PAGE_SIZE] messages and
    // applies DocumentChanges INCREMENTALLY into [msgCache] (decrypting only
    // what actually changed; a metadata-only change to a media message reuses
    // its in-memory payload). Older pages load on demand (loadOlder).
    private val PAGE_SIZE = 60L
    /** chatId -> (docId -> decrypted server message), insertion-ordered. */
    private val msgCache = mutableMapOf<String, LinkedHashMap<String, TikuMessage>>()
    private val hasOlderCache = mutableMapOf<String, Boolean>()
    private val loadingOlder = mutableSetOf<String>()
    /** ROUND 44: chatId -> last AI-image expiry sweep instant (see
     *  [sweepExpiredAiImages]). In-memory on purpose: the guard only
     *  keeps the snapshot hot paths cheap — a fresh session simply
     *  re-checks every chat it loads. */
    private val aiSweepAt = mutableMapOf<String, Long>()
    /** chatId -> my clearedBefore watermark, fed by the threads listener
     *  (the chat doc rides that snapshot — no per-snapshot get() anymore). */
    private val clearedBeforeCache = mutableMapOf<String, Long>()
    // ================= ROUND 33 — HIDE RECOVERY REGISTRY =================
    /** Every message this device has decrypted whose doc carries MY uid
     *  in deletedFor (key "chatId|msgId"), with the decrypted copy.
     *  decryptDoc is the ONE funnel every loaded message passes through
     *  (open-chat pages AND the 40-message preview windows), so this map
     *  is the enumeration of my delete-for-me hides — the data behind
     *  the owner's "Hidden by me" page (OwnerExtras.kt). Session-scoped:
     *  cleared in start(), rebuilt by the listeners; entries drop out
     *  the moment a decrypt shows the doc no longer hides the message. */
    private val hiddenLock = Any()
    private val hiddenCopies = LinkedHashMap<String, HiddenMessage>()

    private fun noteHidden(chatId: String, m: TikuMessage) {
        synchronized(hiddenLock) {
            val k = "$chatId|${m.id}"
            if (m.deletedForMe) hiddenCopies[k] = HiddenMessage(chatId, m)
            else hiddenCopies.remove(k)
        }
    }
    // ---- ROUND 14: requests / hide / block / notes ----
    /** chatId -> my acceptedFor / hiddenFor stamps (ms), fed by the threads
     *  listener exactly like clearedBeforeCache. */
    private val acceptedForCache = mutableMapOf<String, Long>()
    private val hiddenForCache = mutableMapOf<String, Long>()
    /** ROUND 52: chatId -> my archivedFor stamp (ms), fed by the threads
     *  listener exactly like hiddenForCache; and the chatIds whose calls
     *  I muted (chat doc mutedCallsFor contains my uid), read by the
     *  incoming-call paths — the watcher and the reconcile pass — which
     *  run off listener callbacks, not off thread objects. */
    private val archivedForCache = mutableMapOf<String, Long>()
    private val callsMutedCache = mutableSetOf<String>()
    /** ROUND 52: pull-to-refresh completions waiting for the next
     *  applied threads snapshot (see refreshThreads). */
    private val refreshCallbacks = mutableListOf<() -> Unit>()
    /** My blocked uids (users/{me}.blockedUids), fed by the my-doc listener. */
    private var blockedCache: Set<String> = emptySet()
    private var myDocReg: com.google.firebase.firestore.ListenerRegistration? = null
    private val noteRegs = mutableMapOf<String, com.google.firebase.firestore.ListenerRegistration?>()
    // ROUND 62 (Bug C): note-heart derivation state. The deployed
    // rules allow a user to write ONLY their own users/{uid} doc, so
    // a heart can never be written onto the note OWNER's doc (the
    // pre-62 toggleNoteHeart did exactly that and was denied every
    // time). Instead each user stores the hearts they GAVE on their
    // OWN doc as `noteLikes` (ownerUid -> that note's noteAt ms —
    // keying to the note's timestamp means a stale like can never
    // attach itself to the owner's NEXT note), and every client
    // derives a note's hearts from the docs it already listens to:
    // [noteBase] holds each owner's raw note (with its legacy
    // noteHearts), [noteLikesByUser] each seen user's given-likes.
    private val noteBase = mutableMapOf<String, NoteUi>()
    private val noteLikesByUser = mutableMapOf<String, Map<String, Long>>()

    /** ROUND 14 derivation — a thread is a REQUEST when the partner has sent
     *  at least one message, I have sent none, and I never accepted it
     *  (acceptedFor[me] on the chat doc; threads I started count as accepted
     *  because startThreadWith/ensureChatDoc is only reached by my action —
     *  the acceptedFor stamp is written on accept; a thread with NO messages
     *  yet is never a request). */
    /** ROUND 50: chatIds where an outgoing message of mine has EVER
     *  been observed this session — any window, either list path.
     *  Feeds [deriveIsRequest]: a thread I have written in can never
     *  (re)become a "request" just because the currently visible
     *  window — the newest-40 preview, or the post-Clear-chat filtered
     *  set — happens to hold none of my messages right now. That flip
     *  moved a live chat out of the main list into Requests (the
     *  owner's "message gaya, chat gayab" report: after Clear chat,
     *  one partner reply was enough). Session-scoped like the other
     *  derivation caches; cleared with them at lock / sign-out. */
    private val everOutgoing = mutableSetOf<String>()

    private fun deriveIsRequest(
        id: String, msgs: List<TikuMessage>, accepted: Boolean,
        hasOutgoingAny: Boolean = false,
    ): Boolean {
        if (hasOutgoingAny || msgs.any { it.me }) everOutgoing += id
        if (accepted || id in everOutgoing) return false
        if (msgs.isEmpty()) return false
        return msgs.any { !it.me }
    }

    /** Hidden = I hid it and NO message — the partner's or MINE — is
     *  newer than the hide stamp. A new partner message resurfaces the
     *  thread (the original spec semantics); ROUND 53 adds the twin
     *  rule: a message I send after hiding resurfaces it too — the
     *  owner deletes a chat from the list, later searches the person,
     *  messages them, and the chat must be back in the list and stay
     *  there (until he deletes it again). The send funnels also lift
     *  the hide on the doc itself (see liftHideOnSend); this
     *  direction-agnostic derivation is what makes every rebuild path
     *  agree even before that write lands — or if it ever fails. */
    /** ROUND 50: [newestIncomingMs] lets a caller pass the newest
     *  incoming stamp from the RAW snapshot docs — a partner message
     *  that exists server-side but sits outside the decrypted preview
     *  window (or was filtered from it) must still un-hide the thread;
     *  the server doc existing is what counts, not what the window
     *  happened to decrypt. ROUND 53: [newestOutgoingMs] is the same
     *  raw truth for MY docs — my just-sent message un-hides even when
     *  the preview window filtered it out or hasn't decrypted it yet. */
    private fun deriveHidden(
        id: String, msgs: List<TikuMessage>,
        newestIncomingMs: Long = 0L, newestOutgoingMs: Long = 0L,
    ): Boolean {
        val h = hiddenForCache[id] ?: 0L
        if (h <= 0L) return false
        if (newestIncomingMs > h || newestOutgoingMs > h) return false
        return msgs.none { it.tsMs > h }
    }

    /** ROUND 52: archived = I archived it and the partner has not sent
     *  a NEWER message since — the exact deriveHidden rule over the
     *  archivedFor stamp, so a new incoming message un-archives the
     *  chat automatically (owner's spec for the Archived list). */
    private fun deriveArchived(id: String, msgs: List<TikuMessage>, newestIncomingMs: Long = 0L): Boolean {
        val a = archivedForCache[id] ?: 0L
        if (a <= 0L) return false
        if (newestIncomingMs > a) return false
        return msgs.none { !it.me && it.tsMs > a }
    }
    /** Pinned chats (round 8): a per-user LOCAL view preference. */
    private var pinPrefs: android.content.SharedPreferences? = null

    fun lastRead(threadId: String): Long = readPrefs?.getLong("read_$threadId", 0L) ?: 0L

    /**
     * ROUND 8 (item B1) — the read anchor is the NEWEST SERVER TIMESTAMP
     * actually rendered, never the device wall clock. Message `ts` is a
     * Firestore serverTimestamp, so comparing it against
     * System.currentTimeMillis() mixed two clocks: a phone running behind
     * the server left already-read messages "unread" forever (badge never
     * cleared); a phone running ahead swallowed brand-new messages (badge
     * never counted). Anchoring to the newest server-ts message seen makes
     * `tsMs > lastRead` an exact same-clock comparison. Optimistic locals
     * are excluded (their tsMs IS device time) — only SENT (server-backed)
     * messages qualify. Monotonic: never decreases; written with commit()
     * only when it advances, so a kill right after reading can't resurrect
     * the badge on the next launch.
     */
    fun markRead(threadId: String) {
        // ROUND 33 — GHOST READ (owner-only): while the owner's ghost
        // toggle is on, the local read watermark must NOT advance
        // either — his chats keep showing unread to HIM, the honest
        // twin of not sending Seen (see markIncomingSeen). GhostStore
        // .enabled self-gates on OwnerState.isOwner, so for every other
        // account this line never fires.
        if (GhostStore.enabled(appCtx)) return
        val newest = AppState.thread(threadId)?.messages
            ?.filter { it.status == SendStatus.SENT }
            ?.maxOfOrNull { it.tsMs } ?: 0L
        val prev = lastRead(threadId)
        val anchor = maxOf(prev, newest)
        if (anchor > prev) {
            readPrefs?.edit()?.putLong("read_$threadId", anchor)?.commit()
        }
    }

    fun start(ctx: Context) {
        appCtx = ctx.applicationContext
        // ROUND 30: the owner's local vault index loads with the engine
        // (its writes stay gated on OwnerState.isOwner at every call site).
        OwnerVault.init(ctx)
        // ROUND 33: the hide-recovery registry is session-scoped — a new
        // sign-in starts empty and the listeners rebuild it.
        synchronized(hiddenLock) { hiddenCopies.clear() }
        readPrefs = ctx.getSharedPreferences("tiku_read", Context.MODE_PRIVATE)
        pinPrefs = ctx.getSharedPreferences("tiku_pins", Context.MODE_PRIVATE)
        if (uid.isEmpty()) return
        listenersActive = true
        threadsReg?.remove()
        // ROUND 6 — BUGS 2+3 SHARED ROOT CAUSE (proven server-side before this
        // round): this query used to add .orderBy("updatedAt", DESCENDING).
        // array-contains + orderBy on a DIFFERENT field requires a composite
        // index; the project has none, and a live probe (Firestore runQuery
        // executed AS two different users) returned FAILED_PRECONDITION
        // "The query requires an index" for BOTH. The snapshot listener thus
        // ERRORED on attach — and the old handler ignored the error param,
        // treated the null snapshot as "no chats", assigned an EMPTY list and
        // resynced the call watchers to the empty set. Consequences, exactly
        // as the owner reported: (bug 3) server chats never reached the list —
        // only rows inserted locally by search→open survived, (bug 2) no
        // ringing watcher was ever attached, so incoming calls never rang.
        // Fix: query on members ONLY (automatic single-field index) and sort
        // by updatedAt here, client-side. (Creating the composite index via
        // the Admin API was also attempted — the service account lacks
        // index-admin permission, HTTP 403 — so the client must not depend
        // on it anyway.)
        threadsReg = db.collection(Schema.Chats.COLL)
            .whereArrayContains("members", uid)
            .addSnapshotListener { snap, err ->
                if (err != null) {
                    // An errored listener is REMOVED by Firestore — and an
                    // error must NEVER blank the list or detach the call
                    // watchers. Keep current state; re-attach a few times.
                    Log.e("TikuChat", "threads listener error — keeping current list/watchers", err)
                    if (threadsErrorRetries < 3) {
                        threadsErrorRetries++
                        scope.launch { delay(3000); if (sessionLive()) start(appCtx) }
                    }
                    return@addSnapshotListener
                }
                threadsErrorRetries = 0
                scope.launch {
                    runCatching {
                        var skipped = 0
                        val built = snap?.documents?.mapNotNull { doc ->
                            @Suppress("UNCHECKED_CAST")
                            val parts = doc.get("members") as? List<String> ?: return@mapNotNull null
                            val peerUid = parts.firstOrNull { it != uid } ?: return@mapNotNull null
                            val existing = AppState.thread(doc.id)
                            // transient profile-fetch failure must NOT drop the thread from
                            // under an open ChatScreen — fall back to the known person.
                            val peer = runCatching { fetchPerson(peerUid) }.getOrNull()
                                ?: existing?.person ?: run {
                                    // ROUND 50: NEVER drop the row. A
                                    // transient profile-fetch failure
                                    // (offline, slow network) used to
                                    // remove the whole chat from the
                                    // list — after 2 retries, for the
                                    // rest of the session — which is
                                    // exactly the owner's "chat gayab"
                                    // report. The row now stands on a
                                    // placeholder person (blank name —
                                    // the UI falls back to the username,
                                    // then to "Tiku") and the failure
                                    // still counts into the self-heal
                                    // re-attach below, so the real
                                    // profile replaces the placeholder
                                    // as soon as any fetch succeeds.
                                    skipped++
                                    Person(
                                        uid = peerUid, name = "", username = "",
                                        emoji = "🙂", colorArgb = avatarColorFor(peerUid),
                                    )
                                }
                            val ts = doc.getTimestamp("updatedAt")?.toDate()?.time ?: 0L
                            // round 6: the peer's nickname lives on the chat
                            // doc, keyed by the nickname OWNER's uid (the peer).
                            @Suppress("UNCHECKED_CAST")
                            val nickMap = doc.get("nicknames") as? Map<String, Any?>
                            val nickname = (nickMap?.get(peerUid) as? String)?.takeIf { it.isNotBlank() }
                            // ROUND 8: the chat doc rides THIS snapshot — harvest
                            // the fields attachMessages used to re-fetch with a
                            // get() on every messages snapshot (peer typing state
                            // + my clearedBefore watermark) at zero extra reads.
                            @Suppress("UNCHECKED_CAST")
                            val typingMap = doc.get("typing") as? Map<String, Any?>
                            // ROUND 22: the peer's typing entry is an
                            // epoch-ms stamp (freshness judged reader-
                            // side against the 5 s window). A legacy
                            // Boolean from a pre-round-22 peer carries
                            // no stamp to age: true counts as fresh on
                            // the snapshot that carries it (that client
                            // still clears its own entry), false as off.
                            val peerTypingAt = when (val rawTyping = typingMap?.get(peerUid)) {
                                is Number -> rawTyping.toLong()
                                is Boolean -> if (rawTyping) System.currentTimeMillis() else 0L
                                else -> 0L
                            }
                            AppState.setPeerTypingAt(doc.id, peerTypingAt)
                            @Suppress("UNCHECKED_CAST")
                            val cbMap = doc.get("clearedBefore") as? Map<String, Any?>
                            clearedBeforeCache[doc.id] = (cbMap?.get(uid) as? Number)?.toLong() ?: 0L
                            // ROUND 14: request/hide stamps ride this snapshot too.
                            @Suppress("UNCHECKED_CAST")
                            val accMap = doc.get("acceptedFor") as? Map<String, Any?>
                            val accMs = (accMap?.get(uid) as? Number)?.toLong()
                                ?: (accMap?.get(uid) as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L
                            acceptedForCache[doc.id] = accMs
                            @Suppress("UNCHECKED_CAST")
                            val hidMap = doc.get("hiddenFor") as? Map<String, Any?>
                            val hidMs = (hidMap?.get(uid) as? Number)?.toLong()
                                ?: (hidMap?.get(uid) as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L
                            hiddenForCache[doc.id] = hidMs
                            // ROUND 52: the per-user list states (pin /
                            // mute messages / mute calls / archive) ride
                            // this same snapshot — additive fields, absent
                            // on every pre-52 doc, ignored by old builds.
                            @Suppress("UNCHECKED_CAST")
                            val arcMap = doc.get("archivedFor") as? Map<String, Any?>
                            val arcMs = (arcMap?.get(uid) as? Number)?.toLong()
                                ?: (arcMap?.get(uid) as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L
                            archivedForCache[doc.id] = arcMs
                            val pinnedForList = (doc.get("pinnedFor") as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                            val mutedForList = (doc.get("mutedFor") as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                            val mutedCallsForList = (doc.get("mutedCallsFor") as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                            if (uid in mutedCallsForList) callsMutedCache += doc.id else callsMutedCache -= doc.id
                            val createdMs = doc.getTimestamp("createdAt")?.toDate()?.time
                                ?: existing?.createdAtMs?.takeIf { it > 0L } ?: ts
                            // ROUND 10: per-chat details ride this same
                            // snapshot (theme, receipts, pinned messages, MY
                            // nickname) — zero extra reads, both members see
                            // the same chat-doc values.
                            val myNickname = (nickMap?.get(uid) as? String)?.takeIf { it.isNotBlank() }
                            val receiptsOffList = (doc.get("receiptsOff") as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                            val pinnedMsgsList = (doc.get("pinnedMsgs") as? List<*>)?.mapNotNull { it as? String } ?: existing?.pinnedMsgIds ?: emptyList()
                            val themeAccentVal = doc.getLong("themeAccent")?.toInt()
                            val themeWallpaperVal = doc.getLong("themeWallpaper")?.toInt()
                            val pinnedIds = pinPrefs?.getStringSet("ids", emptySet()) ?: emptySet()
                            val knownMsgs = existing?.messages ?: mutableListOf()
                            ts to ChatThread(id = doc.id, person = peer,
                                messages = knownMsgs,
                                unread = existing?.unread ?: 0,
                                time = fmtTime(ts),
                                // ROUND 52: the doc's pinnedFor wins, the
                                // legacy local pin prefs still count.
                                pinned = uid in pinnedForList || doc.id in pinnedIds,
                                // ROUND 52: message mute = the doc's
                                // mutedFor, ORed with the legacy local
                                // ThreadMuteStore so the ChatDetails
                                // toggle keeps working unchanged. This
                                // derivation is what the push gate reads
                                // (ROUND 58: TikuFcmService's muted check).
                                muted = uid in mutedForList || ThreadMuteStore.isMuted(doc.id),
                                callsMuted = uid in mutedCallsForList,
                                nickname = nickname,
                                hasOlder = existing?.hasOlder ?: (hasOlderCache[doc.id] ?: false),
                                myNickname = myNickname,
                                themeAccent = themeAccentVal,
                                themeWallpaper = themeWallpaperVal,
                                // ROUND 26: the shared wallpaper theme
                                // (missing field = Default, "").
                                themeId = doc.getString("theme") ?: "",
                                // ROUND 35: the custom-theme asset
                                // version (missing = no asset, 0).
                                themeAssetAt = doc.getTimestamp("themeAssetAt")?.toDate()?.time ?: 0L,
                                receiptsOffMine = uid in receiptsOffList,
                                pinnedMsgIds = pinnedMsgsList,
                                isRequest = deriveIsRequest(doc.id, knownMsgs, accMs > 0L),
                                createdAtMs = createdMs,
                                hiddenForMe = deriveHidden(doc.id, knownMsgs),
                                archivedForMe = deriveArchived(doc.id, knownMsgs),
                                // ROUND 20: this from-scratch rebuild must
                                // not wipe the open-time unread capture.
                                unreadAtOpen = existing?.unreadAtOpen
                                    ?: (unreadAtOpenCache[doc.id] ?: 0))
                        } ?: emptyList()
                        // client-side updatedAt DESC (the query no longer orders)
                        // ROUND 14: a blocked person's threads never surface.
                        val list = built.sortedByDescending { it.first }.map { it.second }
                            .filter { it.person.uid !in blockedCache }
                        AppState.threads.value = list
                        // ROUND 52: a pull-to-refresh waiting on this
                        // re-attach completes now — the fresh snapshot
                        // has actually been applied, spinner honesty.
                        val cbs = synchronized(refreshCallbacks) {
                            val c = refreshCallbacks.toList(); refreshCallbacks.clear(); c
                        }
                        cbs.forEach { cb -> runCatching { cb() } }
                        // ROUND 35: custom gallery themes — make sure
                        // every custom chat's encrypted photo asset is
                        // cached + published (no-ops for built-ins and
                        // for already-current caches).
                        ensureCustomThemeAssets(list)
                        // ROUND 5: a chat skipped over a transient profile-fetch
                        // failure must not stay invisible until some unrelated
                        // write re-fires this listener — on a quiet account that
                        // reads as "my chats didn't come back" after a restore.
                        // Re-attach once or twice so the initial snapshot is
                        // rebuilt with the profile fetch retried.
                        if (skipped > 0 && threadsRetryCount < 2) {
                            threadsRetryCount++
                            Log.w("TikuChat", "threads snapshot skipped $skipped chat(s) " +
                                "(peer profile fetch failed) — re-attaching listener, retry $threadsRetryCount")
                            scope.launch { delay(3000); if (sessionLive()) start(appCtx) }
                        } else if (skipped == 0) {
                            threadsRetryCount = 0
                        }
                        // incoming-call watchers + crash-residue sweep follow the thread set
                        val ids = list.map { it.id }.toSet()
                        syncCallWatchers(ids)
                        syncPreviewListeners(ids)
                        syncNoteListeners(list.map { it.person.uid }.toSet())
                        sweepStaleCalls(ids)
                        // ROUND 78 (WS-3): the thread set this drain
                        // needs now exists — offer the outbox its
                        // re-stage pass (a no-op when the box is empty
                        // or everything pending is already in flight).
                        drainOutbox()
                    }
                }
            }
        attachMyDocListener()
        // ROUND 56: the consent-based AI-share listeners ride the
        // engine session (attached here = signed-in + unlocked, or
        // the alert service's gated bootstrap; removed by stop()).
        AiShare.start()
        // ROUND 78 (WS-3): the send outbox rides the session too —
        // the connectivity callback re-drains it when a network
        // returns, and this first drain covers sends that were
        // pending when the session (re)started.
        registerNetCallback()
        drainOutbox()
    }

    // ================= CHAT-LIST PREVIEW LISTENERS (round 6, bug 3 layer 2) ====
    /** One lightweight messages listener per known chat. The threads listener
     *  alone could only build EMPTY rows (messages were populated solely by
     *  attachMessages on open) — so even a delivered row had no preview and no
     *  unread badge until the chat was opened once. These listeners keep the
     *  newest ≤40 messages of every UNOPENED chat decrypted (light path: media
     *  payloads are NOT downloaded — a stub carries kind/duration/amps, which
     *  is all a preview needs) and maintain messages + unread on the thread.
     *  While a chat is open, attachMessages owns its message list and the
     *  preview path stays out of the way.
     *  ROUND 80 (WS-Q1 — read dedupe): an OPEN chat no longer carries a
     *  preview listener at all. Before this round the preview listener
     *  (limit 40) stayed attached alongside attachMessages' own
     *  subscription (limit 60) to the SAME subcollection, so every doc
     *  change in the open chat was delivered — and billed — TWICE,
     *  while applyPreviewSnapshot discarded its own deliveries for
     *  open chats anyway (its openChatIds early return). Now an open
     *  chat's preview registration is removed on open (and skipped
     *  here), and re-registered on close, when the preview path
     *  resumes feeding the list row exactly as before. */
    private fun syncPreviewListeners(threadIds: Set<String>) {
        (previewRegs.keys - threadIds).forEach { previewRegs.remove(it)?.remove() }
        threadIds.forEach { tid ->
            // ROUND 80 (WS-Q1): never register a preview listener for
            // an open chat — and drop one that is somehow still
            // attached (attachMessages owns that chat's list).
            if (tid in openChatIds) {
                previewRegs.remove(tid)?.remove()
                return@forEach
            }
            if (!previewRegs.containsKey(tid)) {
                previewRegs[tid] = db.collection(Schema.Chats.COLL).document(tid)
                    .collection(Schema.Chats.MESSAGES)
                    .orderBy("ts", Query.Direction.DESCENDING).limit(40)
                    .addSnapshotListener { snap, err ->
                        if (err != null) {
                            Log.e("TikuChat", "preview listener error for chat $tid", err)
                            // ROUND 49: an errored listener is REMOVED by
                            // Firestore — and until this round the dead
                            // registration STAYED in previewRegs, whose
                            // containsKey gate then never re-registered
                            // it: that chat's alerts silently died until
                            // the next engine restart (a real "message
                            // aaya hi nahi" stall on a good network).
                            // Drop the corpse and re-register shortly;
                            // syncPreviewListeners rebuilds from the
                            // live thread set.
                            previewRegs.remove(tid)?.remove()
                            scope.launch {
                                delay(5000)
                                if (sessionLive() && listenersActive) {
                                    syncPreviewListeners(
                                        AppState.threads.value.map { it.id }.toSet()
                                    )
                                }
                            }
                            return@addSnapshotListener
                        }
                        val docs = snap?.documents ?: return@addSnapshotListener
                        scope.launch { runCatching { applyPreviewSnapshot(tid, docs) } }
                    }
            }
        }
    }

    /** ROUND 18/19 — metadata stub for a message doc whose ciphertext
     *  can't be opened on this device (history written under a retired
     *  keypair — e.g. the pre-reset journal's chats). Kind, sender and
     *  ts are plaintext doc fields, so the stub is honest, and ROUND 19
     *  marks it [TikuMessage.undecryptable]: EVERY surface (chat list,
     *  open chat, pagination) renders the placeholder "This message
     *  can't be opened on this phone" from it — never a blank bubble.
     *  Used by the preview path, the open-chat listener and loadOlder
     *  alike. A tombstone-shaped delAll doc never reaches here
     *  (decryptDoc returns it without touching ciphertext). */
    private fun undecryptableStub(doc: com.google.firebase.firestore.DocumentSnapshot): TikuMessage? {
        val sender = doc.getString("senderId") ?: return null
        val kind = when (doc.getString("kind") ?: "text") {
            "image" -> MsgKind.IMAGE; "voice" -> MsgKind.VOICE; "call" -> MsgKind.CALL
            "video" -> MsgKind.VIDEO; "audio" -> MsgKind.AUDIO; "game" -> MsgKind.GAME
            else -> MsgKind.TEXT
        }
        val my = myUid()
        @Suppress("UNCHECKED_CAST")
        val deletedFor = (doc.get("deletedFor") as? List<String>) ?: emptyList<String>()
        val tsMs = doc.getTimestamp("ts")?.toDate()?.time ?: 0L
        return TikuMessage(
            id = doc.id, senderUid = sender, kind = kind, text = "",
            time = fmtTime(tsMs), me = sender == my,
            deletedForMe = deletedFor.contains(my), tsMs = tsMs,
            undecryptable = true,
        )
    }

    /** ROUND 19 — does this copy hold content worth protecting from a
     *  stub? (Decrypted text, a decrypted image/poster, or a playable
     *  local file.) A metadata-only VIDEO/AUDIO stub does NOT qualify —
     *  it carries no plaintext — but it never reaches the stub fallback
     *  anyway (those kinds don't throw in decryptDoc). */
    private fun TikuMessage.hasPlaintext(): Boolean =
        !undecryptable && (text.isNotEmpty() || photo != null || localPath != null ||
            kind == MsgKind.CALL && callOutcome.isNotEmpty())

    /** My clearedBefore watermark for a chat: served from the threads-
     *  listener-fed cache; a one-time get() only on a cold cache. */
    private suspend fun clearedBeforeFor(id: String): Long {
        clearedBeforeCache[id]?.let { return it }
        val v = runCatching {
            val cd = db.collection(Schema.Chats.COLL).document(id).get().await()
                .get("clearedBefore") as? Map<*, *>
            (cd?.get(uid) as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L)
        clearedBeforeCache[id] = v
        return v
    }

    private suspend fun applyPreviewSnapshot(
        id: String,
        docs: List<com.google.firebase.firestore.DocumentSnapshot>,
        retry: Boolean = true,
    ) {
        if (openChatIds.contains(id)) return // the open-chat listener owns this thread
        val th = AppState.thread(id) ?: return
        val peerUid = th.person.uid
        if (peerUid.isEmpty()) return
        val key = convKeyOrNull(id, peerUid) ?: run {
            // keys often land a beat after the first snapshot (fresh chat)
            if (retry) { delay(1500); applyPreviewSnapshot(id, docs, retry = false) }
            return
        }
        val clearedBefore = clearedBeforeFor(id)
        val dmCutoff = if (SettingsStore.state.value.toggles["dm"] == true)
            System.currentTimeMillis() - 24L * 3600 * 1000 else 0L
        val existingById = th.messages.associateBy { it.id }
        val serverMsgs = docs.mapNotNull { d ->
            // ROUND 18: a doc whose ciphertext this device cannot open
            // (written under a retired key — e.g. the pre-reset journal's
            // chats) must still EXIST in the list. Dropping it silently
            // left threads with real messages rendering a BLANK preview
            // (the owner's abu2 row: name + "now", no text). The stub
            // carries only the doc's plaintext metadata (kind / sender /
            // ts) and is flagged undecryptable (ROUND 19).
            // ROUND 19: a stub must never overwrite a copy whose
            // plaintext this device already holds — if an earlier
            // snapshot decrypted this doc and this one (transiently)
            // didn't, the held copy wins over the stub.
            runCatching { decryptDoc(id, d, key, peerUid, light = true) }.getOrNull()
                ?: existingById[d.id]?.takeIf { it.hasPlaintext() }
                ?: undecryptableStub(d)
        }.filter { m ->
            !m.deletedForMe && m.tsMs >= clearedBefore && (dmCutoff == 0L || m.tsMs >= dmCutoff)
        }.sortedBy { it.tsMs }
        // ROUND 79 (WS-1): this rebuild REPLACES the thread's list —
        // before this round it silently dropped every staged send
        // whose doc hadn't landed yet (the pending local is in NO
        // server doc — that's the point of pending), which is exactly
        // the owner's offline-send vanish on leave/re-enter and after
        // relaunch. Pending entries now render FROM THE OUTBOX STORE,
        // merged by doc id alongside the snapshot window: an entry
        // already in the window (landed) or already visible wins, the
        // rest are appended as SENDING/FAILED locals. The chat-list
        // preview therefore shows the pending message too, and the
        // copy survives into applyCacheToThread's tail merge when the
        // chat is opened — no path depends on the drain having run.
        val pendingLocals = outboxLocalsFor(id, serverMsgs.map { it.id }.toSet())
            .filter { it.tsMs >= clearedBefore }
        val msgs = mergePendingById(serverMsgs, pendingLocals)
        val lr = lastRead(id)
        val unread = msgs.count { !it.me && it.kind != MsgKind.CALL && it.tsMs > lr }
        AppState.threads.value = AppState.threads.value.map { t ->
            if (t.id == id && !openChatIds.contains(id))
                t.copy(
                    messages = msgs.toMutableList(), unread = unread,
                    // ROUND 14: every fresh preview window re-derives the
                    // request flag, the hide state (a NEW partner message is
                    // exactly what un-hides a thread) and the creation time.
                    isRequest = deriveIsRequest(
                        id, msgs, (acceptedForCache[id] ?: 0L) > 0L,
                        // ROUND 50: the RAW docs are the window-independent
                        // truth for "I have written in this chat" — the
                        // filtered window alone could hide every outgoing
                        // message (Clear chat, paging) and flip the
                        // thread into Requests.
                        hasOutgoingAny = docs.any { it.getString("senderId") == uid },
                    ),
                    hiddenForMe = deriveHidden(
                        id, msgs,
                        // ROUND 50: same raw truth for un-hiding — any
                        // partner doc newer than the hide stamp, even one
                        // the preview window didn't decrypt or display.
                        newestIncomingMs = docs.maxOfOrNull { d ->
                            val s = d.getString("senderId")
                            if (s != null && s != uid) d.getTimestamp("ts")?.toDate()?.time ?: 0L else 0L
                        } ?: 0L,
                        // ROUND 53: the mirror raw truth for MY docs —
                        // a message I sent after hiding un-hides too,
                        // even one this window didn't decrypt or display.
                        newestOutgoingMs = docs.maxOfOrNull { d ->
                            if (d.getString("senderId") == uid)
                                d.getTimestamp("ts")?.toDate()?.time ?: 0L else 0L
                        } ?: 0L,
                    ),
                    // ROUND 52: the same raw truth un-archives — any
                    // partner doc newer than the archive stamp brings
                    // the chat back to the main list on this pass.
                    archivedForMe = deriveArchived(
                        id, msgs,
                        newestIncomingMs = docs.maxOfOrNull { d ->
                            val s = d.getString("senderId")
                            if (s != null && s != uid) d.getTimestamp("ts")?.toDate()?.time ?: 0L else 0L
                        } ?: 0L,
                    ),
                    createdAtMs = if (t.createdAtMs > 0L) t.createdAtMs
                        else msgs.firstOrNull()?.tsMs ?: 0L,
                )
            else t
        }
        // ROUND 44: this freshly built preview window doubles as the
        // thread-list expiry pass — an expired /tika image sitting in an
        // UNOPENED chat is swept from here (opened chats are covered by
        // the message listener's pass in attachMessages).
        sweepExpiredAiImages(id, msgs)
        // ROUND 58: no alert hook here any more — the Round-9→52
        // in-process delta judge (OwnerNotify) is deleted; alerts are
        // FCM pushes triggered by the SENDER at write time (PushSender),
        // so this preview path is purely display state again.
    }

    // ================= CALL SIGNALING WATCHERS =================
    /** One ringing-listener per chat I belong to. ROUND 53 (item 2): a
     *  ringing call presents in-app ONLY while unlocked, foregrounded
     *  AND that chat is the one open on screen (checked in
     *  handleIncomingCall) — never merely because the app came to the
     *  foreground. Outside that, a call stays invisible until the chat
     *  is opened, where openThread's reconcile presents it; closed-app
     *  call alerts are the FCM push the CALLER fires at placement time
     *  (ROUND 58 — PushSender.notifyCall / TikuFcmService), which
     *  replaced the Round-29/52 in-process alert branch that used to
     *  sit in handleIncomingCall. */
    private fun syncCallWatchers(threadIds: Set<String>) {
        (callsRegs.keys - threadIds).forEach { callsRegs.remove(it)?.remove() }
        threadIds.forEach { tid ->
            if (!callsRegs.containsKey(tid)) {
                callsRegs[tid] = db.collection(Schema.Chats.COLL).document(tid).collection("calls")
                    .whereEqualTo("state", "ringing")
                    .addSnapshotListener { snap, err ->
                        if (err != null) {
                            Log.e("TikuCall", "incoming-call watcher failed for chat $tid", err)
                            return@addSnapshotListener
                        }
                        snap?.documents?.forEach { doc -> handleIncomingCall(tid, doc.id, doc) }
                    }
            }
        }
    }

    private fun handleIncomingCall(chatId: String, callId: String, doc: com.google.firebase.firestore.DocumentSnapshot) {
        val caller = doc.getString("caller") ?: return
        if (caller == uid) return // my own outgoing call echo
        // ROUND 52: calls muted for this chat (mutedCallsFor) — the call
        // never rings or alerts on my side. The doc is left strictly
        // alone (no busy-delete): the caller's own ring timeout ends it
        // and the caller records the missed-call event in the chat.
        if (chatId in callsMutedCache) return
        // ROUND 7 ROOT FIX ("Offer missing" on receive): this watcher re-fires
        // on EVERY update to the ringing doc — and the caller pushes ICE
        // candidates (arrayUnion writes) continuously from the moment the
        // call is created. Once the callee was ringing, state was no longer
        // Idle, so the re-fire fell into the "busy" branch below and DELETED
        // the very call doc it was ringing for — offer included. When the
        // callee then tapped Accept, readOffer() found nothing. A re-fire
        // for the call I am already ringing / in is ALWAYS a no-op now.
        if (CallController.activeCallId() == callId) return
        val kind = doc.getString("kind") ?: "audio"
        val offerEnc = doc.getString("offer")
        val createdAt = doc.getTimestamp("createdAt")?.toDate()?.time ?: System.currentTimeMillis()
        scope.launch {
            runCatching {
                // re-check inside the coroutine: the state may have become
                // this very call while fetchPerson was in flight elsewhere.
                if (CallController.activeCallId() == callId) return@runCatching
                when {
                    // stale ringing doc (caller crashed) — sweep it silently
                    System.currentTimeMillis() - createdAt > Config.CALL_RING_TIMEOUT_MS ->
                        CallSignal.deleteCallTree(chatId, callId)
                    // already in a DIFFERENT call: clear the new one (busy)
                    CallController.state.value !is CallUiState.Idle ->
                        CallSignal.deleteCallTree(chatId, callId)
                    // ROUND 53 (item 2): the in-app ring fires ONLY
                    // when THIS chat is the one open on screen — that
                    // is the owner's rule: an incoming call becomes
                    // visible when he opens the chat, never on its own
                    // while he is anywhere else in the app (the list,
                    // Settings, another chat). While he is elsewhere
                    // the snapshot falls through to NOTHING in-process
                    // — so nothing presents — and the call surfaces
                    // later, still inside its ring window, through
                    // openThread's reconcile when he opens this chat.
                    // A call that starts while he is already inside
                    // this chat still presents right here: the chat
                    // being open IS the presentation context.
                    // (ROUND 58: the old fall-through alert branch is
                    // gone with the alert service — closed-app calls
                    // arrive as FCM pushes instead.)
                    ChatSession.unlocked && ChatSession.foreground &&
                        openChatIds.contains(chatId) -> {
                        val person = fetchPerson(caller)
                        // ROUND 7: hand the offer from THIS snapshot to the
                        // controller — accept() uses the cached copy first.
                        CallController.onIncoming(chatId, callId, kind, person, offerEnc)
                    }
                    // ROUND 58: no in-process alert branch any more.
                    // Not in front (backgrounded or closed): the call
                    // alerts through the FCM push the caller fired when
                    // placing it, or — if that push never landed — it
                    // simply never rings here; it times out and deletes
                    // itself on the caller's side, and the caller
                    // records the missed-call event in the chat.
                }
            }
        }
    }

    /** ROUND 52 (item 5) — INCOMING-CALL RECONCILE. The watcher rings
     *  only at snapshot time, gated on unlocked+foreground THEN; a call
     *  that started while the receiver was elsewhere (YouTube, shade,
     *  another app) took no in-app branch (ROUND 58: FCM pushes cover
     *  the closed-app case the old alert branch served), and when he came back
     *  seconds later nothing re-ran the watcher — the still-ringing
     *  call never surfaced (his exact report). This pass is the
     *  baseline-free counterpart: a one-shot query of the calls
     *  subcollection(s) for state == "ringing", judged purely on the
     *  call doc's own fields — not the caller → a live incoming call;
     *  createdAt inside the ring window (the caller's own timeout
     *  value) → still ringable. Declined/ended calls are not
     *  state == "ringing" and expired ones fail the window test, so
     *  nothing dead can resurrect. ROUND 53 (item 2): the ONLY caller
     *  left is openThread — the owner reversed the auto-popup half of
     *  Round 52 item 5, so the MainActivity.onResume foreground
     *  trigger is gone and foregrounding the app alone never presents
     *  a call; the full-list mode below simply has no caller by
     *  design now. It self-gates on the same unlocked+foreground+idle
     *  conditions the watcher uses, and on mutedCallsFor (a
     *  calls-muted chat never pops up). */
    fun reconcileIncomingCalls(onlyChatId: String? = null) {
        if (uid.isEmpty()) return
        if (!ChatSession.unlocked || !ChatSession.foreground) return
        if (CallController.state.value !is CallUiState.Idle) return
        val ids = if (onlyChatId != null) listOf(onlyChatId)
            else AppState.threads.value.map { it.id }
        if (ids.isEmpty()) return
        scope.launch {
            runCatching {
                for (tid in ids) {
                    if (tid in callsMutedCache) continue
                    if (CallController.state.value !is CallUiState.Idle) return@runCatching
                    val docs = db.collection(Schema.Chats.COLL).document(tid).collection("calls")
                        .whereEqualTo("state", "ringing").get().await().documents
                    val live = docs.mapNotNull { doc ->
                        val caller = doc.getString("caller") ?: return@mapNotNull null
                        if (caller == uid) return@mapNotNull null
                        val createdAt = doc.getTimestamp("createdAt")?.toDate()?.time
                            ?: return@mapNotNull null
                        if (System.currentTimeMillis() - createdAt > Config.CALL_RING_TIMEOUT_MS) {
                            return@mapNotNull null
                        }
                        Triple(doc.id, caller, doc)
                    }.minByOrNull { it.third.getTimestamp("createdAt")?.toDate()?.time ?: Long.MAX_VALUE }
                    if (live != null) {
                        val (callId, caller, doc) = live
                        if (CallController.activeCallId() == callId) return@runCatching
                        val person = fetchPerson(caller)
                        CallController.onIncoming(
                            tid, callId, doc.getString("kind") ?: "audio",
                            person, doc.getString("offer"),
                        )
                        return@runCatching // one live call presented; done
                    }
                }
            }.onFailure { Log.e("TikuCall", "reconcileIncomingCalls failed", it) }
        }
    }

    /** ROUND 52 (item 6) — PULL-TO-REFRESH, a genuine re-sync: the
     *  profile cache is dropped (profiles re-read), every preview
     *  registration is dropped (syncPreviewListeners re-registers them
     *  from the fresh snapshot) and the threads listener is re-attached
     *  via the proven full start() path — the same re-attach the error
     *  retries and the Round-49 keepalive use. [onDone] fires from the
     *  threads snapshot handler once the fresh list has actually been
     *  applied (see refreshCallbacks), never on a timer here. */
    override fun refreshThreads(onDone: () -> Unit) {
        if (uid.isEmpty()) { onDone(); return }
        synchronized(refreshCallbacks) { refreshCallbacks += onDone }
        profileCache.clear()
        previewRegs.values.forEach { it.remove() }
        previewRegs.clear()
        start(appCtx)
    }

    /** Crash-residue cleanup: delete ended calls and anything older than 2 hours. */
    private var sweepDoneFor: Set<String> = emptySet()
    private fun sweepStaleCalls(threadIds: Set<String>) {
        val fresh = threadIds - sweepDoneFor
        if (fresh.isEmpty()) return
        sweepDoneFor = sweepDoneFor + fresh
        scope.launch {
            runCatching {
                val cutoff = System.currentTimeMillis() - 2L * 3600 * 1000
                fresh.forEach { tid ->
                    val docs = db.collection(Schema.Chats.COLL).document(tid).collection("calls")
                        .get().await().documents
                    docs.forEach { doc ->
                        val st = doc.getString("state") ?: ""
                        val ts = doc.getTimestamp("createdAt")?.toDate()?.time ?: 0L
                        if (st == "ended" || ts < cutoff) CallSignal.deleteCallTree(tid, doc.id)
                    }
                }
            }
        }
    }

    fun stop() {
        listenersActive = false
        // ROUND 78 (WS-3): the outbox's connectivity callback dies
        // with the session (the box itself persists — it is drained
        // by the next session's start()).
        netCallback?.let { cb ->
            runCatching {
                (appCtx.getSystemService(Context.CONNECTIVITY_SERVICE)
                    as android.net.ConnectivityManager).unregisterNetworkCallback(cb)
            }
        }
        netCallback = null
        // ROUND 56: the AI-share listeners + state die with the session.
        AiShare.stop()
        threadsReg?.remove(); msgsReg?.remove()
        callsRegs.values.forEach { it.remove() }; callsRegs.clear()
        previewRegs.values.forEach { it.remove() }; previewRegs.clear()
        myDocReg?.remove(); myDocReg = null
        noteRegs.values.forEach { it?.remove() }; noteRegs.clear()
    }

    // ================= ROUND 14: MY DOC (block list + my note) =================
    /** One listener on users/{me}: feeds AppState.blockedUids (+ the resolved
     *  people for Settings) and MY note entry in AppState.notes. Attached from
     *  start(); removed by stop()/signOut. */
    private fun attachMyDocListener() {
        if (uid.isEmpty()) return
        myDocReg?.remove()
        myDocReg = db.collection(Schema.Users.COLL).document(uid)
            .addSnapshotListener { snap, err ->
                if (err != null || snap == null) return@addSnapshotListener
                @Suppress("UNCHECKED_CAST")
                val blocked = (snap.get("blockedUids") as? List<String>)?.toSet() ?: emptySet()
                if (blocked != blockedCache) {
                    blockedCache = blocked
                    AppState.blockedUids.value = blocked
                    // a newly blocked person's threads vanish immediately;
                    // unblocking re-runs start() from unblockUser instead.
                    if (blocked.isNotEmpty()) {
                        AppState.threads.value = AppState.threads.value
                            .filter { it.person.uid !in blocked }
                    }
                    scope.launch {
                        AppState.blockedPeople.value = blocked.mapNotNull { b ->
                            runCatching { fetchPerson(b) }.getOrNull()
                        }
                    }
                }
                applyNoteSnapshot(uid, snap)
            }
    }

    /** Fold one user doc's note fields into AppState.notes (24h window,
     *  blank text = no note). Shared by the my-doc and per-peer listeners.
     *  ROUND 62 (Bug C): the doc's `noteLikes` (hearts this user GAVE,
     *  ownerUid -> noteAt ms) is folded too, and the published hearts
     *  are DERIVED by [publishNotes] — a heart lives on the LIKER's
     *  doc, never written to the owner's (the rules forbid that).
     *  ROUND 68: the additive `noteMentions` (WS8, list of {uid,
     *  username, displayName} maps) and `noteMusic` (WS10, {videoId,
     *  title, startSec, endSec} map) fold the same way — read-only
     *  here, written only onto the owner's OWN doc by [setMyNoteFull].
     *  Docs written by older builds lack both fields and read as
     *  empty / null, so old notes render exactly as before. */
    private fun applyNoteSnapshot(ownerUid: String, snap: com.google.firebase.firestore.DocumentSnapshot) {
        val text = snap.getString("noteText")?.trim().orEmpty()
        val atMs = snap.getTimestamp("noteAt")?.toDate()?.time ?: 0L
        @Suppress("UNCHECKED_CAST")
        val hearts = (snap.get("noteHearts") as? List<String>)?.toSet() ?: emptySet()
        @Suppress("UNCHECKED_CAST")
        val likes = (snap.get("noteLikes") as? Map<String, Any?>)?.mapNotNull { (k, v) ->
            (v as? Number)?.toLong()?.let { k to it }
        }?.toMap() ?: emptyMap()
        @Suppress("UNCHECKED_CAST")
        val mentions = (snap.get("noteMentions") as? List<Map<String, Any?>>)?.mapNotNull { m ->
            val uid = (m["uid"] as? String).orEmpty()
            if (uid.isEmpty()) null else NoteMention(
                uid = uid,
                username = (m["username"] as? String).orEmpty(),
                displayName = (m["displayName"] as? String).orEmpty(),
            )
        } ?: emptyList()
        @Suppress("UNCHECKED_CAST")
        val musicMap = snap.get("noteMusic") as? Map<String, Any?>
        val music = musicMap?.let {
            val videoId = (it["videoId"] as? String).orEmpty()
            if (videoId.isEmpty()) null else NoteMusic(
                videoId = videoId,
                title = (it["title"] as? String).orEmpty(),
                startSec = (it["startSec"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
                endSec = (it["endSec"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
            )
        }?.takeIf { it.endSec > it.startSec }
        // ROUND 79 (WS-3): the local-device song (additive `noteSong`
        // map) — parsed independently of the YouTube-shaped noteMusic
        // above; a note can carry either, both, or neither.
        @Suppress("UNCHECKED_CAST")
        val songMap = snap.get("noteSong") as? Map<String, Any?>
        val song = songMap?.let {
            val chunks = (it["chunks"] as? Number)?.toInt() ?: 0
            if (chunks <= 0) null else NoteSong(
                title = (it["title"] as? String).orEmpty(),
                mime = (it["mime"] as? String).orEmpty(),
                durSec = (it["durSec"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
                bytes = (it["bytes"] as? Number)?.toLong() ?: 0L,
                chunks = chunks,
            )
        }
        noteLikesByUser[ownerUid] = likes
        val fresh = text.isNotEmpty() && atMs > 0L &&
            System.currentTimeMillis() - atMs < 24L * 3600 * 1000
        if (fresh) {
            noteBase[ownerUid] = NoteUi(ownerUid, text, hearts, atMs, mentions, music, song)
        } else {
            noteBase.remove(ownerUid)
        }
        publishNotes()
    }

    /** ROUND 62 (Bug C): publish AppState.notes from [noteBase] with
     *  each note's hearts derived: the owner's legacy noteHearts PLUS
     *  every seen user whose own-doc `noteLikes` names this owner
     *  with THIS note's exact noteAt ms. Runs on every note-relevant
     *  snapshot (owner docs and liker docs alike), so a like appears
     *  for the liker at once (their own doc listener) and for the
     *  owner as soon as the liker's doc snapshot reaches them (the
     *  per-peer note listener they already hold). */
    private fun publishNotes() {
        AppState.notes.value = noteBase.mapValues { (owner, base) ->
            val derived = noteLikesByUser.entries
                .filter { (_, likes) -> likes[owner] == base.atMs }
                .map { it.key }
            base.copy(hearts = base.hearts + derived)
        }
    }

    /** Per-peer user-doc listeners feeding AppState.notes — the note set is
     *  exactly my thread partners (spec: notes are visible to thread
     *  partners). Synced from the threads listener like the preview regs.
     *  ROUND 77 (WS-B): the SAME snapshot also folds PRESENCE (see
     *  [applyPresenceSnapshot]) — this listener was already receiving every
     *  peer presence write live and discarding the online/lastSeen fields,
     *  which is why the chat header's last seen went stale (see there). */
    private fun syncNoteListeners(peerUids: Set<String>) {
        (noteRegs.keys - peerUids).forEach { noteRegs.remove(it)?.remove() }
        peerUids.forEach { p ->
            if (!noteRegs.containsKey(p)) {
                noteRegs[p] = db.collection(Schema.Users.COLL).document(p)
                    .addSnapshotListener { snap, err ->
                        if (err != null || snap == null) return@addSnapshotListener
                        applyNoteSnapshot(p, snap)
                        applyPresenceSnapshot(p, snap)
                    }
            }
        }
    }

    /**
     * ROUND 77 (WS-B) — LIVE PRESENCE FOLD. Root cause of the stale
     * last-seen header: the reader side had NO live path at all.
     * [fetchPerson] is a one-time get() whose result is served from
     * [profileCache] forever after (cleared only on lock / sign-out /
     * pull-to-refresh), and the threads listener — the only code that
     * rebuilds the ChatThread the header reads — calls fetchPerson, so
     * every rebuild re-published the FIRST presence ever fetched (e.g.
     * 3:44 PM) no matter what the peer's doc said later (5:14 PM).
     * This per-peer user-doc listener, by contrast, already fired on
     * every peer presence write; it simply threw online/lastSeen away.
     * Now each snapshot folds the doc's CURRENT online/lastSeen into
     * the profile cache (so later fetchPerson consumers are fresh too)
     * and onto every live thread with that peer, republishing
     * AppState.threads — an open chat's header therefore updates LIVE
     * while it stays open. Privacy is unchanged: lastSeen is still
     * published only under the peer's "Last seen" toggle (toggle off =
     * no lastSeen field on the doc = 0L here); the one new field read,
     * hbAt (ROUND 88), is a freshness-only stamp the peer's own client
     * publishes on every heartbeat — it is never displayed as a
     * last-seen time.
     */
    private fun applyPresenceSnapshot(
        peerUid: String,
        snap: com.google.firebase.firestore.DocumentSnapshot,
    ) {
        val online = snap.getBoolean("online") == true
        val lsMs = snap.getTimestamp("lastSeen")?.toDate()?.time ?: 0L
        val hbMs = snap.getTimestamp("hbAt")?.toDate()?.time ?: 0L
        // ROUND 95: peer identity rotation (start-fresh / new keypair)
        // must be picked up live — this listener already receives the
        // peer's publicKey on every snapshot and used to discard it,
        // so this phone kept encrypting to the retired key until
        // lock/restart. On change: refresh the cache and evict the
        // derived conversation keys for chats with this peer.
        snap.getString("publicKey")?.takeIf { it.isNotEmpty() }?.let { pub ->
            if (publicKeyCache[peerUid] != pub) {
                publicKeyCache[peerUid] = pub
                AppState.threads.value
                    .filter { it.person.uid == peerUid }
                    .forEach { convKeyCache.remove(it.id) }
            }
        }
        profileCache[peerUid]?.let { cached ->
            if (cached.online != online || cached.lastSeenMs != lsMs || cached.hbAtMs != hbMs) {
                profileCache[peerUid] = cached.copy(online = online, lastSeenMs = lsMs, hbAtMs = hbMs)
            }
        }
        var changed = false
        val updated = AppState.threads.value.map { t ->
            if (t.person.uid == peerUid &&
                (t.person.online != online || t.person.lastSeenMs != lsMs || t.person.hbAtMs != hbMs)
            ) {
                changed = true
                t.copy(person = t.person.copy(online = online, lastSeenMs = lsMs, hbAtMs = hbMs))
            } else t
        }
        if (changed) AppState.threads.value = updated
    }

    // ================= CHAT DOC BOOTSTRAP =================
    // Message/call writes are gated by rules on the PARENT chat doc
    // (chats/{id}), so the doc — with members=[me, peer] — must EXIST and be
    // committed before the first message or call write. Send and call paths
    // AWAIT ensureChatDoc() first; failures rethrow and surface, never
    // swallowed; duplicate ensures are de-duped per chat.
    //
    // ROUND 3.2 — the build-20 ensure was itself the send bug: it probed with
    // ref.get() and only set() when the snapshot said "missing". But the
    // chats read rule is `request.auth.uid in resource.data.members`, and for
    // a doc that does not exist yet `resource` is null — so the PROBE ITSELF
    // was refused with PERMISSION_DENIED and the create was never attempted
    // (server probe without the read: create of the same doc/members = 200;
    // the values were never wrong). Existence can never be probed with get()
    // under member rules — ensure must WRITE, unconditionally: a merge-set of
    // members (+ updatedAt, so the orderBy("updatedAt") thread list can see
    // the doc). Merge keeps an existing doc's other fields; on a missing doc
    // it is a plain create, checked against request.resource.data.members.
    // typing / clearedBefore are deliberately NOT written here — they are
    // created lazily by dot-path updates, so a re-ensure can never wipe a
    // peer's typing state or a user's clearedBefore watermark.
    private val chatDocJobs = mutableMapOf<String, Deferred<Unit>>()

    suspend fun ensureChatDoc(id: String, peerUid: String) {
        // members are ALWAYS built from the live auth uid + the thread's
        // stored peer uid — never from display state (names/usernames).
        val me = uid
        require(me.isNotEmpty()) { "ensureChatDoc: not signed in (chat $id)" }
        require(peerUid.isNotEmpty()) { "ensureChatDoc: peer uid missing (chat $id)" }
        require(peerUid != me) { "ensureChatDoc: peer uid is my own uid (chat $id)" }
        val job = synchronized(chatDocJobs) {
            chatDocJobs.getOrPut(id) {
                scope.async {
                    val members = listOf(me, peerUid)
                    Log.d("TikuSend", "ensureChatDoc merge-set chatId=$id me=$me peer=$peerUid members=$members")
                    db.collection(Schema.Chats.COLL).document(id)
                        .set(mapOf(
                            "members" to members,
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ), SetOptions.merge())
                        .await()
                    Log.d("TikuSend", "ensureChatDoc ok chatId=$id me=$me peer=$peerUid")
                    Unit // keep the async Deferred<Unit> — Log.d returns Int
                }
            }
        }
        try {
            job.await()
        } catch (e: Exception) {
            synchronized(chatDocJobs) { chatDocJobs.remove(id) }
            Log.e("TikuSend", "ensureChatDoc FAILED chatId=$id me=$me peer=$peerUid", e)
            throw e
        }
    }

    /** Plain-language reason for a failed send/call write (toast + bubble). */
    fun sendFailureReason(e: Throwable): String {
        val fe = e as? com.google.firebase.firestore.FirebaseFirestoreException
        return when (fe?.code) {
            com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                "the server refused the write (check the Firestore rules are published)"
            com.google.firebase.firestore.FirebaseFirestoreException.Code.UNAVAILABLE ->
                "no connection to the server"
            com.google.firebase.firestore.FirebaseFirestoreException.Code.NOT_FOUND ->
                "the chat isn't set up on the server yet"
            else -> e.message?.take(70) ?: "unknown error"
        }
    }

    /** INSTANT RE-LOCK: stop listeners, zeroize the private key + conversation keys in RAM,
     *  drop all caches. After this the session is cryptographically dead. */
    fun lock() {
        // any live call ends with the session — and its signaling docs are deleted
        CallController.endSilently()
        stop()
        synchronized(chatDocJobs) { chatDocJobs.clear() }
        threadsReg = null; msgsReg = null
        runCatching { myPrivBytes?.fill(0) }
        myPrivBytes = null
        convKeyCache.clear(); profileCache.clear(); publicKeyCache.clear()
        everOutgoing.clear()
        openChatIds.clear()
        // ROUND 77 (WS-B): the seen re-mark page cache dies too.
        latestMsgDocs.clear()
        // ROUND 8: the decrypted message cache + pagination bookkeeping die
        // with the session too, and so do the decrypted voice-note FILES in
        // the app cache (dl_*.m4a) — a chat trace that used to outlive the
        // lock. They simply re-download on the next unlock.
        msgCache.clear(); hasOlderCache.clear(); clearedBeforeCache.clear(); loadingOlder.clear()
        runCatching {
            // ROUND 95: purge EVERY decrypted-media cache prefix, not
            // just voice — dl_* video/audio/game plaintext and camera/
            // staging captures survived the re-lock. outbox_* staged
            // sends are kept deliberately (pending-send payload).
            val prefixes = listOf("dl_", "vid_", "capvid_", "cap_inapp_", "vn_")
            appCtx.cacheDir.listFiles()?.forEach { f ->
                if (prefixes.any { f.name.startsWith(it) }) f.delete()
            }
        }
    }

    // ROUND 8 (item A) + ROUND 88: presence heartbeat — while I'm online,
    // my heartbeat stamp is refreshed every 30s so a crash/kill (which
    // never gets to write online=false) SELF-EXPIRES on the peer's screen
    // within ~90 seconds (see presenceText / PresencePolicy) instead of
    // showing "online" forever with a days-old last seen next to it.
    // ROUND 88: the job lives in the engine's process-lifetime scope, so
    // it keeps ticking while the app is BACKGROUNDED-but-alive — a mere
    // minimize is not an exit and must not cancel it (the old
    // MainActivity.onPause setPresence(false) did exactly that; removed).
    @Volatile private var presenceOnline = false
    private var presenceJob: kotlinx.coroutines.Job? = null

    // ROUND 95: the signed-in user's ID token, refreshed on every
    // heartbeat tick so the exit write (PresenceExitRest) always has
    // a fresh one without an async fetch while the process is dying.
    @Volatile private var cachedIdToken: String = ""

    private fun refreshCachedIdToken() {
        runCatching {
            auth.currentUser?.getIdToken(false)
                ?.addOnSuccessListener { r -> r.token?.let { cachedIdToken = it } }
        }
    }

    /**
     * ROUND 95 — real-exit offline write (swipe-away via
     * PresenceExitService.onTaskRemoved, or MainActivity.onDestroy).
     * Cancels the heartbeat FIRST so a process that survives the
     * swipe can never re-assert online=true, then writes
     * online=false via the SDK and, synchronously on IO, via REST —
     * the SDK update is queued in-process and may die with the
     * process before landing; the REST PATCH is a blocking HTTP
     * call that lands in seconds while the system still lets us
     * run. No-op when presence was not online (locked / signed out
     * already wrote their own offline). A fast reopen re-asserts
     * online=true from onResume, and the next heartbeat tick
     * re-asserts it again, so an exit write landing after a reopen
     * self-heals within one tick.
     */
    fun markOfflineOnExit() {
        if (!presenceOnline) return
        val myUid = uid
        val token = cachedIdToken
        val lsOn = SettingsStore.state.value.lastSeen
        setPresence(false)
        if (myUid.isNotEmpty() && token.isNotEmpty()) {
            scope.launch(Dispatchers.IO) {
                PresenceExitRest.writeOffline(myUid, token, lsOn)
            }
        }
    }

    fun setPresence(online: Boolean) {
        if (uid.isEmpty()) return
        presenceOnline = online
        presenceJob?.cancel(); presenceJob = null
        val lsOn = SettingsStore.state.value.lastSeen
        val ref = db.collection(Schema.Users.COLL).document(uid)
        if (online) {
            // ROUND 95: arm the swipe-away exit signal + cache a
            // fresh ID token for its REST write. setPresence(true)
            // only runs in the foreground (resume/unlock/onboarding),
            // so starting the service here never trips the
            // background-start restriction; re-starting an already
            // running service is a no-op delivery.
            if (::appCtx.isInitialized) PresenceExitService.start(appCtx)
            refreshCachedIdToken()
            val updates = mutableMapOf<String, Any>(
                "online" to true,
                // ROUND 88: hbAt rides EVERY presence write, toggle or
                // not — it is the freshness stamp the peer's reader uses
                // to expire a dead process; it is never displayed as a
                // last-seen time, so the "Last seen" toggle still fully
                // controls what the peer can SEE.
                "hbAt" to FieldValue.serverTimestamp(),
            )
            // stamp immediately too — "last active" starts moving from the
            // first second, not the first heartbeat.
            if (lsOn) updates["lastSeen"] = FieldValue.serverTimestamp()
            runCatching { ref.update(updates) }
            // ROUND 77 (WS-B) + ROUND 88: the heartbeat job now ALWAYS
            // runs while online and re-reads the "Last seen" toggle on
            // every tick (R77 fixed the toggle flip mid-session). Each
            // tick re-asserts online=true WITH the stamps. R88 change:
            // the tick writes online + hbAt EVEN when the toggle is off
            // (lastSeen only when it is on) — otherwise a toggle-off
            // user who is killed can never expire on the peer's screen,
            // because no stamp exists at all. Toggle off still means
            // no lastSeen field is ever written, exactly as before.
            presenceJob = scope.launch {
                while (presenceOnline) {
                    delay(PresencePolicy.HEARTBEAT_INTERVAL_MS)
                    if (presenceOnline) runCatching {
                        // ROUND 95: keep the exit write's token fresh.
                        refreshCachedIdToken()
                        val tick = mutableMapOf<String, Any>(
                            "online" to true,
                            "hbAt" to FieldValue.serverTimestamp(),
                        )
                        if (SettingsStore.state.value.lastSeen) {
                            tick["lastSeen"] = FieldValue.serverTimestamp()
                        }
                        ref.update(tick)
                    }
                }
            }
        } else {
            val updates = mutableMapOf<String, Any>("online" to false)
            if (lsOn) updates["lastSeen"] = FieldValue.serverTimestamp()
            else updates["lastSeen"] = FieldValue.delete() // sharing off: keep no stamp at all
            runCatching { ref.update(updates) }
        }
    }

    // ================= CHATREPO =================
    override fun closeThread(id: String) {
        openChatIds -= id
        // ROUND 77 (WS-B): a closed chat's cached page dies with it —
        // the foreground re-mark must never act on a stale page.
        latestMsgDocs.remove(id)
        // ROUND 80 (WS-Q1): the chat is closed, so its preview
        // listener (removed on open — see openThread) resumes:
        // re-register it from the current full thread set, exactly
        // the set the threads-list rebuild would pass. Guarded on
        // listenersActive: a composition disposing during session
        // teardown must not resurrect listeners stop() just removed.
        if (listenersActive) {
            syncPreviewListeners(AppState.threads.value.map { it.id }.toSet())
        }
    }

    /**
     * SEEN MARKING (round 4, item 1): the recipient adds their uid to a
     * message doc's seenBy. Called with the docs of the open chat — on EVERY
     * messages snapshot while the chat is open (attachMessages) and on each
     * pagination page (loadOlder), so a message that arrives while I'm
     * looking at the chat is marked seen immediately, not on the next entry.
     * (Round 8 removed the old extra full-collection get() at open — the
     * listener's own snapshot covers the newest page.) The sender's client
     * derives "Seen" purely from this field (decryptDoc → seenByPeer), so
     * it survives re-entry/restore. Call events are excluded — seen doesn't
     * apply to them. Batched; a snapshot that finds nothing unseen writes
     * nothing (no listener write-loop).
     */
    /** ROUND 77 (WS-B): the live evaluation of [seenGatePasses] for
     *  this process — the ONE gate every seen write passes through. */
    fun isChatActivelyVisible(id: String): Boolean = seenGatePasses(
        foreground = ChatSession.foreground,
        unlocked = ChatSession.unlocked,
        screen = AppState.screen,
        chatId = id,
        openIds = openChatIds,
    )

    /** ROUND 77 (WS-B): the newest-page docs of each open chat, as
     *  last delivered by its messages listener. Kept so the instant
     *  the app returns to the foreground with a chat genuinely on
     *  screen, [refreshSeenForForegroundChat] can mark exactly what
     *  the user is now looking at — the listener itself does not
     *  re-fire for docs that landed while backgrounded. Cleared with
     *  the session in [lock]. */
    private val latestMsgDocs =
        mutableMapOf<String, List<com.google.firebase.firestore.DocumentSnapshot>>()

    /**
     * ROUND 77 (WS-B) — foreground re-mark. Called from
     * MainActivity.onResume (right after presence goes back online).
     * If a chat is the current destination, the messages it shows are
     * genuinely being viewed NOW, so the seen marks the background
     * gate withheld are written — from the listener's latest docs,
     * through the same gated [markIncomingSeen]. On a fresh LAUNCH
     * the screen is the facade/Home (never a chat), so nothing is
     * marked retroactively for messages that arrived while the app
     * was closed: they mark only when the user actually opens that
     * chat in the foreground, via the listener snapshot that
     * openThread's attach delivers.
     */
    fun refreshSeenForForegroundChat() {
        val s = AppState.screen as? Screen.Chat ?: return
        if (!isChatActivelyVisible(s.threadId)) return
        latestMsgDocs[s.threadId]?.let { markIncomingSeen(s.threadId, it) }
        markRead(s.threadId)
    }

    private fun markIncomingSeen(id: String, docs: List<com.google.firebase.firestore.DocumentSnapshot>) {
        // ROUND 77 (WS-B) — THE GATE, first, before every other check:
        // a chat left open under a backgrounded / locked / navigated-
        // away app must NOT mark anything seen. Before this round the
        // only condition was membership in openChatIds, which survives
        // minimizing the app (the composition, the open set and the
        // Firestore listener all live on — above all for the owner's
        // App-lock-OFF session, which is never torn down on
        // backgrounding), so every message that landed while the phone
        // sat in a pocket was instantly "Seen" for the peer. The gate
        // is centralised HERE so every caller (live listener,
        // pagination, foreground refresh) inherits it.
        if (!isChatActivelyVisible(id)) return
        // ROUND 33 — GHOST READ (owner-only): while the owner's ghost
        // toggle is on, his client writes NO seenBy marks at all — the
        // sender never sees his Seen. GhostStore.enabled self-gates on
        // OwnerState.isOwner and the owner's per-account pref, so for
        // every other account (and the owner with ghost off) the global
        // and per-chat receipts switches below rule exactly as before.
        if (GhostStore.enabled(appCtx)) return
        if (!SettingsStore.state.value.readReceipts) return
        // ROUND 10: this chat's own receipts switch wins over the global one —
        // my uid in the chat doc's receiptsOff means my client never writes
        // seenBy marks here.
        if (AppState.thread(id)?.receiptsOffMine == true) return
        val unseen = docs.filter { d ->
            d.getString("senderId") != uid && d.getString("kind") != "call" &&
                !((d.get("seenBy") as? List<*>) ?: emptyList<Any>()).contains(uid)
        }
        if (unseen.isEmpty()) return
        scope.launch {
            runCatching {
                val batch = db.batch()
                unseen.forEach { batch.update(it.reference, "seenBy", FieldValue.arrayUnion(uid)) }
                batch.commit().await()
                Log.d("TikuChat", "marked ${unseen.size} message(s) seen in chat $id")
            }.onFailure { Log.e("TikuChat", "markIncomingSeen failed for chat $id", it) }
        }
    }

    override fun openThread(id: String) {
        // ROUND 20 — DIVIDER RACE, killed at the source. The list-row tap
        // calls openThread BEFORE navigating; markRead (below) advances
        // the read watermark and attachMessages' first snapshot then
        // republishes the thread with unread = 0 — both routinely beat
        // the chat screen's first composition, so the round-18/19 divider
        // captured 0 and never rendered on device. Record the badge the
        // row was showing RIGHT HERE, synchronously, before anything can
        // zero it, and write it onto the live thread object in the same
        // instant so the very first chat composition already carries it.
        // ROUND 21: capture ONLY on a closed->open transition. The chat
        // screen now calls openThread itself as an entry safety net (so
        // go()-only entries — call screens, deep links — get the full
        // open sequence too); without this guard, that second call,
        // landing after markRead, would re-capture the badge as 0 and
        // erase the row tap's good capture.
        if (id !in openChatIds) {
            val badgeAtOpen = AppState.thread(id)?.unread ?: 0
            unreadAtOpenCache[id] = badgeAtOpen
            AppState.threads.value = AppState.threads.value.map { t ->
                if (t.id == id) t.copy(unreadAtOpen = badgeAtOpen) else t
            }
        }
        markRead(id)
        // opening a chat also tops up the parent doc guarantee (async, logged)
        AppState.thread(id)?.person?.uid?.takeIf { it.isNotEmpty() }?.let { peerUid ->
            scope.launch {
                runCatching { ensureChatDoc(id, peerUid) }
                    .onFailure { Log.e("TikuSend", "ensureChatDoc on open failed for $id", it) }
            }
        }
        openChatIds += id
        // ROUND 80 (WS-Q1): the open chat's preview listener comes
        // off NOW (after the id joins openChatIds, so a racing
        // syncPreviewListeners can never re-register it) —
        // attachMessages below is this chat's only messages
        // subscription while it is open. See syncPreviewListeners.
        previewRegs.remove(id)?.remove()
        attachMessages(id)
        // ROUND 79 (WS-1): render this thread's persisted pending
        // sends the instant it opens — one cache+outbox merge pass
        // now, instead of waiting for the first snapshot (which,
        // offline, arrives from Firestore's local cache and can never
        // contain the pending doc). applyCacheToThread's tail merge
        // re-derives them from the outbox store by doc id.
        msgCache.getOrPut(id) { LinkedHashMap() }
        scope.launch { runCatching { applyCacheToThread(id) } }
        // ROUND 52: opening a chat is a reconcile point for item 5 — a
        // call that started ringing while this phone was elsewhere
        // (YouTube, shade) must surface here even if the watcher's
        // snapshot was consumed by the background alert path.
        // ROUND 53 (item 2): this is now the ONLY reconcile point —
        // per the owner's reversal, the call becomes visible exactly
        // here, when he opens this chat, and nowhere else.
        reconcileIncomingCalls(id)
        // ROUND 8: no more full-collection get() here — the old code read
        // EVERY message doc of the chat on EVERY open just to seen-mark them
        // (thousands of reads on a long chat). Seen-marking now runs off the
        // listener's own snapshot (newest page) and off each loadOlder page
        // as it is fetched — the same coverage, zero extra reads.
    }

    private fun attachMessages(id: String) {
        msgsReg?.remove()
        val peerUid = AppState.thread(id)?.person?.uid ?: return
        msgsReg = db.collection(Schema.Chats.COLL).document(id)
            .collection(Schema.Chats.MESSAGES)
            .orderBy("ts", Query.Direction.DESCENDING).limit(PAGE_SIZE)
            .addSnapshotListener { snap, err ->
                // ROUND 95: a listener error used to freeze the open
                // chat silently forever. Drop the dead registration
                // and re-attach while the chat stays open.
                if (err != null) {
                    Log.e("TikuChat", "messages listener error chat=$id", err)
                    msgsReg?.remove(); msgsReg = null
                    if (openChatIds.contains(id)) {
                        scope.launch { delay(2_000); if (openChatIds.contains(id)) attachMessages(id) }
                    }
                    return@addSnapshotListener
                }
                if (snap == null) return@addSnapshotListener
                // ROUND 77 (WS-B): remember this page for the
                // foreground re-mark (see refreshSeenForForegroundChat)
                // — stored whether or not the gate passes right now.
                latestMsgDocs[id] = snap.documents
                // round 4: while this chat is OPEN on screen, incoming messages
                // are marked seen as they land (drives the sender's "Seen").
                // ROUND 77 (WS-B): "open" now means ACTUALLY VISIBLE —
                // markIncomingSeen applies the seen gate itself.
                if (openChatIds.contains(id)) markIncomingSeen(id, snap.documents)
                scope.launch {
                    // EVERYTHING in this listener is failure-tolerant: a key that is not
                    // ready (fresh searched chat), a transient fetch error, or a broken
                    // doc must degrade to "no messages yet", never crash the process.
                    runCatching {
                        // ROUND 85 (WS-A): the key gate no longer gives
                        // up after one retry. On a cold open (the
                        // notification-tap path above all) the identity
                        // / peer key can land seconds after the first
                        // snapshot; abandoning the pass left the chat
                        // empty until some unrelated doc change happened
                        // to re-fire the listener. Keep attempting the
                        // ACTUAL missing piece while this chat stays
                        // open — the render side shows the loading
                        // treatment meanwhile, never a placeholder.
                        var key = convKeyOrNull(id, peerUid)
                        var keyTries = 0
                        while (key == null && keyTries < 40 && openChatIds.contains(id)) {
                            delay(1500)
                            key = convKeyOrNull(id, peerUid)
                            keyTries++
                        }
                        val readyKey = key ?: return@runCatching
                        val cache = msgCache.getOrPut(id) { LinkedHashMap() }
                        val initialFill = cache.isEmpty()
                        // ROUND 8 — INCREMENTAL: decrypt/apply ONLY the docs
                        // this snapshot actually changed. A peer's seen-mark
                        // or reaction used to re-decrypt (and re-download) the
                        // WHOLE chat; now it touches exactly one doc.
                        for (change in snap.documentChanges) {
                            when (change.type) {
                                com.google.firebase.firestore.DocumentChange.Type.ADDED,
                                com.google.firebase.firestore.DocumentChange.Type.MODIFIED -> {
                                    val doc = change.document
                                    // ROUND 85 (WS-A/B): the attempt is
                                    // classified + applied by the shared
                                    // gate path (see applyDecryptAttempt).
                                    applyDecryptAttempt(id, doc, readyKey, peerUid, cache)
                                }
                                com.google.firebase.firestore.DocumentChange.Type.REMOVED -> {
                                    // Messages are NEVER hard-deleted in this
                                    // schema (delete-for-me is a flag → MODIFIED).
                                    // A REMOVED change means the doc slid out
                                    // of the newest-page live window — it stays
                                    // in the cache and in the visible history.
                                }
                            }
                        }
                        // ROUND 85 (WS-B): pendings that were NOT part
                        // of this snapshot's changes get a re-attempt
                        // from the snapshot's own docs when their
                        // payload count has landed (the count update
                        // usually IS a change — this covers a pending
                        // installed by an older page / a raced pass).
                        val changedIds = snap.documentChanges.map { it.document.id }.toSet()
                        for (doc in snap.documents) {
                            if (doc.id in changedIds) continue
                            if (pendingDecryptIds[id]?.contains(doc.id) != true) continue
                            if ((doc.getLong("mediaChunks") ?: 0L) <= 0L) continue
                            applyDecryptAttempt(id, doc, readyKey, peerUid, cache)
                        }
                        if (initialFill) {
                            hasOlderCache[id] = snap.size() >= PAGE_SIZE.toInt()
                        }
                        // ROUND 44: expired /tika images leave with this
                        // same pass — evicted from the cache + the visible
                        // list BEFORE the rebuild below, so an expired
                        // image never flashes back in (see
                        // sweepExpiredAiImages).
                        sweepExpiredAiImages(id, cache.values)
                        applyCacheToThread(id)
                    } // end runCatching guard — failure = "no messages yet", never a crash
                }
            }
    }

    // ================= ROUND 85 (WS-A/B): pending-decrypt machinery ====
    // A message whose payload hasn't landed yet (DecryptGate PENDING)
    // is tracked here per chat. Chunk writes produce NO change event
    // on the message doc, so a latched pending state needs its own
    // re-attempt driver: the retry job below re-fetches the pending
    // docs (the only trigger Firestore offers for subcollection
    // completion), the listener re-attempts from its snapshots, and a
    // bubble tap can force one pass via retryDecrypt. Success or a
    // PERMANENT verdict removes the id; the job stops when the chat
    // closes or the set empties.

    private val pendingDecryptIds = mutableMapOf<String, MutableSet<String>>()
    private val pendingRetryJobs = mutableMapOf<String, Job>()

    /** A metadata-only PENDING copy for a doc whose decrypt threw in
     *  a gate-pending way (a chunk missing mid-download): same honest
     *  metadata as the Round-19 stub, but flagged pending — it renders
     *  the loading treatment and is re-attempted, never the
     *  placeholder. */
    private fun pendingStub(doc: com.google.firebase.firestore.DocumentSnapshot): TikuMessage? {
        val stub = undecryptableStub(doc) ?: return null
        val kindRaw = doc.getString("kind") ?: "text"
        val vo = (doc.getLong("vo")?.toInt())?.takeIf {
            (kindRaw == "image" || kindRaw == "video") && it in 1..2
        }
        return stub.copy(
            undecryptable = false,
            pendingDecrypt = true,
            mediaChunks = (doc.getLong("mediaChunks") ?: 0L).toInt(),
            mimeType = doc.getString("mime") ?: "",
            mediaBytes = doc.getLong("mediaBytes") ?: 0L,
            vo = vo,
        )
    }

    private fun markPendingDecrypt(chatId: String, msgId: String) {
        pendingDecryptIds.getOrPut(chatId) { mutableSetOf() } += msgId
        schedulePendingRetry(chatId)
    }

    private fun clearPendingDecrypt(chatId: String, msgId: String) {
        pendingDecryptIds[chatId]?.remove(msgId)
    }

    private fun schedulePendingRetry(chatId: String) {
        if (pendingRetryJobs[chatId]?.isActive == true) return
        pendingRetryJobs[chatId] = scope.launch {
            var attempt = 0
            while (openChatIds.contains(chatId)) {
                if (pendingDecryptIds[chatId].isNullOrEmpty()) break
                // The missing piece is the sender's upload landing —
                // re-check it on a gentle backoff (1.2 s → 10 s cap),
                // for a bounded window; any later doc change, chat
                // re-open or bubble tap re-arms the job.
                delay(minOf(1200L * (attempt + 1), 10_000L))
                attempt++
                if (attempt > 30) break
                runCatching { retryPendingDecrypts(chatId) }
            }
        }
    }

    /** One gate-classified decrypt attempt applied to the cache: the
     *  ONE path the open-chat listener, the snapshot re-attempt pass,
     *  pageOlder and the retry job all share. Returns true when the
     *  cache entry changed. */
    private suspend fun applyDecryptAttempt(
        chatId: String,
        doc: com.google.firebase.firestore.DocumentSnapshot,
        key: javax.crypto.SecretKey,
        peerUid: String,
        cache: MutableMap<String, TikuMessage>,
    ): Boolean {
        val existing = cache[doc.id]
        val attempt = runCatching { decryptDoc(chatId, doc, key, peerUid, cached = existing) }
        val decoded = attempt.getOrNull()
        val verdict = DecryptGate.verdict(
            keyReady = true,
            kindRaw = doc.getString("kind") ?: "text",
            mediaChunks = (doc.getLong("mediaChunks") ?: 0L).toInt(),
            error = attempt.exceptionOrNull(),
        )
        return when {
            decoded != null && !decoded.pendingDecrypt -> {
                cache[doc.id] = decoded
                clearPendingDecrypt(chatId, doc.id)
                true
            }
            decoded != null -> {
                // decryptDoc's own pending build (payload in flight).
                val changed = existing == null || !existing.hasPlaintext()
                if (changed) cache[doc.id] = decoded
                markPendingDecrypt(chatId, doc.id)
                changed
            }
            verdict == DecryptGate.Verdict.PENDING -> {
                // A throw the gate still reads as pending (a chunk
                // missing mid-download): keep any held copy, else
                // install a metadata pending copy; the retry set
                // lands the payload when it arrives.
                var changed = false
                if (existing == null) {
                    pendingStub(doc)?.let { cache[doc.id] = it; changed = true }
                }
                markPendingDecrypt(chatId, doc.id)
                changed
            }
            else -> {
                // PERMANENT (Round 19): the honest placeholder — but
                // NEVER over a copy whose plaintext we already hold.
                clearPendingDecrypt(chatId, doc.id)
                if (existing == null || existing.undecryptable || existing.pendingDecrypt) {
                    undecryptableStub(doc)?.let { cache[doc.id] = it }
                    true
                } else false // held plaintext wins; keep it
            }
        }
    }

    /** Re-fetch + re-attempt every pending doc of one chat (the retry
     *  job's pass; also the bubble tap's forced pass). Applies the
     *  rebuild once if anything landed. */
    private suspend fun retryPendingDecrypts(chatId: String) {
        val peerUid = AppState.thread(chatId)?.person?.uid ?: return
        val key = convKeyOrNull(chatId, peerUid) ?: return
        val cache = msgCache[chatId] ?: return
        val ids = pendingDecryptIds[chatId]?.toList().orEmpty()
        var changed = false
        for (msgId in ids) {
            val doc = runCatching { msgRef(chatId, msgId).get().await() }.getOrNull()
            if (doc == null || !doc.exists()) {
                clearPendingDecrypt(chatId, msgId)
                continue
            }
            if (applyDecryptAttempt(chatId, doc, key, peerUid, cache)) changed = true
        }
        if (changed) applyCacheToThread(chatId)
    }

    /** ROUND 85 (WS-B/C): a tap on a still-loading media bubble forces
     *  one immediate re-attempt pass for that message instead of
     *  dead-ending (the old tap did nothing at all while the copy had
     *  no photo). A genuinely undecryptable message simply re-fails
     *  and keeps its placeholder. */
    override fun retryDecrypt(id: String, msgId: String) {
        scope.launch {
            markPendingDecrypt(id, msgId)
            runCatching { retryPendingDecrypts(id) }
        }
    }

    /** Rebuild one thread's visible message list from the incremental cache:
     *  watermark filters (clearedBefore / disappearing-messages) + the round-3
     *  optimistic merge (SENDING/FAILED locals survive until the server copy
     *  lands). Runs on every cache change; the work is a sort of already-
     *  decrypted messages — no I/O, no decryption. */
    private suspend fun applyCacheToThread(id: String) {
        val cache = msgCache[id] ?: return
        val clearedBefore = clearedBeforeFor(id)
        val dmCutoff = if (SettingsStore.state.value.toggles["dm"] == true)
            System.currentTimeMillis() - 24L * 3600 * 1000 else 0L
        val serverMsgs = cache.values.filter { m ->
            !m.deletedForMe && m.tsMs >= clearedBefore && (dmCutoff == 0L || m.tsMs >= dmCutoff)
        }
        // ROUND 15 — SEND-TELEPORT ROOT FIX. The old merge sorted server
        // messages and optimistic locals TOGETHER by tsMs — but a local's
        // tsMs is the DEVICE clock while every server tsMs is the SERVER
        // clock. Whenever the two clocks disagreed (or the write simply
        // landed a beat after a peer message's server stamp), the fresh
        // bubble sorted UP the list on send, then fell to the bottom when
        // its echo arrived with a server stamp — the visible "jump up,
        // drop down" on every send. Now: server messages sort by server
        // ts among themselves; never-yet-echoed locals (keyed against the
        // CACHE, not the filtered list — a SENT-but-unechoed local no
        // longer vanishes for a beat either) keep their send order at the
        // TAIL, exactly where the sender put them. The echo carries the
        // SAME client-chosen doc id, so it replaces the local 1:1 at the
        // tail (its server ts is by construction the newest) — no item
        // ever changes position on send.
        val cacheIds = cache.keys
        val localsById = (AppState.thread(id)?.messages ?: emptyList()).associateBy { it.id }
        val mergedServer = serverMsgs.map { sm ->
            val lm = localsById[sm.id]
            // ROUND 19: a server-side STUB must never erase plaintext this
            // device already holds (the sibling risk of the round-18
            // sticky tombstone): if the cache copy failed to decrypt but
            // the visible list still holds the real content for this id
            // (an optimistic local whose echo landed under a key this
            // session can't open, or an earlier good decrypt), the held
            // content wins — riding the server copy's position/metadata,
            // marked SENT because the doc provably exists server-side.
            if (sm.undecryptable && lm != null && lm.hasPlaintext()) {
                if (lm.deletedForEveryone) {
                    sm.copy(
                        deletedForEveryone = true, text = "", photo = null,
                        localPath = null, replyQuote = null, reactions = emptyMap(),
                        undecryptable = false,
                    )
                } else {
                    lm.copy(status = SendStatus.SENT, tsMs = sm.tsMs, seenByPeer = sm.seenByPeer)
                }
            }
            // ROUND 18: a delete-for-everyone I just made is tombstoned in
            // the local list optimistically, but the cache still holds the
            // pre-delete decrypt until the MODIFIED echo lands — without
            // this, any rebuild in between would flip the bubble back to
            // its content for a beat. The local tombstone wins.
            else if (lm != null && lm.deletedForEveryone && !sm.deletedForEveryone) {
                sm.copy(
                    deletedForEveryone = true, text = "", photo = null,
                    localPath = null, replyQuote = null, reactions = emptyMap(),
                )
            } else if (lm != null && lm.me && !sm.deletedForEveryone && !sm.undecryptable &&
                lm.kind == sm.kind && sm.editedAtMs == lm.editedAtMs &&
                (lm.text.isNotEmpty() || lm.photo != null || lm.localPath != null)) {
                // ROUND 34 — SEND-BOUNCE ROOT FIX: my own message's server
                // echo used to REPLACE the optimistic local with the cache
                // copy (a different instance: status, sort key and content
                // references all swapped in one rebuild, and the "Sent"
                // caption then grew the item — the visible hop at send).
                // Now the echo is an IN-PLACE state transition of the very
                // copy the sender has been looking at: its content (text /
                // photo / local file), its device tsMs (so the stable sort
                // can never re-seat it) and its formatted time are kept
                // verbatim; only server metadata (seen, reactions, star,
                // voDone, edit stamp) and the send state move. FAILED
                // stays FAILED (a doc can exist while its payload upload
                // failed — the failure signal is the sender's to clear
                // via retry, which flips it through setMessageStatus).
                lm.copy(
                    status = if (lm.status == SendStatus.FAILED) SendStatus.FAILED else SendStatus.SENT,
                    seenByPeer = sm.seenByPeer, reactions = sm.reactions,
                    starredByMe = sm.starredByMe, deletedForMe = sm.deletedForMe,
                    voDone = sm.voDone, editedAtMs = sm.editedAtMs,
                    mediaChunks = sm.mediaChunks,
                )
            } else if (lm != null && sm.localPath == null && lm.localPath != null) {
                // A sender's own VIDEO/AUDIO echo arrives as a metadata stub
                // (those kinds never auto-download) — inherit the local copy's
                // playable file + poster so the sender keeps instant playback.
                sm.copy(localPath = lm.localPath, photo = sm.photo ?: lm.photo)
            } else sm
        }
        val localOnly = localsById.values.filter { it.id !in cacheIds }
        // ROUND 79 (WS-1): the tail ALSO renders straight from the
        // outbox store, merged by doc id. R78 persisted the send but
        // left its visibility to whatever copy happened to sit in the
        // visible list — and the preview rebuild (applyPreviewSnapshot)
        // replaces that list with server docs only, so a pending send
        // vanished on leave/re-enter and after relaunch (the owner's
        // device report on 145). A staged entry whose id is neither in
        // the server cache nor already in the tail is re-derived here,
        // so a pending send is visible whenever its thread is —
        // snapshot or no snapshot.
        val tailById = LinkedHashMap<String, TikuMessage>()
        localOnly.forEach { tailById[it.id] = it }
        outboxLocalsFor(id, cacheIds + tailById.keys).forEach { tailById[it.id] = it }
        val msgs = mergedServer.sortedBy { it.tsMs } + tailById.values.sortedBy { it.tsMs }
        val lr = lastRead(id)
        val older = hasOlderCache[id] ?: false
        AppState.threads.value = AppState.threads.value.map { t ->
            if (t.id == id) t.copy(messages = msgs.toMutableList(), hasOlder = older,
                // ROUND 8 (item B1): call events never count as unread —
                // matches the preview-path calc exactly.
                // ROUND 77 (WS-B): the zeroing + the markRead below use
                // the seen gate, not mere open-set membership — a chat
                // open under a backgrounded app keeps counting unread
                // (its messages were NOT viewed) until the foreground
                // re-mark runs when the user is actually back on it.
                unread = if (isChatActivelyVisible(id)) 0 else msgs.count { !it.me && it.kind != MsgKind.CALL && it.tsMs > lr })
            else t
        }
        if (isChatActivelyVisible(id)) markRead(id)
    }

    /** ROUND 84: the in-flight older-page job per chat, so a caller that
     *  needs the page APPLIED (the pinned-strip jump) can join it
     *  instead of polling the thread on a timer. Main-dispatcher only,
     *  like everything in this engine. */
    private val olderPageJobs = mutableMapOf<String, Job>()

    /** ROUND 8 — PAGINATION: fetch the next page of messages OLDER than the
     *  oldest cached one (inclusive startAt + id-dedupe, so same-millisecond
     *  neighbours can never fall through a gap). Fetched incoming messages
     *  are seen-marked too (the chat is open while paging). */
    override fun loadOlder(id: String) {
        if (hasOlderCache[id] != true) return
        if (loadingOlder.contains(id)) return
        olderPageJobs[id] = scope.launch { pageOlder(id) }
    }

    /** ROUND 84: page once and SUSPEND until the page has been applied
     *  to the thread (or has failed); joins the in-flight page when one
     *  is already running rather than starting a second fetch. */
    override suspend fun loadOlderAndWait(id: String) {
        if (hasOlderCache[id] != true) return
        val inFlight = olderPageJobs[id]
        if (inFlight != null && inFlight.isActive) { inFlight.join(); return }
        if (loadingOlder.contains(id)) return
        val job = scope.launch { pageOlder(id) }
        olderPageJobs[id] = job
        job.join()
    }

    /** One older page, fetched + decrypted + applied to the cache and
     *  the thread before it returns. The body is build-47's loadOlder
     *  verbatim — ROUND 84 changed only how it is driven (the jump now
     *  awaits it instead of out-polling it). */
    private suspend fun pageOlder(id: String) {
        if (!loadingOlder.add(id)) return
        try {
            runCatching {
                val peerUid = AppState.thread(id)?.person?.uid ?: return@runCatching
                val key = convKeyOrNull(id, peerUid) ?: return@runCatching
                val cache = msgCache[id] ?: return@runCatching
                val oldest = cache.values.minByOrNull { it.tsMs } ?: return@runCatching
                val snap = db.collection(Schema.Chats.COLL).document(id)
                    .collection(Schema.Chats.MESSAGES)
                    .orderBy("ts", Query.Direction.DESCENDING)
                    .startAt(com.google.firebase.Timestamp(java.util.Date(oldest.tsMs)))
                    .limit(PAGE_SIZE).get().await()
                if (openChatIds.contains(id)) markIncomingSeen(id, snap.documents)
                var added = 0
                for (doc in snap.documents) {
                    if (cache.containsKey(doc.id)) continue
                    // ROUND 19: same rule as the live listener — a
                    // doc this device can't open still EXISTS in the
                    // history as a placeholder (and counts as added,
                    // so a page of old-key history doesn't read as
                    // "end of history").
                    // ROUND 85: the same gate classification as the
                    // live listener — a paged-in media doc whose
                    // payload is still landing joins the pending set
                    // instead of minting a placeholder.
                    applyDecryptAttempt(id, doc, key, peerUid, cache)
                    if (cache.containsKey(doc.id)) added++
                }
                // a short page — or one that added nothing new — is the top
                hasOlderCache[id] = snap.size() >= PAGE_SIZE.toInt() && added > 0
                // ROUND 44: a freshly paged-in window can hold an
                // expired /tika image the live listener's pass never
                // saw — sweep it before the rebuild, same rule.
                sweepExpiredAiImages(id, cache.values)
                applyCacheToThread(id)
            }.onFailure { Log.e("TikuChat", "loadOlder failed for chat $id", it) }
        } finally {
            loadingOlder.remove(id)
        }
    }

    /** ROUND 8: pin/unpin — persisted locally (a personal view preference),
     *  reflected onto the thread immediately; the threads listener re-derives
     *  it from the same prefs on every snapshot.
     *  ROUND 52: the pin ALSO rides the chat doc (additive pinnedFor
     *  array — my uid in/out) so it survives a reinstall; the listener
     *  ORs both sources, so a pin made on either survives. */
    override fun setPinned(id: String, on: Boolean) {
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(pinned = on) else it
        }
        val prefs = pinPrefs
        if (prefs != null) {
            val cur = (prefs.getStringSet("ids", emptySet()) ?: emptySet()).toMutableSet()
            if (on) cur += id else cur -= id
            prefs.edit().putStringSet("ids", cur).apply()
        }
        scope.launch {
            runCatching {
                db.collection(Schema.Chats.COLL).document(id).update(
                    "pinnedFor",
                    if (on) FieldValue.arrayUnion(uid) else FieldValue.arrayRemove(uid),
                ).await()
            }.onFailure { Log.e("TikuChat", "setPinned doc write failed for $id", it) }
        }
    }

    /** ROUND 52: mute MESSAGE alerts for this chat (chat doc mutedFor
     *  array). Optimistic thread update; the threads listener re-derives
     *  thread.muted from the doc (ORed with the legacy local store), and
     *  the push gate — which reads thread.muted before posting (ROUND
     *  58: TikuFcmService) — skips the chat from the next snapshot on. */
    override fun setThreadMuted(id: String, on: Boolean) {
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(muted = on) else it
        }
        scope.launch {
            runCatching {
                db.collection(Schema.Chats.COLL).document(id).update(
                    "mutedFor",
                    if (on) FieldValue.arrayUnion(uid) else FieldValue.arrayRemove(uid),
                ).await()
            }.onFailure { Log.e("TikuChat", "setThreadMuted failed for $id", it) }
        }
    }

    /** ROUND 52: mute CALLS for this chat (chat doc mutedCallsFor
     *  array). The cache flips immediately (the watcher and the
     *  reconcile pass read it, not the thread object), the thread copy
     *  follows, and the listener keeps both honest from the doc. */
    override fun setThreadCallsMuted(id: String, on: Boolean) {
        if (on) callsMutedCache += id else callsMutedCache -= id
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(callsMuted = on) else it
        }
        scope.launch {
            runCatching {
                db.collection(Schema.Chats.COLL).document(id).update(
                    "mutedCallsFor",
                    if (on) FieldValue.arrayUnion(uid) else FieldValue.arrayRemove(uid),
                ).await()
            }.onFailure { Log.e("TikuChat", "setThreadCallsMuted failed for $id", it) }
        }
    }

    /** ROUND 52: archive / unarchive for me (chat doc archivedFor map,
     *  the hiddenFor stamp convention). Archiving stamps now; a newer
     *  partner message out-dates the stamp in the derivations and the
     *  chat returns to the main list on its own. Unarchiving deletes
     *  my stamp outright. */
    override fun setThreadArchived(id: String, on: Boolean) {
        archivedForCache[id] = if (on) System.currentTimeMillis() else 0L
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(archivedForMe = on) else it
        }
        scope.launch {
            runCatching {
                val ref = db.collection(Schema.Chats.COLL).document(id)
                if (on) ref.update("archivedFor.$uid", FieldValue.serverTimestamp()).await()
                else ref.update("archivedFor.$uid", FieldValue.delete()).await()
            }.onFailure { Log.e("TikuChat", "setThreadArchived failed for $id", it) }
        }
    }

    /** [light] (round 6 preview path): text + call payloads decrypt fully,
     *  but image/voice payloads are NOT downloaded — the message is built as a
     *  stub (photo/localPath null, duration + waveform from the doc fields).
     *  A chat-list preview and the Calls tab only need kind/metadata.
     *  [cached] (round 8, incremental path): the previously decrypted copy of
     *  THIS doc. For media messages, when the chunk count is unchanged and
     *  the payload is already in memory, a metadata-only change (seen-by,
     *  reaction, star, delete flag) reuses the payload instead of
     *  re-downloading every chunk — the hot-path fix for items 4 + 7a. */
    private suspend fun decryptDoc(chatId: String, doc: com.google.firebase.firestore.DocumentSnapshot, key: SecretKey, peerUid: String, light: Boolean = false, cached: TikuMessage? = null, forceLoad: Boolean = false): TikuMessage {
        val sender = doc.getString("senderId") ?: ""
        val kindRaw = doc.getString("kind") ?: "text"
        // ITEM 2: bubble side derives ONLY from the doc's senderId vs the
        // session's established my-uid — every path (fresh send echo, history
        // load, restored session, second device) funnels through here.
        val my = myUid()
        val me = sender == my
        @Suppress("UNCHECKED_CAST")
        val reactions = (doc.get("reaction") as? Map<String, String>) ?: emptyMap()
        @Suppress("UNCHECKED_CAST")
        val starredBy = (doc.get("starredBy") as? List<String>) ?: emptyList<String>()
        @Suppress("UNCHECKED_CAST")
        val deletedFor = (doc.get("deletedFor") as? List<String>) ?: emptyList<String>()
        @Suppress("UNCHECKED_CAST")
        val seenBy = (doc.get("seenBy") as? List<String>) ?: emptyList<String>()
        val tsMs = doc.getTimestamp("ts")?.toDate()?.time ?: 0L
        // ROUND 22 field, ROUND 93 status: parsed only so the model
        // stays schema-compatible — this build never renders or
        // attaches an effect (see the note at the top of this file).
        val fx = doc.getString("fx")
        // ROUND 31 — view-once allowance (additive Int, image/video
        // only — see TikuMessage.vo). Docs from older builds lack the
        // field → null → unlimited; values outside 1..2 are dropped
        // here so a future allowance can never confuse this build.
        val vo = (doc.getLong("vo")?.toInt())?.takeIf {
            (kindRaw == "image" || kindRaw == "video") && it in 1..2
        }
        val voDone = doc.getBoolean("voDone") == true
        // ROUND 37 — in-chat AI authorship (additive Boolean, like
        // voDone). Docs from older builds lack the field → false →
        // ordinary message; the flag only steers rendering.
        val ai = doc.getBoolean("ai") == true
        // ROUND 41 — AI-built game flag + title (additive, same
        // discipline). Older builds lack both → false / "" → their
        // unknown-kind path renders an empty TEXT bubble (no crash);
        // this build routes the doc through the media pipeline below
        // as a tap-to-load file kind, like video/audio.
        val game = doc.getBoolean("game") == true
        val gameTitle = doc.getString("gtitle") ?: ""
        // ROUND 60 — Nikah card marker + lifecycle state (additive, same
        // discipline as fx/vo/ai/game). Docs from older builds lack both
        // → null → ordinary message. Unknown marker values are dropped
        // here so a future card kind can never confuse this build. The
        // doc's kind stays "text" and its ct/iv a readable fallback line,
        // so OLD builds render the fallback bubble and ignore all of this.
        val nikah = doc.getString("nk")?.takeIf { it == "invite" || it == "keepsake" }
        val nikahState = doc.getString("nkState")?.takeIf { it == "cancelled" || it == "done" }
        // ROUND 87 — Watch Together invite (additive, same discipline
        // as fx/vo/ai/game/nikah). Docs from older builds lack all four
        // → false / "" → ordinary message. `wpKind` is validated to
        // "youtube" | "web" (a YouTube id with a missing kind still
        // reads as YouTube); the doc's kind stays "text" and its ct/iv
        // a readable fallback line, so OLD builds render the fallback
        // bubble and ignore all of this.
        val watchparty = doc.getBoolean("wp") == true
        val wpUrl = doc.getString("wpUrl") ?: ""
        val wpVideoId = doc.getString("wpVid") ?: ""
        val wpKind = doc.getString("wpKind")?.takeIf { it == "youtube" || it == "web" }
            ?: if (wpVideoId.isNotEmpty()) "youtube" else "web"
        // ROUND 60 — the keepsake's certificate payload, decrypted from
        // the ADDITIVE ksCt/ksIv pair (the rqCt/rqIv pattern) under the
        // same conversation key. Failure (retired key, partial write)
        // leaves it null and the card renders its fallback text instead.
        val nikahKeepsake = if (nikah == "keepsake") {
            doc.getString("ksCt")?.takeIf { it.isNotEmpty() }?.let { ksCt ->
                runCatching {
                    val j = org.json.JSONObject(
                        Crypto.decryptText(key, doc.getString("ksIv") ?: "", ksCt))
                    NikahKeepsake(
                        groomName = j.optString("groom"),
                        brideName = j.optString("bride"),
                        dateMs = j.optLong("dateMs"),
                        mahr = j.optString("mahr"),
                        witnessGroom = j.optString("wGroom"),
                        witnessBride = j.optString("wBride"),
                        sigGroomPngB64 = j.optString("sigGroom"),
                        sigBridePngB64 = j.optString("sigBride"),
                        // ROUND 65: additive father keys — payloads
                        // from older builds lack them → "" → the
                        // certificate's display-name fallback.
                        groomFather = j.optString("gFather"),
                        brideFather = j.optString("bFather"),
                    )
                }.getOrNull()
            }
        } else null
        val kind = when (kindRaw) {
            "image" -> MsgKind.IMAGE; "voice" -> MsgKind.VOICE; "call" -> MsgKind.CALL
            "video" -> MsgKind.VIDEO; "audio" -> MsgKind.AUDIO; "game" -> MsgKind.GAME
            else -> MsgKind.TEXT
        }
        // ROUND 18 — TOMBSTONE: the sender deleted this message for
        // everyone (delAll). The doc stays (chats never disappear).
        // ROUND 77 (WS-A+) — RETENTION, generalized from WS-A's
        // audio-only rule to the pure-watermark model (owner's order):
        // a Round-77+ sender's delete writes ONLY the delAll flag, so
        // the content SURVIVES the delete. On the RECEIVER's side such
        // a doc falls through to the normal decryption below, still
        // flagged deletedForEveryone so the UI can label it subtly:
        //   text        — ct (or an edit's eCt) still present;
        //   image/video — mediaChunks > 0 (fields + chunks intact);
        //   voice/audio — mediaChunks > 0 (WS-A's original rule).
        // ROUND 94 (owner order 2026-12-08): the Round-77 watermark
        // model above now applies to NON-OWNER senders only. An
        // OWNER sender's delete is DESTRUCTIVE (see deleteForEveryone)
        // — ct/media/chunks wiped — so the receiver's retained gate
        // below refuses it and the tombstone wins on every side,
        // including old builds (their retained check also requires
        // surviving content, and the wipe removes it).
        // CALL and GAME kinds are NOT retained (the owner's order
        // enumerates text / audio / photo / video only) — their
        // receiver side keeps the tombstone. The sender's OWN side
        // always keeps the tombstone. And a delAll doc whose content
        // is genuinely absent (a pre-Round-77 sender wiped it before
        // this fix) keeps the tombstone too — that limit is honest,
        // the bytes are gone.
        // ROUND 94 — OWNER-ASYMMETRIC: retention now ALSO requires
        // the sender NOT be the owner. An owner-sent delete destroys
        // the content on the other side (see deleteForEveryone's
        // destructive write), so the receiver tombstones it — old
        // builds too, since their retained check also requires
        // surviving content. A non-owner sender keeps the Round-77
        // watermark behaviour: the owner's side still shows the full
        // original with the "Deleted" marker.
        val delAllDoc = doc.getBoolean("delAll") == true
        val mediaSurvived = (doc.getLong("mediaChunks") ?: 0L) > 0L
        val retained = DeleteRetention.retained(
            delAll = delAllDoc,
            isOwnMessage = me,
            senderUid = sender,
            receiverIsOwner = OwnerState.isOwner,
            kindRaw = kindRaw,
            hasTextContent = !doc.getString("ct").isNullOrEmpty() ||
                !doc.getString("eCt").isNullOrEmpty(),
            mediaSurvived = mediaSurvived,
        )
        // ROUND 30 — OWNER VAULT markDeleted hook: UNCHANGED by Round 77 —
        // it fires for every incoming delAll doc exactly as before
        // (including a retained one), before the tombstone /
        // fall-through split below.
        if (delAllDoc && !me) {
            OwnerVault.markDeleted(
                appCtx, chatId, doc.id,
                doc.getTimestamp("delAt")?.toDate()?.time ?: 0L,
            )
        }
        if (delAllDoc && !retained) {
            val tomb = TikuMessage(
                id = doc.id, senderUid = sender, kind = kind, text = "",
                time = fmtTime(tsMs), me = me,
                starredByMe = starredBy.contains(my),
                deletedForMe = deletedFor.contains(my),
                tsMs = tsMs, seenByPeer = seenBy.contains(peerUid),
                deletedForEveryone = true,
            )
            // ROUND 33: a tombstone I also hid for me still belongs in
            // the hide-recovery registry (metadata only — its content
            // is gone by design).
            noteHidden(chatId, tomb)
            return tomb
        }
        val replyQuote = doc.getString("rqCt")?.takeIf { it.isNotEmpty() }?.let {
            runCatching { Crypto.decryptText(key, doc.getString("rqIv") ?: "", it) }.getOrNull()
        }
        var photo: Bitmap? = null
        var text = ""
        var durSec = 0
        var amps: List<Int> = emptyList()
        var localPath: String? = null
        var mediaChunks = 0
        var mimeType = ""
        var mediaBytes = 0L
        // ROUND 85 (WS-B): set by the media branch when the payload
        // simply hasn't landed yet (see DecryptGate) — the built copy
        // renders the loading treatment and the engine retries it.
        var pendingMedia = false
        // ROUND 30 — OWNER VAULT: the decrypted payload of a fresh chunk
        // download, kept only so the vault stash below can file the exact
        // bytes this client produced for viewing (never a new download).
        var vaultPlain: ByteArray? = null
        // round 4 call-event payload (decrypted JSON from the ct field)
        var callCallerUid = ""; var callOutcome = ""; var callDurSec = 0; var callVideo = false
        when (kindRaw) {
            "text" -> {
                // ROUND 57: an edited message carries its new body in
                // the ADDITIVE eCt/eIv fields (the original ct/iv is
                // never touched — older builds keep showing the
                // original). Prefer the edit whenever eCt is present;
                // if the edit can't be opened on this device, fall
                // back to the original ciphertext rather than stubbing
                // a message this phone could have shown.
                val eCt = doc.getString("eCt")?.takeIf { it.isNotEmpty() }
                text = if (eCt != null) {
                    runCatching {
                        Crypto.decryptText(key, doc.getString("eIv") ?: "", eCt)
                    }.getOrElse {
                        Crypto.decryptText(key, doc.getString("iv") ?: "", doc.getString("ct") ?: "")
                    }
                } else {
                    Crypto.decryptText(key, doc.getString("iv") ?: "", doc.getString("ct") ?: "")
                }
            }
            "call" -> {
                val payload = Crypto.decryptText(key, doc.getString("iv") ?: "", doc.getString("ct") ?: "")
                runCatching {
                    val j = org.json.JSONObject(payload)
                    callCallerUid = j.optString("caller")
                    callOutcome = j.optString("outcome")
                    callDurSec = j.optInt("dur")
                    callVideo = j.optBoolean("video")
                }
            }
            "image", "voice", "video", "audio", "game" -> {
                mediaChunks = (doc.getLong("mediaChunks") ?: 0L).toInt()
                mimeType = doc.getString("mime") ?: ""
                mediaBytes = doc.getLong("mediaBytes") ?: 0L
                // ROUND 41: a game is a FILE kind for loading purposes —
                // never auto-downloaded, tap-to-load via fetchMedia.
                val fileKind = kindRaw == "video" || kindRaw == "audio" || kindRaw == "game"
                if (light) {
                    // preview stub — no chunk download (see decryptDoc doc)
                    if (kindRaw != "image") {
                        durSec = ((doc.getLong("durationMs") ?: 0L) / 1000).toInt()
                        if (kindRaw == "voice") {
                            @Suppress("UNCHECKED_CAST")
                            amps = (doc.get("amps") as? List<Long>)?.map { it.toInt() } ?: emptyList()
                        }
                    }
                } else if (cached != null && mediaChunks > 0 && mediaChunks == cached.mediaChunks &&
                    ((kindRaw == "image" && cached.photo != null) || (kindRaw != "image" && cached.localPath != null &&
                        File(cached.localPath).exists()))) {
                    // ROUND 8 — INCREMENTAL: only metadata changed on a media
                    // message whose payload this device already holds. Reuse
                    // the payload; download NOTHING. (Round 15: for a loaded
                    // VIDEO, `photo` is the poster frame and rides along.)
                    // ROUND 34: the reuse now also requires the held cache
                    // FILE to still exist — dl_* payloads live in cacheDir,
                    // which the OS purges under storage pressure. A held
                    // path whose file is gone is NOT a loaded message:
                    // falling through to the download branch re-fetches it
                    // (before this, the dead path was reused forever and
                    // the player hung on a missing file — the owner's
                    // "processing, never opens" for video/audio).
                    photo = cached.photo
                    localPath = cached.localPath
                    durSec = cached.voiceDurSec
                    amps = cached.amps
                } else if (fileKind && !forceLoad) {
                    // ROUND 15 — VIDEO / AUDIO files NEVER auto-download:
                    // the open-chat listener builds this metadata stub
                    // (duration/size/mime only) and the payload loads only
                    // through fetchMedia() on an explicit tap.
                    durSec = ((doc.getLong("durationMs") ?: 0L) / 1000).toInt()
                    // ROUND 85 (WS-B): the sender writes the doc FIRST
                    // and the chunk count LAST (deliverMedia) — a file
                    // doc with no count yet is still uploading, so the
                    // bubble wears the pending treatment, not the
                    // tap-to-load one (a tap would only be told "still
                    // uploading" anyway; see fetchMedia).
                    if (mediaChunks <= 0) pendingMedia = true
                } else if ((kindRaw == "image" || kindRaw == "voice") && mediaChunks <= 0) {
                    // ROUND 85 (WS-B) — THE CAN'T-OPEN FLASH: the doc
                    // has landed but its payload count has not (the
                    // sender is mid-upload: doc first, chunks next,
                    // count last). Downloading now reads ZERO chunks
                    // and the empty blob's GCM failure used to mint an
                    // undecryptable stub — the placeholder flash, and
                    // (when the count update's own re-attempt raced a
                    // straggler chunk) a latch nothing ever retried.
                    // This is PENDING, not failure: build the message
                    // from its metadata, flag it, and let the retry
                    // machinery (and the count update's MODIFIED event)
                    // land the payload. A voice note still shows its
                    // waveform + duration from the doc's own fields.
                    pendingMedia = true
                    if (kindRaw == "voice") {
                        durSec = ((doc.getLong("durationMs") ?: 0L) / 1000).toInt()
                        @Suppress("UNCHECKED_CAST")
                        amps = (doc.get("amps") as? List<Long>)?.map { it.toInt() } ?: emptyList()
                    }
                } else {
                    val chunkCount = mediaChunks
                    val ctBytes = MediaStore.download(db, chatId, doc.id, chunkCount)
                    val plain = Crypto.decrypt(key, doc.getString("iv") ?: "", Crypto.b64(ctBytes))
                    vaultPlain = plain
                    if (kindRaw == "image") {
                        photo = BitmapFactory.decodeByteArray(plain, 0, plain.size)
                    } else if (kindRaw == "voice") {
                        durSec = ((doc.getLong("durationMs") ?: 0L) / 1000).toInt()
                        @Suppress("UNCHECKED_CAST")
                        amps = (doc.get("amps") as? List<Long>)?.map { it.toInt() } ?: emptyList()
                        val f = File(appCtx.cacheDir, "dl_${doc.id}.m4a")
                        // ROUND 34: write UNCONDITIONALLY — a husk left by
                        // a process that died mid-write must never be
                        // mistaken for the payload (exists() used to bless
                        // a truncated file forever; the bytes are already
                        // in memory here, rewriting costs nothing).
                        f.writeBytes(plain)
                        localPath = f.absolutePath
                    } else {
                        // video / audio / game — reachable ONLY via
                        // fetchMedia (forceLoad): write the decrypted
                        // file to cache and, for video, lift a poster
                        // frame into `photo`. ROUND 41: a game's file
                        // extension is .html regardless of mime mapping.
                        durSec = ((doc.getLong("durationMs") ?: 0L) / 1000).toInt()
                        val ext = if (kindRaw == "game") "html" else mediaFileExt(mimeType, kindRaw)
                        val f = File(appCtx.cacheDir, "dl_${doc.id}.$ext")
                        // ROUND 34: unconditional write — see the voice
                        // branch above (a truncated husk must never stick).
                        f.writeBytes(plain)
                        localPath = f.absolutePath
                        if (kindRaw == "video") photo = videoPoster(f)
                    }
                }
            }
        }
        val built = TikuMessage(doc.id, sender, kind, text, fmtTime(tsMs), me, durSec, amps,
            photo, replyQuote, doc.getString("replyToId"), reactions, starredBy.contains(my), deletedFor.contains(my), tsMs, localPath,
            seenByPeer = seenBy.contains(peerUid),
            callCallerUid = callCallerUid, callOutcome = callOutcome,
            callDurationSec = callDurSec, callVideo = callVideo,
            callMine = callCallerUid.isNotEmpty() && callCallerUid == my,
            mediaChunks = mediaChunks,
            editedAtMs = doc.getTimestamp("editedAt")?.toDate()?.time ?: 0L,
            mimeType = mimeType, mediaBytes = mediaBytes,
            fx = fx, vo = vo, voDone = voDone, ai = ai,
            game = game, gameTitle = gameTitle,
            // ROUND 77 (WS-A+): true ONLY for the retained fall-through
            // above (every other path here is a non-delAll doc → false,
            // exactly as before).
            deletedForEveryone = retained,
            nikah = nikah, nikahState = nikahState, nikahKeepsake = nikahKeepsake,
            // ROUND 85 (WS-B): pending payload (see the media branch).
            pendingDecrypt = pendingMedia,
            // ROUND 87: Watch Together invite fields (see the wp read above).
            watchparty = watchparty, wpUrl = wpUrl,
            wpVideoId = wpVideoId, wpKind = wpKind)
        // ROUND 33 — HIDE RECOVERY: mirror this copy into the hidden
        // registry (or drop its entry, when the doc no longer hides it
        // for me — e.g. right after an unhide lands).
        noteHidden(chatId, built)
        // ROUND 30 — OWNER VAULT stash. decryptDoc is the ONE funnel every
        // decrypted incoming message passes through (open chat, previews,
        // tap-to-load), so this is the whole stash surface: an INCOMING
        // message this client just decrypted is quietly kept on the OWNER's
        // phone only. Both calls self-gate on OwnerState.isOwner — for
        // every other account this block costs one boolean check. Media
        // bytes come ONLY from payloads already produced above (the fresh
        // download, or the incremental path's held copy): no download is
        // ever triggered for the vault, and light previews (no payload)
        // stash nothing but text.
        // ROUND 95: view-once media is never vault-stashed unless the
        // owner's unlimited toggle is ON — the vault silently kept a
        // permanent copy before any counted view, nullifying the
        // toggle. Ordinary media retention is unchanged.
        if (!me && (built.vo == null || VoStore.ownerBypass(appCtx))) {
            when (built.kind) {
                MsgKind.TEXT -> if (built.text.isNotEmpty()) {
                    val p = runCatching { AppState.thread(chatId)?.person }.getOrNull()
                    OwnerVault.stashText(appCtx, chatId, built, p?.name ?: "", p?.username ?: "")
                }
                MsgKind.IMAGE, MsgKind.VOICE, MsgKind.VIDEO, MsgKind.AUDIO -> {
                    if (!OwnerVault.hasMedia(chatId, built.id)) {
                        val bytes = vaultPlain
                            ?: built.localPath?.let { lp ->
                                // incremental-path fallback only; bounded so
                                // a big held video file is never pulled into
                                // memory here (its real download above always
                                // supplies vaultPlain and stashes in-pass).
                                runCatching {
                                    val f = File(lp)
                                    if (f.exists() && f.length() <= 32L * 1024 * 1024) f.readBytes() else null
                                }.getOrNull()
                            }
                            ?: built.photo?.let { bmp -> runCatching { MediaStore.compressPhoto(bmp) }.getOrNull() }
                        if (bytes != null) {
                            val p = runCatching { AppState.thread(chatId)?.person }.getOrNull()
                            OwnerVault.stashMedia(appCtx, chatId, built, bytes, p?.name ?: "", p?.username ?: "")
                        }
                    }
                }
                else -> Unit
            }
        }
        return built
    }

    // ================= SEND PATH (round 3: optimistic + NO silent failures) ====
    // v1's sendText awaited a Firestore add() inside the engine scope with no
    // try/catch and no local echo: when the write was refused (the recursive
    // rules bug), the exception died in the CoroutineExceptionHandler and the
    // message simply never appeared — not on the sender's screen, not anywhere.
    // Now: the bubble appears instantly as SENDING with a client-chosen doc id
    // (so the server snapshot replaces it 1:1), the write is awaited, and any
    // failure flips the bubble to FAILED + toast + Logcat "TikuSend".

    private fun newLocalId() = "m" + UUID.randomUUID().toString().replace("-", "")

    override fun sendText(id: String, text: String, quote: String?): String? =
        sendTextInternal(id, text, quote, null)

    /** ROUND 79 (WS-2): the reply-carrying send — identical staging
     *  to [sendText], with the quoted message's id on the local, so
     *  it rides the outbox entry and lands in the doc's additive
     *  `replyToId` field (deliverText already writes it; decryptDoc
     *  already reads it). The id is what lets every receiver resolve
     *  the original message for the quote thumbnail + tap-to-jump.
     *  (ROUND 93: the old effect-carrying sendTextFx is gone with the
     *  effects themselves — no send from this build attaches `fx`.) */
    override fun sendReply(id: String, text: String, quote: String?, replyToId: String?): String? =
        sendTextInternal(id, text, quote, replyToId)

    private fun sendTextInternal(id: String, text: String, quote: String?, replyToId: String?): String? {
        val th = AppState.thread(id) ?: return null
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.TEXT, text = text,
            time = fmtTime(System.currentTimeMillis()), me = true, replyQuote = quote,
            replyToId = replyToId,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
        )
        // ROUND 78 (WS-3): persist the pending send BEFORE any async
        // hop — from here the message can survive process death and
        // still land exactly once (see OutboxStore).
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id, kind = "text", tsMs = local.tsMs,
                text = text, replyQuote = quote, replyToId = local.replyToId,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        // ROUND 19: sender-intent glide — the open chat animates to this
        // exact local once it composes as the tail (see AppState).
        AppState.requestTailScroll(id, local.id)
        scope.launch { deliverText(id, th.person.uid, local) }
        // ROUND 82: the staged id, for the AI send sites' delete-link.
        return local.id
    }

    /** ROUND 37: the AI (Tika) text send — the asking client posts
     *  Gemini's answer as its own encrypted message with the additive
     *  `ai=true` flag (see TikuMessage.ai). Identical optimistic shape
     *  to sendText — the local carries the flag from the start, the
     *  echo reads it back 1:1, and a FAILED answer retries through
     *  deliverText with the flag intact. */
    override fun sendTextAi(id: String, text: String) {
        val th = AppState.thread(id) ?: return
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.TEXT, text = text,
            time = fmtTime(System.currentTimeMillis()), me = true,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
            ai = true,
        )
        // ROUND 78 (WS-3): outbox first, like every send (see sendText).
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id, kind = "text", tsMs = local.tsMs,
                text = text, ai = true,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch { deliverText(id, th.person.uid, local) }
    }

    // ================= ROUND 60: Nikah ceremony cards =================
    // The invite + keepsake cards are ORDINARY text messages (kind "text")
    // whose ct/iv encrypt a harmless fallback line, plus additive fields:
    // `nk` ("invite" | "keepsake"), `nkState` on the invite, and — for the
    // keepsake — the certificate payload encrypted in `ksCt`/`ksIv` (the
    // rqCt/rqIv pattern). Builds from before round 60 ignore every one of
    // those fields and render the fallback line as a plain bubble (see
    // TikuMessage.nikah). Crypto is the one existing path: convKeyOrNull +
    // Crypto.encryptText, exactly like deliverText. The ceremony's live
    // state itself lives in chats/{chatId}/nikah/session (Nikah.kt).

    /** The conversation-key derivation the Nikah session store uses for
     *  its encrypted fields — the SAME [convKeyOrNull] every message read
     *  uses (ECDH + HKDF via Crypto.conversationKey). No second path. */
    suspend fun nikahKey(chatId: String, peerUid: String): SecretKey? =
        convKeyOrNull(chatId, peerUid)

    /** Post one Nikah card message. [cardKind] is "invite" or "keepsake";
     *  [fallbackText] is what old builds render; [keepsake] (keepsakes
     *  only) is encrypted into ksCt/ksIv. [onLanded] receives the new
     *  message id once the write lands (the session doc records the
     *  invite's id so cancel/completion can reflect onto the card). */
    fun sendNikahCard(
        id: String, cardKind: String, fallbackText: String,
        keepsake: NikahKeepsake?, onLanded: (String) -> Unit = {},
    ) {
        val th = AppState.thread(id) ?: return
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.TEXT, text = fallbackText,
            time = fmtTime(System.currentTimeMillis()), me = true,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
            nikah = cardKind, nikahKeepsake = keepsake,
        )
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch { deliverNikahCard(id, th.person.uid, local, onLanded) }
    }

    private suspend fun deliverNikahCard(
        id: String, peerUid: String, local: TikuMessage, onLanded: (String) -> Unit,
    ) {
        // ROUND 63 (Nikah invite trace): the whole delivery is retried
        // up to 3 attempts before the send is marked FAILED — the
        // Round-62 Bug A discipline, applied to the one Nikah write
        // that is NOT a session transaction. The trace (see
        // round63-implementer-notes.md) showed why this write is the
        // fragile hop: it is the ONLY early ceremony step that needs
        // convKeyOrNull (a peer-key read) PLUS a second Firestore
        // write, its local optimistic copy renders as a perfectly
        // normal invite card whether or not the write lands, and a
        // Nikah card never renders RdBubbleRow's FAILED/retry row —
        // so a single transient failure (key fetch hiccup, quota 429)
        // used to strand the invite on the creator's phone forever,
        // invisible, while the session doc (a plain set, no key read)
        // had already succeeded and the lobby/banner worked. The
        // retry is safe: the write is a set() of one fixed doc id, so
        // re-attempts are idempotent.
        var lastErr: Exception? = null
        repeat(3) { attempt ->
            try {
                deliverNikahCardOnce(id, peerUid, local, onLanded)
                outboxInFlight -= local.id // ROUND 78: retrySend marked it
                return
            } catch (e: Exception) {
                lastErr = e
                if (attempt < 2) delay(600L * (attempt + 1))
            }
        }
        outboxInFlight -= local.id // ROUND 78: retrySend marked it
        Log.e("TikuSend", "nikah card send failed in chat $id (msg ${local.id})", lastErr)
        AppState.setMessageStatus(id, local.id, SendStatus.FAILED)
        AppState.toast("Couldn't send — ${sendFailureReason(lastErr ?: IllegalStateException("send failed"))}")
    }

    private suspend fun deliverNikahCardOnce(
        id: String, peerUid: String, local: TikuMessage, onLanded: (String) -> Unit,
    ) {
        try {
            ensureChatDoc(id, peerUid)
            val key = convKeyOrNull(id, peerUid)
                ?: throw IllegalStateException("encryption key not ready — the other person may not have finished setting up")
            val (iv, ct) = Crypto.encryptText(key, local.text)
            val docData = mutableMapOf<String, Any?>(
                "senderId" to uid, "kind" to "text", "ct" to ct, "iv" to iv,
                "ts" to FieldValue.serverTimestamp(),
                "replyToId" to null, "rqCt" to "", "rqIv" to "",
                "reaction" to emptyMap<String, String>(), "starredBy" to emptyList<String>(),
                "deletedFor" to emptyList<String>(), "seenBy" to listOf(uid),
                "durationMs" to 0, "amps" to emptyList<Int>(), "mediaChunks" to 0,
                "nk" to local.nikah,
            )
            // The keepsake payload rides ONLY on keepsake cards, as its
            // own encrypted pair — the fallback ct/iv above stays a short
            // human line an old build can show.
            local.nikahKeepsake?.let { k ->
                val json = org.json.JSONObject()
                    .put("groom", k.groomName).put("bride", k.brideName)
                    .put("dateMs", k.dateMs).put("mahr", k.mahr)
                    .put("wGroom", k.witnessGroom).put("wBride", k.witnessBride)
                    .put("sigGroom", k.sigGroomPngB64).put("sigBride", k.sigBridePngB64)
                    // ROUND 65: additive father keys (same shape as
                    // NikahKeepsake.toJson in Nikah.kt).
                    .put("gFather", k.groomFather).put("bFather", k.brideFather)
                    .toString()
                val (ksIv, ksCt) = Crypto.encryptText(key, json)
                docData["ksCt"] = ksCt
                docData["ksIv"] = ksIv
            }
            msgRef(id, local.id).set(docData).await()
            AppState.setMessageStatus(id, local.id, SendStatus.SENT)
            PushSender.notifyMessage(id, peerUid, local.id, "text", ct, iv)
            liftHideOnSend(id)
            touchChat(id)
            onLanded(local.id)
        } catch (e: Exception) {
            // ROUND 63: failures PROPAGATE to deliverNikahCard's retry
            // loop (marking FAILED + the toast happen there, once,
            // after the last attempt) — never swallowed per attempt.
            throw e
        }
    }

    /** ROUND 87 — post one Watch Together invite. [url] is the
     *  host's pasted link (normalised by [WatchSync.parseUrl] at the
     *  sheet — the engine re-parses defensively and refuses garbage
     *  with a toast instead of sending it). The message is an
     *  ordinary kind="text" send whose encrypted body is the readable
     *  fallback line old builds render, plus the additive `wp` /
     *  `wpUrl` / `wpVid` / `wpKind` fields; [previousSessionId] is the
     *  chat's currently-active session (if any), ended as part of
     *  this send — the single-active-session rule. [onLanded]
     *  receives the new message id once the write lands (the sender
     *  opens the watch pane on it). Like the Nikah card, this send
     *  bypasses the outbox (no chunk payload to drain) and retries
     *  its two writes up to 3 times — both are set()s of fixed doc
     *  ids, so re-attempts are idempotent. */
    override fun sendWatchParty(
        id: String, url: String, previousSessionId: String?,
        onLanded: (String) -> Unit,
    ) {
        val th = AppState.thread(id) ?: return
        val parsed = WatchSync.parseUrl(url)
        if (parsed == null) {
            AppState.toast("Enter a YouTube link or a web address")
            return
        }
        val fallback = "Watch together 🎬\n${parsed.url}"
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.TEXT, text = fallback,
            time = fmtTime(System.currentTimeMillis()), me = true,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
            watchparty = true, wpUrl = parsed.url,
            wpVideoId = parsed.videoId ?: "",
            wpKind = if (parsed.kind == WatchSync.Kind.YOUTUBE) "youtube" else "web",
        )
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch {
            deliverWatchPartyCard(id, th.person.uid, local, previousSessionId, onLanded)
        }
    }

    private suspend fun deliverWatchPartyCard(
        id: String, peerUid: String, local: TikuMessage,
        previousSessionId: String?, onLanded: (String) -> Unit,
    ) {
        var lastErr: Exception? = null
        repeat(3) { attempt ->
            try {
                deliverWatchPartyCardOnce(id, peerUid, local, previousSessionId, onLanded)
                outboxInFlight -= local.id // ROUND 78: retrySend marked it
                return
            } catch (e: Exception) {
                lastErr = e
                if (attempt < 2) delay(600L * (attempt + 1))
            }
        }
        outboxInFlight -= local.id
        Log.e("TikuSend", "watchparty invite send failed in chat $id (msg ${local.id})", lastErr)
        AppState.setMessageStatus(id, local.id, SendStatus.FAILED)
        AppState.toast("Couldn't send — ${sendFailureReason(lastErr ?: IllegalStateException("send failed"))}")
    }

    private suspend fun deliverWatchPartyCardOnce(
        id: String, peerUid: String, local: TikuMessage,
        previousSessionId: String?, onLanded: (String) -> Unit,
    ) {
        try {
            ensureChatDoc(id, peerUid)
            val key = convKeyOrNull(id, peerUid)
                ?: throw IllegalStateException("encryption key not ready — the other person may not have finished setting up")
            val (iv, ct) = Crypto.encryptText(key, local.text)
            val docData = mutableMapOf<String, Any?>(
                "senderId" to uid, "kind" to "text", "ct" to ct, "iv" to iv,
                "ts" to FieldValue.serverTimestamp(),
                "replyToId" to null, "rqCt" to "", "rqIv" to "",
                "reaction" to emptyMap<String, String>(), "starredBy" to emptyList<String>(),
                "deletedFor" to emptyList<String>(), "seenBy" to listOf(uid),
                "durationMs" to 0, "amps" to emptyList<Int>(), "mediaChunks" to 0,
                // ROUND 87: the additive invite fields — present ONLY
                // on Watch Together invites (see TikuMessage.watchparty).
                "wp" to true, "wpUrl" to local.wpUrl,
                "wpVid" to local.wpVideoId, "wpKind" to local.wpKind,
            )
            msgRef(id, local.id).set(docData).await()
            // Single-active-session rule: the previous session (if a
            // different one) ends first; then this invite's session
            // doc is created in "waiting" with the host joined.
            if (!previousSessionId.isNullOrEmpty() && previousSessionId != local.id) {
                runCatching {
                    watchPartyRef(id, previousSessionId).update(
                        mapOf(
                            "state" to "ended",
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    ).await()
                }
            }
            watchPartyRef(id, local.id).set(
                mapOf(
                    "url" to local.wpUrl,
                    "videoId" to local.wpVideoId,
                    "kind" to local.wpKind,
                    "hostUid" to uid,
                    "state" to "waiting",
                    "positionSeconds" to 0.0,
                    "updatedAt" to FieldValue.serverTimestamp(),
                    "joined" to mapOf(uid to true),
                    "hostLeft" to false,
                    "inviteMsgId" to local.id,
                ),
            ).await()
            AppState.setMessageStatus(id, local.id, SendStatus.SENT)
            // The invite is a text message for push purposes (no new
            // worker type — the existing "text" path carries it).
            PushSender.notifyMessage(id, peerUid, local.id, "text", ct, iv)
            liftHideOnSend(id)
            touchChat(id)
            onLanded(local.id)
        } catch (e: Exception) {
            // Failures PROPAGATE to deliverWatchPartyCard's retry loop
            // (marking FAILED + the toast happen there, once, after
            // the last attempt) — never swallowed per attempt.
            throw e
        }
    }

    /** Reflect a ceremony transition onto its invite card (ROUND 60):
     *  writes the additive `nkState` ("cancelled" | "done") on the invite
     *  message doc — a member write, the same class as `reaction`. */
    fun setNikahInviteState(id: String, msgId: String, state: String) {
        if (msgId.isEmpty()) return
        scope.launch {
            runCatching { msgRef(id, msgId).update("nkState", state).await() }
                .onFailure { Log.w("TikuNikah", "invite nkState write failed in chat $id", it) }
        }
    }

    /**
     * ROUND 95 — re-delivery guard: a send that actually landed but
     * whose outbox remove() was lost (process death) used to be
     * re-set() wholesale on the next drain/retry, resurrecting
     * deletes/edits and wiping reactions/stars/seen/voDone. The
     * server doc is the truth: if it exists with content (or a
     * delAll tombstone), the message WAS delivered — drop the
     * outbox entry instead of overwriting. A get() failure (missing
     * doc under member rules) means "not delivered", proceed.
     */
    private suspend fun alreadyDelivered(id: String, msgId: String): Boolean {
        val snap = runCatching { msgRef(id, msgId).get().await() }.getOrNull()
            ?: return false
        if (!snap.exists()) return false
        return snap.getBoolean("delAll") == true ||
            !snap.getString("ct").isNullOrEmpty() ||
            (snap.getLong("mediaChunks") ?: 0L) > 0L
    }

    private suspend fun deliverText(id: String, peerUid: String, local: TikuMessage) {
        outboxInFlight += local.id
        try {
            ensureChatDoc(id, peerUid)
            val key = convKeyOrNull(id, peerUid)
                ?: throw IllegalStateException("encryption key not ready — the other person may not have finished setting up")
            val (iv, ct) = Crypto.encryptText(key, local.text)
            val (rqIv, rqCt) = if (local.replyQuote != null) Crypto.encryptText(key, local.replyQuote) else ("" to "")
            val docData = mutableMapOf<String, Any?>(
                "senderId" to uid, "kind" to "text", "ct" to ct, "iv" to iv,
                "ts" to FieldValue.serverTimestamp(),
                "replyToId" to local.replyToId,
                "rqCt" to rqCt, "rqIv" to rqIv,
                "reaction" to emptyMap<String, String>(), "starredBy" to emptyList<String>(),
                "deletedFor" to emptyList<String>(), "seenBy" to listOf(uid),
                "durationMs" to 0, "amps" to emptyList<Int>(), "mediaChunks" to 0,
            )
            // ROUND 37: same additive discipline for AI authorship —
            // `ai` is written only on Tika's own messages.
            if (local.ai) docData["ai"] = true
            if (alreadyDelivered(id, local.id)) {
                AppState.setMessageStatus(id, local.id, SendStatus.SENT)
                OutboxStore.remove(local.id)
                return
            }
            msgRef(id, local.id).set(docData).await()
            AppState.setMessageStatus(id, local.id, SendStatus.SENT)
            // ROUND 78 (WS-3): the write landed — the outbox entry has
            // done its job (a later drain must never resend this id).
            OutboxStore.remove(local.id)
            // ROUND 58: the write landed — fire the peer's FCM push
            // (best-effort, background, failures swallowed; the
            // message's own ct/iv ride for text, ai_text for Tika's
            // answers, which are normal outgoing sends from the asker).
            PushSender.notifyMessage(
                id, peerUid, local.id,
                if (local.ai) "ai_text" else "text", ct, iv)
            liftHideOnSend(id)
            touchChat(id)
        } catch (e: Exception) {
            Log.e("TikuSend", "text send failed in chat $id (msg ${local.id})", e)
            AppState.setMessageStatus(id, local.id, SendStatus.FAILED)
            AppState.toast("Couldn't send — ${sendFailureReason(e)}")
        } finally {
            // ROUND 78 (WS-3): on FAILURE the outbox entry STAYS (the
            // drain retries it on reconnect / next launch); only the
            // in-flight mark clears.
            outboxInFlight -= local.id
        }
    }

    override fun sendPhoto(id: String, bmp: Bitmap) = sendPhotoVo(id, bmp, null)

    /** ROUND 31: the view-once-carrying photo send. The local optimistic
     *  copy carries [vo] from the start (the sender's badge renders with
     *  zero wait), and deliverMedia writes the additive `vo` doc field;
     *  retry rides the same local through deliverMedia, so a failed
     *  view-once send keeps its allowance. */
    override fun sendPhotoVo(id: String, bmp: Bitmap, vo: Int?) {
        val th = AppState.thread(id) ?: return
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.IMAGE,
            time = fmtTime(System.currentTimeMillis()), me = true, photo = bmp,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
            vo = vo?.takeIf { it in 1..2 },
        )
        // ROUND 78 (WS-3): a photo's payload exists only as a bitmap
        // in memory — stage the compressed bytes to a cache file and
        // persist the outbox entry SYNCHRONOUSLY, before the delivery
        // coroutine exists, so the send survives process death from
        // this instant (see OutboxStore). If the staging write itself
        // fails the entry carries no path and a later drain drops it;
        // the in-session delivery below still runs from memory.
        val bytes = MediaStore.compressPhoto(bmp)
        val staged = File(appCtx.cacheDir, "outbox_${local.id}.jpg")
        val stagedOk = runCatching { staged.writeBytes(bytes); true }.getOrDefault(false)
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id, kind = "image", tsMs = local.tsMs,
                localPath = if (stagedOk) staged.absolutePath else null,
                vo = local.vo,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch { deliverMedia(id, th.person.uid, local, bytes) }
    }

    /** ROUND 37: the AI (Tika) image send — Gemini's generated bitmap
     *  rides the exact photo pipeline (compress → encrypt → chunks)
     *  with the additive `ai=true` flag on the local copy and, through
     *  deliverMedia, on the doc. */
    override fun sendPhotoAi(id: String, bmp: Bitmap) {
        val th = AppState.thread(id) ?: return
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.IMAGE,
            time = fmtTime(System.currentTimeMillis()), me = true, photo = bmp,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
            ai = true,
        )
        // ROUND 78 (WS-3): staged bytes + outbox entry, exactly like
        // sendPhotoVo — an AI image in flight is a send like any other.
        val bytes = MediaStore.compressPhoto(bmp)
        val staged = File(appCtx.cacheDir, "outbox_${local.id}.jpg")
        val stagedOk = runCatching { staged.writeBytes(bytes); true }.getOrDefault(false)
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id, kind = "image", tsMs = local.tsMs,
                localPath = if (stagedOk) staged.absolutePath else null,
                ai = true,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch { deliverMedia(id, th.person.uid, local, bytes) }
    }

    /** ROUND 41: the game send — Tika's validated HTML file rides the
     *  exact media pipeline (encrypt -> doc -> chunk upload via
     *  deliverMedia) under kind "game" with the additive `game` /
     *  `gtitle` fields. The sender's phone writes its playable copy to
     *  the SAME dl_<id>.html cache shape the receiver's tap-to-load
     *  produces, so the sender can play instantly and a FAILED send
     *  can re-read the file on tap-to-retry (the file is KEPT after a
     *  successful send, like the video/audio sources). The size guard
     *  mirrors the generator's validator (200 KB max) so no caller can
     *  push an oversized "game" into the chunk pipeline. */
    override fun sendGame(id: String, html: String, title: String) {
        val th = AppState.thread(id) ?: return
        val bytes = html.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > GAME_MAX_BYTES) {
            AppState.toast("Couldn't send — the game file is too large")
            return
        }
        val localId = newLocalId()
        val f = File(appCtx.cacheDir, "dl_$localId.html")
        val written = runCatching { f.writeBytes(bytes); true }.getOrDefault(false)
        val local = TikuMessage(
            id = localId, senderUid = uid, kind = MsgKind.GAME,
            time = fmtTime(System.currentTimeMillis()), me = true,
            localPath = if (written) f.absolutePath else null,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
            mimeType = "text/html", mediaBytes = bytes.size.toLong(),
            game = true, gameTitle = title.trim().take(48),
        )
        // ROUND 78 (WS-3): the game's HTML already lives in a cache
        // file — persist the outbox entry against it (see OutboxStore).
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id, kind = "game", tsMs = local.tsMs,
                localPath = local.localPath, gameTitle = local.gameTitle,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch { deliverMedia(id, th.person.uid, local, bytes) }
    }

    override fun sendVoice(id: String, audioFile: File?, durSec: Int, amps: List<Int>) {
        val th = AppState.thread(id) ?: return
        if (audioFile == null || !audioFile.exists()) {
            AppState.toast("Couldn't send the voice note — recording missing")
            return
        }
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.VOICE,
            time = fmtTime(System.currentTimeMillis()), me = true,
            voiceDurSec = durSec, amps = amps, localPath = audioFile.absolutePath,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
        )
        // ROUND 78 (WS-3): the recording file is the payload — persist
        // the outbox entry against it before launching (see OutboxStore).
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id, kind = "voice", tsMs = local.tsMs,
                localPath = audioFile.absolutePath, voiceDurSec = durSec, amps = amps,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch {
            val bytes = runCatching { audioFile.readBytes() }.getOrNull()
            if (bytes == null) {
                Log.e("TikuSend", "voice send failed in chat $id: recording unreadable")
                AppState.setMessageStatus(id, local.id, SendStatus.FAILED)
                AppState.toast("Couldn't send — the recording couldn't be read")
            } else {
                deliverMedia(id, th.person.uid, local, bytes)
            }
        }
    }

    // ================= ROUND 15: video + audio FILES =================
    // Size caps, enforced here so EVERY caller is safe. The payload rides
    // the Firestore chunk pipeline (700 KB chunks): 64 MB of video is ~94
    // chunk writes and a similar read count on load — reasonable on the
    // Spark free tier for a 2-person app and a tolerable one-tap wait on
    // mobile data; anything larger turns into minutes of chunk traffic.
    // 32 MB of audio is ~13 minutes of 320 kbps music — far beyond any
    // real song or voice file a picker would offer.
    private const val VIDEO_MAX_BYTES = 64L * 1024 * 1024
    private const val AUDIO_MAX_BYTES = 32L * 1024 * 1024
    /** ROUND 79 (WS-3): the note-song cap (the owner's "~15 MB"). */
    private const val NOTE_SONG_MAX_BYTES = 15L * 1024 * 1024
    /** ROUND 41: a game's HTML cap — the same 200 KB the generator's
     *  validator enforces (GeminiClient.cleanGameHtml). */
    private const val GAME_MAX_BYTES = 200 * 1024

    /** Cache-file extension for a decrypted media file, from its mime. */
    private fun mediaFileExt(mime: String, kindRaw: String): String = when (mime.lowercase()) {
        "video/mp4" -> "mp4"; "video/3gpp" -> "3gp"; "video/x-matroska" -> "mkv"
        "video/webm" -> "webm"; "video/quicktime" -> "mov"
        "audio/mpeg" -> "mp3"; "audio/mp4", "audio/aac" -> "m4a"; "audio/ogg" -> "ogg"
        "audio/wav", "audio/x-wav" -> "wav"; "audio/flac" -> "flac"; "audio/amr" -> "amr"
        else -> if (kindRaw == "video") "mp4" else "mp3"
    }

    /** One poster frame from a decrypted video file (bubble thumbnail). */
    private fun videoPoster(f: File): Bitmap? = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(f.absolutePath)
            r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            runCatching { r.release() }
        }
    }.getOrNull()

    override fun sendVideo(id: String, file: File, mime: String, durSec: Int) {
        sendMediaFile(id, file, mime, durSec, MsgKind.VIDEO)
    }

    /** ROUND 31: the view-once-carrying video send — same pipeline as
     *  [sendVideo], with the sender's allowance on the local copy and
     *  (through deliverMedia) on the doc. */
    override fun sendVideoVo(id: String, file: File, mime: String, durSec: Int, vo: Int?) {
        sendMediaFile(id, file, mime, durSec, MsgKind.VIDEO, vo?.takeIf { it in 1..2 })
    }

    override fun sendAudio(id: String, file: File, mime: String, durSec: Int) {
        sendMediaFile(id, file, mime, durSec, MsgKind.AUDIO)
    }

    /** Shared VIDEO / AUDIO send: cap check -> optimistic bubble (with the
     *  local file already playable + a poster for video) -> deliverMedia.
     *  The source file is an app-cache file by construction (picker copy or
     *  camera capture) and is KEPT after a successful send: it doubles as
     *  the sender's own playable copy (the echo is a metadata stub), and a
     *  FAILED send needs it for tap-to-retry. Cache is OS-purgeable, so
     *  nothing here can fill the phone. */
    private fun sendMediaFile(id: String, file: File, mime: String, durSec: Int, kind: MsgKind, vo: Int? = null) {
        val th = AppState.thread(id) ?: return
        if (!file.exists()) {
            AppState.toast("Couldn't send — the file is missing")
            return
        }
        val cap = if (kind == MsgKind.VIDEO) VIDEO_MAX_BYTES else AUDIO_MAX_BYTES
        if (file.length() > cap) {
            AppState.toast(
                if (kind == MsgKind.VIDEO) "Video is too large — up to 64 MB"
                else "Audio file is too large — up to 32 MB"
            )
            return
        }
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = kind,
            time = fmtTime(System.currentTimeMillis()), me = true,
            voiceDurSec = durSec, localPath = file.absolutePath,
            photo = if (kind == MsgKind.VIDEO) videoPoster(file) else null,
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
            mimeType = mime, mediaBytes = file.length(),
            vo = vo,
        )
        // ROUND 78 (WS-3): the source file is the payload — persist
        // the outbox entry against it before launching (see OutboxStore).
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id,
                kind = if (kind == MsgKind.VIDEO) "video" else "audio",
                tsMs = local.tsMs, localPath = file.absolutePath,
                voiceDurSec = durSec, mimeType = mime, vo = vo,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes == null) {
                Log.e("TikuSend", "$kind send failed in chat $id: file unreadable")
                AppState.setMessageStatus(id, local.id, SendStatus.FAILED)
                AppState.toast("Couldn't send — the file couldn't be read")
            } else {
                deliverMedia(id, th.person.uid, local, bytes)
            }
        }
    }

    /** ROUND 15: tap-to-load for VIDEO / AUDIO — the ONLY path that
     *  downloads those payloads. Fetches the doc fresh, decrypts with
     *  forceLoad (chunks -> cache file -> poster for video), then swaps
     *  the loaded copy into the cache so the thread rebuild picks it up. */
    // ROUND 95: per-message fetch in-flight guard — double-tapping
    // "Tap to load" raced two writers on the same cache file.
    private val fetchInFlight = mutableSetOf<String>()

    override fun fetchMedia(id: String, msgId: String) {
        if (!fetchInFlight.add(msgId)) return
        scope.launch {
          try {
            // ROUND 34: NO silent exits. The old body returned quietly on
            // a missing peer/key/doc and — worst — when the decrypt came
            // back without a localPath, so a stuck tap looked exactly like
            // eternal "Processing": the bubble kept saying "Tap to load"
            // (or the player opened a dead file) with no error and no way
            // forward. Now every outcome is spoken: not-ready-yet (the
            // sender's chunk count hasn't landed — the doc is written
            // BEFORE its chunks finish uploading), one automatic full
            // re-fetch on failure, then a plain error the user can retry
            // by tapping again.
            var lastError: Throwable? = null
            for (attempt in 0..1) {
                val outcome = runCatching {
                    val peerUid = AppState.thread(id)?.person?.uid
                        ?: throw IllegalStateException("chat not ready")
                    val key = convKeyOrNull(id, peerUid)
                        ?: throw IllegalStateException("encryption key not ready")
                    val doc = msgRef(id, msgId).get().await()
                    if (!doc.exists()) throw IllegalStateException("message not found")
                    // ROUND 95: never resurrect a deleted message's
                    // media (owner delete destroys chunks; a retained
                    // copy is the owner's, decided in decryptDoc).
                    if (doc.getBoolean("delAll") == true &&
                        !DeleteRetention.retained(
                            delAll = true, isOwnMessage = false,
                            senderUid = doc.getString("senderId").orEmpty(),
                            receiverIsOwner = OwnerState.isOwner,
                            kindRaw = doc.getString("kind").orEmpty(),
                            hasTextContent = !doc.getString("ct").isNullOrEmpty(),
                            mediaSurvived = (doc.getLong("mediaChunks") ?: 0L) > 0L,
                        )
                    ) throw IllegalStateException("message was deleted")
                    val chunks = (doc.getLong("mediaChunks") ?: 0L).toInt()
                    if (chunks <= 0 && doc.getString("kind") != "image") {
                        // The doc exists but carries no payload yet: the
                        // sender is still uploading (deliverMedia writes
                        // the doc first, the chunk count last). Retrying
                        // in a moment is the honest answer — decrypting
                        // emptiness here used to be the dead end.
                        AppState.toast("Still uploading — try again in a moment")
                        return@launch
                    }
                    val cache = msgCache.getOrPut(id) { LinkedHashMap() }
                    val loaded = decryptDoc(id, doc, key, peerUid, cached = cache[msgId], forceLoad = true)
                    val lp = loaded.localPath
                        ?: throw IllegalStateException("media didn't load")
                    if (!File(lp).exists()) throw IllegalStateException("media file missing")
                    cache[msgId] = loaded
                    applyCacheToThread(id)
                }
                if (outcome.isSuccess) return@launch
                lastError = outcome.exceptionOrNull()
                Log.e("TikuChat", "fetchMedia attempt $attempt failed chat=$id msg=$msgId", lastError)
                if (attempt == 0) delay(800) // one full re-fetch before giving up
            }
            AppState.toast("Couldn't load the media — tap to try again")
          } finally {
            fetchInFlight -= msgId
          }
        }
    }

    /** Shared media delivery: encrypt -> doc under the LOCAL id -> chunk upload. */
    private suspend fun deliverMedia(id: String, peerUid: String, local: TikuMessage, plainBytes: ByteArray) {
        outboxInFlight += local.id
        val kind = when (local.kind) {
            MsgKind.IMAGE -> "image"; MsgKind.VIDEO -> "video"; MsgKind.AUDIO -> "audio"
            MsgKind.GAME -> "game"
            else -> "voice"
        }
        try {
            ensureChatDoc(id, peerUid)
            val key = convKeyOrNull(id, peerUid)
                ?: throw IllegalStateException("encryption key not ready — the other person may not have finished setting up")
            val (iv, ctB64) = Crypto.encrypt(key, plainBytes)
            val ctBytes = Crypto.unb64(ctB64)
            val ref = msgRef(id, local.id)
            val docData = mutableMapOf<String, Any?>(
                "senderId" to uid, "kind" to kind, "ct" to "", "iv" to iv,
                "ts" to FieldValue.serverTimestamp(),
                "rqCt" to "", "rqIv" to "",
                "reaction" to emptyMap<String, String>(), "starredBy" to emptyList<String>(),
                "deletedFor" to emptyList<String>(), "seenBy" to listOf(uid),
                "durationMs" to local.voiceDurSec * 1000, "amps" to local.amps, "mediaChunks" to 0,
                // round 15: file-kind metadata ("" / 0 for image + voice)
                "mime" to local.mimeType, "mediaBytes" to plainBytes.size.toLong(),
            )
            // ROUND 31: the view-once allowance rides ONLY when the
            // sender chose one — the field stays ABSENT on plain sends,
            // so old builds see a doc shape identical to every
            // pre-view-once message (additive law, same as `fx`).
            local.vo?.let { docData["vo"] = it }
            // ROUND 37: same additive discipline for AI authorship.
            if (local.ai) docData["ai"] = true
            // ROUND 41: same additive discipline for games — `game` +
            // `gtitle` ride ONLY on game sends; every other media doc
            // keeps its pre-games shape exactly.
            if (local.game) {
                docData["game"] = true
                docData["gtitle"] = local.gameTitle
            }
            if (alreadyDelivered(id, local.id)) {
                AppState.setMessageStatus(id, local.id, SendStatus.SENT)
                OutboxStore.remove(local.id)
                if (local.kind == MsgKind.IMAGE) {
                    runCatching { File(appCtx.cacheDir, "outbox_${local.id}.jpg").delete() }
                }
                return
            }
            // ROUND 95: a stub doc from a died-mid-upload attempt gets
            // a MERGE set without the social fields, so reactions /
            // stars / seen / deleted-for-me accumulated since are
            // never wiped by the retry.
            val stubExists = runCatching { ref.get().await().exists() }.getOrDefault(false)
            if (stubExists) {
                docData.remove("reaction"); docData.remove("starredBy")
                docData.remove("deletedFor"); docData.remove("seenBy")
                docData.remove("ts")
                ref.set(docData, SetOptions.merge()).await()
            } else {
                ref.set(docData).await()
            }
            val chunks = MediaStore.upload(db, id, local.id, ctBytes)
            ref.update("mediaChunks", chunks).await()
            AppState.setMessageStatus(id, local.id, SendStatus.SENT)
            // ROUND 78 (WS-3): fully landed (doc + chunks) — the
            // outbox entry has done its job, and a photo's staged
            // bytes file goes with it (voice/video/audio/game source
            // files are NOT staged copies; their cleanup rules below
            // and in the send paths are unchanged).
            OutboxStore.remove(local.id)
            if (local.kind == MsgKind.IMAGE) {
                runCatching { File(appCtx.cacheDir, "outbox_${local.id}.jpg").delete() }
            }
            // ROUND 58: the media write fully landed (doc + chunks) —
            // fire the peer's FCM push, metadata only (media pushes
            // never carry ciphertext). Kinds with no Worker type —
            // AUDIO files and GAME — send no push; the peer still gets
            // the message on next sync (documented spec gap: the
            // Worker's type vocabulary has no audio-file/game type).
            when (local.kind) {
                MsgKind.IMAGE -> PushSender.notifyMessage(id, peerUid, local.id, "photo")
                MsgKind.VIDEO -> PushSender.notifyMessage(id, peerUid, local.id, "video")
                MsgKind.VOICE -> PushSender.notifyMessage(id, peerUid, local.id, "voice")
                else -> Unit
            }
            // ROUND 95: the sender's voice file is KEPT as their local
            // copy (like video) — deleting it left localPath dangling,
            // so own-note Save failed and play re-downloaded. The lock
            // purge cleans cache copies on re-lock.
            liftHideOnSend(id)
            touchChat(id)
        } catch (e: Exception) {
            Log.e("TikuSend", "$kind send failed in chat $id (msg ${local.id})", e)
            AppState.setMessageStatus(id, local.id, SendStatus.FAILED)
            AppState.toast("Couldn't send — ${sendFailureReason(e)}")
        } finally {
            // ROUND 78 (WS-3): on FAILURE the outbox entry STAYS for
            // the drain; only the in-flight mark clears (see
            // deliverText's finally).
            outboxInFlight -= local.id
        }
    }

    /** Tap-to-retry on a FAILED bubble: same doc id, same content, fresh attempt. */
    override fun retrySend(id: String, msgId: String) {
        val th = AppState.thread(id) ?: return
        val m = th.messages.firstOrNull { it.id == msgId } ?: return
        if (m.status != SendStatus.FAILED) return
        AppState.setMessageStatus(id, msgId, SendStatus.SENDING)
        // ROUND 78 (WS-3): the retry is a delivery like any other —
        // mark it in flight so a concurrent outbox drain skips it
        // (the deliver funnels clear the mark at every exit; a
        // pre-outbox FAILED message simply has no entry to drain).
        outboxInFlight += msgId
        scope.launch {
            when (m.kind) {
                // ROUND 63: a Nikah card retries through its OWN
                // delivery — deliverText would rewrite the doc WITHOUT
                // the additive `nk` marker and the partner would get a
                // plain fallback bubble instead of the invite card.
                MsgKind.TEXT -> if (m.nikah != null) {
                    // No landing callback on a retry (the keepsake
                    // caller omits it too): it only records the fresh
                    // send's id into the ceremony session.
                    deliverNikahCard(id, th.person.uid, m, onLanded = {})
                } else if (m.watchparty) {
                    // ROUND 87: a Watch Together invite retries through
                    // its OWN delivery — deliverText would rewrite the
                    // doc WITHOUT the additive `wp` fields and the
                    // partner would get a plain fallback bubble instead
                    // of the invite card (and no session doc at all).
                    // No landing callback on a retry: the pane opens
                    // from the local copy, which is already in the
                    // thread; the retry only has to land the doc.
                    // The supersede target is the invite before this
                    // one — but ONLY when this invite is still the
                    // latest: retrying a superseded invite must never
                    // end the newer session that replaced it.
                    val latestWp = th.messages.lastOrNull { it.watchparty }
                    val prev = if (latestWp?.id == msgId) {
                        th.messages.filter { it.watchparty && it.id != msgId }
                            .lastOrNull()?.id
                    } else null
                    deliverWatchPartyCard(id, th.person.uid, m, prev, onLanded = {})
                } else {
                    deliverText(id, th.person.uid, m)
                }
                MsgKind.IMAGE -> {
                    val bmp = m.photo
                    if (bmp == null) {
                        AppState.setMessageStatus(id, msgId, SendStatus.FAILED)
                        AppState.toast("Couldn't resend — the photo is gone from this device")
                    } else deliverMedia(id, th.person.uid, m, MediaStore.compressPhoto(bmp))
                }
                MsgKind.VOICE -> {
                    val f = m.localPath?.let { File(it) }
                    val bytes = f?.takeIf { it.exists() }?.let { runCatching { it.readBytes() }.getOrNull() }
                    if (bytes == null) {
                        AppState.setMessageStatus(id, msgId, SendStatus.FAILED)
                        AppState.toast("Couldn't resend — the recording is gone from this device")
                    } else deliverMedia(id, th.person.uid, m, bytes)
                }
                MsgKind.VIDEO, MsgKind.AUDIO, MsgKind.GAME -> {
                    // the cache source file is kept after a failed send
                    // precisely so this retry can re-read it (ROUND 41:
                    // a game's dl_<id>.html copy rides the same path)
                    val f = m.localPath?.let { File(it) }
                    val bytes = f?.takeIf { it.exists() }?.let { runCatching { it.readBytes() }.getOrNull() }
                    if (bytes == null) {
                        AppState.setMessageStatus(id, msgId, SendStatus.FAILED)
                        AppState.toast("Couldn't resend — the file is gone from this device")
                    } else deliverMedia(id, th.person.uid, m, bytes)
                }
                // call events are system-written, never optimistic/FAILED
                MsgKind.CALL -> AppState.setMessageStatus(id, msgId, SendStatus.SENT)
            }
        }
    }

    /** ROUND 78 (WS-3) — rebuild the optimistic local for one outbox
     *  entry, or null when the entry can never be delivered (its
     *  payload file is gone — the OS purged the cache — or the kind
     *  is unknown). The rebuild is faithful to the original staging:
     *  same client-chosen id, same device ts, same payload pointers,
     *  so the delivery that follows writes the very doc the sender
     *  originally aimed at. */
    private fun rebuildOutboxLocal(e: OutboxStore.PendingSend): TikuMessage? {
        val base = TikuMessage(
            id = e.msgId, senderUid = uid, time = fmtTime(e.tsMs), me = true,
            tsMs = e.tsMs, status = SendStatus.SENDING,
        )
        fun payloadFile(): File? = e.localPath?.let { File(it) }?.takeIf { it.exists() }
        return when (e.kind) {
            "text" -> base.copy(
                kind = MsgKind.TEXT, text = e.text,
                replyQuote = e.replyQuote, replyToId = e.replyToId,
                ai = e.ai,
            )
            // ROUND 79 (WS-1): a media entry whose payload file is
            // GONE (OS purged the cache, or a photo's staging write
            // failed) rebuilds as a FAILED placeholder instead of
            // null — R78 returned null and the drain dropped the
            // entry, so the send vanished without a trace. The
            // placeholder carries the entry's metadata (duration,
            // amps, title) so the bubble renders honestly as FAILED;
            // the entry itself STAYS in the box (see drainOutbox), so
            // every rebuild keeps showing it until the user deletes
            // it or a retry succeeds.
            "image" -> {
                val f = payloadFile() ?: return base.copy(
                    kind = MsgKind.IMAGE, status = SendStatus.FAILED,
                    vo = e.vo, ai = e.ai,
                )
                base.copy(
                    kind = MsgKind.IMAGE, localPath = f.absolutePath,
                    photo = runCatching {
                        android.graphics.BitmapFactory.decodeFile(f.absolutePath)
                    }.getOrNull(),
                    vo = e.vo, ai = e.ai,
                )
            }
            "voice" -> {
                val f = payloadFile() ?: return base.copy(
                    kind = MsgKind.VOICE, status = SendStatus.FAILED,
                    voiceDurSec = e.voiceDurSec, amps = e.amps,
                )
                base.copy(
                    kind = MsgKind.VOICE, localPath = f.absolutePath,
                    voiceDurSec = e.voiceDurSec, amps = e.amps,
                )
            }
            "video" -> {
                val f = payloadFile() ?: return base.copy(
                    kind = MsgKind.VIDEO, status = SendStatus.FAILED,
                    voiceDurSec = e.voiceDurSec, mimeType = e.mimeType,
                    vo = e.vo,
                )
                base.copy(
                    kind = MsgKind.VIDEO, localPath = f.absolutePath,
                    voiceDurSec = e.voiceDurSec, mimeType = e.mimeType,
                    mediaBytes = f.length(), vo = e.vo, photo = videoPoster(f),
                )
            }
            "audio" -> {
                val f = payloadFile() ?: return base.copy(
                    kind = MsgKind.AUDIO, status = SendStatus.FAILED,
                    voiceDurSec = e.voiceDurSec, mimeType = e.mimeType,
                )
                base.copy(
                    kind = MsgKind.AUDIO, localPath = f.absolutePath,
                    voiceDurSec = e.voiceDurSec, mimeType = e.mimeType,
                    mediaBytes = f.length(),
                )
            }
            "game" -> {
                val f = payloadFile() ?: return base.copy(
                    kind = MsgKind.GAME, status = SendStatus.FAILED,
                    mimeType = "text/html", game = true, gameTitle = e.gameTitle,
                )
                base.copy(
                    kind = MsgKind.GAME, localPath = f.absolutePath,
                    mimeType = "text/html", mediaBytes = f.length(),
                    game = true, gameTitle = e.gameTitle,
                )
            }
            else -> null
        }
    }

    /** ROUND 79 (WS-1) — the RENDER half of the outbox guarantee:
     *  rebuild the visible locals for one chat's persisted pending
     *  sends, straight from [OutboxStore]. [present] holds the doc
     *  ids the caller has already accounted for (the server cache,
     *  the snapshot window, a copy already in the visible list) — an
     *  entry whose id is present is skipped, because the landed /
     *  in-session copy wins. Both list-building paths
     *  ([applyCacheToThread] for the open chat, [applyPreviewSnapshot]
     *  for every closed one) merge these in by doc id, so a pending
     *  send renders whenever its thread's list is built — independent
     *  of snapshot state and of whether the drain has run yet. */
    private fun outboxLocalsFor(id: String, present: Set<String>): List<TikuMessage> {
        if (uid.isEmpty()) return emptyList()
        val out = ArrayList<TikuMessage>()
        for (e in OutboxStore.selectPending(OutboxStore.all(), id, present)) {
            rebuildOutboxLocal(e)?.let { out += it }
        }
        return out
    }

    /** ROUND 78 (WS-3) — drain the outbox (see OutboxStore): every
     *  persisted pending send is either dropped (its doc already
     *  landed — exactly-once) or re-staged as a SENDING bubble and
     *  delivered again. Called from [start], from the threads-list
     *  rebuild (by the time a launch's threads exist, the box can
     *  drain against them), and from the connectivity callback the
     *  moment a network returns. Idempotent and cheap when the box
     *  is empty (one prefs read); entries already in flight or whose
     *  thread is not built yet are simply left for the next trigger. */
    /** ROUND 80 (WS-Q2) — drain the OWED-NOTIFY queue (see
     *  OutboxStore's owed section + PushSender.retryOwed): pushes
     *  whose POST finished non-2xx are retried here, and entries
     *  older than [OutboxStore.OWED_MAX_AGE_MS] are dropped without
     *  a retry. Called at the top of [drainOutbox] so every existing
     *  drain trigger (engine start, threads-list rebuild,
     *  connectivity callback) drains owed notifies too. The plan is
     *  computed inside the launched coroutine (PushSender.retryOwed
     *  is itself fire-and-forget per entry). */
    private fun drainOwedNotifies() {
        if (uid.isEmpty()) return
        val entries = OutboxStore.owedAll()
        if (entries.isEmpty()) return
        scope.launch {
            val (deliver, drop) = OutboxStore.planOwed(
                entries, System.currentTimeMillis(), OutboxStore.OWED_MAX_AGE_MS,
            )
            drop.forEach { OutboxStore.removeOwed(it.msgId) }
            deliver.forEach { PushSender.retryOwed(it) }
        }
    }

    fun drainOutbox() {
        // ROUND 80 (WS-Q2): owed notifies drain FIRST — before this
        // function's own empty-box early return below, so a session
        // with nothing left to SEND still retries its owed pushes.
        drainOwedNotifies()
        if (uid.isEmpty()) return
        val entries = OutboxStore.all()
        if (entries.isEmpty()) return
        scope.launch {
            val landed = entries.mapNotNull { e ->
                e.msgId.takeIf { msgCache[e.chatId]?.containsKey(e.msgId) == true }
            }.toSet()
            val (deliver, drop) = OutboxStore.planDrain(entries, landed)
            drop.forEach { OutboxStore.remove(it.msgId) }
            for (e in deliver) {
                // Mark BEFORE launching: two drains queued back to
                // back can then never double-launch one entry.
                if (!outboxInFlight.add(e.msgId)) continue
                val th = AppState.thread(e.chatId)
                if (th == null) {
                    outboxInFlight -= e.msgId
                    continue
                }
                val local = rebuildOutboxLocal(e)
                if (local == null) {
                    // Unknown kind (never written by this app's send
                    // paths): drop the entry — there is nothing honest
                    // to render for it. Payload-purged media no longer
                    // lands here: it rebuilds as a FAILED placeholder
                    // and its entry stays (ROUND 79, see above).
                    OutboxStore.remove(e.msgId)
                    outboxInFlight -= e.msgId
                    continue
                }
                if (th.messages.none { it.id == e.msgId }) {
                    AppState.upsertMessage(e.chatId, local)
                    AppState.requestTailScroll(e.chatId, e.msgId)
                } else if (local.status != SendStatus.FAILED) {
                    AppState.setMessageStatus(e.chatId, e.msgId, SendStatus.SENDING)
                }
                when (e.kind) {
                    "text" -> scope.launch { deliverText(e.chatId, th.person.uid, local) }
                    else -> {
                        val bytes = e.localPath?.let {
                            runCatching { File(it).readBytes() }.getOrNull()
                        }
                        if (bytes == null) {
                            // ROUND 79 (WS-1): the payload file is
                            // gone — the entry STAYS in the box (R78
                            // removed it here, erasing the last trace
                            // of the send). The FAILED placeholder the
                            // rebuild produced above stays visible via
                            // the outbox render merge until the user
                            // deletes the bubble or a retry lands.
                            AppState.setMessageStatus(e.chatId, e.msgId, SendStatus.FAILED)
                            outboxInFlight -= e.msgId
                        } else {
                            scope.launch { deliverMedia(e.chatId, th.person.uid, local, bytes) }
                        }
                    }
                }
            }
        }
    }

    /** ROUND 78 (WS-3): register the connectivity callback that
     *  re-drains the outbox when a network returns (and once
     *  immediately — registration itself reports the current default
     *  network as available). Removed in [stop]. */
    private fun registerNetCallback() {
        if (netCallback != null) return
        val cm = runCatching {
            appCtx.getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
        }.getOrNull() ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                drainOutbox()
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onSuccess { netCallback = cb }
            .onFailure { Log.w("TikuSend", "network callback registration failed", it) }
    }

    /** ROUND 53 (item 1) — SENDING LIFTS MY HIDE. The owner deletes a
     *  chat from the list (the hiddenFor[me] stamp), later searches the
     *  person and messages them: the chat must return to the Messages
     *  list and stay there. Both send funnels ([deliverText] /
     *  [deliverMedia] — retries ride them too) call this once the
     *  message doc has landed: the local cache and the thread flip at
     *  once, and the stamp is deleted on the doc itself, so every
     *  later derivation agrees — on every device, across restarts.
     *  A failed delete is non-fatal: [deriveHidden]'s
     *  direction-agnostic rule (any message newer than the stamp, mine
     *  included) keeps the chat visible wherever the message shows.
     *  [recordCallEvent] deliberately does NOT call this — a call
     *  event is system-written by both clients, not a message I sent,
     *  so a missed call alone never resurrects a deleted chat. */
    private suspend fun liftHideOnSend(id: String) {
        if ((hiddenForCache[id] ?: 0L) <= 0L) return
        hiddenForCache[id] = 0L
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(hiddenForMe = false) else it
        }
        runCatching {
            db.collection(Schema.Chats.COLL).document(id)
                .update("hiddenFor.$uid", FieldValue.delete()).await()
        }.onFailure { Log.e("TikuChat", "liftHideOnSend failed for $id", it) }
    }

    private suspend fun touchChat(id: String) {
        runCatching { db.collection(Schema.Chats.COLL).document(id)
            .update("updatedAt", FieldValue.serverTimestamp()).await() }
        setTypingRaw(id, false)
    }

    private fun msgRef(id: String, msgId: String) =
        db.collection(Schema.Chats.COLL).document(id).collection(Schema.Chats.MESSAGES).document(msgId)

    // ================= ROUND 41: shared game state =================
    // A game's two phones sync through ONE tiny doc per game message:
    //   chats/{chatId}/gamestate/{msgId} {json: String, by: uid, updatedAt}
    // The payload is the game's own JSON state string (the app treats
    // it as opaque — the TikuGame bridge contract lives in
    // GamePlayer.kt). Plaintext by design: it is board state (X/O
    // positions and the like), not chat content; the game HTML itself
    // stays inside the E2EE message chunks like every media payload.
    private fun gameStateRef(chatId: String, msgId: String) =
        db.collection(Schema.Chats.COLL).document(chatId)
            .collection("gamestate").document(msgId)

    /** Observe one game's shared state; the callback receives the
     *  latest json (null = no state published yet) and the uid that
     *  wrote it (the player UI skips its own echo). Registration is
     *  the caller's to remove. Real mode only — the preview player
     *  keeps its state in memory and never calls this. */
    fun listenGameState(
        chatId: String, msgId: String,
        onState: (json: String?, byUid: String?) -> Unit,
    ): ListenerRegistration =
        gameStateRef(chatId, msgId).addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("TikuGame", "gamestate listener failed chat=$chatId msg=$msgId", e)
                return@addSnapshotListener
            }
            onState(snap?.getString("json"), snap?.getString("by"))
        }

    /** Publish one game's new shared state (fire-and-forget; failures
     *  are logged, the in-page copy stays authoritative on this phone
     *  until the next successful write lands). */
    fun writeGameState(chatId: String, msgId: String, json: String) {
        val by = uid
        scope.launch {
            runCatching {
                gameStateRef(chatId, msgId).set(
                    mapOf(
                        "json" to json, "by" to by,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                ).await()
            }.onFailure { Log.w("TikuGame", "gamestate write failed chat=$chatId msg=$msgId", it) }
        }
    }

    // ================= ROUND 87: Watch Together session =================
    // One tiny doc per invite message (sessionId == invite message id):
    //   chats/{chatId}/watchparty/{sessionId}
    //   {url, videoId, kind, hostUid, state, positionSeconds,
    //    updatedAt, joined{uid:bool}, hostLeft, inviteMsgId}
    // Plaintext metadata by design (video id / state / position — the
    // Nikah step-metadata class, not chat content); the URL is shared
    // by design (both partners see the same video). Host writes on
    // state change + a 15 s heartbeat while playing ONLY (see
    // WatchSync.HEARTBEAT_MS); the guest never writes state, only its
    // joined flag. Firestore rules: members-only, like gamestate.
    private fun watchPartyRef(chatId: String, sessionId: String) =
        db.collection(Schema.Chats.COLL).document(chatId)
            .collection("watchparty").document(sessionId)

    /** Observe one watch session; the callback receives the decoded
     *  session (null = no doc yet). Registration is the caller's to
     *  remove — WatchPartyStore owns exactly one per open chat. */
    fun listenWatchParty(
        chatId: String, sessionId: String,
        onState: (WatchSession?) -> Unit,
    ): ListenerRegistration =
        watchPartyRef(chatId, sessionId).addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("TikuWatch", "watchparty listener failed chat=$chatId session=$sessionId", e)
                return@addSnapshotListener
            }
            onState(watchSessionFromDoc(sessionId, snap))
        }

    /** Host publish: a state change or heartbeat (fire-and-forget;
     *  failures are logged, the local player stays authoritative on
     *  this phone until the next successful write lands). */
    fun writeWatchParty(
        chatId: String, sessionId: String, state: String,
        positionSec: Double, hostLeft: Boolean,
    ) {
        scope.launch {
            runCatching {
                watchPartyRef(chatId, sessionId).update(
                    mapOf(
                        "state" to state,
                        "positionSeconds" to positionSec,
                        "updatedAt" to FieldValue.serverTimestamp(),
                        "hostLeft" to hostLeft,
                    ),
                ).await()
            }.onFailure { Log.w("TikuWatch", "watchparty write failed chat=$chatId session=$sessionId", it) }
        }
    }

    /** Mark one participant joined (the host is joined at creation;
     *  a guest joins by opening the pane — see WatchTogetherPane). */
    fun markWatchJoined(chatId: String, sessionId: String, participantUid: String) {
        if (participantUid.isEmpty()) return
        scope.launch {
            runCatching {
                watchPartyRef(chatId, sessionId)
                    .update("joined.$participantUid", true).await()
            }.onFailure { Log.w("TikuWatch", "watchparty join failed chat=$chatId session=$sessionId", it) }
        }
    }

    /** Mark one participant left (their joined flag clears; the
     *  session itself is untouched — a guest leaving never pauses
     *  the host's video). */
    fun markWatchLeft(chatId: String, sessionId: String, participantUid: String) {
        if (participantUid.isEmpty()) return
        scope.launch {
            runCatching {
                watchPartyRef(chatId, sessionId)
                    .update("joined.$participantUid", false).await()
            }.onFailure { Log.w("TikuWatch", "watchparty leave failed chat=$chatId session=$sessionId", it) }
        }
    }

    /** End a session (host's End button, or superseded by a new
     *  invite). Idempotent: ending an ended session is a no-op. */
    fun endWatchParty(chatId: String, sessionId: String) {
        scope.launch {
            runCatching {
                watchPartyRef(chatId, sessionId).update(
                    mapOf(
                        "state" to "ended",
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                ).await()
            }.onFailure { Log.w("TikuWatch", "watchparty end failed chat=$chatId session=$sessionId", it) }
        }
    }

    /** Host leaving the pane: park the session PAUSED at the given
     *  position with hostLeft=true — the guest sees "Host left —
     *  session paused". A transaction, so a session the host already
     *  ENDED (End button, then pane close) is never resurrected as
     *  paused by the dispose racing the end write. */
    fun hostLeaveWatchParty(chatId: String, sessionId: String, positionSec: Double) {
        scope.launch {
            runCatching {
                db.runTransaction { tx ->
                    val ref = watchPartyRef(chatId, sessionId)
                    val snap = tx.get(ref)
                    val cur = snap.getString("state")
                    if (snap.exists() && cur != "ended") {
                        tx.update(
                            ref, mapOf(
                                "state" to "paused",
                                "positionSeconds" to positionSec,
                                "updatedAt" to FieldValue.serverTimestamp(),
                                "hostLeft" to true,
                            ),
                        )
                    }
                    Unit
                }.await()
            }.onFailure { Log.w("TikuWatch", "watchparty host-leave failed chat=$chatId session=$sessionId", it) }
        }
    }

    /**
     * CALL EVENT (round 4, item 3): when a call resolves, a small E2EE note is
     * written INTO the chat's messages — kind="call", the payload (caller uid,
     * outcome, duration, video?) encrypted with the conversation key exactly
     * like a text message. The doc id is deterministic ("call_<callId>") so
     * BOTH clients writing it converge on ONE event, never a duplicate.
     * This is deliberately separate from signaling: the calls/{callId} doc
     * (offer/answer/ICE) is still deleted in full at call end. ROUND 6
     * SUPERSESSION (owner's new rule): the Calls tab now aggregates these
     * encrypted in-chat events into its history list — the event remains a
     * chat message, and no other call record exists anywhere.
     * outcome ∈ "ended" | "declined" | "noanswer". Best-effort by design:
     * a failed event write must never break call teardown.
     */
    suspend fun recordCallEvent(chatId: String, callId: String, callerUid: String,
                                video: Boolean, outcome: String, durationSec: Int) {
        runCatching {
            val peerUid = AppState.thread(chatId)?.person?.uid
                ?.takeIf { it.isNotEmpty() } ?: run {
                    Log.e("TikuCall", "call event skipped: peer unknown for chat $chatId"); return
                }
            ensureChatDoc(chatId, peerUid)
            val key = convKeyOrNull(chatId, peerUid)
                ?: run { Log.e("TikuCall", "call event skipped: key not ready for chat $chatId"); return }
            val payload = org.json.JSONObject().apply {
                put("v", 1); put("caller", callerUid); put("outcome", outcome)
                put("dur", durationSec); put("video", video)
            }.toString()
            val (iv, ct) = Crypto.encryptText(key, payload)
            msgRef(chatId, "call_$callId").set(mapOf(
                "senderId" to uid, "kind" to "call", "ct" to ct, "iv" to iv,
                "ts" to FieldValue.serverTimestamp(),
                "rqCt" to "", "rqIv" to "",
                "reaction" to emptyMap<String, String>(), "starredBy" to emptyList<String>(),
                "deletedFor" to emptyList<String>(), "seenBy" to listOf(uid),
                "durationMs" to 0, "amps" to emptyList<Int>(), "mediaChunks" to 0,
            )).await()
            touchChat(chatId)
            Log.d("TikuCall", "call event recorded chat=$chatId call=$callId outcome=$outcome dur=${durationSec}s")
        }.onFailure { Log.e("TikuCall", "call event write failed for chat $chatId call $callId", it) }
    }

    override fun react(id: String, msgId: String, emoji: String?) {
        scope.launch {
            if (emoji == null) msgRef(id, msgId).update("reaction.$uid", FieldValue.delete()).await()
            else msgRef(id, msgId).update("reaction.$uid", emoji).await()
        }
    }

    /** ROUND 31: the recipient's client marks a view-once message
     *  exhausted (additive `voDone=true` — a member write of exactly the
     *  class [react] already performs, so the sender's next snapshot
     *  renders "Opened"). Best-effort by design: if the write is lost,
     *  the recipient's local count still enforces the allowance; only
     *  the sender's caption lags. */
    override fun markVoDone(id: String, msgId: String) {
        scope.launch {
            runCatching { msgRef(id, msgId).update("voDone", true).await() }
                .onFailure { Log.e("TikuChat", "voDone write failed chat=$id msg=$msgId", it) }
        }
    }

    override fun toggleStar(id: String, msgId: String) {
        scope.launch {
            val m = AppState.thread(id)?.messages?.firstOrNull { it.id == msgId } ?: return@launch
            if (m.starredByMe) msgRef(id, msgId).update("starredBy", FieldValue.arrayRemove(uid)).await()
            else msgRef(id, msgId).update("starredBy", FieldValue.arrayUnion(uid)).await()
        }
    }

    /** Delete = delete-for-me ONLY (append uid to deletedFor). Never a hard delete. */
    override fun deleteForMe(id: String, msgId: String) {
        // ROUND 82 (delete = cancel): if this message is the command
        // that triggered the chat's in-flight AI job, the job dies
        // with it — indicator cleared now, no reply can ever land.
        AiJobs.cancelForCommand(id, msgId)
        // ROUND 78 (WS-3): hiding a message that is still a pending
        // send cancels the send — its outbox entry drops here, or the
        // next drain would resurrect a message the user just hid.
        OutboxStore.remove(msgId)
        // ROUND 33: register the hide in the recovery registry right
        // away (the MODIFIED echo re-registers the identical copy via
        // decryptDoc), so the owner's "Hidden by me" page lists it
        // without waiting for the round-trip.
        AppState.thread(id)?.messages?.firstOrNull { it.id == msgId }?.let {
            noteHidden(id, it.copy(deletedForMe = true))
        }
        scope.launch { msgRef(id, msgId).update("deletedFor", FieldValue.arrayUnion(uid)).await() }
    }

    /** ROUND 33 — the owner's hide-recovery list, newest first. */
    override fun hiddenMessages(): List<HiddenMessage> =
        synchronized(hiddenLock) { hiddenCopies.values.sortedByDescending { it.message.tsMs } }

    /** ROUND 33 — undo a delete-for-me hide: my uid leaves the doc's
     *  deletedFor array, the local copy unflags optimistically, and the
     *  registry entry drops — the message returns to the chat. */
    override fun unhideForMe(id: String, msgId: String) {
        synchronized(hiddenLock) { hiddenCopies.remove("$id|$msgId") }
        AppState.updateThread(id) { t ->
            t.messages.replaceAll { mm ->
                if (mm.id == msgId) mm.copy(deletedForMe = false) else mm
            }
        }
        scope.launch {
            runCatching { msgRef(id, msgId).update("deletedFor", FieldValue.arrayRemove(uid)).await() }
                .onFailure { Log.e("TikuChat", "unhideForMe failed chat=$id msg=$msgId", it) }
        }
    }

    /**
     * ROUND 18 — DELETE FOR EVERYONE (own messages only). The doc is
     * TOMBSTONED, never removed (chats never disappear).
     * ROUND 77 (WS-A+) — PURE WATERMARK (owner's order, generalizing
     * WS-A's audio-only retention to EVERY kind): the update is ONLY
     * {delAll: true, delAt: serverTimestamp} — no ciphertext wipe, no
     * reply/reaction wipe, no media-field zeroing, no chunks deletion.
     * The founding law is "ciphertext/media permanent; delete =
     * watermark only": the SENDER's own client renders the tombstone
     * from the flag alone, while the RECEIVER's client (decryptDoc)
     * falls through and renders the original content, flagged
     * deletedForEveryone. (Pre-Round-77 builds wiped the content
     * fields and deleted the chunks in this same update — content
     * destroyed by an old-build sender stays destroyed; that is the
     * honest cross-version limit, not something this write can undo.)
     * ROUND 94 (owner order 2026-12-08) — OWNER-ASYMMETRIC: the
     * Round-77 watermark now applies to NON-OWNER deleters only.
     * When the OWNER deletes, the write is DESTRUCTIVE (the pre-R77
     * path, restored): every content field is wiped and the chunks
     * subcollection is batch-deleted (the R44 loop, WITHOUT deleting
     * the doc itself — the doc stays as the tombstone), so the other
     * side sees a real tombstone with no content. CALL/GAME kinds
     * ride the same wipe (their payload is ct / chunks). Rules
     * already allow it (any chat member may write messages + chunks).
     * RE-DELETE: owner-deletes made on builds 144–180 were
     * watermark-only, so their bytes still sit on the server. The
     * owner may delete his own already-tombstoned message AGAIN —
     * the guard below allows it for him only — and one targeted doc
     * get checks whether content still survives: if it does, the
     * destructive write runs; if already destroyed, a silent no-op.
     * There is NO time window on delete-for-everyone (verified in
     * the build-180 tree: the only delete-adjacent TTL is the
     * unrelated AI-image 48h expiry).
     * The local list tombstones optimistically; the MODIFIED echo
     * rebuilds each side's shape from the doc.
     * A still-SENDING message has no stable server doc to tombstone (its
     * own set() could land after the update and resurrect it), and a
     * FAILED one never reliably landed — both are refused / local-only.
     */
    override fun deleteForEveryone(id: String, msgId: String) {
        // ROUND 82 (delete = cancel): FIRST, before any guard below
        // can refuse the tombstone (e.g. "still sending") — unsending
        // a slash-command message cancels its in-flight AI job.
        AiJobs.cancelForCommand(id, msgId)
        val m = AppState.thread(id)?.messages?.firstOrNull { it.id == msgId } ?: return
        if (!m.me) return
        // ROUND 94 — RE-DELETE: an already-tombstoned own message may
        // be deleted for everyone AGAIN, but only by the owner (his
        // builds 144–180 deletes were watermark-only; the re-delete is
        // what destroys them on the other side). A non-owner's
        // re-delete would just rewrite the same watermark — refused.
        val isReDelete = m.deletedForEveryone
        if (isReDelete && !DeleteRetention.reDeleteAllowed(OwnerState.isOwner, m.me, m.deletedForEveryone)) return
        when (m.status) {
            SendStatus.SENDING -> {
                AppState.toast("Still sending — try again in a moment")
                return
            }
            SendStatus.FAILED -> {
                // never landed on the server — there is nothing to
                // tombstone; hide the local copy (same as delete-for-me).
                // ROUND 78 (WS-3): its outbox entry drops too, or the
                // next drain would resurrect and send it.
                OutboxStore.remove(msgId)
                AppState.updateThread(id) { t ->
                    t.messages.replaceAll { mm ->
                        if (mm.id == msgId) mm.copy(deletedForMe = true) else mm
                    }
                }
                return
            }
            SendStatus.SENT -> Unit
        }
        AppState.markDeletedForEveryone(id, msgId)
        scope.launch {
            runCatching {
                val ref = msgRef(id, msgId)
                if (DeleteRetention.destructiveWrite(OwnerState.isOwner)) {
                    // ROUND 94 — OWNER deleter: destructive write. On a
                    // re-delete the local copy was tombstoned
                    // optimistically and holds no content knowledge, so
                    // ONE targeted doc get checks whether bytes still
                    // survive; an already-destroyed doc is a silent
                    // no-op (the tombstone is already in place).
                    if (isReDelete) {
                        val doc = ref.get().await()
                        val surviving = DeleteRetention.reDeleteHasSurvivingContent(
                            hasTextContent = !doc.getString("ct").isNullOrEmpty() ||
                                !doc.getString("eCt").isNullOrEmpty(),
                            mediaSurvived = (doc.getLong("mediaChunks") ?: 0L) > 0L,
                        )
                        if (!surviving) return@runCatching
                    }
                    destructiveDeleteForEveryone(ref)
                } else {
                    // ROUND 77 (WS-A+) — PURE WATERMARK for EVERY kind: the
                    // update carries ONLY the flag and its timestamp. ct/iv,
                    // rqCt/rqIv/reaction, every media field and the chunks
                    // subcollection all SURVIVE, so the receiver's client can
                    // rebuild the original message from the same echo (see
                    // decryptDoc's retained fall-through); only the sender's
                    // own side renders the tombstone.
                    ref.update(
                        mapOf<String, Any>(
                            "delAll" to true,
                            // ROUND 30: additive deletion timestamp, written in
                            // the SAME update (the member-update rule already
                            // covers it; no field validation exists to trip).
                            // Only the OWNER's client reads it — for the
                            // "Deleted messages" log's deleted-at time. Older
                            // tombstones lack it and their readers fall back
                            // to first-observed time.
                            "delAt" to FieldValue.serverTimestamp(),
                        ),
                    ).await()
                }
                Log.d("TikuChat", "message $msgId deleted for everyone in chat $id")
            }.onFailure {
                Log.e("TikuChat", "deleteForEveryone failed for $msgId in chat $id", it)
                AppState.toast("Couldn't delete for everyone — try again")
            }
        }
    }

    /**
     * ROUND 94 — the owner-destructive delete-for-everyone write (the
     * pre-Round-77 path, restored): wipe every content field and the
     * flag pair in ONE update, then batch-delete the message's chunks
     * subcollection with the proven R44 [hardDeleteMessage] loop —
     * WITHOUT deleting the doc itself, which stays as the tombstone.
     * The chunk pass rides its own runCatching: the update is the
     * authoritative tombstone (the receiver tombstones from delAll +
     * wiped fields alone), so a chunk-delete hiccup must never surface
     * as a failed delete — it only logs and the next re-delete (or a
     * later sweep) retries from a tombstoned state.
     */
    private suspend fun destructiveDeleteForEveryone(
        ref: com.google.firebase.firestore.DocumentReference,
    ) {
        ref.update(
            mapOf<String, Any>(
                "ct" to "", "iv" to "", "eCt" to "", "eIv" to "",
                "rqCt" to "", "rqIv" to "",
                "reaction" to emptyMap<String, String>(),
                "mediaChunks" to 0, "mediaBytes" to 0, "mime" to "",
                "durationMs" to 0, "amps" to emptyList<Int>(),
                "delAll" to true,
                "delAt" to FieldValue.serverTimestamp(),
                // ROUND 95: every other content-bearing field goes too
                // — the Nikah keepsake payload, plaintext watch URL,
                // game title, nikah state, reply link, view-once
                // allowance. Before this they survived the "destroy".
                "ksCt" to FieldValue.delete(), "ksIv" to FieldValue.delete(),
                "wpUrl" to FieldValue.delete(), "wpVid" to FieldValue.delete(),
                "wpKind" to FieldValue.delete(), "gtitle" to FieldValue.delete(),
                "nk" to FieldValue.delete(), "nkState" to FieldValue.delete(),
                "replyToId" to FieldValue.delete(),
                "vo" to FieldValue.delete(), "voDone" to FieldValue.delete(),
            ),
        ).await()
        // ROUND 95: the game/watch session docs keyed by this message
        // id carry plaintext state (incl. the watch URL) — delete them
        // with the message.
        runCatching {
            val chatRef = ref.parent.parent
            if (chatRef != null) {
                chatRef.collection("gamestate").document(ref.id).delete().await()
                chatRef.collection("watchparty").document(ref.id).delete().await()
            }
        }.onFailure {
            Log.e("TikuChat", "destructive delete session-doc pass failed for ${ref.id}", it)
        }
        runCatching {
            val chunks = ref.collection("chunks").get().await()
            var batch = db.batch()
            var n = 0
            for (d in chunks.documents) {
                batch.delete(d.reference)
                if (++n >= 400) { batch.commit().await(); batch = db.batch(); n = 0 }
            }
            if (n > 0) batch.commit().await()
        }.onFailure {
            Log.e("TikuChat", "destructive delete chunk pass failed for ${ref.id}", it)
        }
    }

    // ================= ROUND 44 — AI-IMAGE EXPIRY (owner's storage law) ====
    /** How long a /tika image may live on Firebase (owner's order). */
    private val AI_IMAGE_TTL_MS = 48L * 3600 * 1000
    /** Minimum gap between two expiry sweeps of the same chat. */
    private val AI_SWEEP_INTERVAL_MS = 3600L * 1000

    /** ROUND 44 — the expiry sweep. [candidates] is any message set this
     *  client has ALREADY loaded for [chatId] (the open-chat cache, a
     *  freshly paged window, a chat-list preview window) — the sweep
     *  never queries Firestore for more. A candidate expires only when
     *  ALL of these hold: kind == IMAGE, ai == true (a /tika result —
     *  real photos/videos, every other kind, games and even ai TEXT are
     *  never touched), and a RESOLVED server timestamp older than
     *  [AI_IMAGE_TTL_MS] (tsMs == 0 = the server stamp hasn't landed —
     *  never delete on a guess). Tombstones and undecryptable stubs
     *  carry ai == false by construction, so they can never match.
     *
     *  Expiry = immediate local eviction (the copy leaves [msgCache]
     *  and the visible thread list in this same pass, so the caller's
     *  rebuild never shows it again; its dl_<id>.* cache file, if any
     *  path ever wrote one, is dropped by name — image payloads normally
     *  live in memory only) + an async HARD delete (see
     *  [hardDeleteMessage]). It deliberately does NOT ride the
     *  delete-for-everyone tombstone: no delAll write and no decryptDoc
     *  pass, so the OwnerVault can never react to an expiry — its only
     *  hooks live inside decryptDoc (the decrypt-time stash and
     *  markDeleted on the delAll observation), and a hard-deleted doc
     *  reaches neither (its REMOVED change in attachMessages is ignored
     *  by design, and preview windows simply stop containing it).
     *
     *  Both clients run the sweep over their own loaded windows; the
     *  deletes are idempotent, so a race is harmless. Guarded to one
     *  run per chat per hour per session (see [aiSweepAt]); failures
     *  are silent — the doc is still on the server, still loaded by
     *  later windows, and a later pass retries. */
    private fun sweepExpiredAiImages(chatId: String, candidates: Collection<TikuMessage>) {
        val now = System.currentTimeMillis()
        synchronized(aiSweepAt) {
            if (now - (aiSweepAt[chatId] ?: 0L) < AI_SWEEP_INTERVAL_MS) return
            aiSweepAt[chatId] = now
        }
        val cutoff = now - AI_IMAGE_TTL_MS
        val expired = candidates.filter {
            // ROUND 50 TIGHTENING (belt on the braces): beyond kind+ai+ts,
            // a victim must ALSO carry real media chunks and must have
            // DECRYPTED — an undecryptable stub (key loss, foreign
            // device) is never touched even if a doc were somehow
            // malformed enough to claim kind=image with ai=true, and a
            // chunk-less "image" is not a /tika product at all. Both
            // additions are provable no-ops for genuine /tika images:
            // they always decrypt for their owner and always carry
            // chunk references (imageChunksFor ≥ 1 part).
            it.kind == MsgKind.IMAGE && it.ai && it.tsMs > 0L && it.tsMs < cutoff &&
                !it.undecryptable && it.mediaChunks > 0
        }
        if (expired.isEmpty()) return
        val ids = expired.mapTo(HashSet()) { it.id }
        msgCache[chatId]?.keys?.removeAll(ids)
        AppState.updateThread(chatId) { t -> t.messages.removeAll { m -> m.id in ids } }
        runCatching {
            appCtx.cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("dl_") && ids.any { id -> f.name.startsWith("dl_$id.") }) f.delete()
            }
        }
        scope.launch {
            for (m in expired) {
                runCatching { hardDeleteMessage(chatId, m) }
                    .onFailure { Log.e("TikuChat", "ai image expiry failed chat=$chatId msg=${m.id}", it) }
            }
        }
    }

    /** ROUND 44: hard-delete ONE message doc + its media chunks. The
     *  chunk half is a proven batch loop (read the chunks subcollection,
     *  batch-delete in 400s); the doc
     *  itself is then DELETED, not tombstoned — "chats never disappear"
     *  yields to the owner's explicit AI-image expiry law for this one
     *  message class. If the chunk pass throws, the doc delete is
     *  skipped with it (the caller's runCatching), so the next sweep
     *  retries from a consistent state; a doc left behind with its
     *  chunks gone renders through the existing missing-media path
     *  until then. */
    private suspend fun hardDeleteMessage(chatId: String, m: TikuMessage) {
        val ref = msgRef(chatId, m.id)
        if (m.mediaChunks > 0) {
            val chunks = ref.collection("chunks").get().await()
            var batch = db.batch()
            var n = 0
            for (d in chunks.documents) {
                batch.delete(d.reference)
                if (++n >= 400) { batch.commit().await(); batch = db.batch(); n = 0 }
            }
            if (n > 0) batch.commit().await()
        }
        ref.delete().await()
    }

    /** Clear chat = per-user clearedBefore timestamp; older messages hide locally only. */
    override fun clearChat(id: String) {
        // ROUND 95: clearing cancels any in-flight AI job for this
        // chat (delete-equals-cancel), and the watermark uses the
        // newest server timestamp already rendered — the device
        // clock could run ahead of server time and hide genuinely
        // new incoming messages as if cleared.
        AiJobs.cancel(id)
        val newestServerTs = AppState.thread(id)?.messages
            ?.maxOfOrNull { it.tsMs } ?: System.currentTimeMillis()
        clearedBeforeCache[id] = newestServerTs
        scope.launch {
            db.collection(Schema.Chats.COLL).document(id)
                .update("clearedBefore.$uid", newestServerTs).await()
            AppState.updateThread(id) { it.messages.clear() }
        }
    }

    /**
     * NICKNAME (round 6, IG semantics): set/clear the PEER's nickname in this
     * chat. Stored on the chat doc as `nicknames[peerUid]` — the key is the
     * nickname OWNER's uid, the write can be made by either member (the chats
     * update rule allows member updates), and BOTH members' thread listeners
     * read the same map, so the nickname applies to both views. Local state
     * updates optimistically; the threads listener confirms from the doc.
     * Clearing uses a field delete so no empty-string nickname lingers.
     */
    override fun setNickname(id: String, nickname: String?) {
        val th = AppState.thread(id) ?: return
        val peerUid = th.person.uid
        if (peerUid.isEmpty()) return
        val clean = nickname?.trim()?.takeIf { it.isNotEmpty() }
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(nickname = clean) else it
        }
        scope.launch {
            runCatching {
                val ref = db.collection(Schema.Chats.COLL).document(id)
                if (clean == null) ref.update("nicknames.$peerUid", FieldValue.delete()).await()
                else ref.update("nicknames.$peerUid", clean).await()
                Log.d("TikuChat", "nickname ${if (clean == null) "cleared" else "set"} in chat $id")
            }.onFailure { Log.e("TikuChat", "setNickname failed for chat $id", it) }
        }
    }

    // ================= ROUND 10 — CHAT DETAILS + MESSAGE OPS =================

    /** ROUND 57 — EDIT MY OWN TEXT MESSAGE. The new body is re-encrypted
     *  through the exact same conversation-key path as a fresh send, but
     *  written to the doc's ADDITIVE `eCt`/`eIv` fields ONLY: the original
     *  ct/iv is never touched, so builds from before this round keep
     *  showing the original text (accepted), while this build's
     *  decryptDoc prefers eCt/eIv on every surface it feeds (open chat,
     *  thread-list preview, search, alerts). No timestamp, no flag —
     *  nothing marks the message as edited anywhere. There is NO time
     *  limit (owner's explicit order). The deployed messages rule grants
     *  member writes (`allow read, write: if … uid in members`), the
     *  same class of update as reactions/seen, so no rules change is
     *  needed. The local copy updates optimistically; the snapshot echo
     *  (same doc, decrypt preferring eCt) confirms the identical text.
     *  SUPERSEDES the round-10 edit, which replaced ct/iv in place and
     *  stamped editedAt (that field is no longer written here; docs an
     *  older build edited that way still decrypt via their ct). */
    override fun editText(id: String, msgId: String, newText: String) {
        val th = AppState.thread(id) ?: return
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return
        val target = th.messages.firstOrNull { it.id == msgId } ?: return
        // Own TEXT messages only — never media, games, AI or tombstones,
        // and only once the send has landed (the UI menu gates the same
        // way; this is the engine backstop).
        if (!target.me || target.kind != MsgKind.TEXT || target.ai ||
            target.deletedForEveryone || target.undecryptable ||
            target.status != SendStatus.SENT
        ) return
        if (trimmed == target.text) return
        AppState.upsertMessage(id, target.copy(text = trimmed))
        scope.launch {
            runCatching {
                val key = convKeyOrNull(id, th.person.uid)
                    ?: throw IllegalStateException("encryption key not ready")
                val (eIv, eCt) = Crypto.encryptText(key, trimmed)
                msgRef(id, msgId).update(mapOf(
                    "eCt" to eCt, "eIv" to eIv,
                )).await()
                Log.d("TikuChat", "message $msgId edited in chat $id")
            }.onFailure {
                Log.e("TikuChat", "editText failed for $msgId in chat $id", it)
                AppState.toast("Couldn't edit — try again")
            }
        }
    }

    /** PIN / UNPIN A MESSAGE (chat doc pinnedMsgs, shared, max 3). The cap
     *  is enforced here (the engine is authoritative), not just in the UI. */
    override fun setPinnedMsg(id: String, msgId: String, pin: Boolean) {
        val th = AppState.thread(id) ?: return
        val current = th.pinnedMsgIds
        if (pin && msgId !in current && current.size >= 3) {
            AppState.toast("Up to 3 pinned messages")
            return
        }
        val next = if (pin) (current + msgId).distinct().takeLast(3)
            else current - msgId
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(pinnedMsgIds = next) else it
        }
        scope.launch {
            runCatching {
                db.collection(Schema.Chats.COLL).document(id).update("pinnedMsgs", next).await()
                Log.d("TikuChat", "pinnedMsgs -> $next in chat $id")
            }.onFailure { Log.e("TikuChat", "setPinnedMsg failed for chat $id", it) }
        }
    }

    /** PER-CHAT THEME: themeAccent / themeWallpaper on the chat doc — both
     *  members' thread listeners pick the same values up, like IG. */
    override fun setTheme(id: String, accentIdx: Int?, wallpaperIdx: Int?) {
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(
                themeAccent = accentIdx ?: it.themeAccent,
                themeWallpaper = wallpaperIdx ?: it.themeWallpaper,
            ) else it
        }
        scope.launch {
            runCatching {
                val updates = mutableMapOf<String, Any>()
                accentIdx?.let { updates["themeAccent"] = it }
                wallpaperIdx?.let { updates["themeWallpaper"] = it }
                if (updates.isNotEmpty()) {
                    db.collection(Schema.Chats.COLL).document(id).update(updates).await()
                }
                Log.d("TikuChat", "theme updated in chat $id: $updates")
            }.onFailure { Log.e("TikuChat", "setTheme failed for chat $id", it) }
        }
    }

    /** ROUND 26 — the SHARED wallpaper theme: a single additive string
     *  field `theme` on the chat doc (a ChatThemes id). Both members'
     *  thread listeners stream the chat doc, so either phone setting it
     *  re-skins both chats live, exactly like the legacy theme above.
     *  Default ("") DELETES the field, keeping "absent = Default" the
     *  one true representation; old builds ignore the field entirely. */
    override fun setTheme(id: String, themeId: String) {
        // ROUND 35: leaving a custom gallery theme retires its shared
        // encrypted asset (the photo belongs to the theme, not to the
        // chat's history). Read the outgoing value BEFORE the optimistic
        // update below overwrites it.
        val previous = AppState.threads.value.firstOrNull { it.id == id }?.themeId ?: ""
        val leavingCustom = ChatThemes.isCustom(previous) && !ChatThemes.isCustom(themeId)
        if (leavingCustom) CustomThemeStore.evict(id)
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(themeId = themeId) else it
        }
        scope.launch {
            val wrote = runCatching {
                val ref = db.collection(Schema.Chats.COLL).document(id)
                if (themeId.isBlank()) ref.update("theme", FieldValue.delete()).await()
                else ref.update("theme", themeId).await()
                Log.d("TikuChat", "chat theme -> '$themeId' in chat $id")
            }.onFailure { Log.e("TikuChat", "setTheme(id) failed for chat $id", it) }.isSuccess
            // Only retire the asset once the theme field really moved —
            // if the write failed (offline), the custom theme is still
            // live on the server and its photo must stay put.
            if (leavingCustom && wrote) deleteThemeAsset(id)
        }
    }

    // ================= ROUND 35: custom gallery theme asset =================
    // The photo behind a "custom[:palette]" theme value is an ENCRYPTED
    // blob stored against the chat, in the exact shape of a media
    // message's payload but parented on the chat instead of a message:
    //   chats/{chatId}/themeasset/main        {iv, mime, mediaBytes,
    //                                          mediaChunks, ts}
    //   chats/{chatId}/themeasset/main/chunks/{i}  {d: base64 chunk}
    // Encryption is the conversation key (Crypto.encrypt), so only the
    // two members can ever read the photo — the server holds ciphertext,
    // same as every photo message. The chat doc carries the theme value
    // plus `themeAssetAt` (server ts) as the asset's version.
    //
    // On-device, the DECRYPTED jpeg is cached at filesDir/theme_custom/
    // {chatId}.jpg with its version in prefs "tiku_theme_custom", and the
    // decoded bitmap is published to CustomThemeStore for the render
    // side. A strictly newer themeAssetAt in a threads snapshot means
    // the partner replaced the photo -> re-fetch; an equal version is
    // served from the cache file with no network at all. (This download
    // is the one functional exception to the no-auto-download media
    // law: without it the chosen theme could never be shown. Nothing
    // here ever touches the gallery or leaves app-private storage.)

    private fun themeAssetRef(chatId: String): DocumentReference =
        db.collection(Schema.Chats.COLL).document(chatId)
            .collection("themeasset").document("main")

    /** Chunk writers mirroring MediaStore's message pipeline, but
     *  parented on an arbitrary doc (the theme asset). */
    private suspend fun uploadChunksTo(parent: DocumentReference, ciphertext: ByteArray): Int {
        val chunksRef = parent.collection("chunks")
        val count = (ciphertext.size + MediaStore.CHUNK_BYTES - 1) / MediaStore.CHUNK_BYTES
        var batch = db.batch()
        var inBatch = 0
        for (i in 0 until count) {
            val from = i * MediaStore.CHUNK_BYTES
            val slice = ciphertext.copyOfRange(from, minOf(from + MediaStore.CHUNK_BYTES, ciphertext.size))
            batch.set(chunksRef.document(i.toString()), mapOf("d" to Crypto.b64(slice)))
            if (++inBatch >= 400) { batch.commit().await(); batch = db.batch(); inBatch = 0 }
        }
        if (inBatch > 0) batch.commit().await()
        return count
    }

    private suspend fun downloadChunksFrom(parent: DocumentReference, chunkCount: Int): ByteArray {
        val snap = parent.collection("chunks")
            .orderBy(com.google.firebase.firestore.FieldPath.documentId(), Query.Direction.ASCENDING)
            .get().await()
        val out = java.io.ByteArrayOutputStream()
        val byIndex = snap.documents.associate { (it.id.toIntOrNull() ?: -1) to (it.getString("d") ?: "") }
        for (i in 0 until chunkCount) {
            val d = byIndex[i] ?: continue
            out.write(Crypto.unb64(d))
        }
        return out.toByteArray()
    }

    // ---- on-device cache (decrypted jpeg + its version) ----
    private fun themeCacheDir(): File = File(appCtx.filesDir, "theme_custom").apply { mkdirs() }
    private fun themeCacheFile(chatId: String): File = File(themeCacheDir(), "$chatId.jpg")
    private fun themeCacheVersion(chatId: String): Long =
        appCtx.getSharedPreferences("tiku_theme_custom", Context.MODE_PRIVATE).getLong(chatId, 0L)

    private fun themeCachePut(chatId: String, jpeg: ByteArray, version: Long) {
        runCatching { themeCacheFile(chatId).writeBytes(jpeg) }
        appCtx.getSharedPreferences("tiku_theme_custom", Context.MODE_PRIVATE)
            .edit().putLong(chatId, version).apply()
    }

    private fun themeCacheDrop(chatId: String) {
        runCatching { themeCacheFile(chatId).delete() }
        appCtx.getSharedPreferences("tiku_theme_custom", Context.MODE_PRIVATE)
            .edit().remove(chatId).apply()
    }

    /** Chats with a theme-asset load (cache read or network fetch)
     *  currently in flight — the threads listener fires often and must
     *  never stack duplicate downloads of the same photo. */
    private val themeAssetBusy = mutableSetOf<String>()

    /**
     * Set THIS chat's theme to the custom [jpeg] photo (already
     * downscaled by the caller) with the palette [paletteId] ("" =
     * Default colours). Applies locally at once — cache file, version,
     * published bitmap, optimistic thread — then uploads the encrypted
     * asset and stamps the chat doc (theme + themeAssetAt in one
     * update, so the partner's listener always sees a consistent pair).
     * Called from the Customize picker on the real engine only; the
     * harness takes the PreviewStore path instead.
     */
    fun setCustomTheme(id: String, peerUid: String, paletteId: String, jpeg: ByteArray) {
        val value = ChatThemes.customValue(paletteId)
        val localVersion = System.currentTimeMillis()
        if (::appCtx.isInitialized) {
            themeCachePut(id, jpeg, localVersion)
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { CustomThemeStore.publish(id, it) }
        }
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(themeId = value, themeAssetAt = localVersion) else it
        }
        scope.launch {
            runCatching {
                val key = convKeyOrNull(id, peerUid)
                    ?: throw IllegalStateException("encryption key not ready — the other person may not have finished setting up")
                val (iv, ctB64) = Crypto.encrypt(key, jpeg)
                val ctBytes = Crypto.unb64(ctB64)
                val asset = themeAssetRef(id)
                asset.set(mapOf(
                    "iv" to iv, "mime" to "image/jpeg",
                    "mediaBytes" to jpeg.size.toLong(), "mediaChunks" to 0,
                    "ts" to FieldValue.serverTimestamp(),
                )).await()
                val chunks = uploadChunksTo(asset, ctBytes)
                asset.update("mediaChunks", chunks).await()
                val chatRef = db.collection(Schema.Chats.COLL).document(id)
                chatRef.update(mapOf(
                    "theme" to value,
                    "themeAssetAt" to FieldValue.serverTimestamp(),
                )).await()
                // Pin the cache version to the EXACT server stamp so
                // this phone never re-downloads its own upload when
                // the listener echo lands. If the read-back fails, the
                // local version stands and the worst case is one
                // redundant (identical) fetch.
                val serverAt = chatRef.get().await().getTimestamp("themeAssetAt")?.toDate()?.time
                if (serverAt != null && ::appCtx.isInitialized) {
                    appCtx.getSharedPreferences("tiku_theme_custom", Context.MODE_PRIVATE)
                        .edit().putLong(id, serverAt).apply()
                }
                Log.d("TikuChat", "custom theme set in chat $id ('$value', $chunks chunks)")
            }.onFailure {
                Log.e("TikuChat", "setCustomTheme failed for chat $id", it)
                AppState.toast("Couldn't set the custom theme — ${sendFailureReason(it)}")
            }
        }
    }

    /** Threads-listener hook (called on every snapshot): for each
     *  custom-themed chat, publish the cached photo if we hold it, and
     *  fetch the encrypted asset when the snapshot's version is newer
     *  than the cache's. No-ops for everything else. */
    private fun ensureCustomThemeAssets(threads: List<ChatThread>) {
        if (!::appCtx.isInitialized) return
        for (t in threads) {
            if (!ChatThemes.isCustom(t.themeId)) continue
            val stale = t.themeAssetAt > themeCacheVersion(t.id)
            val unpublished = CustomThemeStore.bitmap(t.id) == null && themeCacheFile(t.id).exists()
            if (!stale && !unpublished) continue
            val go = synchronized(themeAssetBusy) { themeAssetBusy.add(t.id) }
            if (!go) continue
            if (stale) {
                fetchCustomThemeAsset(t)
            } else {
                scope.launch {
                    runCatching {
                        val bytes = themeCacheFile(t.id).readBytes()
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            ?.let { CustomThemeStore.publish(t.id, it) }
                    }
                    synchronized(themeAssetBusy) { themeAssetBusy.remove(t.id) }
                }
            }
        }
    }

    private fun fetchCustomThemeAsset(thread: ChatThread) {
        val chatId = thread.id
        scope.launch {
            try {
                runCatching {
                    val doc = themeAssetRef(chatId).get().await()
                    val chunks = (doc.getLong("mediaChunks") ?: 0L).toInt()
                    val iv = doc.getString("iv") ?: ""
                    if (chunks <= 0 || iv.isEmpty()) return@runCatching
                    val key = convKeyOrNull(chatId, thread.person.uid) ?: return@runCatching
                    val ctBytes = downloadChunksFrom(themeAssetRef(chatId), chunks)
                    val plain = Crypto.decrypt(key, iv, Crypto.b64(ctBytes))
                    themeCachePut(chatId, plain, thread.themeAssetAt)
                    BitmapFactory.decodeByteArray(plain, 0, plain.size)
                        ?.let { CustomThemeStore.publish(chatId, it) }
                    Log.d("TikuChat", "custom theme asset fetched for chat $chatId (v${thread.themeAssetAt})")
                }.onFailure { Log.e("TikuChat", "custom theme fetch failed for chat $chatId", it) }
            } finally {
                synchronized(themeAssetBusy) { themeAssetBusy.remove(chatId) }
            }
        }
    }

    /** Retire a chat's custom-theme asset (switching to a built-in
     *  theme or Default): chunk docs + asset doc + the chat doc's
     *  version stamp + the local cache all go. Best-effort — a failure
     *  leaves an orphaned asset that nothing references. */
    private suspend fun deleteThemeAsset(chatId: String) {
        if (::appCtx.isInitialized) themeCacheDrop(chatId)
        runCatching {
            val asset = themeAssetRef(chatId)
            val chunks = asset.collection("chunks").get().await()
            val batch = db.batch()
            chunks.documents.forEach { batch.delete(it.reference) }
            batch.delete(asset)
            batch.commit().await()
            db.collection(Schema.Chats.COLL).document(chatId)
                .update("themeAssetAt", FieldValue.delete()).await()
            Log.d("TikuChat", "custom theme asset deleted for chat $chatId")
        }.onFailure { Log.e("TikuChat", "deleteThemeAsset failed for chat $chatId", it) }
    }

    /** MY READ RECEIPTS IN THIS CHAT: receiptsOff on the chat doc carries
     *  MY uid while my receipts are off here. markIncomingSeen honours it;
     *  the chat screen also hides my "Seen" caption while it is set. */
    override fun setReceipts(id: String, on: Boolean) {
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(receiptsOffMine = !on) else it
        }
        scope.launch {
            runCatching {
                val ref = db.collection(Schema.Chats.COLL).document(id)
                if (on) ref.update("receiptsOff", FieldValue.arrayRemove(uid)).await()
                else ref.update("receiptsOff", FieldValue.arrayUnion(uid)).await()
                Log.d("TikuChat", "receipts ${if (on) "on" else "off"} in chat $id")
            }.onFailure { Log.e("TikuChat", "setReceipts failed for chat $id", it) }
        }
    }

    /** ROUND 22 — typing presence stamps (see the chat-doc schema
     *  note): my entry in chats/{id}.typing is the epoch ms of my last
     *  refresh, and the peer renders "typing…" only while it is
     *  younger than 5 s. This ledger is my outstanding stamp per
     *  thread (threadId -> stamp written): refreshes write at most
     *  once per 3 s, and a clear is written only when a stamp is
     *  actually outstanding — the composer's per-keystroke calls are
     *  therefore cheap. Every write is a single-leaf
     *  update("typing.$uid", …): no other chat-doc field (updatedAt
     *  included) is touched, and messages live in the subcollection,
     *  so typing traffic can never perturb previews, unread counts or
     *  the notification delta judge. All failures are silent —
     *  presence is best-effort by design. */
    private val typingStamps = mutableMapOf<String, Long>()

    override fun setTyping(id: String, on: Boolean) {
        if (on) {
            if (SettingsStore.state.value.hideTyping) return
            val now = System.currentTimeMillis()
            val last = typingStamps[id]
            if (last != null && now - last < 3_000L) return
            typingStamps[id] = now
            scope.launch {
                runCatching {
                    db.collection(Schema.Chats.COLL).document(id).update("typing.$uid", now).await()
                }
            }
        } else {
            if (typingStamps.remove(id) == null) return
            scope.launch { setTypingRaw(id, false) }
        }
    }

    /** The unconditional clear — the send path (touchChat) funnels
     *  here so a send always drops my stamp even if the throttle
     *  ledger lost track of it. Clearing DELETES the leaf: a missing
     *  entry reads as "not typing" on every client, old and new. */
    private suspend fun setTypingRaw(id: String, on: Boolean) {
        if (on) { setTyping(id, true); return }
        typingStamps.remove(id)
        runCatching {
            db.collection(Schema.Chats.COLL).document(id)
                .update("typing.$uid", FieldValue.delete()).await()
        }
    }

    // ================= ROUND 14: REQUESTS / HIDE / BLOCK / NOTES =================
    override fun acceptThread(id: String) {
        acceptedForCache[id] = System.currentTimeMillis()
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(isRequest = false) else it
        }
        scope.launch {
            runCatching {
                db.collection(Schema.Chats.COLL).document(id)
                    .update("acceptedFor.$uid", FieldValue.serverTimestamp()).await()
            }.onFailure { Log.e("TikuChat", "acceptThread failed for $id", it) }
        }
    }

    override fun hideThread(id: String) {
        hiddenForCache[id] = System.currentTimeMillis()
        AppState.threads.value = AppState.threads.value.map {
            if (it.id == id) it.copy(hiddenForMe = true) else it
        }
        scope.launch {
            runCatching {
                db.collection(Schema.Chats.COLL).document(id)
                    .update("hiddenFor.$uid", FieldValue.serverTimestamp()).await()
            }.onFailure { Log.e("TikuChat", "hideThread failed for $id", it) }
        }
    }

    override fun blockUser(uid2: String) {
        if (uid2.isEmpty() || uid2 == uid) return
        blockedCache = blockedCache + uid2
        AppState.blockedUids.value = blockedCache
        // our thread with them hides everywhere at once
        AppState.threads.value.firstOrNull { it.person.uid == uid2 }?.let { hideThread(it.id) }
        AppState.threads.value = AppState.threads.value.filter { it.person.uid != uid2 }
        scope.launch {
            runCatching {
                db.collection(Schema.Users.COLL).document(uid)
                    .update("blockedUids", FieldValue.arrayUnion(uid2)).await()
            }.onFailure { Log.e("TikuChat", "blockUser failed for $uid2", it) }
        }
    }

    override fun unblockUser(uid2: String) {
        if (uid2.isEmpty()) return
        blockedCache = blockedCache - uid2
        AppState.blockedUids.value = blockedCache
        AppState.blockedPeople.value = AppState.blockedPeople.value.filter { it.uid != uid2 }
        scope.launch {
            runCatching {
                db.collection(Schema.Users.COLL).document(uid)
                    .update("blockedUids", FieldValue.arrayRemove(uid2)).await()
            }.onFailure { Log.e("TikuChat", "unblockUser failed for $uid2", it) }
            // their thread was filtered out of the list while blocked — a
            // fresh threads snapshot brings it back.
            if (ChatSession.unlocked) start(appCtx)
        }
    }

    override fun setMyNote(text: String) {
        // ROUND 79 (WS-3): the plain share passes the stored local
        // song through untouched, exactly like HomeScreen passes the
        // stored YouTube song — only the composer's explicit Remove
        // (or a fresh upload) ever changes it.
        setMyNoteFull(text, emptyList(), null, AppState.notes.value[uid]?.song)
    }

    /** ROUND 68 (WS8 + WS10): publish/replace MY note WITH its @mentions
     *  and attached song. One own-doc write (users/{me}) — the only
     *  users-doc write the deployed rules allow — carrying the additive
     *  `noteMentions` (list of {uid, username, displayName} maps) and
     *  `noteMusic` ({videoId, title, startSec, endSec} map) fields
     *  alongside the existing noteText / noteAt / noteHearts. Older
     *  builds ignore both new fields and render the plain text note.
     *  Called from HomeScreen via a cast (AppState.repo is the ChatRepo
     *  interface, which this round does not change); preview mode falls
     *  back to [setMyNote]. */
    fun setMyNoteFull(text: String, mentions: List<NoteMention>, music: NoteMusic?, song: NoteSong?) {
        // ROUND 79 (WS-3): the fourth field is the LOCAL-device song
        // (additive `noteSong` map — see [NoteSong]); [song] = null
        // clears it (the composer's explicit Remove, or a delete).
        // Callers pass the currently stored song through when the
        // share doesn't touch it, so a plain re-share never wipes an
        // attached song.
        val t = text.trim().take(60)
        if (t.isEmpty()) { deleteMyNote(); return }
        val cleanMusic = music?.takeIf { it.videoId.isNotBlank() && it.endSec > it.startSec }
        val cleanSong = song?.takeIf { it.chunks > 0 }
        val cleanMentions = mentions.filter { it.uid.isNotEmpty() && it.username.isNotEmpty() }
        AppState.notes.value = AppState.notes.value +
            (uid to NoteUi(uid, t, emptySet(), System.currentTimeMillis(), cleanMentions, cleanMusic, cleanSong))
        scope.launch {
            runCatching {
                db.collection(Schema.Users.COLL).document(uid).update(mapOf(
                    "noteText" to t,
                    "noteAt" to FieldValue.serverTimestamp(),
                    "noteHearts" to emptyList<String>(),
                    "noteMentions" to cleanMentions.map { m ->
                        mapOf("uid" to m.uid, "username" to m.username, "displayName" to m.displayName)
                    },
                    "noteMusic" to (cleanMusic?.let { m ->
                        mapOf(
                            "videoId" to m.videoId, "title" to m.title,
                            "startSec" to m.startSec, "endSec" to m.endSec,
                        )
                    } ?: FieldValue.delete()),
                    "noteSong" to (cleanSong?.let { s ->
                        mapOf(
                            "title" to s.title, "mime" to s.mime,
                            "durSec" to s.durSec, "bytes" to s.bytes,
                            "chunks" to s.chunks,
                        )
                    } ?: FieldValue.delete()),
                )).await()
            }.onFailure { Log.e("TikuChat", "setMyNoteFull failed", it) }
        }
    }

    override fun deleteMyNote() {
        AppState.notes.value = AppState.notes.value - uid
        scope.launch {
            runCatching {
                db.collection(Schema.Users.COLL).document(uid).update(mapOf(
                    "noteText" to FieldValue.delete(),
                    "noteAt" to FieldValue.delete(),
                    "noteHearts" to emptyList<String>(),
                    "noteMentions" to FieldValue.delete(),
                    "noteMusic" to FieldValue.delete(),
                    "noteSong" to FieldValue.delete(),
                )).await()
            }.onFailure { Log.e("TikuChat", "deleteMyNote failed", it) }
            // ROUND 79 (WS-3): the song's chunks go with the note.
            deleteNoteAsset()
        }
    }

    // ================= ROUND 79 (WS-3): the note's local song =================
    // The song's bytes live under MY OWN user doc —
    // users/{me}/noteasset/main + its `chunks` subcollection — the
    // theme-asset chunk shape (uploadChunksTo / downloadChunksFrom),
    // NOT the chat pipeline: a note's audience is every thread
    // partner, so the pairwise conversation key chat media uses
    // could never serve them. Notes are plaintext by design (the
    // note text is a plaintext field on this same doc), and the
    // chunks inherit exactly that level. The noteasset parent doc
    // carries {mime, mediaBytes, durSec, title, mediaChunks, ts}
    // with mediaChunks written LAST (0 = still uploading), the same
    // contract as a media message doc.

    private fun noteAssetRef(ownerUid: String): com.google.firebase.firestore.DocumentReference =
        db.collection(Schema.Users.COLL).document(ownerUid)
            .collection("noteasset").document("main")

    /** Delete my note song's parent doc + every chunk (replace,
     *  remove and note-delete all funnel here). Best-effort: a
     *  failure is logged, never fatal to the note write itself. */
    private suspend fun deleteNoteAsset() {
        runCatching {
            val parent = noteAssetRef(uid)
            val chunks = parent.collection("chunks").get().await()
            var batch = db.batch()
            var n = 0
            for (d in chunks.documents) {
                batch.delete(d.reference)
                if (++n >= 400) { batch.commit().await(); batch = db.batch(); n = 0 }
            }
            batch.delete(parent)
            batch.commit().await()
        }.onFailure { Log.w("TikuChat", "deleteNoteAsset failed", it) }
    }

    /** Attach a NEW local song and share the note with it: upload
     *  the picked file's chunks under my noteasset doc FIRST (the
     *  parent doc lands with mediaChunks = 0, the count lands last),
     *  then publish the note carrying the song reference. An upload
     *  failure aborts the share with a toast — the note is never
     *  published pointing at a song that isn't there. The cap is
     *  15 MB (the owner's round-79 "~15 MB"): ~22 chunk docs at
     *  700 KB — a full song, not an album. Called from HomeScreen
     *  via the same cast as [setMyNoteFull]. */
    fun shareNoteWithSong(
        text: String, mentions: List<NoteMention>, music: NoteMusic?,
        file: File, title: String, mime: String, durSec: Int,
    ) {
        val t = text.trim().take(60)
        if (t.isEmpty()) { deleteMyNote(); return }
        if (file.length() > NOTE_SONG_MAX_BYTES) {
            AppState.toast("Song is too large — up to 15 MB")
            return
        }
        scope.launch {
            runCatching {
                val bytes = file.readBytes()
                deleteNoteAsset() // a replaced song's chunks never linger
                val parent = noteAssetRef(uid)
                parent.set(mapOf(
                    "mime" to mime, "mediaBytes" to bytes.size.toLong(),
                    "durSec" to durSec, "title" to title,
                    "mediaChunks" to 0, "ts" to FieldValue.serverTimestamp(),
                )).await()
                val chunks = uploadChunksTo(parent, bytes)
                parent.update("mediaChunks", chunks).await()
                setMyNoteFull(
                    text, mentions, music,
                    NoteSong(
                        title = title, mime = mime, durSec = durSec,
                        bytes = bytes.size.toLong(), chunks = chunks,
                    ),
                )
            }.onFailure {
                Log.e("TikuChat", "note song upload failed", it)
                AppState.toast("Couldn't upload the song — try again")
            }
        }
    }

    /** ROUND 79 (WS-3): the composer's explicit Remove — the chunks
     *  behind the noteSong reference go too (the field itself is
     *  cleared by the share write that follows the remove). */
    fun removeMyNoteSongAsset() {
        scope.launch { deleteNoteAsset() }
    }

    /** Download a note's song for playback (mine or a partner's):
     *  reads the owner's noteasset doc, pulls the chunks, writes the
     *  plaintext to the app's cache (dl_note_<owner>.<ext> — the
     *  media cache shape) and hands the file to [onReady] (null =
     *  failed / still uploading; a toast says which). A cached copy
     *  whose size still matches the doc is reused with no network. */
    fun fetchNoteSong(ownerUid: String, onReady: (File?) -> Unit) {
        scope.launch {
            var stillUploading = false
            val f = runCatching {
                val parent = noteAssetRef(ownerUid)
                val snap = parent.get().await()
                val chunks = (snap.getLong("mediaChunks") ?: 0L).toInt()
                if (chunks <= 0) { stillUploading = true; return@runCatching null }
                val mime = snap.getString("mime") ?: "audio/mpeg"
                val size = snap.getLong("mediaBytes") ?: 0L
                val out = File(appCtx.cacheDir, "dl_note_$ownerUid.${mediaFileExt(mime, "audio")}")
                if (out.exists() && size > 0L && out.length() == size) return@runCatching out
                val bytes = downloadChunksFrom(parent, chunks)
                out.writeBytes(bytes)
                out
            }.getOrElse {
                Log.e("TikuChat", "fetchNoteSong failed for $ownerUid", it)
                null
            }
            if (f == null) {
                AppState.toast(
                    if (stillUploading) "Still uploading — try again in a moment"
                    else "Couldn't load the song",
                )
            }
            onReady(f)
        }
    }

    override fun toggleNoteHeart(ownerUid: String) {
        if (ownerUid.isEmpty() || ownerUid == uid) return
        val cur = AppState.notes.value[ownerUid] ?: return
        val hearted = uid in cur.hearts
        // ROUND 62 (Bug C): the heart is recorded on MY OWN doc
        // (users/{me}.noteLikes[ownerUid] = the note's noteAt ms) —
        // the only users-doc write the deployed rules allow a partner
        // to make. (Pre-62 this wrote noteHearts onto the OWNER's
        // doc, which the rules deny — `allow write: if uid == uid` —
        // so every like was silently permission-denied and the next
        // snapshot reverted the optimistic heart.) Optimistic first:
        // fold the change into my given-likes and re-derive; my own
        // doc listener confirms it moments later. On failure the
        // optimistic fold is reverted (pre-62 never reverted locally —
        // it just waited for the owner's snapshot to erase it).
        val prevLikes = noteLikesByUser[uid] ?: emptyMap()
        noteLikesByUser[uid] = if (hearted) prevLikes - ownerUid
            else prevLikes + (ownerUid to cur.atMs)
        publishNotes()
        scope.launch {
            runCatching {
                val myDoc = db.collection(Schema.Users.COLL).document(uid)
                if (hearted) {
                    myDoc.update("noteLikes.$ownerUid", FieldValue.delete()).await()
                } else {
                    myDoc.update("noteLikes.$ownerUid", cur.atMs).await()
                }
            }.onFailure {
                Log.e("TikuChat", "toggleNoteHeart failed for $ownerUid", it)
                noteLikesByUser[uid] = prevLikes
                publishNotes()
            }
        }
    }

    /** Note reply: a normal text send whose quote snapshot is the note
     *  ("Note: <text>") with the "__note__" replyToId sentinel. */
    override fun sendNoteReply(id: String, text: String, noteText: String) {
        val th = AppState.thread(id) ?: return
        val local = TikuMessage(
            id = newLocalId(), senderUid = uid, kind = MsgKind.TEXT, text = text,
            time = fmtTime(System.currentTimeMillis()), me = true,
            replyQuote = "Whisper: $noteText", replyToId = "__note__",
            tsMs = System.currentTimeMillis(), status = SendStatus.SENDING,
        )
        // ROUND 78 (WS-3): outbox first, like every send (see sendText).
        OutboxStore.enqueue(
            OutboxStore.PendingSend(
                msgId = local.id, chatId = id, kind = "text", tsMs = local.tsMs,
                text = text, replyQuote = local.replyQuote, replyToId = local.replyToId,
            ),
        )
        outboxInFlight += local.id
        AppState.upsertMessage(id, local)
        AppState.requestTailScroll(id, local.id)
        scope.launch { deliverText(id, th.person.uid, local) }
    }

    /** Edit-profile Name field: displayName + search tokens on my user doc. */
    suspend fun updateDisplayName(name: String): Result<Unit> = runCatching {
        val n = name.trim()
        require(n.isNotEmpty()) { "Name can't be empty." }
        db.collection(Schema.Users.COLL).document(uid).update(mapOf(
            "displayName" to n,
            "nameTokens" to SearchNorm.tokens(myPerson.username, n),
        )).await()
        myPerson = myPerson.copy(name = n)
    }

    override fun startThreadWith(person: Person): String {
        val id = chatIdFor(uid, person.uid)
        // v1 crash fix: surface the thread SYNCHRONOUSLY so the Chat screen that
        // opens right after always finds it (the Firestore create runs async below).
        if (AppState.thread(id) == null) {
            AppState.threads.value = listOf(ChatThread(id = id, person = person, time = "now")) + AppState.threads.value
        }
        // the parent chat doc is created through the SAME awaited path the send
        // and call flows use — and a failure here is logged, never silent.
        if (person.uid.isNotEmpty()) {
            scope.launch {
                runCatching { ensureChatDoc(id, person.uid) }
                    .onFailure { Log.e("TikuSend", "ensureChatDoc failed for new thread $id", it) }
            }
        }
        return id
    }

    fun fmtTime(tsMs: Long): String {
        if (tsMs <= 0) return "now"
        val now = System.currentTimeMillis()
        val sameDay = Calendar.getInstance().apply { timeInMillis = tsMs }
            .get(Calendar.DAY_OF_YEAR) == Calendar.getInstance().get(Calendar.DAY_OF_YEAR) &&
            Calendar.getInstance().apply { timeInMillis = tsMs }.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR)
        return when {
            now - tsMs < 60_000 -> "now"
            sameDay -> SimpleDateFormat("h:mm", Locale.getDefault()).format(Date(tsMs))
            else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(tsMs))
        }
    }

    /**
     * ROUND 8 (item A) — IG-form last seen: "last seen today at 7:41 PM" /
     * "yesterday at …" / "Oct 12 at …" (+"yyyy" across years). Buckets are
     * computed on DEVICE-LOCAL epoch days (the stored value is an absolute
     * epoch from the server timestamp; Calendar/SimpleDateFormat render it
     * in the device's own timezone). The old one-liner reused fmtTime, which
     * printed a bare "h:mm" (no AM/PM) for today and a bare date with NO
     * time for anything older — the "count sahi nhi hota" the owner meant.
     */
    fun fmtLastSeen(tsMs: Long): String {
        if (tsMs <= 0) return ""
        fun epochDay(ms: Long): Long {
            val c = Calendar.getInstance().apply { timeInMillis = ms }
            val local = ms + c.get(Calendar.ZONE_OFFSET) + c.get(Calendar.DST_OFFSET)
            return Math.floorDiv(local, 86_400_000L)
        }
        val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(tsMs))
        val dayDiff = epochDay(System.currentTimeMillis()) - epochDay(tsMs)
        val sameYear = Calendar.getInstance().apply { timeInMillis = tsMs }.get(Calendar.YEAR) ==
            Calendar.getInstance().get(Calendar.YEAR)
        return when {
            dayDiff == 0L -> "last seen today at $time"
            dayDiff == 1L -> "last seen yesterday at $time"
            sameYear -> "last seen ${SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(tsMs))} at $time"
            else -> "last seen ${SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(tsMs))} at $time"
        }
    }

    /**
     * ROUND 8 (item A) + ROUND 88 — the peer's presence line,
     * freshness-aware: "online" is honoured only while the peer's
     * heartbeat stamp is fresh (≤90 s — PresencePolicy.STALE_MS) or
     * unmeasurable (no stamp at all — old build / never stamped; then
     * the online flag is taken at face value). ROUND 88: freshness is
     * read off hbAt when present, else lastSeen — so a peer whose
     * "Last seen" toggle is off still expires after a kill. A STALE
     * online flag (app crashed / killed before it could write offline)
     * falls through to the exact last-seen instead of showing "online"
     * forever. The displayed last-seen still comes ONLY from lastSeenMs
     * (hbAt is never shown); an explicit online=false is instant and
     * never waits on this window.
     */
    fun presenceText(p: Person): String = when {
        PresencePolicy.isOnline(
            p.online,
            PresencePolicy.freshnessMs(p),
            System.currentTimeMillis(),
        ) -> "online"
        p.lastSeenMs > 0L -> fmtLastSeen(p.lastSeenMs)
        else -> "offline"
    }

    /** Re-wrap target for password change (Change password row in Settings). */
    suspend fun updateBackupBlob(blob: Map<String, String>) {
        db.collection(Schema.Users.COLL).document(uid).update("keyBackup", blob).await()
    }

    private val momentsCache = mutableMapOf<String, List<String>>()

    /** Moments items for a contact (moments/{uid}/items) — real data model, read-only in v1. */
    suspend fun loadMoments(person: Person): List<String> {
        momentsCache[person.uid]?.let { return it }
        if (person.uid.isEmpty()) return emptyList()
        val items = runCatching {
            db.collection(Schema.Moments.COLL).document(person.uid).collection("items")
                .orderBy("ts", Query.Direction.DESCENDING).limit(3).get().await()
                .documents.mapNotNull { it.getString("quote") }
        }.getOrDefault(emptyList())
        momentsCache[person.uid] = items
        return items
    }

    fun signOut(ctx: Context) {
        // ROUND 88: sign-out is a CLEAN exit — flip the peer's header
        // offline instantly, FIRST, while the auth session is still
        // live (after auth.signOut() the uid is gone and the write
        // would no-op). Without this the peer saw "online" until the
        // staleness window expired.
        if (!Config.PREVIEW_UI_ONLY && signedIn) setPresence(false)
        // ROUND 58: sign-out retires this device's push registration —
        // the FCM token is deleted and the users/{me}.fcmToken field
        // cleared FIRST, while the auth session is still live (the
        // cleanup fires its writes synchronously; see FcmTokenSync).
        FcmTokenSync.clearOnSignOut()
        stop()
        auth.signOut()
        myPrivBytes = null
        convKeyCache.clear(); profileCache.clear(); publicKeyCache.clear()
        everOutgoing.clear()
        AppState.threads.value = emptyList()
        // ROUND 14: no note/block state may leak into the next session.
        AppState.notes.value = emptyMap()
        noteBase.clear(); noteLikesByUser.clear()
        AppState.blockedUids.value = emptySet()
        AppState.blockedPeople.value = emptyList()
        blockedCache = emptySet()
        acceptedForCache.clear(); hiddenForCache.clear()
        // ROUND 52: the archive / calls-mute derivations are per-user too.
        archivedForCache.clear(); callsMutedCache.clear()
        ctx.getSharedPreferences("tiku_prefs", Context.MODE_PRIVATE).edit().putBoolean("onboarded", false).apply()
        AppState.go(Screen.Welcome)
    }
}
