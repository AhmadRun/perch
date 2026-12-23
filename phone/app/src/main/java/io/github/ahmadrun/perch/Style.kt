package io.github.ahmadrun.perch

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontStyle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The look of Flea, the Omarchy file manager: one mono font, square corners, thin lines, a path on top,
// a status bar below, and color only on the selected thing.

val Int.c get() = Color(this)
private fun mix(a: Int, b: Int, part: Float): Int {
    fun p(s: Int): Int = (((a shr s) and 255) * (1 - part) + ((b shr s) and 255) * part).toInt() and 255
    return (255 shl 24) or (p(16) shl 16) or (p(8) shl 8) or p(0)
}
/** Quiet surfaces, made from the live theme colors. */
val Colors.side get() = if (dark) mix(bg, 0xff000000.toInt(), 0.28f) else mix(bg, ink, 0.06f)
val Colors.sel get() = mix(bg, acc, if (dark) 0.20f else 0.16f)
val Colors.icon get() = mix(bg, mut, 0.72f)
val Colors.edge get() = mix(bg, mut, 0.30f)
val Colors.bad get() = if (dark) 0xfff7768e.toInt() else 0xffb8002f.toInt()

/** JetBrains Mono, and IBM Plex Sans Arabic for the letters it does not have. */
object Faces {
    private lateinit var faces: Map<Int, FontFamily>
    fun open(c: Context) {
        fun one(w: Int, arabic: Int): FontFamily {
            val mono = Font.Builder(c.resources, R.font.mono).setFontVariationSettings("'wght' $w").setWeight(w).build()
            val plex = Font.Builder(c.resources, arabic).setWeight(w).build()
            return FontFamily(Typeface.CustomFallbackBuilder(android.graphics.fonts.FontFamily.Builder(mono).build()).addCustomFallback(android.graphics.fonts.FontFamily.Builder(plex).build())
                .setStyle(FontStyle(w, FontStyle.FONT_SLANT_UPRIGHT)).setSystemFallback("sans-serif").build())
        }
        faces = mapOf(400 to one(400, R.font.plex_regular), 500 to one(500, R.font.plex_medium), 700 to one(700, R.font.plex_bold))
    }
    fun of(weight: Int) = faces.getValue(if (weight >= 600) 700 else if (weight >= 500) 500 else 400)
}

private val icons = mapOf(
    "folder" to "M3 5h6l2 3h10v11H3Z", "file" to "M6 3h8l4 4v14H6ZM14 3v4h4M9 12h6M9 16h6", "home" to "M4 11l8-7 8 7v9h-5v-6H9v6H4Z", "clip" to "M6 5h12v16H6ZM9 3h6v4H9Z",
    "bell" to "M6 17v-7a6 6 0 0 1 12 0v7M4 17h16M10 21h4", "pad" to "M5 3h14v18H5ZM5 14h14M12 14v7", "plug" to "M4 8h5V5h4v3h5v5h3v4h-3v4H4Z", "bag" to "M4 8h16v13H4ZM8 8V6a4 4 0 0 1 8 0v2",
    "bolt" to "M13 3 5 14h6l-1 7 8-11h-6Z", "tune" to "M4 7h9M17 7h3M4 17h3M11 17h9M13 5v4h4V5ZM7 15v4h4v-4Z", "laptop" to "M5 5h14v10H5ZM2 19h20", "screen" to "M7 3h10v18H7ZM11 18h2",
    "send" to "M12 19V5M6 11l6-6 6 6", "get" to "M12 5v14M6 13l6 6 6-6", "photo" to "M4 4h16v16H4ZM4 16l5-5 4 4 3-3 4 4M9 8h.01", "moon" to "M19 14a8 8 0 1 1-9-10 6 6 0 0 0 9 10Z",
    "mail" to "M3 5h18v14H3ZM3 7l9 6 9-6", "lock" to "M5 11h14v10H5ZM8 11V7a4 4 0 0 1 8 0v4", "ring" to "M4 9h4l5-4v14l-5-4H4ZM17 9a4 4 0 0 1 0 6", "back" to "M20 12H5M11 6l-6 6 6 6",
    "grid" to "M4 4h6v6H4ZM14 4h6v6h-6ZM4 14h6v6H4ZM14 14h6v6h-6Z", "list" to "M8 6h12M8 12h12M8 18h12M4 6h.01M4 12h.01M4 18h.01", "find" to "M5 11a6 6 0 1 0 12 0 6 6 0 1 0-12 0M16 16l5 5",
    "check" to "M5 12l5 5 9-11", "play" to "M7 4l12 8-12 8Z", "pause" to "M7 5h3v14H7ZM14 5h3v14h-3Z", "prev" to "M18 5v14L8 12ZM6 5v14", "next" to "M6 5v14l10-7ZM18 5v14",
    "call" to "M5 3h4l2 5-3 2a12 12 0 0 0 6 6l2-3 5 2v4a2 2 0 0 1-2 2A17 17 0 0 1 3 5a2 2 0 0 1 2-2Z", "plus" to "M12 5v14M5 12h14", "clock" to "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18ZM12 7v5l4 2")

@Composable
fun Icon(name: String, color: Int, size: Int = 20, stroke: Float = 2f) {
    val path = remember(name) { PathParser().parsePathString(icons.getValue(name)).toPath() }
    val flip = name == "back" && LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(Modifier.size(size.dp)) {
        val k = this.size.width / 24f
        withTransform({ if (flip) scale(-1f, 1f); scale(k, k, androidx.compose.ui.geometry.Offset.Zero) }) { drawPath(path, color.c, style = Stroke(stroke, cap = StrokeCap.Butt, join = StrokeJoin.Miter)) }
    }
}

@Composable
fun T(text: String, size: Int, modifier: Modifier = Modifier, weight: Int = 400, color: Int = Link.colors.ink, align: TextAlign = TextAlign.Start, lines: Int = Int.MAX_VALUE) =
    T(AnnotatedString(text), size, modifier, weight, color, align, lines)
@Composable
fun T(text: AnnotatedString, size: Int, modifier: Modifier = Modifier, weight: Int = 400, color: Int = Link.colors.ink, align: TextAlign = TextAlign.Start, lines: Int = Int.MAX_VALUE, ltr: Boolean = false) {
    // Start means the start of the screen, not of the text: a Latin name in Arabic stays on the right.
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val side = if (align == TextAlign.Start) (if (rtl) TextAlign.Right else TextAlign.Left) else align
    BasicText(text, modifier, TextStyle(color.c, size.sp, fontFamily = Faces.of(weight), lineHeight = (size * if (rtl) 1.5 else 1.38).sp, textAlign = side, textDirection = if (ltr) TextDirection.Ltr else TextDirection.Content), overflow = TextOverflow.Ellipsis, maxLines = lines)
}
@Composable
fun Title(text: String, color: Int = Link.colors.strong, size: Int = 20) = T(text, size, Modifier.semantics { heading() }, 700, color)
val Colors.strong get() = mix(ink, if (dark) 0xffffffff.toInt() else 0xff000000.toInt(), 0.35f)
/** Longer text between rows. */
@Composable
fun Note(text: String, color: Int = Link.colors.mut) = T(text, 13, Modifier.padding(14.dp, 8.dp), color = color)

/** A square key with a thin frame. The main one is filled. */
@Composable
fun Action(text: String, modifier: Modifier = Modifier, main: Boolean = true, bg: Int = Link.colors.acc, ink: Int = Link.colors.on, size: Int = 15, icon: String? = null, bad: Boolean = false, onClick: () -> Unit) {
    val c = Link.colors; val fg = if (bad) c.bad else if (main) ink else c.ink
    Row(modifier.heightIn(min = 48.dp).then(if (main && !bad) Modifier.background(bg.c) else Modifier).border(1.dp, (if (bad) c.bad else if (main) bg else c.edge).c)
        .clickable(role = Role.Button, onClick = onClick).padding(8.dp, 10.dp), Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        if (icon != null) Icon(icon, fg, 18)
        if (text.isNotEmpty()) T(text, size, weight = if (main) 700 else 500, color = fg, align = TextAlign.Center)
    }
}

/** Uppercase section name, as in Flea's side bar. */
@Composable
fun Label(text: String, end: String = "") {
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 6.dp), Arrangement.SpaceBetween) {
        T(text.uppercase(), 13, Modifier.semantics { heading() }, 500, Link.colors.mut); if (end.isNotEmpty()) T(end, 13, color = Link.colors.mut)
    }
}

/** One line of a list: icon, name, a second quiet line, and something at the end. */
@Composable
fun Line(icon: String, name: String, end: String = "", sub: String = "", on: Boolean = false, dim: Boolean = false, endColor: Int? = null, iconColor: Int? = null, role: Role = Role.Button, onClick: (() -> Unit)? = null) {
    val c = Link.colors
    Row(Modifier.fillMaxWidth().then(if (on) Modifier.background(c.sel.c).border(1.dp, c.acc.c) else Modifier).then(if (onClick != null) Modifier.clickable(role = role, onClick = onClick) else Modifier)
        .heightIn(min = if (sub.isEmpty()) 47.dp else 56.dp).padding(14.dp, 7.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Icon(icon, iconColor ?: if (on) c.acc else c.icon)
        Column(Modifier.weight(1f)) { T(name, 15, color = if (on) c.strong else if (dim) c.mut else c.ink, lines = 2); if (sub.isNotEmpty()) T(sub, 13, color = c.mut, lines = 2) }
        if (end.isNotEmpty()) T(end, 13, color = endColor ?: c.mut, align = TextAlign.End)
    }
}
/** [x] or [ ], as in a terminal. */
@Composable
fun Check(icon: String, name: String, on: Boolean, sub: String = "", onTurn: () -> Unit) {
    val c = Link.colors; val say = stringResource(if (on) R.string.on else R.string.off)
    Box(Modifier.semantics(mergeDescendants = true) { stateDescription = say }) { Line(icon, name, if (on) "[x]" else "[ ]", sub, dim = !on, endColor = if (on) c.acc else c.mut, role = Role.Switch, onClick = onTurn) }
}

@Composable
fun Usage(part: Float, modifier: Modifier = Modifier) { val c = Link.colors; Box(modifier.fillMaxWidth().height(6.dp).background(c.edge.c)) { Box(Modifier.fillMaxWidth(part.coerceIn(0f, 1f)).height(6.dp).background(c.acc.c)) } }
@Composable
fun Rule() = Box(Modifier.fillMaxWidth().height(1.dp).background(Link.colors.edge.c))

@Composable
fun Parts(names: List<String>, now: Int, onPick: (Int) -> Unit) {
    val c = Link.colors
    Row(Modifier.fillMaxWidth()) { names.forEachIndexed { i, n -> Column(Modifier.weight(1f).clickable(role = Role.Tab) { onPick(i) }.semantics { selected = i == now }) {
        Box(Modifier.fillMaxWidth().height(43.dp), Alignment.Center) { T(n, 14, color = if (i == now) c.strong else c.mut, align = TextAlign.Center) }
        Box(Modifier.fillMaxWidth().height(2.dp).background((if (i == now) c.acc else c.bg).c))
    } } }
    Rule()
}

@Composable
fun Input(text: String, hint: String, modifier: Modifier = Modifier, icon: String? = null, action: ImeAction = ImeAction.Done, onSend: () -> Unit = {}, onChange: (String) -> Unit) {
    val c = Link.colors; var here by remember { mutableStateOf(false) }
    Row(modifier.heightIn(min = 48.dp).border(1.dp, (if (here) c.acc else c.edge).c).padding(14.dp, 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        if (icon != null) Icon(icon, if (here) c.acc else c.icon, 19) else T(">", 16, color = c.acc)
        Box(Modifier.weight(1f)) {
            if (text.isEmpty()) T(hint, 15, color = c.mut, lines = 1)
            BasicTextField(text, onChange, Modifier.fillMaxWidth().onFocusChanged { here = it.isFocused }.semantics { contentDescription = hint }, singleLine = true, textStyle = TextStyle(c.strong.c, 16.sp, fontFamily = Faces.of(400)), cursorBrush = SolidColor(c.acc.c),
                keyboardOptions = KeyboardOptions(imeAction = action), keyboardActions = KeyboardActions(onAny = { onSend() }))
        }
    }
}

/** Every page: the path, the content, the keys, the status bar. */
@Composable
fun Place(path: List<String>, onBack: (() -> Unit)?, left: String, right: String = stringResource(Link.road), tools: @Composable RowScope.() -> Unit = {}, head: @Composable ColumnScope.() -> Unit = {},
          keys: (@Composable RowScope.() -> Unit)? = null, scroll: Boolean = true, body: @Composable ColumnScope.() -> Unit) {
    val c = Link.colors
    if (onBack != null) BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(c.bg.c).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            val back = stringResource(R.string.back)
            Box(Modifier.size(46.dp, 48.dp).then(if (onBack != null) Modifier.clickable(role = Role.Button, onClick = onBack).semantics { contentDescription = back } else Modifier), Alignment.Center) { Icon(if (onBack != null) "back" else "laptop", if (onBack != null) c.ink else c.acc) }
            T(buildAnnotatedString { withStyle(SpanStyle(c.mut.c)) { append(path.dropLast(1).joinToString("") { "\u2068$it\u2069/\u200e" }) }; append("\u2068${path.last()}\u2069") }, 15, Modifier.weight(1f).semantics { heading() }, 500, c.strong, lines = 1, ltr = true)
            tools()
        }
        Rule(); head()
        Column(Modifier.weight(1f).fillMaxWidth().then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier), content = body)
        if (keys != null) Row(Modifier.fillMaxWidth().padding(14.dp, 10.dp), Arrangement.spacedBy(8.dp), content = keys)
        Rule()
        Row(Modifier.fillMaxWidth().height(34.dp).padding(horizontal = 14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { T(left, 13, Modifier.weight(1f), color = c.mut, lines = 1); T(right, 13, color = c.mut, lines = 1) }
    }
}
