package com.tiku.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/**
 * INFO — ROUND 14: the owner's TikuRedesign InfoScreen, ported onto the
 * real thread (this file replaces the build-47 ChatDetailsScreen — the
 * old glass details UI is gone). Glowing avatar header, Day-N-together
 * pill from the thread's real creation time, RoundActions
 * Profile/Search/Mute/Options with real subpages, Customize (per-chat
 * theme swatches on the EXISTING theme storage + the real text-size
 * store), Starred (real list), Privacy & safety (Block via the engine's
 * block API + Clear chat), Nicknames (the existing nicknames engine),
 * Shared media (the thread's real image messages).
 *
 * Hard-NO honoured: no follower stats, no bio, no follow button, no
 * Restrict, no Report, no group creation, no fake devices.
 */

// ================= per-thread local mute (Round 14 spec) =================
/**
 * Local per-thread mute flag. There is no server mute and (outside the
 * owner account) no notifications at all in Tik, so muting is a purely
 * local preference: a muted thread's rows lose their unread-dot emphasis
 * in Messages (Worker A's shell reads [muted]). Persisted in
 * SharedPreferences; every access is guarded because AppState.appCtx is
 * a lateinit that is unset in the screenshot harness.
 */
object ThreadMuteStore {
    private val _muted = MutableStateFlow<Set<String>>(emptySet())
    val muted: StateFlow<Set<String>> = _muted

    @Volatile
    private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        runCatching {
            val prefs = AppState.appCtx.getSharedPreferences("tiku_thread_mute", Context.MODE_PRIVATE)
            _muted.value = prefs.getStringSet("muted", emptySet())?.toSet() ?: emptySet()
        }
    }

    fun isMuted(threadId: String): Boolean {
        ensureLoaded()
        return threadId in _muted.value
    }

    fun setMuted(threadId: String, on: Boolean) {
        ensureLoaded()
        _muted.value = if (on) _muted.value + threadId else _muted.value - threadId
        runCatching {
            AppState.appCtx.getSharedPreferences("tiku_thread_mute", Context.MODE_PRIVATE)
                .edit().putStringSet("muted", _muted.value).apply()
        }
    }
}

// ================= redesign tokens (verbatim from TikuRedesign) =================
private val RdICard = Color(0xFF1B1B1F)
private val RdIRose = Color(0xFFFF5C8A)
private val RdIRoseDeep = Color(0xFFE23D74)
private val RdISub = Color(0xFF9A99A6)
private val RdIDanger = Color(0xFFFF453A)
private val RdIEase = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
private val RdIThemes = listOf(
    Color(0xFFFF5C8A) to Color(0xFFE23D74),
    Color(0xFF6AA8FF) to Color(0xFF3D7BE0),
    Color(0xFF8E7CFF) to Color(0xFF6A55E0),
    Color(0xFFFFB347) to Color(0xFFE08A1E),
    Color(0xFF4FD1C5) to Color(0xFF22A99D),
)
private val RdIAvatarHues = listOf(
    Color(0xFFFF5C8A), Color(0xFF8E7CFF), Color(0xFFFFB347), Color(0xFF4FD1C5),
    Color(0xFF6AA8FF), Color(0xFFB07A5A), Color(0xFF5A82B0), Color(0xFF4F9A7E),
)

/** The file's .rise entrance. */
private fun Modifier.rdIRise(i: Int): Modifier = composed {
    val a = remember { Animatable(0f) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(i * 70L); a.animateTo(1f, spring(0.6f, 360f)) }
    this.graphicsLayer { alpha = a.value.coerceIn(0f, 1f); translationY = (1f - a.value) * 28f }
}

/** The file's .press feedback. */
private fun Modifier.rdIPress(onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val down by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (down) 0.95f else 1f, spring(0.6f, 500f), label = "rdIPress")
    this.scale(s).clickable(src, null, onClick = onClick)
}

/** Redesign avatar on real data (same chain as Chat's RdAv). */
@Composable
private fun RdInfoAv(person: Person, size: Int) {
    val seed = person.uid.ifEmpty { person.name }
    val hue = RdIAvatarHues[((seed.hashCode() % RdIAvatarHues.size) + RdIAvatarHues.size) % RdIAvatarHues.size]
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(hue),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = person.photoBitmap
        when {
            bmp != null -> Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            person.photoUrl.isNotEmpty() -> coil.compose.AsyncImage(
                person.photoUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            )
            EmojiArt.assetName(person.emoji) != null -> EmojiArt(person.emoji, (size * 0.62f).dp)
            else -> Text(
                person.name.take(1).uppercase(), color = Color.White,
                fontSize = (size * 0.38f).sp, fontWeight = FontWeight.SemiBold, fontFamily = InterTight,)
        }
    }
}

/** ROUND 68 (WS9): tap a profile picture → the full profile picture.
 *  Full-screen black overlay over the details screen (same pinch-zoom
 *  pattern as Chat.kt's ImageViewerOverlay): the uploaded photo large,
 *  falling back to the same emoji/initial avatar when there is no
 *  photo. ✕ or system Back closes. No Save button — this is a profile
 *  photo, not a shared message. No other visual change anywhere. */
@Composable
// ROUND 68 (WS9): internal (not private) so the chat header in
// Chat.kt can open the same viewer.
internal fun RdIProfilePhotoViewer(person: Person, onClose: () -> Unit) {
    BackHandler { onClose() }
    var zoom by remember { mutableFloatStateOf(1f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }
    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
        zoom = (zoom * zoomChange).coerceIn(1f, 4f)
        if (zoom > 1f) { panX += panChange.x; panY += panChange.y } else { panX = 0f; panY = 0f }
    }
    Box(
        Modifier.fillMaxSize().background(Color(0xF2000000)),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = person.photoBitmap
        Box(
            Modifier.fillMaxSize().padding(12.dp)
                .graphicsLayer {
                    scaleX = zoom; scaleY = zoom
                    translationX = panX; translationY = panY
                }
                .transformable(transformState),
            contentAlignment = Alignment.Center,
        ) {
            when {
                bmp != null -> Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                person.photoUrl.isNotEmpty() -> coil.compose.AsyncImage(
                    person.photoUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                )
                EmojiArt.assetName(person.emoji) != null -> EmojiArt(person.emoji, 160.dp)
                else -> Text(
                    person.name.take(1).uppercase(), color = Color.White,
                    fontSize = 120.sp, fontWeight = FontWeight.SemiBold, fontFamily = InterTight,
                )
            }
        }
        Box(
            Modifier.align(Alignment.TopStart).padding(14.dp).size(40.dp).clip(CircleShape)
                .background(RdICard).border(1.dp, Color.White.copy(0.12f), CircleShape)
                .rdIPress(onClose),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.Close, null, tint = Color.White, modifier = Modifier.size(20.dp)) }
    }
}

// ================= the file's Info atoms =================
@Composable
private fun RdIBackBtn(onBack: () -> Unit) {
    Box(
        Modifier.size(42.dp).clip(CircleShape).background(RdICard)
            .border(1.dp, Color.White.copy(0.08f), CircleShape)
            .rdIPress(onBack),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.ArrowBack, null, tint = Color.White, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun RdICardRow(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(RdICard).padding(6.dp),
    ) { content() }
}

@Composable
private fun RdITwoLine(
    t: String,
    s: String? = null,
    chevron: Boolean = false,
    danger: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val mod = if (onClick != null) Modifier.fillMaxWidth().rdIPress(onClick) else Modifier.fillMaxWidth()
    Row(mod.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(t, color = if (danger) RdIDanger else Color.White, fontSize = 15.sp, fontFamily = PoppinsFamily)
            if (s != null) Text(s, color = RdISub, fontSize = 12.sp, fontFamily = PoppinsFamily)
        }
        if (chevron) Icon(Icons.Filled.KeyboardArrowRight, null, tint = RdISub, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun RdINavRow(
    t: String,
    s: String? = null,
    danger: Boolean = false,
    chevron: Boolean = true,
    onClick: () -> Unit,
) = RdITwoLine(t, s, chevron, danger, onClick)

@Composable
private fun RdIToggle(on: Boolean) {
    val x = remember { Animatable(if (on) 25f else 3f) }
    LaunchedEffect(on) { x.animateTo(if (on) 25f else 3f, spring(0.55f, 420f)) }
    Box(
        Modifier.size(52.dp, 30.dp).clip(RoundedCornerShape(999.dp))
            .background(if (on) RdIRose else Color.White.copy(0.15f)),
    ) {
        Box(
            Modifier.offset { IntOffset(x.value.roundToInt(), 0) }.padding(top = 3.dp)
                .size(24.dp).shadow(4.dp, CircleShape).clip(CircleShape).background(Color.White),
        )
    }
}

@Composable
private fun RdIToggleRow(t: String, s: String?, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().rdIPress { onChange(!on) }.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t, color = Color.White, fontSize = 15.sp, fontFamily = PoppinsFamily)
            if (s != null) Text(s, color = RdISub, fontSize = 12.sp, fontFamily = PoppinsFamily)
        }
        RdIToggle(on)
    }
}

@Composable
private fun RdIField(
    value: String,
    onChange: (String) -> Unit,
    label: String? = null,
    placeholder: String = "",
    enabled: Boolean = true,
) {
    Column {
        if (label != null) {
            Text(label, color = RdISub, fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp), fontFamily = InterTight)
        }
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(RdICard)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, color = RdISub, fontSize = 15.sp, fontFamily = PoppinsFamily)
            }
            BasicTextField(
                value, onChange,
                enabled = enabled,
                textStyle = TextStyle(fontFamily = PoppinsFamily, color = if (enabled) Color.White else RdISub, fontSize = 15.sp),
                cursorBrush = SolidColor(RdIRose),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun RdIPill(text: String, filled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(999.dp))
            .background(if (filled) Brush.linearGradient(listOf(RdIRose, RdIRoseDeep)) else SolidColor(RdICard))
            .rdIPress(onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, fontFamily = PoppinsFamily)
    }
}

@Composable
private fun RdISection(t: String) {
    Text(t, color = RdISub, fontSize = 13.sp, modifier = Modifier.padding(start = 4.dp), fontFamily = InterTight)
}

@Composable
private fun RdIDivider() = Box(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(Color.White.copy(0.08f)),
)

@Composable
private fun RdIRoundAction(icon: ImageVector, label: String, active: Boolean = false, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(56.dp).clip(CircleShape)
                .background(if (active) RdIRose else RdICard)
                .border(1.dp, Color.White.copy(0.08f), CircleShape)
                .rdIPress(onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size(24.dp))
        }
        Text(label, color = RdISub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp), fontFamily = PoppinsFamily)
    }
}

/** The file's SubPage shell. */
@Composable
private fun RdISubPage(top: Dp = 8.dp, bottom: Dp, content: LazyListScope.() -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = top, bottom = bottom),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun RdISubHeader(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        RdIBackBtn(onBack)
        Spacer(Modifier.width(14.dp))
        Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, fontFamily = InterTight)
    }
}

// ================= InfoScreen =================
@Composable
fun InfoScreen(threadId: String) {
    val threads by AppState.threads.collectAsState()
    val thread = threads.firstOrNull { it.id == threadId }
    var sub by remember { mutableStateOf<String?>(null) }
    // ROUND 68 (WS9): the full profile-picture viewer, above the subpages.
    var showPhoto by remember { mutableStateOf(false) }
    BackHandler {
        if (showPhoto) showPhoto = false
        else if (sub != null) sub = null else AppState.go(Screen.Chat(threadId))
    }
    if (thread == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text("Chat unavailable", color = RdISub, fontSize = 13.sp, fontFamily = PoppinsFamily)
        }
        return
    }
    val mutedSet by ThreadMuteStore.muted.collectAsState()
    val isMuted = thread.id in mutedSet
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AnimatedContent(
            targetState = sub,
            transitionSpec = {
                if (targetState != null) {
                    (slideInHorizontally(tween(380, easing = RdIEase)) { it / 3 } + fadeIn(tween(300))) togetherWith
                        (slideOutHorizontally(tween(300, easing = RdIEase)) { -it / 4 } + fadeOut(tween(220)))
                } else {
                    (slideInHorizontally(tween(380, easing = RdIEase)) { -it / 3 } + fadeIn(tween(300))) togetherWith
                        (slideOutHorizontally(tween(300, easing = RdIEase)) { it / 4 } + fadeOut(tween(220)))
                }
            },
            label = "infoSub",
        ) { target ->
            when (target) {
                null -> RdIInfoMain(thread, isMuted, onSub = { sub = it }, onPhotoClick = { showPhoto = true })
                "profile" -> RdIProfilePage(thread, onPhotoClick = { showPhoto = true }) { sub = null }
                "search" -> RdISearchPage(thread) { sub = null }
                "customize" -> RdICustomizePage(thread) { sub = null }
                "starred" -> RdIStarredPage(thread) { sub = null }
                "privacy" -> RdIPrivacyPage(thread) { sub = null }
                "nicknames" -> RdINicknamesPage(thread) { sub = null }
                "options" -> RdIOptionsPage(thread) { sub = null }
                else -> RdIInfoMain(thread, isMuted, onSub = { sub = it }, onPhotoClick = { showPhoto = true })
            }
        }
        if (showPhoto) RdIProfilePhotoViewer(thread.person) { showPhoto = false }
    }
}

/** MainActivity routes Screen.ChatDetails here — the redesign's
 *  InfoScreen IS the chat-details surface now; the old glass
 *  ChatDetailsScreen implementation is deleted. */
@Composable
fun ChatDetailsScreen(threadId: String) = InfoScreen(threadId)

@Composable
private fun RdIInfoMain(thread: ChatThread, muted: Boolean, onSub: (String) -> Unit, onPhotoClick: () -> Unit = {}) {
    val ctx = LocalContext.current
    val person = thread.person
    val starred = thread.messages.filter { it.starredByMe && !it.deletedForMe && !it.deletedForEveryone }
    // ROUND 95: shared media excludes delete-for-everyone tombstones
    // and incoming view-once photos (they must not resurface here).
    val images = thread.messages.filter {
        it.kind == MsgKind.IMAGE && !it.deletedForMe && !it.deletedForEveryone &&
            !(it.vo != null && !it.me)
    }
    val days = if (thread.createdAtMs > 0) {
        ((System.currentTimeMillis() - thread.createdAtMs) / 86_400_000L).toInt()
    } else {
        0
    }
    RdISubPage(bottom = 40.dp) {
        item {
            Row { RdIBackBtn { AppState.go(Screen.Chat(thread.id)) } }
        }
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                val glowT = rememberInfiniteTransition(label = "glow")
                val glow by glowT.animateFloat(
                    18f, 38f,
                    infiniteRepeatable(tween(1600, easing = RdIEase), RepeatMode.Reverse),
                    label = "g",
                )
                // ROUND 68 (WS9): tapping the profile picture opens it full-screen.
                Box(
                    Modifier.size(116.dp)
                        .shadow(glow.dp, CircleShape, ambientColor = RdIRose, spotColor = RdIRose)
                        .clip(CircleShape)
                        .border(3.dp, RdIRose, CircleShape)
                        .rdIPress(onPhotoClick),
                    contentAlignment = Alignment.Center,
                ) { RdInfoAv(person, 104) }
                Spacer(Modifier.height(14.dp))
                Text(
                    thread.displayName, color = Color.White, fontSize = 32.sp,
                    fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, fontFamily = InterTight,)
                if (person.username.isNotEmpty()) {
                    Text("@${person.username}", color = RdISub, fontSize = 17.sp, fontFamily = PoppinsFamily)
                }
                if (days >= 1) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.clip(RoundedCornerShape(999.dp)).background(RdICard)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.Favorite, null, tint = RdIRose, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Day $days together", color = Color.White, fontSize = 14.sp, fontFamily = InterTight)
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                Box(Modifier.rdIRise(0)) {
                    RdIRoundAction(Icons.Filled.Person, "Profile") { onSub("profile") }
                }
                Box(Modifier.rdIRise(1)) {
                    RdIRoundAction(Icons.Filled.Search, "Search") { onSub("search") }
                }
                Box(Modifier.rdIRise(2)) {
                    RdIRoundAction(
                        Icons.Filled.Notifications,
                        if (muted) "Unmute" else "Mute",
                        active = muted,
                    ) {
                        ThreadMuteStore.setMuted(thread.id, !muted)
                        AppState.toast(if (!muted) "Chat muted" else "Chat unmuted")
                    }
                }
                Box(Modifier.rdIRise(3)) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            Modifier.size(56.dp).clip(CircleShape).background(RdICard)
                                .border(1.dp, Color.White.copy(0.08f), CircleShape)
                                .rdIPress { onSub("options") },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Filled.MoreVert, null, tint = Color.White,
                                modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = 90f },
                            )
                        }
                        Text("Options", color = RdISub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp), fontFamily = InterTight)
                    }
                }
            }
        }
        item {
            RdICardRow {
                RdINavRow("Customize chat", "Couple themes and text size") { onSub("customize") }
                RdIDivider()
                RdINavRow("Starred messages", "${starred.size} saved") { onSub("starred") }
                RdIDivider()
                RdINavRow("Privacy & safety") { onSub("privacy") }
                RdIDivider()
                RdINavRow("Nicknames", "Set nicknames for each other") { onSub("nicknames") }
                // ROUND 33 — OWNER-ONLY chat export: a plain-text
                // transcript of this chat's loaded messages, shared as
                // a .txt via the share sheet (see ChatExport). The row
                // composes only for the owner account; nobody else's
                // details screen changes.
                if (OwnerState.isOwner) {
                    RdIDivider()
                    RdINavRow(
                        "Export chat (text)",
                        "Share this chat as a text file — only for your account",
                    ) { ChatExport.share(ctx, thread) }
                }
            }
        }
        item { RdISection("Shared media") }
        item {
            RdICardRow {
                if (images.isEmpty()) {
                    Text(
                        "Photos and videos shared in this chat will appear here.",
                        color = RdISub, fontSize = 13.sp,
                        modifier = Modifier.padding(16.dp), fontFamily = PoppinsFamily,)
                } else {
                    LazyRow(
                        Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(images, key = { it.id }) { m ->
                            Box(
                                Modifier.size(110.dp, 130.dp).clip(RoundedCornerShape(16.dp))
                                    .background(Color.Black),
                            ) {
                                m.photo?.let {
                                    Image(
                                        it.asImageBitmap(), null, Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ================= subpages =================
@Composable
private fun RdIProfilePage(thread: ChatThread, onPhotoClick: () -> Unit = {}, onBack: () -> Unit) {
    val startCall = rememberCallStarter()
    RdISubPage(bottom = 40.dp) {
        item { RdISubHeader("Profile", onBack) }
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                // ROUND 68 (WS9): tapping the profile picture opens it full-screen.
                Box(Modifier.rdIPress(onPhotoClick)) { RdInfoAv(thread.person, 96) }
                Spacer(Modifier.height(12.dp))
                Text(
                    thread.displayName, color = Color.White, fontSize = 24.sp,
                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, fontFamily = InterTight,)
                if (thread.person.username.isNotEmpty()) {
                    Text("@${thread.person.username}", color = RdISub, fontSize = 14.sp, fontFamily = PoppinsFamily)
                }
            }
        }
        item {
            RdICardRow {
                RdINavRow("Voice call", "Start a voice call") { startCall(thread.id, false) }
            }
        }
    }
}

@Composable
private fun RdISearchPage(thread: ChatThread, onBack: () -> Unit) {
    var q by remember { mutableStateOf("") }
    // ROUND 93: the old gift-sealed exclusion is gone with the emoji
    // effects — a former gift message is plain text and searches like
    // any other text message.
    val results = if (q.isBlank()) {
        emptyList()
    } else {
        thread.messages.filter {
            // ROUND 95: tombstones never match search.
            !it.deletedForMe && !it.deletedForEveryone && it.kind == MsgKind.TEXT &&
                it.text.contains(q, ignoreCase = true)
        }
    }
    RdISubPage(bottom = 40.dp) {
        item { RdISubHeader("Search", onBack) }
        item { RdIField(q, { q = it }, placeholder = "Search messages") }
        if (q.isNotBlank()) {
            if (results.isEmpty()) {
                item {
                    Text(
                        "No messages found", color = RdISub, fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp), fontFamily = PoppinsFamily,)
                }
            } else {
                item {
                    RdICardRow {
                        results.forEachIndexed { idx, m ->
                            if (idx > 0) RdIDivider()
                            RdITwoLine(if (m.me) "You" else thread.displayName, m.text)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RdICustomizePage(thread: ChatThread, onBack: () -> Unit) {
    val globalSettings by SettingsStore.state.collectAsState()
    // ROUND 39: the gallery launcher lives HERE now, not in a sheet —
    // the theme grid moved inline onto this page (see the Theme card
    // below), and a pick still routes to the Round-35 confirm sheet;
    // nothing is written until that sheet's apply.
    val ctx = LocalContext.current
    val pickLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        // ROUND 95: picker returned — clear the external-activity flag.
        ChatSession.expectExternalActivity = false
        if (uri != null) {
            val picked = runCatching {
                val raw = ctx.contentResolver.openInputStream(uri)
                    ?.use { BitmapFactory.decodeStream(it) }
                raw?.let {
                    val jpeg = MediaStore.compressPhoto(it, maxSide = 1080, quality = 82)
                    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { small -> small to jpeg }
                }
            }.getOrNull()
            if (picked != null) {
                openRdCustomThemeConfirm(thread, picked.first, picked.second)
            } else {
                AppState.toast("Couldn't read that photo")
            }
        }
    }
    RdISubPage(bottom = 40.dp) {
        item { RdISubHeader("Customize chat", onBack) }
        // ROUND 26 — the shared wallpaper themes (the owner's six):
        // picking one re-skins BOTH phones (chats/{id}.theme).
        // ROUND 35: this picker is the ONLY theme control here —
        // the legacy accent-swatch row ("Chat theme": five gradient
        // circles writing the old themeAccent index) was removed on
        // the owner's order. The accent DATA path itself is untouched:
        // effectiveSettings / ThemeCodec still resolve whatever accent
        // a chat already carries, exactly as before; there is simply
        // no UI left that changes it.
        // ROUND 39: the tiles are INLINE under the Theme heading —
        // the "Theme" nav row that used to open the picker as a sheet
        // is deleted on the owner's order: the themes show the moment
        // Customize opens, no extra tap.
        item { RdISection("Theme") }
        item {
            RdICardRow {
                Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) {
                    Text(
                        "Applies to both of you", color = RdISub, fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 10.dp), fontFamily = PoppinsFamily,)
                    Spacer(Modifier.height(12.dp))
                    RdThemeGrid(thread) {
                        // ROUND 95: the gallery picker is an external
                        // activity — set the flag first or MainActivity
                        // re-locks mid-pick (cleared in the callback).
                        ChatSession.expectExternalActivity = true
                        runCatching {
                            pickLauncher.launch(
                                PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                                ),
                            )
                        }.onFailure { ChatSession.expectExternalActivity = false }
                    }
                }
            }
        }
        item { RdISection("Text size") }
        item {
            RdICardRow {
                Column(Modifier.padding(16.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Text size", color = Color.White, fontSize = 15.sp,
                            modifier = Modifier.weight(1f), fontFamily = PoppinsFamily,)
                        Text("${globalSettings.textSizeSp.toInt()} sp", color = RdISub, fontSize = 12.sp, fontFamily = PoppinsFamily)
                    }
                    Slider(
                        value = globalSettings.textSizeSp,
                        onValueChange = { SettingsStore.setTextSize(it) },
                        valueRange = 12f..20f,
                        colors = SliderDefaults.colors(
                            thumbColor = RdIRose,
                            activeTrackColor = RdIRose,
                            inactiveTrackColor = Color.White.copy(0.15f),
                        ),
                    )
                }
            }
        }
    }
}

/** The picker's tile set: the built-ins (Default first) plus, since
 *  ROUND 35, one Custom tile for a gallery photo. */
private sealed interface RdThemeTileSpec {
    data class Builtin(val theme: ChatTheme?) : RdThemeTileSpec
    data object Custom : RdThemeTileSpec
}

/** ROUND 39 — the theme tile grid, hosted INLINE by the Customize
 *  page. ROUND 26 built this as a sheet (openRdThemePicker) behind a
 *  "Theme" nav row in Customize; the owner ordered the row gone and
 *  the themes visible the moment Customize opens, so the sheet form
 *  is deleted and this section composable is what remains of it.
 *
 *  Tiles: Default + the six built-in wallpapers (the owner's images,
 *  decoded from assets exactly as supplied) + the ROUND-35 eighth
 *  tile, "Custom photo". A built-in tap writes the SHARED
 *  chats/{id}.theme via the repo and STAYS on the page (there is no
 *  sheet to close) — both phones re-skin live through the threads
 *  listener, the open chat included. The Custom tile defers to
 *  [onCustomPick]: the page's gallery launcher → the picked image
 *  (downscaled to a ≤1080px JPEG) goes to a confirm sheet where a
 *  colour palette is picked with it, and only then is anything
 *  written — the photo uploads ENCRYPTED as the chat's theme asset
 *  and the field becomes "custom:<palette>" (see
 *  FirebaseEngine.setCustomTheme). */
@Composable
private fun RdThemeGrid(thread: ChatThread, onCustomPick: () -> Unit) {
    val specs: List<RdThemeTileSpec> =
        (listOf<ChatTheme?>(null) + ChatThemes.all).map { RdThemeTileSpec.Builtin(it) } +
            RdThemeTileSpec.Custom
    Column {
        specs.chunked(3).forEachIndexed { rowIdx, rowTiles ->
            if (rowIdx > 0) Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rowTiles.forEach { spec ->
                    when (spec) {
                        is RdThemeTileSpec.Builtin -> RdThemeTile(
                            theme = spec.theme,
                            selected = (spec.theme?.id ?: "") == thread.themeId,
                            modifier = Modifier.weight(1f),
                        ) {
                            AppState.repo.setTheme(thread.id, spec.theme?.id ?: "")
                        }
                        RdThemeTileSpec.Custom -> RdCustomThemeTile(
                            thread = thread,
                            selected = ChatThemes.isCustom(thread.themeId),
                            modifier = Modifier.weight(1f),
                            onClick = onCustomPick,
                        )
                    }
                }
                repeat(3 - rowTiles.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** ROUND 35 — the picker's Custom tile: this chat's current custom
 *  wallpaper when one is cached on this phone, else a plain photo
 *  placeholder. The rose ring + ✓ mark it exactly like a built-in
 *  tile while a custom theme is live on the chat. */
@Composable
private fun RdCustomThemeTile(
    thread: ChatThread,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val customBmps by CustomThemeStore.bitmaps.collectAsState()
    val bmp = customBmps[thread.id]
    Column(modifier) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(0.66f)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF26232B))
                .then(
                    if (selected) Modifier.border(2.5.dp, RdIRose, RoundedCornerShape(14.dp))
                    else Modifier.border(1.dp, Color.White.copy(0.14f), RoundedCornerShape(14.dp)),
                )
                .rdIPress(onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) {
                Image(
                    bmp.asImageBitmap(), null, Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("＋", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text("Photo", color = RdISub, fontSize = 11.sp, fontFamily = PoppinsFamily)
                }
            }
            if (selected) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp)
                        .clip(CircleShape).background(RdIRose),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("✓", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "Custom photo",
            color = if (selected) Color.White else RdISub,
            fontSize = 12.5.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(), fontFamily = PoppinsFamily,)
    }
}

/** ROUND 35 — the custom-theme confirm sheet: the picked photo, the
 *  palette its bubbles + composer will wear (a photo carries no
 *  colours of its own), and the apply action. The dots start on the
 *  palette already in force — a custom theme keeps its palette, a
 *  built-in theme lends its colours to the new photo, Default starts
 *  on Default. */
private fun openRdCustomThemeConfirm(thread: ChatThread, bmp: Bitmap, jpeg: ByteArray) {
    val initialPalette = when {
        ChatThemes.isCustom(thread.themeId) -> ChatThemes.customPaletteId(thread.themeId)
        else -> thread.themeId
    }
    AppState.sheet {
        var paletteId by remember { mutableStateOf(initialPalette) }
        Column(Modifier.padding(horizontal = 6.dp)) {
            Text(
                "Custom photo", color = Color.White, fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontFamily = InterTight,)
            Text(
                "This photo becomes the chat wallpaper for both of you",
                color = RdISub, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp), fontFamily = PoppinsFamily,)
            Spacer(Modifier.height(12.dp))
            Image(
                bmp.asImageBitmap(), null,
                Modifier.fillMaxWidth().padding(horizontal = 10.dp).aspectRatio(1.6f)
                    .clip(RoundedCornerShape(14.dp)),
                contentScale = ContentScale.Crop,
            )
            Spacer(Modifier.height(14.dp))
            Text(
                "Message colours", color = RdISub, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp), fontFamily = InterTight,)
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RdPaletteDot(theme = null, selected = paletteId.isEmpty()) { paletteId = "" }
                ChatThemes.all.forEach { t ->
                    RdPaletteDot(theme = t, selected = paletteId == t.id) { paletteId = t.id }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Colours: ${ChatThemes.byId(paletteId)?.name ?: "Default"}",
                color = Color.White, fontSize = 12.5.sp,
                modifier = Modifier.padding(horizontal = 16.dp), fontFamily = PoppinsFamily,)
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RdIPill("Cancel", filled = false) { AppState.closeSheet() }
                RdIPill("Use this theme", filled = true) {
                    if (Config.PREVIEW_UI_ONLY) {
                        // Harness: no engine, no upload — the local
                        // store + the repo's theme write are the whole
                        // visible behaviour.
                        CustomThemeStore.publish(thread.id, bmp)
                        AppState.repo.setTheme(thread.id, ChatThemes.customValue(paletteId))
                    } else {
                        FirebaseEngine.setCustomTheme(thread.id, thread.person.uid, paletteId, jpeg)
                    }
                    AppState.closeSheet()
                }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

/** ROUND 35 — one palette dot in the custom-theme confirm sheet:
 *  a built-in theme's own-bubble colour, or the neutral dot for the
 *  Default palette. White ring on the live choice. */
@Composable
private fun RdPaletteDot(theme: ChatTheme?, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(34.dp).clip(CircleShape)
            .background(theme?.ownBubble ?: Color(0xFF3A3A40))
            .then(
                if (selected) Modifier.border(2.5.dp, Color.White, CircleShape)
                else Modifier.border(1.dp, Color.White.copy(0.18f), CircleShape),
            )
            .rdIPress(onClick),
    )
}

/** One picker tile: the wallpaper itself (Default = the plain black
 *  chat of today), a rose ring + ✓ on the live theme, name beneath. */
@Composable
private fun RdThemeTile(
    theme: ChatTheme?,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val ctx = LocalContext.current
    Column(modifier) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(0.66f)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black)
                .then(
                    if (selected) Modifier.border(2.5.dp, RdIRose, RoundedCornerShape(14.dp))
                    else Modifier.border(1.dp, Color.White.copy(0.14f), RoundedCornerShape(14.dp)),
                )
                .rdIPress(onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (theme != null) {
                val bmp = remember(theme.id) {
                    runCatching {
                        ctx.assets.open("themes/${theme.asset}")
                            .use { BitmapFactory.decodeStream(it) }
                    }.getOrNull()
                }
                if (bmp != null) {
                    Image(
                        bmp.asImageBitmap(), null, Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            if (selected) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp)
                        .clip(CircleShape).background(RdIRose),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("✓", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            theme?.name ?: "Default",
            color = if (selected) Color.White else RdISub,
            fontSize = 12.5.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(), fontFamily = PoppinsFamily,)
    }
}

@Composable
private fun RdIStarredPage(thread: ChatThread, onBack: () -> Unit) {
    val starred = thread.messages.filter { it.starredByMe && !it.deletedForMe && !it.deletedForEveryone }
    RdISubPage(bottom = 40.dp) {
        item { RdISubHeader("Starred messages", onBack) }
        if (starred.isEmpty()) {
            item {
                Text(
                    "No starred messages yet. Hold a message and tap Star.",
                    color = RdISub, fontSize = 13.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp), fontFamily = PoppinsFamily,)
            }
        } else {
            item {
                RdICardRow {
                    starred.forEachIndexed { idx, m ->
                        if (idx > 0) RdIDivider()
                        RdITwoLine(if (m.me) "You" else thread.displayName, replyQuoteLabel(m))
                    }
                }
            }
        }
    }
}

/** ROUND 95: Clear chat is destructive — it now asks first (both
 *  entry points: Privacy & safety and Options). */
@Composable
private fun RdIClearChatConfirm(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.clip(RoundedCornerShape(24.dp)).background(RdICard).padding(22.dp),
        ) {
            Text(
                "Clear this chat?", color = Color.White, fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold, fontFamily = InterTight,
            )
            Text(
                "Messages are removed from this device. This can't be undone.",
                color = RdISub, fontSize = 13.sp,
                modifier = Modifier.padding(top = 8.dp), fontFamily = PoppinsFamily,
            )
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RdIPill("Cancel", filled = false) { onDismiss() }
                RdIPill("Clear chat", filled = true) { onConfirm() }
            }
        }
    }
}

@Composable
private fun RdIPrivacyPage(thread: ChatThread, onBack: () -> Unit) {
    val blockedUids by AppState.blockedUids.collectAsState()
    val blocked = thread.person.uid in blockedUids
    var confirmClear by remember { mutableStateOf(false) }
    RdISubPage(bottom = 40.dp) {
        item { RdISubHeader("Privacy & safety", onBack) }
        item {
            RdICardRow {
                RdINavRow(if (blocked) "Unblock" else "Block", danger = true, chevron = false) {
                    if (blocked) {
                        AppState.repo.unblockUser(thread.person.uid)
                        AppState.toast("Unblocked")
                    } else {
                        AppState.repo.blockUser(thread.person.uid)
                        AppState.toast("Blocked")
                    }
                }
                RdIDivider()
                RdINavRow("Clear chat", "Removes messages from this device", danger = true, chevron = false) {
                    confirmClear = true
                }
            }
        }
    }
    if (confirmClear) {
        RdIClearChatConfirm(
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                AppState.repo.clearChat(thread.id)
                AppState.toast("Chat cleared")
            },
        )
    }
}

@Composable
private fun RdINicknamesPage(thread: ChatThread, onBack: () -> Unit) {
    var peerNick by remember(thread.id) { mutableStateOf(thread.nickname ?: "") }
    RdISubPage(bottom = 40.dp) {
        item { RdISubHeader("Nicknames", onBack) }
        item { RdISection("Nickname for ${thread.person.name}") }
        item {
            RdIField(peerNick, { peerNick = it }, placeholder = thread.person.name)
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                RdIPill("Save", filled = true) {
                    AppState.repo.setNickname(thread.id, peerNick)
                    AppState.toast("Nickname saved")
                }
            }
        }
        item { RdISection("Your nickname") }
        item {
            RdIField(thread.myNickname ?: "", {}, placeholder = "Not set", enabled = false)
        }
        item {
            Text(
                "Only ${thread.person.name} can set your nickname.",
                color = RdISub, fontSize = 12.5.sp,
                modifier = Modifier.padding(start = 4.dp), fontFamily = PoppinsFamily,)
        }
    }
}

@Composable
private fun RdIOptionsPage(thread: ChatThread, onBack: () -> Unit) {
    val startCall = rememberCallStarter()
    val mutedSet by ThreadMuteStore.muted.collectAsState()
    val muted = thread.id in mutedSet
    val blockedUids by AppState.blockedUids.collectAsState()
    val blocked = thread.person.uid in blockedUids
    var confirmClear by remember { mutableStateOf(false) }
    RdISubPage(bottom = 40.dp) {
        item { RdISubHeader("Options", onBack) }
        item {
            RdICardRow {
                RdINavRow("Voice call") { startCall(thread.id, false) }
                RdIDivider()
                RdIToggleRow("Mute", "Silences the unread dot for this chat", muted) {
                    ThreadMuteStore.setMuted(thread.id, it)
                }
                RdIDivider()
                RdINavRow("Clear chat", danger = true, chevron = false) {
                    confirmClear = true
                }
                RdIDivider()
                RdINavRow(if (blocked) "Unblock" else "Block", danger = true, chevron = false) {
                    if (blocked) {
                        AppState.repo.unblockUser(thread.person.uid)
                        AppState.toast("Unblocked")
                    } else {
                        AppState.repo.blockUser(thread.person.uid)
                        AppState.toast("Blocked")
                    }
                }
            }
        }
    }
    if (confirmClear) {
        RdIClearChatConfirm(
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                AppState.repo.clearChat(thread.id)
                AppState.toast("Chat cleared")
            },
        )
    }
}
