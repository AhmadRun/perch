package io.github.ahmadrun.perch

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import org.json.JSONObject
import kotlin.math.abs

/** This phone as a touchpad, keyboard and media remote for the laptop. */
object Remote {
    /** Null until the laptop answers. False means: the user must press Allow there. */
    var allowed by mutableStateOf<Boolean?>(null)
    var title by mutableStateOf(""); private set
    var artist by mutableStateOf(""); private set
    var playing by mutableStateOf(false); private set
    var volume by mutableStateOf<Int?>(null); private set
    var ringing by mutableStateOf(false)
    /** The volume buttons change slides while the Slides page is open. */
    var slides = false

    fun message(m: JSONObject) { title = m.optString("title"); artist = m.optString("artist"); playing = m.optBoolean("playing"); volume = if (m.optBoolean("muted")) 0 else m.optInt("volume") }
    private fun send(t: String, f: JSONObject.() -> Unit = {}) = Link.tell(JSONObject().put("t", t).apply(f))
    fun open(on: Boolean) { if (on) allowed = null; send("remote") { put("on", on) } }
    fun move(x: Float, y: Float) = send("m") { put("x", (x * 100).toInt() / 100.0); put("y", (y * 100).toInt() / 100.0) }
    fun scroll(x: Float, y: Float) = send("s") { put("x", (x * 100).toInt() / 100.0); put("y", (y * 100).toInt() / 100.0) }
    fun button(b: String, s: String = "click") = send("b") { put("b", b); put("s", s) }
    fun key(k: String, n: Int = 1) = send("key") { put("key", k); put("n", n) }
    fun type(t: String) = send("type") { put("text", t) }
    fun workspace(next: Boolean) = send("ws") { put("next", next) }
    fun media(what: String) = send("media") { put("do", what) }
    fun ring(on: Boolean) = send("ring-laptop") { put("on", on) }
    fun lock() = send("lock")

    /** Only the settings page: Android lets no normal app switch the hotspot itself. */
    fun hotspot(c: Context): Intent {
        val page = Intent(Intent.ACTION_MAIN).setClassName("com.android.settings", "com.android.settings.TetherSettings").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (page.resolveActivity(c.packageManager) != null) page else Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

@Composable
private fun Touchpad(modifier: Modifier) {
    val c = Link.colors; val feel = LocalHapticFeedback.current; val label = stringResource(R.string.touchpad)
    Box(modifier.background(c.side.c).border(1.dp, c.edge.c).semantics { contentDescription = label }.pointerInput(Unit) {
        val slop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(); down.consume()
            var most = 1; var way = 0f; var moved = false; var drag = false; var side = 0f; var switched = false; var last = down.uptimeMillis
            var restX = 0f; var restY = 0f
            while (true) {
                // Resting one finger still for a moment, then moving, drags like holding the button.
                val e = if (!moved && !drag && most == 1) withTimeoutOrNull(450L - (last - down.uptimeMillis).coerceAtMost(449)) { awaitPointerEvent() } else awaitPointerEvent()
                if (e == null) { drag = true; feel.performHapticFeedback(HapticFeedbackType.LongPress); Remote.button("left", "down"); continue }
                val on = e.changes.filter { it.pressed }
                last = e.changes.maxOf { it.uptimeMillis }
                if (on.isEmpty()) { e.changes.forEach { it.consume() }; break }
                most = maxOf(most, on.size)
                val x = on.map { it.positionChange().x }.average().toFloat(); val y = on.map { it.positionChange().y }.average().toFloat()
                e.changes.forEach { it.consume() }
                way += abs(x) + abs(y)
                if (!moved && way > slop) moved = true
                if (!moved && !drag) continue
                when {
                    most == 1 -> {
                        // Slow moves are exact, quick ones go far.
                        val speed = (abs(x) + abs(y)) / density; val k = (0.9f + speed * 0.09f).coerceAtMost(3.2f) / density
                        restX += x * k; restY += y * k
                        if (abs(restX) + abs(restY) >= 0.3f) { Remote.move(restX, restY); restX = 0f; restY = 0f }
                    }
                    most == 2 -> Remote.scroll(-x / density * 1.2f, -y / density * 1.2f)
                    else -> { side += x; if (!switched && abs(side) > 60 * density) { switched = true; Remote.workspace(side > 0); feel.performHapticFeedback(HapticFeedbackType.LongPress) } }
                }
            }
            if (drag) Remote.button("left", "up")
            else if (!moved && last - down.uptimeMillis < 450) Remote.button(if (most == 1) "left" else if (most == 2) "right" else "middle")
        }
    }.padding(24.dp), Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            T(stringResource(R.string.touchpad), 15, align = TextAlign.Center); Spacer(Modifier.height(6.dp))
            T(stringResource(R.string.touchpad_more), 13, color = c.mut, align = TextAlign.Center)
        }
    }
}

/** Sends what changes while typing, so word suggestions and corrections arrive too. */
@Composable
private fun Typing(modifier: Modifier) {
    var text by remember { mutableStateOf("") }
    Input(text, stringResource(R.string.type_here), modifier, action = ImeAction.Send, onSend = { Remote.key("Return"); text = "" }) { new ->
        val same = text.commonPrefixWith(new).length
        val gone = text.codePointCount(same, text.length)
        if (gone > 0) Remote.key("BackSpace", gone)
        if (new.length > same) Remote.type(new.substring(same))
        text = new.takeLast(400)
    }
}

@Composable
private fun RowScope.Small(name: Int, main: Boolean = false, icon: String? = null, onClick: () -> Unit) = Action(stringResource(name), Modifier.weight(1f), main = main, size = 14, icon = icon, onClick = onClick)

@Composable
fun RemotePage() {
    val c = Link.colors; var part by remember { mutableIntStateOf(0) }
    LifecycleStartEffect(Link.connected) { if (Link.connected) Remote.open(true); onStopOrDispose { Remote.open(false) } }
    DisposableEffect(part) { Remote.slides = part == 2; onDispose { Remote.slides = false } }
    val names = listOf(stringResource(R.string.f_touchpad), stringResource(R.string.f_media), stringResource(R.string.f_slides)); val asked = Remote.allowed == false
    Place(listOf("~", laptopName(), stringResource(R.string.f_remote), names[part]), { Nav.at = "" }, if (part == 1) stringResource(if (Remote.playing) R.string.playing else R.string.paused) else stringResource(R.string.f_remote), head = { Parts(names, part) { part = it } }, scroll = false, keys = {
        Small(if (Remote.ringing) R.string.ring_laptop_stop else R.string.ring_laptop, Remote.ringing, "ring") { Remote.ring(!Remote.ringing) }; Small(R.string.lock_laptop, icon = "lock") { Remote.lock() }
    }) {
        if (!Link.connected) { Note(stringResource(R.string.not_connected)); return@Place }
        if (asked) { Note(stringResource(R.string.remote_allow_more), c.ink); Line("lock", stringResource(R.string.remote_allow), stringResource(R.string.again), on = true) { Remote.open(true) }; return@Place }
        when (part) {
            0 -> Column(Modifier.fillMaxSize().padding(14.dp, 14.dp, 14.dp, 0.dp)) {
                Touchpad(Modifier.fillMaxWidth().weight(1f))
                Row { Small(R.string.click_left) { Remote.button("left") }; Small(R.string.click_right) { Remote.button("right") } }
                Spacer(Modifier.height(10.dp)); Typing(Modifier.fillMaxWidth()); Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Small(R.string.key_esc) { Remote.key("Escape") }; Small(R.string.key_tab) { Remote.key("Tab") }; Small(R.string.key_enter) { Remote.key("Return") } }
            }
            1 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Column(Modifier.fillMaxWidth().padding(14.dp).background(c.side.c).border(1.dp, c.edge.c).padding(18.dp, 24.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
                    Icon(if (Remote.playing) "play" else "pause", if (Remote.playing) c.acc else c.icon, 72, 1.4f); Spacer(Modifier.height(10.dp))
                    T(Remote.title.ifEmpty { stringResource(R.string.media_none) }, 20, weight = 700, color = c.strong, align = TextAlign.Center, lines = 2); T(Remote.artist.ifEmpty { stringResource(R.string.media_where) }, 14, color = c.mut, align = TextAlign.Center)
                }
                val before = stringResource(R.string.media_prev); val after = stringResource(R.string.media_next)
                Row(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp)) {
                    Action("", Modifier.weight(1f).semantics { contentDescription = before }, main = false, icon = "prev") { Remote.media("prev") }
                    Action(stringResource(if (Remote.playing) R.string.pause else R.string.play), Modifier.weight(1.4f), icon = if (Remote.playing) "pause" else "play") { Remote.media("play") }
                    Action("", Modifier.weight(1f).semantics { contentDescription = after }, main = false, icon = "next") { Remote.media("next") }
                }
                Label(stringResource(R.string.l_volume), "${Remote.volume ?: 0}%"); Usage((Remote.volume ?: 0) / 100f, Modifier.padding(horizontal = 14.dp))
                Row(Modifier.padding(14.dp), Arrangement.spacedBy(8.dp)) { Small(R.string.quieter) { Remote.media("down") }; Small(R.string.mute) { Remote.media("mute") }; Small(R.string.louder) { Remote.media("up") } }
            }
            else -> Column(Modifier.fillMaxSize().padding(14.dp, 14.dp, 14.dp, 0.dp), Arrangement.spacedBy(8.dp)) {
                Action(stringResource(R.string.slide_next), Modifier.fillMaxWidth().weight(1f), size = 24, icon = "next") { Remote.key("Right") }
                Action(stringResource(R.string.slide_back), Modifier.fillMaxWidth().height(90.dp), main = false, icon = "prev") { Remote.key("Left") }
                T(stringResource(R.string.slide_more), 13, color = c.mut)
            }
        }
    }
}
