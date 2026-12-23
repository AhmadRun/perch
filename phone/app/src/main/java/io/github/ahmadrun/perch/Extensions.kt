package io.github.ahmadrun.perch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import org.json.JSONArray
import org.json.JSONObject

class ExtSetting(val key: String, val type: String, val label: String, val more: String, val options: List<String>, val min: Double?, val max: Double?, val step: Double, val value: Any?)
class ExtCommand(val target: String, val name: String, val arg: String?)
class Extension(val id: String, val name: String, val text: String, val on: Boolean, val canDisable: Boolean, val settings: List<ExtSetting>, val commands: List<ExtCommand>)

/** Every plugin on the laptop, also ones installed tomorrow. The laptop describes them, this phone draws the page. */
object Extensions {
    /** Which part of the Plugins page was open, so Back returns there. */
    var part by mutableIntStateOf(0)
    var list by mutableStateOf<List<Extension>?>(null); private set
    var allowed by mutableStateOf(true); private set
    var open by mutableStateOf<String?>(null)
    /** The last answer: plugin id, text, and if it worked. */
    var said by mutableStateOf<Triple<String, String, Boolean>?>(null)
    var busy by mutableStateOf(false); private set

    private fun <T> JSONArray?.all(f: (JSONObject) -> T) = this?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map(f) }.orEmpty()
    private fun JSONObject.text(k: String) = if (isNull(k)) null else optString(k)
    private fun JSONObject.number(k: String) = if (isNull(k)) null else optDouble(k)

    fun message(m: JSONObject) {
        busy = false
        if (m.optString("t") == "ext-said") { said = Triple(m.optString("id"), m.optString("text"), m.optBoolean("ok")); return }
        allowed = m.optBoolean("allowed")
        list = m.optJSONArray("list").all { p -> Extension(p.optString("id"), p.optString("name"), p.optString("text"), p.optBoolean("on"), p.optBoolean("can_disable"),
            p.optJSONArray("settings").all { s -> ExtSetting(s.optString("key"), s.optString("type"), s.optString("label"), s.optString("more"),
                s.optJSONArray("options")?.let { o -> (0 until o.length()).map(o::optString) }.orEmpty(), s.number("min"), s.number("max"), s.number("step") ?: 1.0, s.opt("value").takeIf { it != JSONObject.NULL }) },
            p.optJSONArray("commands").all { c -> ExtCommand(c.optString("target"), c.optString("name"), c.text("arg")) }) }
    }
    private fun send(t: String, f: JSONObject.() -> Unit = {}) { busy = true; said = null; Link.tell(JSONObject().put("t", t).apply(f)) }
    fun ask() = send("exts")
    fun set(id: String, key: String, value: Any) = send("ext-set") { put("id", id); put("key", key); put("value", value) }
    fun run(id: String, c: ExtCommand, arg: String?) = send("ext-run") { put("id", id); put("target", c.target); put("name", c.name); if (arg != null) put("arg", arg) }
    fun turn(id: String, on: Boolean) = send("ext-on") { put("id", id); put("on", on) }
}

/** "cycleAnc" becomes "Cycle anc". */
private fun words(name: String) = name.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace('_', ' ').replace('-', ' ').lowercase().replaceFirstChar { it.uppercase() }

/** Names in the style of files: "JBL Control" becomes "jbl-control". */
private fun fileName(n: String) = n.trim().lowercase().replace(Regex("\\s+"), "-")

@Composable
fun ExtensionList() {
    val c = Link.colors
    if (!Link.connected) { Note(stringResource(R.string.not_connected)); return }
    if (!Extensions.allowed) { Note(stringResource(R.string.exts_allow), c.ink); Line("lock", stringResource(R.string.remote_allow), stringResource(R.string.again), on = true) { Extensions.ask() }; return }
    val list = Extensions.list
    if (list == null) { Note(stringResource(R.string.loading)); return }
    for (on in listOf(true, false)) { val l = list.filter { it.on == on }; if (l.isNotEmpty()) {
        Label(stringResource(if (on) R.string.on else R.string.off), "${l.size}")
        l.forEach { p -> Line("folder", fileName(p.name), stringResource(if (on) R.string.on else R.string.off).lowercase(), dim = !on) { Extensions.said = null; Extensions.open = p.id } }
    } }
}

@Composable
private fun Field(start: String, hint: String, button: String, onSend: (String) -> Unit) {
    var text by remember(start) { mutableStateOf(start) }
    Row(Modifier.fillMaxWidth().padding(14.dp, 2.dp, 14.dp, 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) { Input(text, hint, Modifier.weight(1f), onSend = { onSend(text) }) { text = it.take(300) }; Action(button, main = false, size = 14) { onSend(text) } }
}

@Composable
private fun Setting(id: String, s: ExtSetting) {
    val c = Link.colors
    if (s.type == "boolean") { Check("tune", s.label, s.value == true, s.more) { Extensions.set(id, s.key, s.value != true) }; return }
    Line("tune", s.label, if (s.type == "string") "" else s.value?.toString().orEmpty(), s.more, endColor = c.acc)
    when (s.type) {
        "enum" -> s.options.chunked(3).forEach { row -> Row(Modifier.fillMaxWidth().padding(14.dp, 0.dp, 14.dp, 6.dp), Arrangement.spacedBy(6.dp)) {
            row.forEach { o -> val on = o == s.value?.toString(); Action(o, Modifier.weight(1f), main = on, size = 13) { if (!on) Extensions.set(id, s.key, o) } }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        } }
        "integer", "number" -> {
            val now = (s.value as? Number)?.toDouble() ?: 0.0; val whole = s.type == "integer"
            fun send(n: Double) { val x = n.coerceIn(s.min ?: -1e9, s.max ?: 1e9); if (x != now) Extensions.set(id, s.key, if (whole) x.toLong() else Math.round(x * 1000) / 1000.0) }
            Row(Modifier.fillMaxWidth().padding(14.dp, 0.dp, 14.dp, 8.dp), Arrangement.spacedBy(8.dp)) { Action("-", Modifier.weight(1f), main = false) { send(now - s.step) }; Action("+", Modifier.weight(1f), main = false) { send(now + s.step) } }
        }
        else -> Field(s.value?.toString().orEmpty(), s.label, stringResource(R.string.save)) { Extensions.set(id, s.key, it) }
    }
}

@Composable
fun ExtensionPage(id: String) {
    val c = Link.colors; val p = Extensions.list?.firstOrNull { it.id == id }
    if (p == null) { LaunchedEffect(Unit) { Extensions.open = null }; return }
    val said = Extensions.said?.takeIf { it.first == id }
    val line = if (Extensions.busy) stringResource(R.string.press_working) else if (said == null) items(p.commands.size + p.settings.size) else if (!said.third) stringResource(R.string.press_failed) else said.second.ifBlank { stringResource(R.string.done) }
    Place(listOf("~", stringResource(R.string.f_plugins), fileName(p.name)), { Extensions.open = null }, line, stringResource(if (p.on) R.string.on else R.string.off).lowercase(), keys = if (!p.on || p.canDisable) ({
        Action(stringResource(if (p.on) R.string.ext_off else R.string.ext_on), Modifier.weight(1f), main = !p.on) { if (!Extensions.busy) Extensions.turn(id, !p.on) }
    }) else null) {
        if (p.text.isNotBlank()) { Note(p.text); Rule() }
        if (said?.third == false && said.second.isNotBlank()) Note(said.second, c.bad)
        if (p.commands.isNotEmpty()) Label(stringResource(R.string.ext_do))
        p.commands.filter { it.arg == null }.forEach { a -> Line("play", words(a.name).lowercase()) { if (!Extensions.busy) Extensions.run(id, a, null) } }
        p.commands.filter { it.arg != null }.forEach { a -> Line("play", words(a.name).lowercase(), words(a.arg!!).lowercase()); Field("", words(a.arg).lowercase(), stringResource(R.string.ext_send)) { if (!Extensions.busy) Extensions.run(id, a, it) } }
        if (p.settings.isNotEmpty()) Label(stringResource(R.string.ext_settings))
        p.settings.forEach { Setting(id, it) }
        if (p.commands.isEmpty() && p.settings.isEmpty()) Note(stringResource(R.string.ext_nothing))
        Spacer(Modifier.height(10.dp))
    }
}
