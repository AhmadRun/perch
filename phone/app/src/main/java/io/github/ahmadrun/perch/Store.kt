package io.github.ahmadrun.perch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONObject

class Offer(val id: String, val name: String, val text: String, val author: String, val kind: String, val stars: Int, val checked: Boolean, val have: Boolean)

/** The official Omarchy store. The laptop reads it and installs; this phone searches and asks. */
object Store {
    var query by mutableStateOf("")
    var list by mutableStateOf<List<Offer>?>(null); private set
    var total by mutableIntStateOf(0); private set
    var error by mutableStateOf(""); private set
    var open by mutableStateOf<Offer?>(null)
    /** asking, working, done, refused or failed. Empty when nothing happens. */
    var state by mutableStateOf(""); private set
    var why by mutableStateOf(""); private set

    fun message(m: JSONObject) {
        if (m.optString("t") == "store-said") { state = m.optString("state"); why = m.optString("text"); if (state == "done") { search(); Extensions.ask() }; return }
        if (m.optString("q") != query.trim()) return // an answer to an older search
        val a = m.optJSONArray("list") ?: return
        total = m.optInt("total"); error = m.optString("error")
        list = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Offer(it.optString("id"), it.optString("name"), it.optString("text"), it.optString("author"), it.optString("kind"), it.optInt("stars"), it.optBoolean("verified"), it.optBoolean("have")) }
    }
    fun search() = Link.tell(JSONObject().put("t", "store").put("q", query.trim()))
    fun add(o: Offer) { state = "asking"; why = ""; Link.tell(JSONObject().put("t", "store-add").put("id", o.id)) }
    fun show(o: Offer?) { if (state != "working") { state = ""; why = "" }; open = o }
}

@Composable
fun StoreList() {
    val c = Link.colors
    // Waits for a pause in the typing, so each letter is not a search of its own.
    LaunchedEffect(Store.query, Link.connected) { if (Link.connected) { delay(if (Store.list == null) 0 else 350); Store.search() } }
    val list = Store.list
    Place(listOf("~", laptopName(), stringResource(R.string.f_store)), { Nav.at = "" }, stringResource(R.string.store_count, Store.total.toString()), head = {
        Input(Store.query, stringResource(R.string.store_search), Modifier.fillMaxWidth().padding(14.dp, 10.dp, 14.dp, 6.dp), "find", ImeAction.Search) { Store.query = it.take(80) }
    }) {
        if (!Link.connected) Note(stringResource(R.string.not_connected)) else if (list == null) Note(stringResource(R.string.loading)) else if (Store.error.isNotEmpty()) Note(stringResource(R.string.store_error) + "\n" + Store.error, c.bad)
        list?.forEach { o -> Line("bag", o.name, if (o.have) stringResource(R.string.store_have).lowercase() else if (o.stars > 0) "★ ${o.stars}" else "", (if (o.checked) "" else stringResource(R.string.store_unchecked) + ". ") + o.text.take(120), endColor = if (o.have) c.acc else c.mut) { Store.show(o) } }
    }
}

@Composable
fun StorePage(o: Offer) {
    val c = Link.colors; val now = Store.list?.firstOrNull { it.id == o.id } ?: o; val free = Store.state != "asking" && Store.state != "working"
    val text = when (Store.state) { "asking" -> R.string.store_asking; "working" -> R.string.store_working; "done" -> R.string.store_done; "refused" -> R.string.store_refused; "failed" -> R.string.store_failed; else -> null }
    Place(listOf("~", stringResource(R.string.f_store), o.name), { Store.show(null) }, if (text != null) stringResource(text) else o.kind, keys = {
        if (now.have) Action(stringResource(R.string.store_use), Modifier.weight(1f)) { Store.show(null); Nav.at = "plugins"; Extensions.part = 1; Extensions.open = o.id }
        else Action(stringResource(if (free) R.string.store_install else text!!), Modifier.weight(1f), main = free, icon = if (free) "plus" else null) { if (free) Store.add(o) }
    }) {
        Column(Modifier.fillMaxWidth().background(c.side.c).padding(14.dp), Arrangement.spacedBy(6.dp)) { Title(o.name, size = 24); T(stringResource(R.string.store_by, o.author), 13, color = c.mut) }
        Rule(); T(o.text, 15, Modifier.padding(14.dp))
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).border(1.dp, (if (o.checked) c.edge else c.bad).c).padding(14.dp), Arrangement.spacedBy(4.dp)) {
            T(stringResource(if (o.checked) R.string.store_checked else R.string.store_unchecked), 14, weight = 700, color = if (o.checked) c.acc else c.bad); T(stringResource(if (o.checked) R.string.store_warn else R.string.store_warn_more), 13, color = c.mut)
        }
        if (text != null) Note(stringResource(text) + (if (Store.why.isEmpty()) "" else "\n" + Store.why), if (Store.state == "failed") c.bad else c.ink)
    }
}
