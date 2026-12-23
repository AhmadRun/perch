package io.github.ahmadrun.perch

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** Which folder is open. Empty is home. */
object Nav {
    var at by mutableStateOf("")
    /** Files chosen for sending, before the user presses Send. */
    var picked by mutableStateOf<List<Pair<Uri, Item>>>(emptyList())
}
/** The last files that went over, by name only. */
object Sent {
    class One(val name: String, val count: Int, val out: Boolean, val time: Long)
    var list by mutableStateOf<List<One>>(emptyList()); private set
    private lateinit var prefs: android.content.SharedPreferences
    fun open(c: Context) {
        prefs = c.getSharedPreferences("sent", Context.MODE_PRIVATE)
        runCatching { JSONArray(prefs.getString("list", "[]")) }.getOrNull()?.let { a -> list = (0 until a.length()).map { a.getJSONObject(it) }.map { One(it.getString("n"), it.getInt("c"), it.getBoolean("o"), it.getLong("t")) } }
    }
    fun add(m: Moving) {
        list = (listOf(One(m.name, m.count, m.out, System.currentTimeMillis())) + list).take(8)
        prefs.edit().putString("list", JSONArray().apply { list.forEach { put(JSONObject().put("n", it.name).put("c", it.count).put("o", it.out).put("t", it.time)) } }.toString()).apply()
    }
    fun forget() { list = emptyList(); prefs.edit().clear().apply() }
}

@Composable
fun laptopName() = Link.laptop?.name ?: "omarchy"
@Composable
fun items(n: Int) = pluralStringResource(R.plurals.items, n, n.toString())
fun iconOf(name: String) = if (name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "mp4", "mkv", "webm", "mov")) "photo" else "file"

private class Folder(val at: String, val icon: String, val name: Int, val end: String = "")

@Composable
fun HomePage() {
    val context = LocalContext.current; val c = Link.colors
    val prefs = remember { context.getSharedPreferences("look", Context.MODE_PRIVATE) }
    var rows by remember { mutableStateOf(prefs.getBoolean("rows", false)) }
    fun show(r: Boolean) { rows = r; prefs.edit().putBoolean("rows", r).apply() }
    val rules = Rules.list.count { it.on }
    val all = listOf(Folder("send", "send", R.string.f_send), Folder("clipboard", "clip", R.string.f_clipboard, if (Link.clips.isEmpty()) "" else "${Link.clips.size}"), Folder("notifications", "bell", R.string.f_notifications),
        Folder("remote", "pad", R.string.f_remote), Folder("photos", "photo", R.string.f_photos), Folder("plugins", "plug", R.string.f_plugins, Extensions.list?.size?.toString().orEmpty()),
        Folder("store", "bag", R.string.f_store), Folder("rules", "bolt", R.string.f_rules, if (rules == 0) "" else "$rules"), Folder("settings", "tune", R.string.f_settings))
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { l -> if (l.isNotEmpty()) { Nav.picked = l.map { it to Files.describe(it) }; Nav.at = "send" } }
    fun go(f: Folder) { if (f.at == "photos") { if (Link.connected) photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) } else Nav.at = f.at }
    // The folder used last is the selected one, like the cursor in a file manager.
    val last = remember { prefs.getString("last", "send") }
    val open = { f: Folder -> prefs.edit().putString("last", f.at).apply(); go(f) }
    Place(listOf("~", laptopName()), null, items(all.size), tools = {
        for ((r, icon, say) in listOf(Triple(false, "grid", R.string.as_grid), Triple(true, "list", R.string.as_list))) {
            val name = stringResource(say)
            Box(Modifier.size(46.dp, 48.dp).clickable(role = Role.Tab) { show(r) }.semantics { contentDescription = name; selected = rows == r }, Alignment.Center) { Icon(icon, if (rows == r) c.strong else c.icon, 19) }
        }
    }) {
        Column(Modifier.fillMaxWidth().background(c.side.c).padding(14.dp), Arrangement.spacedBy(10.dp)) {
            FetchBlock()
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) { T(stringResource(Link.state), 13, Modifier.weight(1f), color = c.mut); Link.battery?.let { T(stringResource(if (Link.charging) R.string.battery_charging else R.string.battery, it), 13) } }
            Usage((Link.battery ?: 0) / 100f)
        }
        Rule()
        Todo()
        Files.moving?.let { Progress(it) }
        if (rows) Column(Modifier.padding(vertical = 6.dp)) { all.forEach { f -> Line(f.icon, stringResource(f.name), f.end, on = f.at == last) { open(f) } } }
        else Column(Modifier.padding(6.dp)) { all.chunked(3).forEach { r -> Row(Modifier.fillMaxWidth()) { r.forEach { f ->
            val on = f.at == last
            Column(Modifier.weight(1f).height(104.dp).then(if (on) Modifier.background(c.sel.c).border(1.dp, c.acc.c) else Modifier).clickable(role = Role.Button) { open(f) }, Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                Icon(f.icon, if (on) c.acc else c.icon, 44, 1.7f); T(stringResource(f.name), 13, color = if (on) c.strong else c.ink, align = TextAlign.Center, lines = 1)
            }
        } } } }
        Rule()
        Pinned { Nav.at = "plugins"; Extensions.part = 0 }
        if (Sent.list.isNotEmpty()) {
            Label(stringResource(R.string.l_recent))
            Sent.list.take(4).forEach { s -> Line(iconOf(s.name), if (s.count == 1) s.name else s.name + " +${s.count - 1}", clock(s.time, false), stringResource(if (s.out) R.string.move_sent else R.string.move_saved)) }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
fun Progress(m: Moving) {
    val c = Link.colors; val context = LocalContext.current
    Column(Modifier.fillMaxWidth().background(c.sel.c).border(1.dp, c.acc.c).padding(14.dp), Arrangement.spacedBy(8.dp)) {
        T(stringResource(moveWords(m)), 15, weight = 700, color = c.strong); T(fileText(context, m.name, m.count, m.size), 13, color = c.ink)
        if (m.state == Move.Moving && m.done == 0L && Link.bluetooth) T(stringResource(R.string.direct_wait), 13)
        if (m.state == Move.Moving && m.size != null && m.size > 0) Usage(m.done.toFloat() / m.size)
        Action(stringResource(if (m.active) R.string.cancel else R.string.done), Modifier.fillMaxWidth(), main = false) { Files.stop(true) }
    }
}

@Composable
fun SendPage() {
    val context = LocalContext.current; val c = Link.colors
    fun more(l: List<Uri>) { if (l.isNotEmpty()) Nav.picked = (Nav.picked + l.map { it to Files.describe(it) }).distinctBy { it.first }.take(500) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { more(it) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(100)) { more(it) }
    val n = Nav.picked.size; val busy = Files.moving?.active == true
    Place(listOf("~", laptopName(), stringResource(R.string.f_send)), { Nav.picked = emptyList(); Nav.at = "" }, items(n), keys = {
        if (n > 0 && Link.connected && !busy) Action(stringResource(R.string.send_n, items(n)), Modifier.weight(1f), icon = "send") { LinkService.send(context, Nav.picked.map { it.first }); Nav.picked = emptyList(); Nav.at = "" }
        else Action(stringResource(if (!Link.connected) R.string.not_connected else if (busy) R.string.busy else R.string.choose_first), Modifier.weight(1f), main = false) {}
    }) {
        Label(stringResource(R.string.l_choose))
        Line("folder", stringResource(R.string.pick_files)) { files.launch(arrayOf("*/*")) }
        Line("photo", stringResource(R.string.pick_photos)) { photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }
        if (n > 0) {
            Label(stringResource(R.string.l_chosen), stringResource(R.string.tap_remove))
            Nav.picked.forEach { p -> Line(iconOf(p.second.name), p.second.name, p.second.size?.let { android.text.format.Formatter.formatShortFileSize(context, it) } ?: "", on = true) { Nav.picked = Nav.picked - p } }
        } else Note(stringResource(R.string.send_hint))
    }
}

@Composable
fun Incoming(a: Ask) {
    val context = LocalContext.current; val c = Link.colors
    Place(listOf("~", laptopName(), stringResource(R.string.f_incoming)), { Files.answer(a.id, false) }, items(a.items.size), keys = {
        Action(stringResource(R.string.refuse), Modifier.weight(1f), main = false) { Files.answer(a.id, false) }; Action(stringResource(R.string.save), Modifier.weight(1f), icon = "check") { Files.answer(a.id, true) }
    }) {
        Box(Modifier.fillMaxWidth().padding(14.dp).height(200.dp).background(c.side.c).border(1.dp, c.edge.c), Alignment.Center) { Icon(iconOf(a.items[0].name), c.icon, 104, 1.2f) }
        Box(Modifier.padding(horizontal = 14.dp)) { Title(stringResource(R.string.save_ask, laptopName())) }
        Label(stringResource(R.string.l_files), a.size?.let { android.text.format.Formatter.formatShortFileSize(context, it) } ?: "")
        a.items.take(40).forEach { Line(iconOf(it.name), it.name, it.size?.let { s -> android.text.format.Formatter.formatShortFileSize(context, s) } ?: "") }
        if (a.items.size > 40) Note("+${a.items.size - 40}")
        Note(stringResource(R.string.save_where))
    }
}

@Composable
fun ClipPage() {
    val context = LocalContext.current; val c = Link.colors
    var said by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(said) { if (said != null) { delay(2500); said = null } }
    Place(listOf("~", laptopName(), stringResource(R.string.f_clipboard)), { Nav.at = "" }, items(Link.clips.size), keys = { Action(stringResource(said ?: R.string.clip_send_long), Modifier.weight(1f), icon = "send") { said = Link.sendClipboard(context) } }) {
        val first = Link.clips.firstOrNull()
        if (first == null) Note(stringResource(R.string.clip_none)) else {
            Label(stringResource(if (first.mine) R.string.clip_mine else R.string.clip_theirs), clock(first.time, false))
            Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp).background(c.sel.c).border(1.dp, c.acc.c).clickable(role = Role.Button) { Link.copyAgain(first.text); said = R.string.copied }.padding(14.dp)) { T(first.text.take(400), 15, color = c.strong) }
            if (Link.clips.size > 1) Label(stringResource(R.string.l_earlier), stringResource(R.string.tap_copy))
            Link.clips.drop(1).forEach { i -> Line("clip", i.text.replace(Regex("\\s+"), " ").take(160), clock(i.time, false), stringResource(if (i.mine) R.string.clip_mine else R.string.clip_theirs)) { Link.copyAgain(i.text); said = R.string.copied } }
        }
        Label(stringResource(R.string.l_options))
        Check("laptop", stringResource(R.string.clip_auto), Link.wantClips) { Link.wantClips(!Link.wantClips) }
        Note(stringResource(R.string.clip_auto_more))
    }
}

@Composable
fun NotesPage() {
    val context = LocalContext.current
    val on = Notes.apps.entries.sortedBy { it.value.lowercase() }.filter { it.key !in Notes.off }; val off = Notes.apps.entries.sortedBy { it.value.lowercase() }.filter { it.key in Notes.off }
    Place(listOf("~", laptopName(), stringResource(R.string.f_notifications)), { Nav.at = "" }, items(Notes.apps.size)) {
        if (!Notes.allowed(context)) { Note(stringResource(R.string.notes_ask_more)); Line("tune", stringResource(R.string.notes_ask), ">") { Nav.at = "settings" }; return@Place }
        if (on.isNotEmpty()) { Label(stringResource(R.string.l_sent)); on.forEach { Check("bell", it.value, true) { Notes.turn(it.key) } } }
        if (off.isNotEmpty()) { Label(stringResource(R.string.l_stays)); off.forEach { Check("lock", it.value, false) { Notes.turn(it.key) } } }
        Note(stringResource(if (Notes.apps.isEmpty()) R.string.notes_none else R.string.notes_more))
    }
}
