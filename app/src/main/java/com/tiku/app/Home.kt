package com.tiku.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.hazeSource
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ROUND 14 — the Tik shell in the owner's TikuRedesign model: pure-black
 * root, the panes as the Haze source, AnimatedContent with the file's
 * screenSpec depth transitions over destinations (0 Messages · 1 Calls ·
 * 3 Setting · 7 Requests; destination 2 was Watch, removed in ROUND 75),
 * the sliding-lens NavPill (pane tabs
 * only), the CallPill above it for a minimized live call, and the note
 * sheet overlay. Chat (9) and Info (8) stay Screen-routed overlays in
 * TikuRoot (Screen.Chat / Screen.ChatDetails), per the round-14 split.
 * The build-47 glass panes (ChatsPane/CallsPane/MePane + glass nav) are
 * PERMANENTLY deleted. All data is the real engine's.
 */

/** The preview build's my-uid key for notes (the real engine's is the
 *  Firebase uid). Notes are keyed by owner uid in AppState.notes. */
fun myUidKey(): String = if (Config.PREVIEW_UI_ONLY) "me" else FirebaseEngine.myUid()

/** Last-message preview, build-47 rules: media kinds by label, call events
 *  by their pill label, never raw call text. ROUND 18: a delete-for-everyone
 *  tombstone previews as itself, and the preview is NEVER blank while a
 *  message exists. ROUND 19: an undecryptable last message (retired-key
 *  ciphertext, flagged on the preview path's metadata stub) never blanks
 *  the preview. ROUND 50: in the LIST it reads as the neutral "Message"
 *  (the owner's order — the list is a glance, not a diagnosis); the chat
 *  itself keeps the honest "can't be opened on this phone" line. */
fun threadPreview(th: ChatThread): String {
    // ROUND 21 — IG LIST RULE (owner's Instagram reference): with
    // several unread, the preview line itself becomes the summary —
    // more than 5 unread reads "4+ new messages", 2–5 reads
    // "N new messages". A single unread (and any read thread) keeps
    // the ordinary last-message preview below.
    if (th.unread > 5) return "4+ new messages"
    if (th.unread >= 2) return "${th.unread} new messages"
    val last = th.messages.lastOrNull { !it.deletedForMe } ?: return ""
    // ROUND 77 (WS-A+): a RECEIVER-side retained message (its content
    // survived the sender's delete — see retainedDeleted in Chat.kt)
    // previews as its real content below, exactly like a live message;
    // only a true tombstone (my own delete, or content an old-build
    // sender destroyed) previews as deleted.
    if (last.deletedForEveryone && !retainedDeleted(last)) return "This message was deleted"
    if (last.undecryptable) return "Message"
    // ROUND 60: Nikah cards preview as themselves, not as their
    // old-build fallback line.
    if (last.nikah == "invite") return "💍 Nikah invitation"
    if (last.nikah == "keepsake") return "💍 Nikah complete"
    return when (last.kind) {
        MsgKind.VOICE -> "Voice message"
        MsgKind.IMAGE -> "Photo"
        MsgKind.VIDEO -> "Video"
        MsgKind.AUDIO -> "Audio file"
        MsgKind.CALL -> callEventLabel(last, last.callMine)
        else -> last.text.ifBlank { "Message" }
    }
}

internal sealed interface NoteTarget {
    data object Me : NoteTarget
    data class Peer(val thread: ChatThread) : NoteTarget
}

@Composable
fun HomeScreen() {
    val ctx = LocalContext.current
    // QUICK EXIT (lock rule): Back at ChatRoot home re-locks instantly to the facade.
    BackHandler { ChatSession.quickExit(ctx) }
    val haze = LocalHazeState.current
    val dest = AppState.tikDestination
    val screen = AppState.screen
    val threads by AppState.threads.collectAsState()
    val blocked by AppState.blockedUids.collectAsState()
    var noteTarget by remember { mutableStateOf<NoteTarget?>(null) }
    // ---- ROUND 79 (WS-3): the note's local song, host-owned ----
    // The staged pick (copied into cache, not yet shared), the
    // explicit-remove flag, and the playback state for whichever
    // note sheet is open. The player is the chat voice-note player
    // (local files only); a partner's song is downloaded on first
    // play via FirebaseEngine.fetchNoteSong.
    var noteSongPick by remember { mutableStateOf<File?>(null) }
    var noteSongPickTitle by remember { mutableStateOf("") }
    var noteSongPickMime by remember { mutableStateOf("") }
    var noteSongPickDur by remember { mutableIntStateOf(0) }
    var noteSongRemoved by remember { mutableStateOf(false) }
    var noteSongPlaying by remember { mutableStateOf(false) }
    val noteSongPlayer = remember { VoicePlayer() }
    val noteSongScope = rememberCoroutineScope()
    LaunchedEffect(noteTarget) {
        if (noteTarget == null) {
            noteSongPlayer.stop()
            noteSongPlaying = false
            noteSongPick = null
            noteSongRemoved = false
        }
    }
    fun toggleNoteSong(ownerUid: String) {
        if (noteSongPlaying) {
            noteSongPlayer.stop()
            noteSongPlaying = false
            return
        }
        val staged = noteSongPick
        if (staged != null) {
            noteSongPlaying = true
            noteSongPlayer.toggle("note_song", staged) { noteSongPlaying = false }
            return
        }
        val eng = AppState.repo as? FirebaseEngine
        if (eng == null) {
            AppState.toast("Songs play in the real app")
            return
        }
        eng.fetchNoteSong(ownerUid) { f ->
            if (f != null && noteTarget != null) {
                noteSongPlaying = true
                noteSongPlayer.toggle("note_song", f) { noteSongPlaying = false }
            }
        }
    }
    val pickNoteSong = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        ChatSession.expectExternalActivity = false
        if (uri == null) return@rememberLauncherForActivityResult
        noteSongScope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching {
                    val f = File(ctx.cacheDir, "note_pick_${System.currentTimeMillis()}")
                    val ok = ctx.contentResolver.openInputStream(uri)?.use { input ->
                        f.outputStream().use { input.copyTo(it) }
                        true
                    } ?: false
                    if (!ok) return@runCatching null
                    val title = runCatching {
                        ctx.contentResolver.query(
                            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                            null, null, null,
                        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Song"
                    val mime = ctx.contentResolver.getType(uri) ?: "audio/mpeg"
                    val dur = runCatching {
                        val r = android.media.MediaMetadataRetriever()
                        r.setDataSource(f.absolutePath)
                        val ms = r.extractMetadata(
                            android.media.MediaMetadataRetriever.METADATA_KEY_DURATION,
                        )?.toLongOrNull() ?: 0L
                        r.release()
                        (ms / 1000).toInt()
                    }.getOrDefault(0)
                    Triple(f, title, mime) to dur
                }.getOrNull()
            }
            if (picked == null) {
                AppState.toast("Couldn't read that file")
                return@launch
            }
            val (meta, dur) = picked
            val (f, title, mime) = meta
            if (f.length() > 15L * 1024 * 1024) {
                AppState.toast("Song is too large — up to 15 MB")
                f.delete()
                return@launch
            }
            noteSongPlayer.stop()
            noteSongPlaying = false
            noteSongPick = f
            noteSongPickTitle = title
            noteSongPickMime = mime
            noteSongPickDur = dur
            noteSongRemoved = false
        }
    }
    // ROUND 52: the Archived list rides as an overlay of this shell
    // (the note sheet's pattern) — no new destination was added.
    var showArchived by remember { mutableStateOf(false) }
    // ROUND 95: Back closes the open surface first — the note sheet,
    // the Archived overlay, the Requests destination — instead of
    // falling through to the unconditional quickExit BackHandler
    // above and re-locking the whole app. Registered after it, so
    // these win while enabled; with none open, Back still quick-exits.
    BackHandler(enabled = noteTarget != null) { noteTarget = null }
    BackHandler(enabled = showArchived) { showArchived = false }
    BackHandler(enabled = dest == 7) { AppState.goTik(0) }

    // minimized live call -> CallPill (the file's model; replaces the
    // build-47 FloatingCallWindow, which TikuRoot no longer composes).
    val callState by CallController.state.collectAsState()
    val pip by CallController.pipMinimized.collectAsState()
    val connected = callState as? CallUiState.Connected
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(connected?.callId) {
        if (connected == null) return@LaunchedEffect
        while (true) { delay(500); nowMs = System.currentTimeMillis() }
    }
    val callPerson: Person?
    val callVideo: Boolean
    val callSecs: Int
    when (val s = callState) {
        is CallUiState.Connected -> {
            callPerson = s.person; callVideo = s.video
            callSecs = (((nowMs - s.atMs) / 1000).coerceAtLeast(0)).toInt()
        }
        is CallUiState.Outgoing -> { callPerson = s.person; callVideo = s.video; callSecs = 0 }
        else -> { callPerson = null; callVideo = false; callSecs = 0 }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Box(
            Modifier.fillMaxSize()
                .then(if (haze != null) Modifier.hazeSource(haze) else Modifier),
        ) {
            AnimatedContent(
                targetState = dest,
                transitionSpec = RdScreenSpec,
                label = "tik-screen",
            ) { s ->
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    when (s) {
                        0 -> MessagesScreen(
                            onNote = { noteTarget = it },
                            onRequests = { AppState.goTik(7) },
                            onArchived = { showArchived = true },
                        )
                        1 -> CallsScreen()
                        3 -> SettingsScreen()
                        7 -> RequestsScreen(onBack = { AppState.goTik(0) })
                        else -> MessagesScreen(
                            onNote = { noteTarget = it },
                            onRequests = { AppState.goTik(7) },
                            onArchived = { showArchived = true },
                        )
                    }
                }
            }
        }

        // NavPill (+ CallPill) — pane tabs only, never over chat/info/requests.
        // ROUND 96: also never over a Settings subpage (the shared
        // AI-chat transcript reader lives there — the pill covered
        // its last messages, owner screenshot) or the Archived
        // overlay, whose lists carry only 40 dp of bottom padding.
        AnimatedVisibility(
            visible = screen is Screen.Home && dest in 0..3 &&
                !AppState.homeSubpageOpen && !showArchived,
            enter = slideInVertically(tween(480, easing = RdEase)) { it } + fadeIn(),
            exit = slideOutVertically(tween(320, easing = RdEase)) { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AnimatedVisibility(
                    visible = pip && callPerson != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    val p = callPerson
                    if (p != null) {
                        CallPill(
                            haze, p, if (callVideo) "Video call" else "Voice call", callSecs,
                            onTap = { CallController.restoreCall() },
                            onEnd = { CallController.hangup() },
                        )
                    }
                }
                NavPill(
                    haze, dest,
                    hasUnread = threads.any {
                        it.unread > 0 && !it.isRequest && !it.hiddenForMe && !it.muted &&
                            it.person.uid !in blocked
                    },
                ) { AppState.goTik(it) }
            }
        }

        // Note sheet overlay (the file's bottom glass sheet over a backdrop).
        AnimatedVisibility(
            visible = noteTarget != null,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            val nt = noteTarget
            Box(
                Modifier.fillMaxSize().rdBackdrop(haze)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { noteTarget = null },
                contentAlignment = Alignment.BottomCenter,
            ) {
                if (nt != null) Box(
                    Modifier.imePadding().animateEnterExit(
                        enter = slideInVertically(spring(0.85f, 360f)) { it } + fadeIn(),
                        exit = slideOutVertically(tween(220, easing = RdEase)) { it } + fadeOut(),
                    ),
                ) {
                    val notes by AppState.notes.collectAsState()
                    when (nt) {
                        is NoteTarget.Me -> NoteSheet(
                            haze, mine = true, headerName = "", note = notes[myUidKey()]?.text ?: "",
                            hearted = false, headerAvatar = {},
                            onShare = { t ->
                                if (t.isBlank()) AppState.toast("Write something first")
                                else { AppState.repo.setMyNote(t); AppState.toast("Whisper shared") }
                                noteTarget = null
                            },
                            onDelete = { AppState.repo.deleteMyNote(); AppState.toast("Whisper deleted"); noteTarget = null },
                            onHeart = {},
                            onReply = {},
                            // ROUND 68 (WS8): mentions ride the note;
                            // candidates are thread partners (the only
                            // people who can see a note). The repo interface
                            // is unchanged, so the full write goes to the
                            // real engine directly; preview falls back to
                            // the plain setMyNote above.
                            // ROUND 75 (WS4): Notes music is removed from
                            // the UI, but a song stored by an older build
                            // is user data — the share write passes the
                            // CURRENTLY STORED song through untouched, so
                            // re-sharing a note never deletes it (the new
                            // UI simply never offers, changes or plays it).
                            mentions = notes[myUidKey()]?.mentions ?: emptyList(),
                            mentionCandidates = threads.map { it.person },
                            onShareFull = { t, mentioned ->
                                if (t.isBlank()) AppState.toast("Write something first")
                                else {
                                    // ROUND 79 (WS-3): the song leg of
                                    // the share — a fresh pick uploads
                                    // and attaches; an explicit Remove
                                    // clears the field AND the chunks;
                                    // otherwise the stored song passes
                                    // through untouched (the round-75
                                    // pass-through law, now for both
                                    // song kinds).
                                    val eng = AppState.repo as? FirebaseEngine
                                    val stored = notes[myUidKey()]
                                    val pick = noteSongPick
                                    when {
                                        eng == null -> AppState.repo.setMyNote(t)
                                        pick != null -> eng.shareNoteWithSong(
                                            t, mentioned, stored?.music,
                                            pick, noteSongPickTitle, noteSongPickMime, noteSongPickDur,
                                        )
                                        noteSongRemoved -> {
                                            eng.setMyNoteFull(t, mentioned, stored?.music, null)
                                            eng.removeMyNoteSongAsset()
                                        }
                                        else -> eng.setMyNoteFull(
                                            t, mentioned, stored?.music, stored?.song,
                                        )
                                    }
                                    AppState.toast("Whisper shared")
                                }
                                noteTarget = null
                            },
                            // ROUND 79 (WS-3): the local-song surface.
                            song = if (noteSongRemoved) null else notes[myUidKey()]?.song,
                            songPickLabel = noteSongPick?.let {
                                if (noteSongPickDur > 0) {
                                    "$noteSongPickTitle · ${noteSongPickDur / 60}:${(noteSongPickDur % 60).toString().padStart(2, '0')}"
                                } else noteSongPickTitle
                            },
                            onPickSong = {
                                ChatSession.expectExternalActivity = true
                                pickNoteSong.launch("audio/*")
                            },
                            onRemoveSong = {
                                noteSongPlayer.stop()
                                noteSongPlaying = false
                                if (noteSongPick != null) noteSongPick = null
                                else noteSongRemoved = true
                            },
                            songPlaying = noteSongPlaying,
                            onSongToggle = { toggleNoteSong(myUidKey()) },
                        )
                        is NoteTarget.Peer -> {
                            val person = nt.thread.person
                            val note = notes[person.uid]
                            NoteSheet(
                                haze, mine = false, headerName = nt.thread.displayName,
                                note = note?.text ?: "",
                                hearted = myUidKey() in (note?.hearts ?: emptySet()),
                                headerAvatar = { Av(person, 40) },
                                onShare = {},
                                onDelete = {},
                                onHeart = { AppState.repo.toggleNoteHeart(person.uid) },
                                onReply = { t ->
                                    if (t.isNotBlank()) {
                                        if (person.uid in blocked) {
                                            AppState.toast("Unblock to message")
                                        } else {
                                            AppState.repo.sendNoteReply(nt.thread.id, t.trim(), note?.text ?: "")
                                            AppState.toast("Reply sent")
                                        }
                                    }
                                    noteTarget = null
                                },
                                // ROUND 68 (WS8): render the note's
                                // mentions highlighted. ROUND 75 (WS4):
                                // a stored YouTube song is no longer
                                // rendered or played. ROUND 79 (WS-3):
                                // the LOCAL song below IS rendered and
                                // played — a different feature.
                                mentions = note?.mentions ?: emptyList(),
                                song = note?.song,
                                songPlaying = noteSongPlaying,
                                onSongToggle = { toggleNoteSong(person.uid) },
                            )
                        }
                    }
                }
            }
        }

        // ROUND 52: the Archived list overlay (long-press ▸ Archive
        // sends chats here; a new incoming message un-archives them
        // back to Messages on its own — see the engine derivations).
        AnimatedVisibility(
            visible = showArchived,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            ArchivedScreen(onBack = { showArchived = false })
        }
    }
}

/** ROUND 52 — the Archived list: the Messages rows, reused whole
 *  (same ThreadRow — its long-press sheet offers Unarchive there),
 *  over the shell's black. Only my archived, non-request, non-hidden
 *  chats live here. */
@Composable
private fun ArchivedScreen(onBack: () -> Unit) {
    val threads by AppState.threads.collectAsState()
    val blocked by AppState.blockedUids.collectAsState()
    val archived = threads.filter {
        it.archivedForMe && !it.isRequest && !it.hiddenForMe && it.person.uid !in blocked
    }.sortedByDescending { it.pinned }
    // ROUND 96: same 15 s presence re-evaluation as Messages.
    var presenceNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) { delay(15_000); presenceNow = System.currentTimeMillis() }
    }
    LazyColumn(
        Modifier.fillMaxSize().background(Color.Black),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 40.dp),
    ) {
        item {
            BackBtn(onBack); Spacer(Modifier.height(14.dp)); Title("Archived")
            Spacer(Modifier.height(18.dp))
        }
        if (archived.isEmpty()) {
            item { Text("No archived chats", color = Sub, fontSize = 14.sp, fontFamily = PoppinsFamily) }
        }
        itemsIndexed(archived, key = { _, th -> th.id }) { idx, th ->
            ThreadRow(th, idx, Modifier.animateItem(), nowMs = presenceNow)
        }
    }
}

// ================= Messages =================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessagesScreen(
    onNote: (NoteTarget) -> Unit,
    onRequests: () -> Unit,
    onArchived: () -> Unit = {},
) {
    val threads by AppState.threads.collectAsState()
    val notes by AppState.notes.collectAsState()
    val blocked by AppState.blockedUids.collectAsState()
    // ROUND 52: archived chats leave this list (they live one tap
    // away in Archived); pinned chats sort above the rest — the
    // stable sort keeps the engine's recency order inside each half.
    val visible = threads.filter {
        !it.isRequest && !it.hiddenForMe && !it.archivedForMe && it.person.uid !in blocked
    }.sortedByDescending { it.pinned }
    val archivedCount = threads.count {
        it.archivedForMe && !it.isRequest && !it.hiddenForMe && it.person.uid !in blocked
    }
    val reqCount = threads.count { it.isRequest && !it.hiddenForMe && it.person.uid !in blocked }
    val now = System.currentTimeMillis()
    val notedThreads = visible.filter { th ->
        val n = notes[th.person.uid]
        n != null && n.text.isNotEmpty() && now - n.atMs < 24L * 3600 * 1000
    }
    // ROUND 52 (item 6): pull-to-refresh — a genuine engine re-sync
    // (FirebaseEngine.refreshThreads re-attaches the listeners and
    // re-reads profiles); the indicator clears when the fresh
    // snapshot has actually been applied, with a 4 s safety so a dead
    // network can never pin it forever. The LazyColumn keeps its own
    // state — scroll position and the Requests header are untouched.
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) { delay(4000); refreshing = false }
    }
    // ROUND 96 (owner order): the green online dot on list avatars
    // re-evaluates on the chat header's 15 s tick, so a peer whose
    // heartbeat goes stale flips offline while the list stays open
    // (live online=false already arrives via the threads flow).
    var presenceNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) { delay(15_000); presenceNow = System.currentTimeMillis() }
    }
    // ROUND 54 (Part B): warm the companion's local store so its row
    // subtitle shows the last exchange, not the first-run label.
    LaunchedEffect(Unit) { TikaBotStore.ensureLoaded() }
    Column(Modifier.fillMaxSize()) {
        // ROUND 76 (WS4, owner order): when an update is available,
        // its banner pins to the very top of Messages (UpdateBanner —
        // it renders nothing at all when no update is pending).
        UpdateBanner()
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                refreshing = true
                AppState.repo.refreshThreads { refreshing = false }
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
        LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 210.dp),
    ) {
        item {
            // ROUND 56: a pending AI-chat sharing request addressed
            // to me — a persistent banner above everything else in
            // the list until I decide, plus the consent dialog (the
            // host renders nothing while no request is pending).
            AiShareConsentHost()
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Title("Messages") }
                // the single sanctioned addition to the file's layout: the
                // REAL compose entry (NewChatSheet) as one circular button.
                Box(
                    Modifier.size(46.dp).clip(CircleShape).background(CardC)
                        .border(1.dp, Color.White.copy(0.1f), CircleShape)
                        .press { NewChatSheet.open() },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Edit, null, tint = Color.White, modifier = Modifier.size(21.dp)) }
            }
        }
        item {
            LazyRow(
                Modifier.padding(top = 18.dp, bottom = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item {
                    val myNote = notes[myUidKey()]
                    NoteItem(
                        "Your whisper", myNote?.text ?: "Share a thought", myNote == null,
                        heart = false, idx = 0,
                        onClick = { onNote(NoteTarget.Me) },
                        avatar = { AvMe(58) },
                        song = myNote?.song != null,
                    )
                }
                itemsIndexed(notedThreads) { idx, th ->
                    val n = notes[th.person.uid]
                    NoteItem(
                        th.displayName, n?.text ?: "", placeholder = false,
                        heart = myUidKey() in (n?.hearts ?: emptySet()), idx = idx + 1,
                        onClick = { onNote(NoteTarget.Peer(th)) },
                        avatar = { Av(th.person, 58) },
                        song = n?.song != null,
                    )
                }
            }
        }
        item {
            // ROUND 54 (Part B): the Tika AI companion — a FIXED row
            // pinned at the top of the list, directly under the notes
            // row and above the first real chat. It is NOT a thread:
            // no Firestore doc, no long-press menu, no unread machinery
            // — a plain CardRow like the other fixed entries. Subtitle:
            // "AI companion" until the first exchange, then the last
            // companion message (TikaBotStore.preview).
            val tikaPreview by TikaBotStore.preview.collectAsState()
            val tikaNick by TikaBotStore.nickname.collectAsState()
            CardRow({ AppState.go(Screen.TikaBot) }, idx = 2) {
                // ROUND 68 — the chosen ghost-blob avatar (assets,
                // TikaAvatar); it replaces the old mascot drawable
                // on this card completely.
                TikaAvatar(Modifier.size(50.dp).clip(CircleShape))
                TwoLine(
                    tikaNick ?: "Tika", tikaPreview,
                    Modifier.weight(1f).padding(start = 14.dp),
                )
                Icon(Icons.Filled.KeyboardArrowRight, null, tint = Sub, modifier = Modifier.size(22.dp))
            }
        }
        item {
            // ROUND 14 (owner order, 2026-11-03): the couple-memories web
            // app, integrated as a Tik surface (Moments.kt) — a fixed
            // feature entry (not data-gated) directly under the notes
            // row, in the file's CardRow language.
            CardRow({ AppState.go(Screen.Moments) }, idx = 3) {
                Box(
                    Modifier.size(50.dp).clip(CircleShape).background(Rose.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) { TikIcon("heartFill", Modifier.size(24.dp), tint = Rose) }
                TwoLine(
                    "Memories", "Your private place, together",
                    Modifier.weight(1f).padding(start = 14.dp),
                )
                Icon(Icons.Filled.KeyboardArrowRight, null, tint = Sub, modifier = Modifier.size(22.dp))
            }
        }
        if (archivedCount > 0) {
            item {
                // ROUND 52: the Archived entry — same CardRow language
                // as Memories, shown only while something is archived.
                CardRow(onArchived, idx = 4) {
                    Box(
                        Modifier.size(50.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.08f)),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.Archive, null, tint = Color.White, modifier = Modifier.size(22.dp)) }
                    TwoLine(
                        "Archived",
                        if (archivedCount == 1) "1 chat" else "$archivedCount chats",
                        Modifier.weight(1f).padding(start = 14.dp),
                    )
                    Icon(Icons.Filled.KeyboardArrowRight, null, tint = Sub, modifier = Modifier.size(22.dp))
                }
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Messages", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), fontFamily = InterTight)
                Text(
                    if (reqCount > 0) "Requests · $reqCount" else "Requests",
                    color = Rose, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.press(onRequests).padding(6.dp), fontFamily = PoppinsFamily,)
            }
        }
        if (visible.isEmpty() && !Config.PREVIEW_UI_ONLY) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(top = 42.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Start a chat", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, fontFamily = InterTight)
                    Text("Search a username to start a chat", color = Sub, fontSize = 14.sp, fontFamily = PoppinsFamily)
                }
            }
        }
        itemsIndexed(visible, key = { _, th -> th.id }) { idx, th ->
            ThreadRow(th, idx, Modifier.animateItem(), nowMs = presenceNow)
        }
        }
        }
    }
}

/** ROUND 52 — "Mark as unread" view state. Purely local and
 *  per-device (the ThreadMuteStore pattern): the engine's unread
 *  count is read-watermark truth and must not be forged, so a manual
 *  mark lives here instead — the row shows its unread dot until the
 *  chat is opened, then the mark clears. Persisted in
 *  SharedPreferences; every access is guarded because
 *  AppState.appCtx is a lateinit that is unset in the screenshot
 *  harness. */
object MarkedUnreadStore {
    private val _marked = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    val marked: kotlinx.coroutines.flow.StateFlow<Set<String>> = _marked

    @Volatile
    private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            val prefs = AppState.appCtx.getSharedPreferences("tiku_marked_unread", android.content.Context.MODE_PRIVATE)
            _marked.value = prefs.getStringSet("ids", emptySet())?.toSet() ?: emptySet()
        }
    }

    fun isMarked(threadId: String): Boolean {
        ensureLoaded()
        return threadId in _marked.value
    }

    fun setMarked(threadId: String, on: Boolean) {
        ensureLoaded()
        _marked.value = if (on) _marked.value + threadId else _marked.value - threadId
        runCatching {
            AppState.appCtx.getSharedPreferences("tiku_marked_unread", android.content.Context.MODE_PRIVATE)
                .edit().putStringSet("ids", _marked.value).apply()
        }
    }
}

/** One Messages row (the file's CardRow shape) with the real thread data;
 *  long-press opens the thread actions sheet (Open / Clear / Delete). */
@Composable
private fun ThreadRow(
    th: ChatThread,
    idx: Int,
    modifier: Modifier = Modifier,
    nowMs: Long = System.currentTimeMillis(),
) {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) 0.95f else 1f, spring(0.6f, 500f), label = "press")
    val markedSet by MarkedUnreadStore.marked.collectAsState()
    val markedUnread = th.id in markedSet
    Row(
        modifier.fillMaxWidth().padding(bottom = 10.dp).rise(idx + 3)
            .clip(RoundedCornerShape(24.dp)).background(CardC).scale(s)
            .combinedClickable(
                interactionSource = src, indication = null,
                onClick = {
                    // ROUND 52: opening clears a manual unread mark.
                    if (markedUnread) MarkedUnreadStore.setMarked(th.id, false)
                    AppState.repo.openThread(th.id)
                    AppState.go(Screen.Chat(th.id))
                },
                onLongClick = { ThreadActionsSheet.open(th) },
            )
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // ROUND 79 (WS-7): one unread predicate for the whole row —
        // a real unread count or a manual mark-as-unread, and never
        // on a muted thread (muted rows stay silent, as always).
        val unreadActive = (th.unread > 0 || markedUnread) && !th.muted
        // ROUND 96 (owner order): green online dot on the profile
        // icon — the EXACT chat-header signal (PresencePolicy:
        // online flag + hbAt staleness, R95 timing), so the list
        // and the header can never disagree. Offline = no dot.
        val personOnline = PresencePolicy.isOnline(
            th.person.online,
            PresencePolicy.freshnessMs(th.person),
            nowMs,
        )
        Box {
            Av(th.person, 50)
            if (personOnline) {
                Box(
                    Modifier.align(Alignment.BottomEnd)
                        .testTag("online_dot_${th.person.uid}")
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(NkGreen)
                        .border(2.5.dp, CardC, CircleShape),
                )
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            // ROUND 79 (WS-7): the standard unread treatment — an
            // unread thread's name goes BOLD (read threads keep the
            // SemiBold they have always had).
            Text(th.displayName, color = Color.White, fontSize = 16.sp,
                fontWeight = if (unreadActive) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = InterTight)
            // ROUND 52 (item 9) made 4+ unread previews bold/bright;
            // ROUND 79 (WS-7) GENERALISES that emphasis to EVERY
            // unread thread (any count, or a manual mark): Bold,
            // full-strength ink, at the row's normal 14 sp. Read
            // threads keep the exact muted regular preview.
            Text(
                threadPreview(th), fontFamily = rememberChatFontFamily(),
                color = if (unreadActive) Color.White else Sub,
                fontSize = 14.sp,
                fontWeight = if (unreadActive) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (th.pinned) {
                    Icon(Icons.Filled.PushPin, null, tint = Sub, modifier = Modifier.padding(end = 4.dp).size(11.dp))
                }
                Text(th.time, color = Sub, fontSize = 12.sp, fontFamily = PoppinsFamily)
            }
            // ROUND 79 (WS-7): the unread COUNT BADGE — a brand-rose
            // pill with the count — replaces the barely-visible 9 dp
            // dot as the primary unread signal. A manual mark-as-
            // unread carries no count, so it keeps the plain dot.
            if (unreadActive) {
                if (th.unread > 0) {
                    Box(
                        Modifier.padding(top = 6.dp).height(18.dp)
                            .defaultMinSize(minWidth = 18.dp)
                            .clip(CircleShape).background(Rose)
                            .padding(horizontal = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (th.unread > 99) "99+" else th.unread.toString(),
                            color = Color.White, fontSize = 11.sp,
                            fontWeight = FontWeight.Bold, fontFamily = PoppinsFamily,
                        )
                    }
                } else {
                    Box(Modifier.padding(top = 8.dp).size(9.dp).clip(CircleShape).background(Rose))
                }
            }
        }
    }
}

/** Long-press thread actions (re-skinned sheet).
 *  ROUND 52 (item 7): the full Instagram-style set, every row wired
 *  end-to-end — Pin (chat doc pinnedFor), Mute notifications (chat
 *  doc mutedFor → the alert pipeline skips the chat), Mute calls
 *  (chat doc mutedCallsFor → no ring/popup; the call still lands as
 *  a missed call), Mark as unread (local view state), Archive (chat
 *  doc archivedFor → the Archived list; a new incoming message
 *  un-archives), Clear chat and Delete chat — both of which are, as
 *  they have always been, MY-view-only operations (item 1: the
 *  engine's clearedBefore / hiddenFor writes; no message doc is
 *  ever touched). Toggle labels read the thread snapshot taken at
 *  open time; the sheet re-opens fresh on every long-press. */
object ThreadActionsSheet {
    fun open(th: ChatThread) {
        val marked = MarkedUnreadStore.isMarked(th.id)
        AppState.sheet {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Av(th.person, 44)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(th.displayName, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, fontFamily = InterTight)
                    Text("@" + th.person.username, color = Sub, fontSize = 12.sp, fontFamily = PoppinsFamily)
                }
            }
            MenuItem("Open", onClick = {
                AppState.closeSheet()
                if (marked) MarkedUnreadStore.setMarked(th.id, false)
                AppState.repo.openThread(th.id)
                AppState.go(Screen.Chat(th.id))
            }) {}
            Divider1()
            MenuItem(if (th.pinned) "Unpin chat" else "Pin chat", onClick = {
                AppState.repo.setPinned(th.id, !th.pinned)
                AppState.closeSheet()
                AppState.toast(if (th.pinned) "Chat unpinned" else "Chat pinned")
            }) {}
            Divider1()
            MenuItem(if (th.muted) "Unmute notifications" else "Mute notifications", onClick = {
                AppState.repo.setThreadMuted(th.id, !th.muted)
                AppState.closeSheet()
                AppState.toast(if (th.muted) "Notifications unmuted" else "Notifications muted")
            }) {}
            Divider1()
            MenuItem(if (th.callsMuted) "Unmute calls" else "Mute calls", onClick = {
                AppState.repo.setThreadCallsMuted(th.id, !th.callsMuted)
                AppState.closeSheet()
                AppState.toast(if (th.callsMuted) "Calls unmuted" else "Calls muted")
            }) {}
            if (th.unread == 0 && !marked) {
                Divider1()
                MenuItem("Mark as unread", onClick = {
                    MarkedUnreadStore.setMarked(th.id, true)
                    AppState.closeSheet()
                    AppState.toast("Marked as unread")
                }) {}
            }
            Divider1()
            MenuItem(if (th.archivedForMe) "Unarchive" else "Archive", onClick = {
                AppState.repo.setThreadArchived(th.id, !th.archivedForMe)
                AppState.closeSheet()
                AppState.toast(if (th.archivedForMe) "Chat unarchived" else "Chat archived")
            }) {}
            Divider1()
            MenuItem("Clear chat", onClick = {
                AppState.repo.clearChat(th.id)
                AppState.closeSheet()
                AppState.toast("Chat cleared")
            }) {}
            Divider1()
            MenuItem("Delete chat", danger = true, onClick = {
                AppState.repo.hideThread(th.id)
                AppState.closeSheet()
                AppState.toast("Chat deleted")
            }) {}
        }
    }
}

// ================= Requests =================
@Composable
fun RequestsScreen(onBack: () -> Unit) {
    val threads by AppState.threads.collectAsState()
    val blocked by AppState.blockedUids.collectAsState()
    val reqs = threads.filter { it.isRequest && !it.hiddenForMe && it.person.uid !in blocked }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 40.dp),
    ) {
        item {
            BackBtn(onBack); Spacer(Modifier.height(14.dp)); Title("Requests")
            Text(
                "People you don’t follow can’t message you until you accept.",
                color = Sub, fontSize = 14.sp,
                modifier = Modifier.padding(top = 14.dp, bottom = 18.dp), fontFamily = PoppinsFamily,)
        }
        if (reqs.isEmpty()) item { Text("No message requests", color = Sub, fontSize = 14.sp, fontFamily = PoppinsFamily) }
        itemsIndexed(reqs, key = { _, r -> r.id }) { idx, th ->
            var out by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            fun go(f: () -> Unit) { out = true; scope.launch { delay(340); f() } }
            AnimatedVisibility(
                visible = !out,
                exit = fadeOut(tween(260)) +
                    androidx.compose.animation.slideOutHorizontally(tween(320, easing = RdEase)) { it / 2 } +
                    shrinkVertically(tween(320, easing = RdEase)),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 12.dp).rise(idx)
                        .clip(RoundedCornerShape(24.dp)).background(CardC).padding(14.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Av(th.person, 56)
                        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                            Text(th.displayName, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = InterTight)
                            Text(threadPreview(th), fontFamily = rememberChatFontFamily(), color = Sub, fontSize = 15.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(th.time, color = Sub, fontSize = 13.sp, fontFamily = PoppinsFamily)
                    }
                    Row(
                        Modifier.padding(top = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Pill("Delete", Modifier.weight(1f), false) { go { AppState.repo.hideThread(th.id) } }
                        Pill("Block", Modifier.weight(1f), false) { go { AppState.repo.blockUser(th.person.uid) } }
                        Pill("Accept", Modifier.weight(1f), true) { go { AppState.repo.acceptThread(th.id) } }
                    }
                }
            }
        }
    }
}

// ================= Calls =================
@Composable
fun CallsScreen() {
    val threads by AppState.threads.collectAsState()
    val blocked by AppState.blockedUids.collectAsState()
    val events = remember(threads) {
        threads.filter { !it.hiddenForMe && it.person.uid !in blocked }
            // ROUND 19: an undecryptable call stub carries no call
            // payload (caller/outcome never decrypted) — it must not
            // surface in the Calls tab as an empty/unknown event.
            .flatMap { th -> th.messages.filter { it.kind == MsgKind.CALL && !it.undecryptable }.map { th to it } }
            .sortedByDescending { it.second.tsMs }
    }
    val startCall = rememberCallStarter()
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 210.dp),
    ) {
        item { Title("Call"); Section("Recent") }
        if (events.isEmpty()) {
            item {
                Text(
                    "No calls yet — when you make, miss or decline a call, a note of it appears here.",
                    color = Sub, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp), fontFamily = PoppinsFamily,)
            }
        }
        itemsIndexed(events, key = { _, (th, m) -> th.id + "_" + m.id }) { idx, (th, m) ->
            val missed = m.callOutcome == "noanswer" && !m.callMine
            val kind = if (m.callVideo) "Video" else "Voice"
            val meta = buildString {
                append(kind); append(" · ")
                append(
                    when (m.callOutcome) {
                        "noanswer" -> if (m.callMine) "No answer" else "Missed"
                        "declined" -> "Declined"
                        else -> "Ended"
                    },
                )
                if (m.callOutcome == "ended" && m.callDurationSec > 0) {
                    append(" · ${m.callDurationSec / 60}:${(m.callDurationSec % 60).toString().padStart(2, '0')}")
                }
                append(" · ${m.time}")
            }
            CardRow({ startCall(th.id, m.callVideo) }, idx = idx) {
                Av(th.person, 50)
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text(th.displayName, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = InterTight)
                    Text(meta, color = if (missed) Danger else Sub, fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = PoppinsFamily)
                }
                Box(
                    Modifier.size(42.dp).clip(CircleShape).background(Color.White.copy(0.1f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (m.callVideo) Icons.Filled.Videocam else Icons.Filled.Call,
                        null, tint = Color.White, modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

// ================= Settings =================
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by SettingsStore.state.collectAsState()
    val blockedUids by AppState.blockedUids.collectAsState()
    val blockedPeople by AppState.blockedPeople.collectAsState()
    var page by remember { mutableStateOf("") }
    // REAL measured Coil disk-cache size for the Clear cache row.
    var cacheBytes by remember { mutableStateOf(-1L) }
    LaunchedEffect(Unit) {
        cacheBytes = withContext(Dispatchers.IO) {
            runCatching { coil.Coil.imageLoader(ctx.applicationContext).diskCache?.size ?: 0L }
                .getOrDefault(0L)
        }
    }
    val cacheLabel = when {
        cacheBytes < 0 -> "…"
        cacheBytes >= 1_000_000 -> "Frees up %.1f MB".format(cacheBytes / 1_000_000.0)
        cacheBytes >= 1_000 -> "Frees up %.0f KB".format(cacheBytes / 1_000.0)
        else -> "Empty"
    }
    BackHandler(enabled = page.isNotEmpty()) { page = "" }
    // ROUND 96: while any Settings subpage is open, tell the shell
    // to hide the floating NavPill (see AppState.homeSubpageOpen) —
    // it covered the shared AI-chat transcript's last messages.
    // Cleared on dispose so leaving the Settings pane (or locking)
    // can never strand the pill hidden on the main panes.
    SideEffect { AppState.homeSubpageOpen = page.isNotEmpty() }
    DisposableEffect(Unit) {
        onDispose { AppState.homeSubpageOpen = false }
    }
    AnimatedContent(
        targetState = page, transitionSpec = RdSubSpec, label = "settings-page",
    ) { pv ->
        when (pv) {
            "edit" -> EditProfilePage { page = "" }
            "blocked" -> SubPage("Blocked accounts", { page = "" }) {
                if (blockedPeople.isEmpty()) {
                    item { Text("No blocked accounts", color = Sub, fontSize = 14.sp, fontFamily = PoppinsFamily) }
                }
                items(blockedPeople) { p ->
                    CardRow({
                        AppState.repo.unblockUser(p.uid)
                        AppState.toast("Unblocked @${p.username}")
                    }) {
                        Av(p, 48)
                        TwoLine(p.name, "@${p.username}", Modifier.weight(1f).padding(start = 14.dp))
                        Text("Unblock", color = Rose, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 8.dp), fontFamily = PoppinsFamily)
                    }
                }
            }
            // ROUND 30: the owner-only deleted-messages log page. The row
            // that leads here exists only in the Owner section; the page
            // itself also re-checks isOwner before listing anything.
            "deleted" -> DeletedMessagesPage { page = "" }
            // ROUND 33: the owner-only hide-recovery page — same deal:
            // the row exists only in the Owner section and the page
            // re-checks isOwner before listing anything.
            "hidden" -> HiddenMessagesPage { page = "" }
            // ROUND 56: the owner-only AI-chats page (consent-based
            // Tika sharing) — same deal: Owner-section row only, and
            // the page re-checks isOwner before listing anyone.
            "aichats" -> AiChatsPage { page = "" }
            "devices" -> SubPage("Linked devices", { page = "" }) {
                item {
                    CardRow({}) {
                        TwoLine("This phone", "Active now", Modifier.weight(1f))
                    }
                }
            }
            else -> SettingsMain(
                settings = settings, cacheLabel = cacheLabel,
                blockedCount = blockedUids.size,
                onEdit = { page = "edit" },
                onBlocked = { page = "blocked" },
                onDevices = { page = "devices" },
                onChangePassword = { ChangePasswordSheet.open(ctx, scope) },
                onRecoveryKey = { RecoveryKeySheet.open(ctx, scope) },
                onClearCache = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val loader = coil.Coil.imageLoader(ctx.applicationContext)
                                loader.memoryCache?.clear()
                                loader.diskCache?.clear()
                                android.webkit.WebStorage.getInstance().deleteAllData()
                            }
                        }
                        cacheBytes = 0L
                        AppState.toast("Cache cleared")
                    }
                },
                onLogout = {
                    // ROUND 95: signOut (engine-side) never cleared the
                    // session flag — drop it here so no live "unlocked"
                    // survives into the signed-out Welcome.
                    ChatSession.unlocked = false
                    // ROUND 58: signOut itself retires the FCM token
                    // (FcmTokenSync.clearOnSignOut, inside the engine) —
                    // the Round-15 notify-service stop that used to sit
                    // here died with that service.
                    if (Config.PREVIEW_UI_ONLY) AppState.go(Screen.Welcome)
                    else FirebaseEngine.signOut(ctx)
                },
                onDeleted = { page = "deleted" },
                onHidden = { page = "hidden" },
                onAiChats = { page = "aichats" },
            )
        }
    }
}

@Composable
private fun SettingsMain(
    settings: TikuUiSettings,
    cacheLabel: String,
    blockedCount: Int,
    onEdit: () -> Unit,
    onBlocked: () -> Unit,
    onDevices: () -> Unit,
    onChangePassword: () -> Unit,
    /** ROUND 51: recovery-key create/rotate (RecoveryKeySheet). */
    onRecoveryKey: () -> Unit,
    onClearCache: () -> Unit,
    onLogout: () -> Unit,
    /** ROUND 30: owner-only "Deleted messages" log navigation. */
    onDeleted: () -> Unit,
    /** ROUND 33: owner-only "Hidden by me" recovery navigation. */
    onHidden: () -> Unit,
    /** ROUND 56: owner-only "AI chats" (consent sharing) navigation. */
    onAiChats: () -> Unit = {},
) {
    val ctx = LocalContext.current
    // Launched from the Notifications row's enable path (ROUND 18: that
    // row is for every user now — same pattern as the Owner section's
    // toggle, which keeps its own launcher).
    // ROUND 61: the Notifications row's status subtitle — derived
    // from the POST_NOTIFICATIONS permission + whether this phone's
    // fcmToken is verified on the user's own doc (FcmTokenSync).
    var pushPermGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        pushPermGranted = granted
        if (granted) FcmTokenSync.register(ctx)
    }
    LaunchedEffect(Unit) {
        // Re-read the permission on entry too (it can be changed in
        // system settings while the app is away).
        pushPermGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        FcmTokenSync.refreshTokenPresence()
    }
    val pushStatusSub = when {
        // ROUND 63: the switch is real again — OFF says so plainly.
        !OwnerPrefs.notifyOn -> "Off"
        !pushPermGranted -> "Permission needed — tap"
        FcmTokenSync.tokenPresent == true -> "Push ready"
        else -> "Setting up…"
    }
    val myName = FirebaseEngine.myPerson.name.takeIf { it.isNotBlank() && it != "You" }
        ?: AppState.myUsername.ifEmpty { "You" }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 210.dp),
    ) {
        item { Title("Settings") }
        // ROUND 95 (owner order): "AI chats" was buried in the Owner
        // section at the bottom — he couldn't find the button. For
        // the owner it now sits at the very TOP of Settings, first
        // row under the title. Non-owners never see it; the consent
        // flow behind it is unchanged.
        if (OwnerState.isOwner) {
            item {
                NavRow(
                    "AI chats",
                    "Request access to a user's AI chat — you see it only if they approve",
                ) { onAiChats() }
            }
        }
        item {
            // ROUND 18 (owner order): in-app updates — an "App update" row
            // for EVERY user. The sub shows this install's CI build
            // number (stamped into assets at build time); 0 = a
            // pre-system install, which shows the check prompt instead.
            // Tap = a manual check that ignores the 6h throttle.
            // ROUND 75 (WS7): a newer build now DOWNLOADS INSIDE the app
            // (progress / error / install-permission UI renders under
            // this row via UpdateDownloadUi) and hands the APK to the
            // system installer — the browser is never opened.
            // ROUND 76 (WS4, owner order): the row is PINNED HERE — the
            // first row under the Settings title, permanently. It used
            // to sit buried in Additional settings; never again.
            val installed = remember { UpdateCheck.installedBuild(ctx) }
            Column {
                NavRow(
                    "App update",
                    if (installed > 0) "Version $installed" else "Check for the latest version",
                ) {
                    UpdateCheck.checkNow(ctx) { result ->
                        when (result) {
                            is UpdateCheck.ManualResult.Newer ->
                                UpdateDownloader.start(ctx, result.info.apk)
                            UpdateCheck.ManualResult.UpToDate ->
                                AppState.toast("You're on the latest version")
                            UpdateCheck.ManualResult.Failed ->
                                AppState.toast("Couldn't check — check your connection")
                        }
                    }
                }
                // Live download progress / error+Retry /
                // install-permission explanation for the row above;
                // renders nothing while idle.
                UpdateDownloadUi()
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().padding(top = 18.dp).clip(RoundedCornerShape(24.dp))
                    .background(CardC).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AvMe(58)
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text(myName, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = InterTight)
                    Text(
                        "@${AppState.myUsername.ifEmpty { "you" }} · Encrypted",
                        color = Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = PoppinsFamily,)
                }
                Box(
                    Modifier.clip(CircleShape)
                        .background(Brush.horizontalGradient(listOf(Rose, Color(0xFFFF7AA2))))
                        .press(onEdit).padding(horizontal = 16.dp, vertical = 10.dp),
                ) { Text("Edit profile", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = PoppinsFamily) }
            }
        }
        item { Section("Appearance") }
        item {
            CardRow({
                AppState.toast(
                    if (!settings.darkMode) "Light mode coming soon" else "Dark mode is Tiku's only look",
                )
            }, idx = 1) {
                listOf(false to "Light", true to "Dark").forEach { (dark, label) ->
                    val on = settings.darkMode == dark
                    Box(
                        Modifier.weight(1f).height(42.dp).clip(CircleShape)
                            .background(if (on) Color.White else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) { Text(label, color = if (on) Color.Black else Sub, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = PoppinsFamily) }
                }
            }
        }
        item {
            CardRow({}, idx = 2) {
                Column(Modifier.weight(1f)) {
                    TwoLine("Text size", "Adjust chat text size", Modifier.fillMaxWidth())
                    Slider(
                        value = settings.textSizeSp, onValueChange = { SettingsStore.setTextSize(it) },
                        valueRange = 12f..20f,
                        colors = SliderDefaults.colors(
                            thumbColor = Rose, activeTrackColor = Rose, inactiveTrackColor = Color.White.copy(0.15f),
                        ),
                    )
                }
            }
        }
        item { Section("Privacy") }
        item {
            // ROUND 15: this row reads/writes OwnerPrefs — the SINGLE
            // source of truth the password gate itself reads (OwnerGate).
            // It previously wrote only SettingsStore's "al" key, which the
            // gate never consults, so flipping this switch changed
            // nothing at the gate. "al" is still mirrored so the settings
            // state flow can't drift.
            // ROUND 18 (owner order): the row is functional for EVERY
            // signed-in user, not just the owner — OwnerPrefs is a
            // device-local prefs store despite the name, the defaults are
            // unchanged (lock ON), and the gate honours it per device.
            // (Non-owners used to get a dummy row stuck on with an
            // "Always on for safety" toast.)
            ToggleRow(
                "App lock", "Ask for password on open", OwnerPrefs.appLockOn,
            ) {
                val on = !OwnerPrefs.appLockOn
                OwnerPrefs.setAppLock(on)
                SettingsStore.setToggle("al", on)
                AppState.toast(if (on) "App lock on" else "App lock off — the password won't be asked on open")
            }
        }
        item {
            // ROUND 15 (owner order): the Notifications row lives
            // HERE, directly under App lock.
            // ROUND 63 (owner correction 2026-11-09, reversing Round
            // 62's frozen always-on row): a REAL working switch for
            // EVERY user, bound to OwnerPrefs.notifyOn — the same
            // preference the FCM display gate reads. It DEFAULTS ON
            // (WhatsApp-style); OFF shows nothing at all. Subtitle:
            // "Off" while off, else the Round-61 live push status
            // ("Permission needed — tap" / "Push ready" /
            // "Setting up…") from the permission + verified fcmToken.
            ToggleRow(
                "Notifications",
                pushStatusSub,
                OwnerPrefs.notifyOn,
            ) {
                val on = !OwnerPrefs.notifyOn
                OwnerPrefs.setNotify(on)
                if (on) {
                    // Turning it ON without the OS permission: fire
                    // the system request (without it Android shows
                    // nothing regardless of the switch); with it,
                    // (re)store this phone's push token.
                    if (!pushPermGranted) {
                        permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        FcmTokenSync.register(ctx)
                    }
                }
                AppState.toast(if (on) "Notifications on" else "Notifications off")
            }
        }
        item {
            ToggleRow("Read receipts", "Show “Seen” when read", settings.readReceipts) {
                SettingsStore.setToggle("rr", !settings.readReceipts)
            }
        }
        item {
            ToggleRow("Last seen", "Let contacts see when you were online", settings.lastSeen) {
                SettingsStore.setToggle("ls", !settings.lastSeen)
            }
        }
        item {
            ToggleRow("Block screenshots", "Block screenshots and app-switcher previews of chats", settings.blockScreenshots) {
                SettingsStore.setToggle("bs", !settings.blockScreenshots)
            }
        }
        item {
            ToggleRow("Hide typing status", "Don’t show “typing…”", settings.hideTyping) {
                SettingsStore.setToggle("ht", !settings.hideTyping)
            }
        }
        item { NavRow("Blocked accounts", "$blockedCount accounts", onClick = onBlocked) }
        item { Section("Data and storage") }
        item { NavRow("Clear cache", cacheLabel, onClick = onClearCache) }
        item { Section("Account") }
        item { NavRow("Linked devices", "Manage where Tiku is open", onClick = onDevices) }
        item { NavRow("Change password", "Keeps all your chats", onClick = onChangePassword) }
        item { NavRow("Recovery key", "Brings your chats back if you forget your password", onClick = onRecoveryKey) }
        item { NavRow("Log out", danger = true, chevron = false, onClick = onLogout) }
        item { Section("Additional settings") }
        item {
            ToggleRow("Camera on for video calls", "Front camera starts enabled on outgoing calls", settings.cameraDefaultOn) {
                SettingsStore.setToggle("vcd", !settings.cameraDefaultOn)
            }
        }
        item {
            ToggleRow("Speaker on video calls", "Audio through the speaker on video calls", settings.speakerDefaultOn) {
                SettingsStore.setToggle("vsp", !settings.speakerDefaultOn)
            }
        }
        // ROUND 76 (WS4): the App update row no longer lives here —
        // it is pinned as the first row under the Settings title
        // (see the top of this list).
        if (OwnerState.isOwner) {
            item {
                OwnerSection(
                    onOpenDeleted = onDeleted,
                    onOpenHidden = onHidden,
                    onOpenAiChats = onAiChats,
                )
            }
        }
    }
}

/** Edit profile subpage (the file's shape; every control is the app's REAL
 *  flow: photo presets/gallery, display name, validated username). */
@Composable
private fun EditProfilePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember {
        mutableStateOf(
            FirebaseEngine.myPerson.name.takeIf { it.isNotBlank() && it != "You" }
                ?: AppState.myUsername,
        )
    }
    var username by remember { mutableStateOf(AppState.myUsername) }
    var avail by remember { mutableStateOf<Boolean?>(null) }
    var checking by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(username) {
        val u = username.trim()
        avail = null
        if (u == AppState.myUsername) return@LaunchedEffect
        if (u.length < 3) return@LaunchedEffect
        checking = true
        delay(450)
        avail = runCatching { !FirebaseEngine.usernameTaken(u) }.getOrNull()
        checking = false
    }
    val un = username.trim()
    val unOk = un == AppState.myUsername || (un.length >= 3 && avail == true)
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // ROUND 95: pair with the launch-site flag below.
        ChatSession.expectExternalActivity = false
        if (uri != null) scope.launch {
            val res = runCatching {
                val bytes = ctx.contentResolver.openInputStream(uri)!!.readBytes()
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                FirebaseEngine.updateProfilePhoto(bmp)
            }
            if (res.isSuccess) AppState.toast("Photo updated")
            else AppState.toast("Couldn't update your photo — try again")
        }
    }
    SubPage("Edit profile", onBack) {
        item {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                AvMe(84)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Change photo", color = Rose, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    // ROUND 95: the system picker backgrounds the app —
                    // flag it so onStop doesn't re-lock mid-pick.
                    modifier = Modifier.press {
                        ChatSession.expectExternalActivity = true
                        pickPhoto.launch("image/*")
                    }.padding(6.dp), fontFamily = PoppinsFamily,)
            }
        }
        item {
            PresetAvatarPicker(dark = true) { bmp ->
                scope.launch {
                    val r = runCatching { FirebaseEngine.updateProfilePhoto(bmp) }
                    if (r.isSuccess) AppState.toast("Photo updated")
                    else AppState.toast("Couldn't update your photo — try again")
                }
            }
        }
        item { Section("Name") }
        item { Field(name, { name = it }, "Display name") }
        item { Section("Username") }
        item {
            Field(username, { v ->
                username = v.lowercase().filter { it.isLetterOrDigit() || it == '.' || it == '_' }.take(20)
            }, "username")
        }
        item {
            val hint = when {
                checking -> "Checking…"
                un == AppState.myUsername -> "This is your current username"
                un.length < 3 -> "At least 3 letters"
                avail == true -> "Available ✓"
                avail == false -> "Already taken"
                else -> "Letters, numbers, . and _"
            }
            Text(hint, color = Sub, fontSize = 12.sp, modifier = Modifier.padding(bottom = 12.dp), fontFamily = PoppinsFamily)
        }
        item {
            Pill("Save", Modifier.fillMaxWidth(), true) {
                if (saving) return@Pill
                saving = true
                scope.launch {
                    var ok = true
                    if (un != AppState.myUsername) {
                        val r = FirebaseEngine.changeUsername(un)
                        ok = r.isSuccess
                        if (!ok) AppState.toast(r.exceptionOrNull()?.message ?: "Couldn't change username")
                    }
                    if (ok && name.trim().isNotEmpty() && name.trim() != FirebaseEngine.myPerson.name) {
                        val r = FirebaseEngine.updateDisplayName(name)
                        ok = r.isSuccess
                        if (!ok) AppState.toast(r.exceptionOrNull()?.message ?: "Couldn't save name")
                    }
                    saving = false
                    if (ok) { AppState.toast("Profile saved"); onBack() }
                }
            }
        }
    }
}

/**
 * The OWNER section (the build-47 OwnerSection, transplanted with identical
 * behaviour into the redesign rows): composed ONLY for the owner account —
 * the rest of the app never references notifications or an optional lock.
 */
@Composable
fun OwnerSection(
    onOpenDeleted: () -> Unit = {},
    /** ROUND 33: opens the "Hidden by me" recovery page. */
    onOpenHidden: () -> Unit = {},
    /** ROUND 56: opens the "AI chats" consent-sharing page. */
    onOpenAiChats: () -> Unit = {},
) {
    val ctx = LocalContext.current
    // ROUND 61: the same push-status derivation as the shared
    // Settings ▸ Notifications row (permission + verified fcmToken).
    var pushPermGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        pushPermGranted = granted
        if (granted) FcmTokenSync.register(ctx)
    }
    LaunchedEffect(Unit) {
        pushPermGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        FcmTokenSync.refreshTokenPresence()
    }
    val pushStatusSub = when {
        // ROUND 63: the switch is real again — OFF says so plainly.
        !OwnerPrefs.notifyOn -> "Off"
        !pushPermGranted -> "Permission needed — tap"
        FcmTokenSync.tokenPresent == true -> "Push ready"
        else -> "Setting up…"
    }
    Section("Owner")
    // ROUND 63 (reversing Rounds 58/62's owner always-on): the owner
    // is governed by the SAME preference as everyone else — this row
    // is the shared Settings ▸ Notifications switch's twin, bound to
    // the same OwnerPrefs.notifyOn (default ON), with the same
    // subtitle states and the same turn-on behaviour (permission
    // request if needed, else token (re)store).
    ToggleRow(
        "Notifications",
        pushStatusSub,
        OwnerPrefs.notifyOn,
    ) {
        val on = !OwnerPrefs.notifyOn
        OwnerPrefs.setNotify(on)
        if (on) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                FcmTokenSync.register(ctx)
            }
        }
        AppState.toast(if (on) "Notifications on" else "Notifications off")
    }
    ToggleRow(
        "App lock",
        "Ask for your password every time you open your journal on this phone",
        OwnerPrefs.appLockOn,
    ) {
        val on = !OwnerPrefs.appLockOn
        OwnerPrefs.setAppLock(on)
        SettingsStore.setToggle("al", on)
        AppState.toast(if (on) "App lock on" else "App lock off — the password won't be asked on open")
    }
    // ROUND 57 (Fix 5) — owner direct entry: with this on (the
    // default), opening the app lands straight on the episode gate
    // instead of the facade — no double-tap. The gate itself is
    // unchanged (the password is still asked; see MainActivity's
    // entry routing through SecretEntry). Owner-section only, and
    // the routing re-checks isOwner, so the row exists solely for
    // the owner account.
    ToggleRow(
        "Skip home screen",
        "Open straight to the sign-in box — no double-tap",
        OwnerPrefs.skipHome,
    ) {
        OwnerPrefs.applySkipHome(!OwnerPrefs.skipHome)
    }
    // ROUND 31 — the view-once override: with this on, photos and
    // videos OTHERS sent as view once / view twice never run out of
    // views on this phone (opens don't consume, the bubble never
    // expires, Save stays available). Owner-section only, and the
    // stored choice is per account (VoStore's per-uid prefs) — every
    // other account keeps the normal limits and never sees this row.
    var voUnlimited by remember { mutableStateOf(VoStore.unlimited(ctx)) }
    ToggleRow(
        "One-look media — unlimited for me",
        "Photos and videos sent to you as one-look or two-looks never run out of views on this phone — only for your account",
        voUnlimited,
    ) {
        val on = !voUnlimited
        VoStore.setUnlimited(ctx, on)
        voUnlimited = on
        AppState.toast(
            if (on) "One-look media is unlimited for you"
            else "One-look limits apply to you again",
        )
    }
    // ROUND 33 — GHOST READ: while this is on, opening a chat marks
    // nothing — no Seen for the sender, and the chat stays unread on
    // this phone too (the engine skips both read writes; see
    // GhostStore). The stored choice is per account (GhostStore's
    // per-uid prefs) — the row exists solely for the owner account.
    var ghostRead by remember { mutableStateOf(GhostStore.enabled(ctx)) }
    ToggleRow(
        "Read without Seen",
        "While this is on, opening chats doesn't mark them read — no Seen for the sender, and chats stay unread here too — only for your account",
        ghostRead,
    ) {
        val on = !ghostRead
        GhostStore.setEnabled(ctx, on)
        ghostRead = on
        AppState.toast(
            if (on) "Ghost read on — your Seen stays hidden"
            else "Ghost read off — chats mark read as usual",
        )
    }
    // ROUND 30 — the owner vault log: texts others deleted for everyone,
    // kept only on this phone (see OwnerVault). Owner-section only, so the
    // row exists solely for the owner account.
    NavRow(
        "Deleted messages",
        "Texts others deleted for everyone — the copies kept on this phone, with their times",
    ) { onOpenDeleted() }
    // ROUND 33 — hide recovery: the messages the owner himself hid with
    // Delete for me, with a way back (see HiddenMessagesPage).
    NavRow(
        "Hidden by me",
        "Messages you hid with Delete for me — bring any of them back",
    ) { onOpenHidden() }
    // ROUND 56 — consent-based AI sharing: ask a user to share their
    // Tika chat; nothing arrives here unless they approve on their
    // own phone (see AiShare).
    NavRow(
        "AI chats",
        "Ask a user to share their chat with Tika — you only see it if they approve",
    ) { onOpenAiChats() }
    NavRow(
        "Lock now",
        "Lock right away — the password will be asked on the next open, even while App lock is off",
    ) {
        OwnerPrefs.requestGateOnce()
        ChatSession.lock(ctx)
    }
}

// ================= Sheets (kept flows, re-skinned where Round 14 owns them) =================

/**
 * NEW-CHAT sheet (Round 14 re-skin: the host's dark sheet + the redesign
 * Field/CardRow rows). Search, debounce and start behaviour are the
 * build-47 flow, unchanged. TEST SEAM preserved: [searcher] is injectable.
 */
object NewChatSheet {
    internal var searcher: suspend (String) -> List<Person> = { q ->
        if (Config.PREVIEW_UI_ONLY) {
            delay(250)
            PreviewStore.people.filter {
                it.username.contains(q, ignoreCase = true) || it.name.contains(q, ignoreCase = true)
            }
        } else FirebaseEngine.searchPeople(q)
    }

    fun open() {
        var query = ""
        var people: List<Person> = emptyList()
        var searching = false
        AppState.sheet {
            val scope = rememberCoroutineScope()
            var q by remember { mutableStateOf(query) }
            var results by remember { mutableStateOf(people) }
            var busy by remember { mutableStateOf(searching) }
            val threads by AppState.threads.collectAsState()
            LaunchedEffect(q) {
                val queryText = q.trim()
                if (queryText.length < 2) {
                    results = emptyList(); busy = false; return@LaunchedEffect
                }
                busy = true
                delay(280)
                results = runCatching { searcher(queryText) }.getOrDefault(emptyList())
                busy = false
            }
            Column(Modifier.padding(horizontal = 6.dp)) {
                Text(
                    "Start a chat", color = Color.White, fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontFamily = InterTight,)
                Field(q, { q = it }, "Search by username…")
                if (busy) {
                    Text("Searching…", color = Sub, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontFamily = PoppinsFamily)
                } else if (q.trim().length >= 2 && results.isEmpty()) {
                    Text("No one with that username yet", color = Sub, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontFamily = PoppinsFamily)
                }
                results.forEach { p ->
                    val existingId = threads.firstOrNull { it.person.uid == p.uid }?.id
                    CardRow({
                        AppState.closeSheet()
                        val id = AppState.repo.startThreadWith(p)
                        AppState.repo.openThread(id)
                        AppState.go(Screen.Chat(id))
                        check(existingId == null || existingId == id)
                    }) {
                        Av(p, 46)
                        TwoLine(p.name, "@${p.username}", Modifier.weight(1f).padding(start = 12.dp))
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

/**
 * EDIT-PROFILE sheet (photo + presets only). Kept for compatibility — the
 * Round 14 surface for the same actions is the Settings ▸ Edit profile
 * subpage; the sheet's behaviour (gallery pick + 7 presets) is unchanged.
 */
object EditProfileSheet {
    fun open() {
        AppState.sheet {
            val scope = rememberCoroutineScope()
            val ctx = LocalContext.current
            val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
                // ROUND 95: pair with the launch-site flag below.
                ChatSession.expectExternalActivity = false
                if (uri != null) scope.launch {
                    val res = runCatching {
                        val bytes = ctx.contentResolver.openInputStream(uri)!!.readBytes()
                        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        FirebaseEngine.updateProfilePhoto(bmp)
                    }
                    if (res.isSuccess) { AppState.toast("Photo updated"); AppState.closeSheet() }
                    else AppState.toast("Couldn't update your photo — try again")
                }
            }
            Column(Modifier.padding(horizontal = 6.dp)) {
                Text(
                    "Your photo", color = Color.White, fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontFamily = InterTight,)
                Pill("Choose from gallery", Modifier.fillMaxWidth().padding(vertical = 6.dp), false) {
                    // ROUND 95: picker backgrounds the app — don't re-lock mid-pick.
                    ChatSession.expectExternalActivity = true
                    pick.launch("image/*")
                }
                PresetAvatarPicker(dark = true) { bmp ->
                    scope.launch {
                        val r = runCatching { FirebaseEngine.updateProfilePhoto(bmp) }
                        if (r.isSuccess) { AppState.toast("Photo updated"); AppState.closeSheet() }
                        else AppState.toast("Couldn't update your photo — try again")
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/**
 * ROUND 51 — RECOVERY KEY sheet (Settings ▸ Account ▸ Recovery key).
 * For accounts that predate recovery keys (no `keyRecovery` blob) this
 * is where one is born; for accounts that have one, this is where it
 * ROTATES — creating a new key replaces the blob, so the old key
 * stops working the moment the new one lands (the copy says so before
 * the tap). The key itself is shown ONCE, here, with a copy button
 * and the same unticked-by-default saved-confirmation as setup; it is
 * never stored on this phone or anywhere else. Only reachable inside
 * Tik (unlocked), where the engine holds the identity it wraps.
 */
object RecoveryKeySheet {
    fun open(ctx: android.content.Context, scope: kotlinx.coroutines.CoroutineScope) {
        AppState.sheet {
            val clipboard = LocalClipboardManager.current
            var hasKey by remember { mutableStateOf<Boolean?>(null) }
            var code by remember { mutableStateOf("") }
            var confirmed by remember { mutableStateOf(false) }
            var copied by remember { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                if (!Config.PREVIEW_UI_ONLY) hasKey = FirebaseEngine.hasRecoveryKey()
                else hasKey = false
            }
            Column(Modifier.padding(horizontal = 6.dp)) {
                TikSheetTitle("Recovery key")
                if (code.isEmpty()) {
                    Text(
                        when (hasKey) {
                            true -> "A recovery key already protects this account. It was shown once, when it was created, and can't be shown again. Creating a new one replaces it — the old key stops working right away."
                            false -> "If you forget your journal password, your recovery key is the only way to bring your chats back on a new phone. Create one now and keep it somewhere safe — it is shown only once."
                            null -> "Checking…"
                        },
                        color = Sub, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontFamily = PoppinsFamily,)
                    Spacer(Modifier.height(16.dp))
                    TikPrimaryButton(
                        if (busy) "Creating…" else if (hasKey == true) "Create a new recovery key" else "Create recovery key",
                        enabled = !busy && hasKey != null,
                    ) {
                        busy = true
                        scope.launch {
                            val r = FirebaseEngine.createRecoveryKey(ctx)
                            busy = false
                            val c = r.getOrNull()
                            if (c != null) code = c
                            else AppState.toast("Couldn't create the recovery key — check your connection and try again")
                        }
                    }
                } else {
                    Text(
                        "Save this key now — it won't be shown again. Anyone who has it together with your Google account can restore your journal, so keep it somewhere only you can reach.",
                        color = Sub, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontFamily = PoppinsFamily,)
                    Spacer(Modifier.height(12.dp))
                    Box(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Sub.copy(alpha = 0.10f))
                            .border(1.dp, Sub.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 14.dp, vertical = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(code, color = androidx.compose.ui.graphics.Color.White, fontSize = 16.5.sp, fontFamily = InterTight,
                            fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(if (copied) "Copied ✓" else "Copy the key",
                        color = Rose, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = PoppinsFamily,
                        modifier = Modifier.fillMaxWidth()
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                clipboard.setText(AnnotatedString(code))
                                copied = true
                            },
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Spacer(Modifier.height(14.dp))
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { confirmed = !confirmed }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(24.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (confirmed) Rose else androidx.compose.ui.graphics.Color.Transparent)
                                .border(1.5.dp, if (confirmed) Rose else Sub, RoundedCornerShape(7.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (confirmed) Text("✓", color = androidx.compose.ui.graphics.Color.White, fontSize = 14.sp, fontFamily = PoppinsFamily)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text("I have saved my recovery key somewhere safe.",
                            fontSize = 13.sp, fontFamily = PoppinsFamily, color = androidx.compose.ui.graphics.Color.White)
                    }
                    Spacer(Modifier.height(16.dp))
                    TikPrimaryButton("Done", enabled = confirmed) {
                        AppState.closeSheet()
                        AppState.toast("Recovery key saved — keep it safe")
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

/**
 * CHANGE-PASSWORD sheet (existing real flow, untouched): verifies the
 * current password locally against the stored verifier, then re-wraps the
 * identity key under the new password and uploads the new backup blob.
 */
object ChangePasswordSheet {
    fun open(ctx: android.content.Context, scope: kotlinx.coroutines.CoroutineScope) {
        var current = ""
        var newPw = ""
        var confirm = ""
        var busy = false
        AppState.sheet {
            var cur by remember { mutableStateOf(current) }
            var np by remember { mutableStateOf(newPw) }
            var cf by remember { mutableStateOf(confirm) }
            var b by remember { mutableStateOf(busy) }
            Column(Modifier.padding(horizontal = 6.dp)) {
                TikSheetTitle("Change password")
                Text(
                    "Your chats stay exactly as they are — this only changes the password that unlocks them.",
                    color = Sub, fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontFamily = PoppinsFamily,)
                Spacer(Modifier.height(10.dp))
                PasswordField(cur, { cur = it }, "Current password")
                Spacer(Modifier.height(10.dp))
                PasswordField(np, { np = it }, "New password (min 6 characters)")
                Spacer(Modifier.height(10.dp))
                PasswordField(cf, { cf = it }, "Confirm new password")
                Spacer(Modifier.height(16.dp))
                TikPrimaryButton(if (b) "Changing…" else "Change password", enabled = !b) {
                    // ROUND 95: trimmed like the gate — the stored
                    // verifier/backup must match what the gate will
                    // type back in (see CreatePasswordScreen).
                    val curT = cur.trim()
                    val npT = np.trim()
                    when {
                        SettingsStore.passwordHash(ctx)?.let { Crypto.passwordVerify(curT, it) } != true ->
                            AppState.toast("Current password doesn't match")
                        npT.length < 6 -> AppState.toast("New password needs at least 6 characters")
                        npT != cf.trim() -> AppState.toast("New passwords don't match")
                        else -> {
                            b = true
                            scope.launch {
                                val r = runCatching {
                                    val backup = FirebaseEngine.backupBlob()
                                        ?: error("No key backup found for this account.")
                                    val priv = runCatching { Crypto.backupUnwrap(backup, curT) }
                                        .getOrElse { error("Couldn't unlock your key with the current password.") }
                                    val blob = Crypto.backupWrap(priv, npT)
                                    FirebaseEngine.updateBackupBlob(blob)
                                    SettingsStore.savePasswordHash(ctx, Crypto.passwordHash(npT))
                                }
                                b = false
                                if (r.isSuccess) { AppState.closeSheet(); AppState.toast("Password changed") }
                                else AppState.toast(r.exceptionOrNull()?.message ?: "Couldn't change the password")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

// ---- story placeholder (facade-adjacent; kept from build 47) ----
// Merged model: the (title, body, emoji) shape StoryHelper writes, plus the
// build-47 StoryScreen fields (quotes/grads/personIndex/person) defaulted
// from it, so both consumers compile against one declaration.
data class StoryContent(
    val title: String,
    val body: String,
    val emoji: String,
    val quotes: List<String> = listOf(body),
    val grads: List<Pair<Color, Color>> = themeList,
    val personIndex: Int = 0,
    val person: Person = Person(name = title),
)

object StoryHelper {
    fun open(title: String, body: String, emoji: String) {
        AppState.story = StoryContent(title, body, emoji)
    }
}
