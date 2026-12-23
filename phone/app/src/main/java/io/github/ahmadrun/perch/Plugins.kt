package io.github.ahmadrun.perch

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Words in some languages. The app picks the one the phone uses. */
class Words(private val all: Map<String, String>) {
    fun get(lang: String) = all[lang] ?: all["en"] ?: all.values.firstOrNull().orEmpty()
    companion object { fun read(j: JSONObject?) = Words(j?.keys()?.asSequence()?.associateWith { j.optString(it) }.orEmpty()) }
}
class Moment(val name: Words, val at: Long, val minor: Boolean, val sound: String?)
sealed interface Card { val id: String; val title: Words }
/** A card with moments in time, such as prayers. The app counts down by itself, so the laptop may be off. */
class TimesCard(override val id: String, override val title: Words, val note: Words, val h12: Boolean, val remind: Int?, val items: List<Moment>) : Card
class Press(val name: Words, val action: String, val value: String, val on: Boolean, val sure: Words?)
class Line(val title: Words, val text: Words, val at: Long?, val bold: Boolean, val action: String?, val value: String)
/** A card with live values and buttons. The buttons need the laptop. */
class PanelCard(override val id: String, override val title: Words, val note: Words, val big: String?, val copy: Boolean, val until: Long?, val text: Words,
    val meters: List<Pair<Words, Int>>, val choices: List<Press>, val buttons: List<Press>, val rows: List<Line>) : Card
class Page(val title: Words, val note: Words, val text: Words)

object Plugins {
    var cards by mutableStateOf<List<Card>>(emptyList()); private set
    val times get() = cards.filterIsInstance<TimesCard>()
    var page by mutableStateOf<Page?>(null)
    /** The card whose button is working now, and the one whose button failed. */
    var working by mutableStateOf<String?>(null); private set
    var failed by mutableStateOf<String?>(null); private set
    var why by mutableStateOf(""); private set
    /** True while an azan is playing. */
    var sounding by mutableStateOf(false)
    private lateinit var app: Context
    private var asked = emptySet<String>()
    var hidden by mutableStateOf<Set<String>>(emptySet()); private set
    private lateinit var prefs: SharedPreferences

    fun open(c: Context) {
        app = c.applicationContext
        prefs = c.getSharedPreferences("plugins", Context.MODE_PRIVATE)
        offs = prefs.getStringSet("offs", null)?.toSet().orEmpty()
        hidden = prefs.getStringSet("hidden", null)?.toSet().orEmpty()
        prefs.getString("cards", null)?.let { t -> runCatching { cards = read(JSONArray(t)) } }
        Alerts.plan(c)
    }

    /** Switches of a card: alert, sound, quiet, remind. All start on. */
    private var offs by mutableStateOf<Set<String>>(emptySet())
    fun on(id: String, what: String) = "$id/$what" !in offs
    fun turn(id: String, what: String) { val k = "$id/$what"; offs = if (k in offs) offs - k else offs + k; prefs.edit().putStringSet("offs", offs).apply(); Alerts.plan(app) }

    private fun dir() = java.io.File(app.filesDir, "sounds").apply { mkdirs() }
    private val shape = Regex("[0-9a-f]{64}")
    fun soundFile(hash: String?) = hash?.takeIf { it.matches(shape) }?.let { java.io.File(dir(), it) }?.takeIf { it.isFile }
    /** Asks the laptop once for each azan file that is not here yet, and removes ones no longer used. */
    fun sounds() {
        val want = times.flatMap { it.items }.mapNotNull { it.sound }.filter { it.matches(shape) }.toSet()
        if (Link.connected) (want.filter { soundFile(it) == null }.toSet() - asked).forEach { asked = asked + it; Link.tell(JSONObject().put("t", "sound").put("hash", it)) }
        if (want.isNotEmpty()) dir().listFiles()?.filter { it.name.matches(shape) && it.name !in want }?.forEach { it.delete() }
    }
    fun askAgain() { asked = emptySet() }
    /** Saves a sound from the laptop, only if its content really has the asked name. */
    fun saveSound(hash: String, i: java.io.InputStream): Boolean {
        if (hash !in asked || !hash.matches(shape)) return false
        val part = java.io.File(dir(), "$hash.part"); val sum = java.security.MessageDigest.getInstance("SHA-256"); var size = 0
        try {
            val d = java.io.DataInputStream(i.buffered(65_536)); val buf = ByteArray(256 * 1024)
            part.outputStream().use { o -> while (true) { val n = d.readInt(); if (n == 0) break; size += n; if (n < 0 || n > buf.size || size > 20_000_000) return false; d.readFully(buf, 0, n); sum.update(buf, 0, n); o.write(buf, 0, n) } }
            return sum.digest().joinToString("") { "%02x".format(Locale.ROOT, it) } == hash && part.renameTo(java.io.File(dir(), hash))
        } finally { part.delete() }
    }

    fun press(id: String, action: String, value: String) {
        if (!Link.connected || working != null) return
        working = id; failed = null; why = ""
        Link.tell(JSONObject().put("t", "card-do").put("id", id).put("action", action).put("value", value))
        Link.io.schedule({ Link.ui { if (working == id) { working = null; failed = id } } }, 35, java.util.concurrent.TimeUnit.SECONDS)
    }
    fun open(j: JSONObject) { working = null; page = Page(Words.read(j.optJSONObject("title")), Words.read(j.optJSONObject("note")), Words.read(j.optJSONObject("text"))) }
    fun fail(id: String, text: String) { working = null; failed = id; why = text.take(120) }
    fun message(m: JSONObject) {
        val list = m.optJSONArray("list") ?: return
        val new = runCatching { read(list) }.getOrNull() ?: return
        cards = new; working = null; prefs.edit().putString("cards", list.toString()).apply()
        sounds(); Alerts.plan(app)
    }
    fun forget() { cards = emptyList(); prefs.edit().remove("cards").apply(); Alerts.plan(app) }
    fun pin(id: String) { hidden = if (id in hidden) hidden - id else hidden + id; prefs.edit().putStringSet("hidden", hidden).apply() }

    private fun read(a: JSONArray) = (0 until minOf(a.length(), 30)).mapNotNull { a.optJSONObject(it) }.mapNotNull { c -> when (c.optString("kind")) { "times" -> times(c); "panel" -> panel(c); else -> null } }
    private fun <T : Any> list(a: JSONArray?, f: (JSONObject) -> T) = a?.let { l -> (0 until minOf(l.length(), 40)).mapNotNull { l.optJSONObject(it) }.map(f) }.orEmpty()
    private fun press(j: JSONObject) = Press(Words.read(j.optJSONObject("name")), j.getString("action"), j.optString("value"), j.optBoolean("on") || j.optBoolean("main"), j.optJSONObject("sure")?.let(Words::read))
    private fun JSONObject.time(k: String) = optLong(k, 0).takeIf { it > 0 }
    private fun panel(c: JSONObject) = PanelCard(c.getString("id"), Words.read(c.optJSONObject("title")), Words.read(c.optJSONObject("note")), if (c.isNull("big")) null else c.optString("big"), c.optBoolean("copy"),
        c.time("until"), Words.read(c.optJSONObject("text")), list(c.optJSONArray("meters")) { Words.read(it.optJSONObject("name")) to it.optInt("percent").coerceIn(0, 100) },
        list(c.optJSONArray("choices"), ::press), list(c.optJSONArray("buttons"), ::press),
        list(c.optJSONArray("rows")) { Line(Words.read(it.optJSONObject("title")), Words.read(it.optJSONObject("text")), it.time("at"), it.optBoolean("bold"), if (it.isNull("action")) null else it.optString("action"), it.optString("value")) })
    private fun times(c: JSONObject): TimesCard {
        val i = c.getJSONArray("items")
        return TimesCard(c.getString("id"), Words.read(c.optJSONObject("title")), Words.read(c.optJSONObject("note")), c.optBoolean("h12"), if (c.isNull("remind")) null else c.optInt("remind").coerceIn(0, 120),
            (0 until minOf(i.length(), 400)).map { n -> i.getJSONObject(n).let { Moment(Words.read(it.optJSONObject("name")), it.getLong("at"), it.optBoolean("minor"), if (it.isNull("sound")) null else it.optString("sound")) } }.sortedBy { it.at })
    }
}

@Composable
private fun lang() = LocalConfiguration.current.locales[0].language

/** The clock of the cards. It moves only while a card is on the screen, exactly when the minute changes. */
@Composable
private fun now(): Long {
    var t by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(60_000 - System.currentTimeMillis() % 60_000 + 20); t = System.currentTimeMillis() } }
    return t
}
@Composable
fun clock(at: Long, h12: Boolean) = SimpleDateFormat(if (h12) "h:mm a" else "HH:mm", if (lang() == "ar") Locale.forLanguageTag("ar-u-nu-latn") else Locale.ENGLISH).format(Date(at))
@Composable
private fun left(ms: Long): String {
    val min = ((ms + 59_999) / 60_000).toInt()
    return if (min >= 60) stringResource(R.string.in_hours, min / 60, min % 60) else stringResource(R.string.in_minutes, min)
}

/** A times card, such as prayers: the next one big, the day below. */
@Composable
private fun Times(card: TimesCard) {
    val c = Link.colors; val l = lang(); val t = now(); val context = LocalContext.current
    val next = card.items.firstOrNull { !it.minor && it.at > t }
    if (next == null) { Label(card.title.get(l)); Note(stringResource(R.string.card_old)); return }
    // The day of the next moment: after the last one tonight it already shows tomorrow.
    val from = Calendar.getInstance().apply { timeInMillis = next.at; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
    val start = from.timeInMillis; from.add(Calendar.DAY_OF_MONTH, 1)
    val before = card.items.lastOrNull { !it.minor && it.at <= t }?.at
    Column(Modifier.fillMaxWidth().background(c.side.c).padding(14.dp, 16.dp), Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { T(card.title.get(l), 13, color = c.mut); T(card.note.get(l), 13, color = c.mut) }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) { T(next.name.get(l), 26, Modifier.weight(1f), 700, c.strong, lines = 1); T(clock(next.at, card.h12), if (card.h12) 28 else 38, weight = 700, color = c.pin) }
        if (before != null) Usage((t - before).toFloat() / (next.at - before))
        T(left(next.at - t), 13)
    }
    Rule()
    card.items.filter { !it.minor && it.at >= start && it.at < from.timeInMillis }.take(12).forEach { Line("moon", it.name.get(l), clock(it.at, card.h12), on = it === next) }
    Label(stringResource(R.string.l_options))
    if (card.remind != null) {
        Check("bell", stringResource(R.string.azan_alert), Plugins.on(card.id, "alert")) { Plugins.turn(card.id, "alert") }
        if (Plugins.on(card.id, "alert")) {
            Check("ring", stringResource(R.string.azan_sound), Plugins.on(card.id, "sound"), stringResource(R.string.azan_sound_more)) { Plugins.turn(card.id, "sound") }
            if (Plugins.on(card.id, "sound")) Check("lock", stringResource(R.string.azan_quiet), Plugins.on(card.id, "quiet"), stringResource(R.string.azan_quiet_more)) { Plugins.turn(card.id, "quiet") }
            if (card.remind > 0) Check("clock", stringResource(R.string.azan_remind, card.remind), Plugins.on(card.id, "remind")) { Plugins.turn(card.id, "remind") }
            var trying by remember { mutableStateOf(false) }
            LaunchedEffect(trying) { if (trying) { delay(6000); trying = false } }
            Line("play", stringResource(if (trying) R.string.azan_trying else R.string.azan_try)) { trying = true; Alerts.tryOut(context, card) }
        }
    }
    Check("home", stringResource(R.string.pin_home), card.id !in Plugins.hidden) { Plugins.pin(card.id) }
}

/** The next moment of each pinned card, on Home. */
@Composable
fun Pinned(onOpen: () -> Unit) {
    val c = Link.colors; val l = lang(); val t = now(); val cards = Plugins.times.filter { it.id !in Plugins.hidden }
    if (cards.isEmpty()) return
    Label(stringResource(R.string.l_pinned))
    cards.forEach { card ->
        val next = card.items.firstOrNull { !it.minor && it.at > t }
        if (next == null) Line("moon", card.title.get(l), sub = stringResource(R.string.card_old), onClick = onOpen)
        else Line("moon", next.name.get(l), clock(next.at, card.h12), left(next.at - t), endColor = c.strong, iconColor = c.pin, onClick = onOpen)
    }
}

@Composable
private fun Panel(p: PanelCard) {
    val c = Link.colors; val l = lang(); val t = now()
    var sure by remember(p.id) { mutableStateOf<Press?>(null) }
    val live = Link.connected && Plugins.working == null
    Label(p.title.get(l), if (!Link.connected) stringResource(R.string.needs_laptop) else if (p.until != null) (if (p.until > t) left(p.until - t) else stringResource(R.string.over)) else p.note.get(l))
    if (p.big != null) Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp).background(c.sel.c).border(1.dp, c.acc.c).padding(14.dp, 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        T(p.big, 15, Modifier.weight(1f), 700, c.strong); if (p.copy) Action(stringResource(R.string.copy), size = 14) { Link.copyAgain(p.big) }
    }
    if (p.meters.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(14.dp, 8.dp), Arrangement.spacedBy(14.dp)) { p.meters.forEach { (name, n) -> Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) { T(name.get(l), 13, color = c.mut); T("$n%", 18, weight = 700); Usage(n / 100f) } } }
    val s = sure
    if (s != null) {
        Note(s.sure!!.get(l), c.bad)
        Row(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp)) { Action(stringResource(R.string.cancel), Modifier.weight(1f), main = false) { sure = null }; Action(s.name.get(l), Modifier.weight(1f), bad = true) { sure = null; Plugins.press(p.id, s.action, s.value) } }
    } else for (set in listOf(p.choices, p.buttons)) if (set.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(14.dp, 8.dp, 14.dp, 0.dp).alpha(if (live) 1f else 0.5f), Arrangement.spacedBy(8.dp)) {
        set.forEach { b -> Action(b.name.get(l), Modifier.weight(1f), main = b.on, size = 14) { if (live) { if (b.sure != null) sure = b else Plugins.press(p.id, b.action, b.value) } } }
    }
    val text = if (Plugins.failed == p.id) stringResource(R.string.press_failed) + (if (Plugins.why.isEmpty()) "" else "\n" + Plugins.why) else if (Plugins.working == p.id) stringResource(R.string.press_working) else p.text.get(l)
    if (text.isNotBlank()) Note(text, if (Plugins.failed == p.id) c.bad else c.mut)
    p.rows.forEach { r -> Line("mail", r.title.get(l), r.at?.let { clock(it, false) } ?: "", r.text.get(l), on = r.bold, onClick = if (r.action != null) ({ if (live) Plugins.press(p.id, r.action, r.value) }) else null) }
    Spacer(Modifier.height(10.dp)); Rule()
}

/** Plain text only: nothing from a mail can load pictures or run anything. */
@Composable
fun PageView(p: Page) {
    val c = Link.colors; val l = lang()
    Place(listOf("~", stringResource(R.string.f_plugins), stringResource(R.string.f_mail)), { Plugins.page = null }, p.note.get(l)) {
        Column(Modifier.padding(14.dp), Arrangement.spacedBy(10.dp)) {
            Title(p.title.get(l)); T(p.note.get(l), 13, color = c.mut); Rule()
            androidx.compose.foundation.text.selection.SelectionContainer { T(p.text.get(l), 15) }
        }
    }
}

@Composable
fun PluginsPage() {
    // Live values only while someone looks at them.
    androidx.lifecycle.compose.LifecycleStartEffect(Link.connected) {
        Link.tell(JSONObject().put("t", "cards-open").put("on", true)); if (Link.connected) Extensions.ask()
        onStopOrDispose { Link.tell(JSONObject().put("t", "cards-open").put("on", false)) }
    }
    val part = Extensions.part.coerceIn(0, 1); val names = listOf(stringResource(R.string.f_mine), stringResource(R.string.f_laptop)); val all = Extensions.list
    key(part) { Place(listOf("~", laptopName(), stringResource(R.string.f_plugins), names[part]), { Nav.at = "" }, if (part == 0) items(Plugins.cards.size) else items(all?.size ?: 0), if (part == 1 && all != null) stringResource(R.string.n_on, all.count { it.on }.toString()) else stringResource(Link.road), head = { Parts(names, part) { Extensions.part = it } }) {
        if (part == 1) { ExtensionList(); return@Place }
        if (Plugins.cards.isEmpty()) Note(stringResource(R.string.plugins_none)) else if (!Link.connected) Note(stringResource(R.string.plugins_off))
        Plugins.cards.sortedBy { it is PanelCard }.forEach { if (it is PanelCard) Panel(it) else Times(it as TimesCard) }
    } }
}
