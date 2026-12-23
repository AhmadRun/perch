package io.github.ahmadrun.perch

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

data class Rule(val on: Boolean, val whenIt: String, val act: String)

/** The laptop keeps and runs the rules. The phone only shows and changes them. */
object Rules {
    var list by mutableStateOf<List<Rule>>(emptyList()); private set
    val events = linkedMapOf("call" to R.string.when_call, "away" to R.string.when_away, "near" to R.string.when_near, "battery-low" to R.string.when_low, "battery-full" to R.string.when_full, "charging" to R.string.when_charging, "prayer" to R.string.when_prayer)
    val actions = linkedMapOf("pause" to R.string.do_pause, "mute" to R.string.do_mute, "unmute" to R.string.do_unmute, "lock" to R.string.do_lock, "notify" to R.string.do_notify)

    fun message(m: JSONObject) {
        val a = m.optJSONArray("list") ?: return
        list = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Rule(it.optBoolean("on"), it.optString("when"), it.optString("do")) }.filter { it.whenIt in events && it.act in actions }
    }
    fun save(new: List<Rule>) {
        list = new
        Link.tell(JSONObject().put("t", "rules").put("list", JSONArray().apply { new.forEach { put(JSONObject().put("on", it.on).put("when", it.whenIt).put("do", it.act)) } }))
    }
}

@Composable
fun RulesPage() {
    val c = Link.colors
    var adding by remember { mutableStateOf(false) }; var w by remember { mutableStateOf<String?>(null) }; var d by remember { mutableStateOf<String?>(null) }
    val here = listOf("~", laptopName(), stringResource(R.string.f_rules))
    if (adding) {
        val ready = w != null && d != null
        Place(here + stringResource(R.string.f_new), { adding = false }, stringResource(R.string.rule_pick), keys = {
            Action(stringResource(R.string.cancel), Modifier.weight(1f), main = false) { adding = false }
            Action(stringResource(R.string.save), Modifier.weight(1f), main = ready, icon = "check") { val a = w; val b = d; if (a != null && b != null) { if (Rules.list.none { it.whenIt == a && it.act == b }) Rules.save(Rules.list + Rule(true, a, b)); adding = false; w = null; d = null } }
        }) {
            Label(stringResource(R.string.rule_when)); Rules.events.forEach { (k, n) -> Line("bolt", stringResource(n), if (k == w) "[x]" else "[ ]", on = k == w, role = Role.RadioButton) { w = k } }
            Label(stringResource(R.string.rule_do)); Rules.actions.forEach { (k, n) -> Line("play", stringResource(n), if (k == d) "[x]" else "[ ]", on = k == d, role = Role.RadioButton) { d = k } }
        }
        return
    }
    var open by remember { mutableStateOf<Rule?>(null) }
    Place(here, { Nav.at = "" }, items(Rules.list.size), stringResource(R.string.n_on, Rules.list.count { it.on }.toString()), keys = {
        val o = open
        if (o != null) { Action(stringResource(R.string.cancel), Modifier.weight(1f), main = false) { open = null }; Action(stringResource(R.string.remove_yes), Modifier.weight(1f), bad = true) { Rules.save(Rules.list.filter { it.whenIt != o.whenIt || it.act != o.act }); open = null } }
        else if (Link.connected) Action(stringResource(R.string.rule_add), Modifier.weight(1f), icon = "plus") { adding = true }
    }) {
        if (!Link.connected) { Note(stringResource(R.string.not_connected)); return@Place }
        if (Rules.list.isEmpty()) Note(stringResource(R.string.rules_none)) else Label(stringResource(R.string.rule_when), stringResource(R.string.rule_do_short))
        Rules.list.forEach { r ->
            val on = open?.let { it.whenIt == r.whenIt && it.act == r.act } == true
            Row(Modifier.fillMaxWidth().then(if (on) Modifier.background(c.sel.c).border(1.dp, c.acc.c) else Modifier).padding(start = 14.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable(role = Role.Button) { open = if (on) null else r }.heightIn(min = 56.dp).padding(vertical = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    T(stringResource(Rules.events.getValue(r.whenIt)), 14, Modifier.weight(1f), color = if (r.on) c.ink else c.mut); T(">", 14, color = if (r.on) c.acc else c.mut); T(stringResource(Rules.actions.getValue(r.act)), 14, Modifier.weight(1f), color = if (r.on) c.ink else c.mut)
                }
                val say = stringResource(if (r.on) R.string.on else R.string.off)
                Box(Modifier.size(56.dp).clickable(role = Role.Switch) { Rules.save(Rules.list.map { if (it == r) it.copy(on = !it.on) else it }) }.semantics { stateDescription = say }, Alignment.Center) { T(if (r.on) "[x]" else "[ ]", 14, color = if (r.on) c.acc else c.mut) }
            }
            Rule()
        }
        Note(stringResource(R.string.rules_more))
    }
}
