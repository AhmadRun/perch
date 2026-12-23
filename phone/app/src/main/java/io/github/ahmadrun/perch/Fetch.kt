package io.github.ahmadrun.perch

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** The laptop's fastfetch, as its owner set it up. The last one stays visible while the laptop is away. */
object Fetch {
    var lines by mutableStateOf<List<String>>(emptyList()); private set
    var picture by mutableStateOf<ImageBitmap?>(null); private set
    var colors by mutableStateOf<List<Int>>(emptyList()); private set
    private lateinit var prefs: SharedPreferences

    fun open(c: Context) { prefs = c.getSharedPreferences("fetch", Context.MODE_PRIVATE); prefs.getString("last", null)?.let { runCatching { show(JSONObject(it)) } } }
    fun message(m: JSONObject) { if (runCatching { show(m) }.isSuccess) prefs.edit().putString("last", m.toString()).apply() }
    fun forget() { lines = emptyList(); picture = null; colors = emptyList(); prefs.edit().clear().apply() }
    private fun show(m: JSONObject) {
        val l = m.getJSONArray("lines"); val k = m.optJSONArray("colors")
        lines = (0 until minOf(l.length(), 24)).map { l.getString(it).take(80) }
        colors = (0 until minOf(k?.length() ?: 0, 8)).mapNotNull { runCatching { android.graphics.Color.parseColor(k!!.getString(it)) }.getOrNull() }
        // Asks for the size first, so a strange picture can never fill the memory.
        val b = if (m.isNull("picture")) null else Base64.decode(m.getString("picture"), Base64.DEFAULT)
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }; if (b != null) BitmapFactory.decodeByteArray(b, 0, b.size, size)
        picture = b?.takeIf { size.outWidth in 1..600 && size.outHeight in 1..600 }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.asImageBitmap()
    }
}

@Composable
fun FetchBlock() {
    val c = Link.colors; if (Fetch.lines.isEmpty()) return
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
        T(buildAnnotatedString { withStyle(SpanStyle(c.acc.c)) { append("$ ") }; append("fastfetch") }, 13, color = c.mut, ltr = true)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Fetch.picture?.let { Image(it, null, Modifier.size(88.dp)) }
            Column(Modifier.weight(1f), Arrangement.spacedBy(1.dp)) {
                Fetch.lines.forEachIndexed { i, l -> T(l, 12, weight = if (i == 0) 700 else 400, color = if (i == 0) c.acc else c.ink, lines = 1) }
                if (Fetch.colors.isNotEmpty()) Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(5.dp)) { Fetch.colors.forEach { Box(Modifier.size(12.dp).background(it.c)) } }
            }
        }
    }
}
