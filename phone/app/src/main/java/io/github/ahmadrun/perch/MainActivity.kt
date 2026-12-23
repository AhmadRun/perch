package io.github.ahmadrun.perch

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onKeyDown(code: Int, e: android.view.KeyEvent): Boolean {
        val slide = when (code) { android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> "Right"; android.view.KeyEvent.KEYCODE_VOLUME_UP -> "Left"; else -> null }
        if (!Remote.slides || slide == null) return super.onKeyDown(code, e)
        if (e.repeatCount == 0) Remote.key(slide)
        return true
    }
    override fun onStart() { super.onStart(); Files.onScreen = true }
    override fun onStop() { Files.onScreen = false; super.onStop() }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Link.laptop != null) LinkService.start(this)
        setContent {
            val c = Link.colors
            LaunchedEffect(c.dark) {
                val bar = if (c.dark) SystemBarStyle.dark(0) else SystemBarStyle.light(0, 0)
                enableEdgeToEdge(bar, bar)
            }
            Screen()
        }
    }
}

@Composable
private fun Screen() {
    var scanning by remember { mutableStateOf(false) }
    val pairing = Link.pairing
    when {
        Link.ringing -> Ringing()
        pairing is Pairing.Looking -> Looking()
        pairing is Pairing.Check -> CheckNumber(pairing.number)
        pairing is Pairing.Failed -> Failed { Link.stopPairing(); scanning = true }
        pairing is Pairing.Done -> Paired(pairing.name) { scanning = false; Link.stopPairing() }
        scanning -> Scan { scanning = false }
        Link.laptop == null -> Welcome { scanning = true }
        Files.ask != null -> Incoming(Files.ask!!)
        Plugins.page != null -> PageView(Plugins.page!!)
        Store.open != null -> StorePage(Store.open!!)
        Extensions.open != null -> ExtensionPage(Extensions.open!!)
        else -> when (Nav.at) {
            "send" -> SendPage(); "clipboard" -> ClipPage(); "notifications" -> NotesPage(); "remote" -> RemotePage()
            "plugins" -> PluginsPage(); "store" -> StoreList(); "rules" -> RulesPage(); "settings" -> SettingsPage()
            else -> HomePage()
        }
    }
}

@Composable
private fun Welcome(onPair: () -> Unit) {
    val c = Link.colors
    Place(listOf("~", "perch"), null, stringResource(R.string.no_laptop), right = "", keys = { Action(stringResource(R.string.start_pair), Modifier.weight(1f), onClick = onPair) }) {
        Box(Modifier.fillMaxWidth().padding(14.dp).height(230.dp).background(c.side.c).border(1.dp, c.edge.c), Alignment.Center) {
            Row(horizontalArrangement = Arrangement.spacedBy(26.dp), verticalAlignment = Alignment.CenterVertically) { Icon("laptop", c.icon, 104, 1.2f); T("<>", 20, weight = 700, color = c.acc); Icon("screen", c.icon, 72, 1.4f) }
        }
        Column(Modifier.padding(14.dp), Arrangement.spacedBy(10.dp)) { Title(stringResource(R.string.welcome), size = 22); T(stringResource(R.string.welcome_more), 14, color = c.mut) }
    }
}

@Composable
private fun Scan(onBack: () -> Unit) {
    val context = LocalContext.current; val c = Link.colors
    var allowed by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    var wrong by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED }
    Place(listOf("~", "pair"), onBack, stringResource(if (allowed) R.string.camera_on else R.string.camera_off), right = "", keys = {
        if (!allowed) Action(stringResource(R.string.camera_allow), Modifier.weight(1f)) {
            // After two refusals Android no longer asks, so open the app's settings page instead.
            if ((context as MainActivity).shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) ask.launch(Manifest.permission.CAMERA)
            else context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
        } else Action(stringResource(R.string.cancel), Modifier.weight(1f), main = false, onClick = onBack)
    }) {
        Column(Modifier.padding(14.dp), Arrangement.spacedBy(8.dp)) {
            Title(stringResource(if (allowed) R.string.scan_title else R.string.camera_title))
            if (allowed) T(stringResource(if (wrong) R.string.wrong_code else R.string.scan_more), 14, color = if (wrong) c.bad else c.mut)
        }
        if (allowed) Camera(Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(400.dp).border(1.dp, c.acc.c).clipToBounds()) { text ->
            val code = Code.read(text)
            if (code == null) wrong = true else { Link.startPairing(code); LinkService.start(context); onBack() }
            code != null
        }
    }
}

@Composable
private fun Camera(modifier: Modifier, onText: (String) -> Boolean) {
    val context = LocalContext.current
    val current by rememberUpdatedState(onText)
    val view = remember {
        BarcodeView(context).apply {
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            decodeContinuous(BarcodeCallback { r -> if (current(r.text ?: "")) stopDecoding() })
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { view.resume() }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { view.pause() }
    DisposableEffect(Unit) { onDispose { view.pause() } }
    AndroidView({ view }, modifier)
}

@Composable
private fun Looking() {
    LaunchedEffect(Unit) { delay(45_000); Link.pairingLate() }
    Place(listOf("~", "pair"), { Link.stopPairing() }, stringResource(R.string.looking), right = "", keys = { Action(stringResource(R.string.cancel), Modifier.weight(1f), main = false) { Link.stopPairing() } }) {
        Column(Modifier.padding(14.dp), Arrangement.spacedBy(8.dp)) { Title(stringResource(R.string.looking)); T(stringResource(R.string.looking_more), 14, color = Link.colors.mut) }
    }
}

@Composable
private fun CheckNumber(number: String) {
    val c = Link.colors
    Place(listOf("~", "pair"), { Link.pairingAnswer(false) }, stringResource(R.string.compare), right = "", keys = {
        Action(stringResource(R.string.no_stop), Modifier.weight(1f), main = false) { Link.pairingAnswer(false) }; Action(stringResource(R.string.yes_pair), Modifier.weight(1f), icon = "check") { Link.pairingAnswer(true) }
    }) {
        Column(Modifier.padding(14.dp), Arrangement.spacedBy(14.dp)) {
            Title(stringResource(R.string.same_number))
            Box(Modifier.fillMaxWidth().height(180.dp).background(c.sel.c).border(1.dp, c.acc.c), Alignment.Center) { T(number.take(3) + "\u00a0" + number.drop(3), 56, weight = 700, color = c.strong, align = TextAlign.Center) }
            T(stringResource(R.string.same_number_more), 14, color = c.mut)
        }
    }
}

@Composable
private fun Failed(onAgain: () -> Unit) {
    Place(listOf("~", "pair"), { Link.stopPairing() }, stringResource(R.string.failed), right = "", keys = {
        Action(stringResource(R.string.cancel), Modifier.weight(1f), main = false) { Link.stopPairing() }; Action(stringResource(R.string.again), Modifier.weight(1f), onClick = onAgain)
    }) { Column(Modifier.padding(14.dp), Arrangement.spacedBy(8.dp)) { Title(stringResource(R.string.failed)); T(stringResource(R.string.failed_more), 14, color = Link.colors.mut) } }
}

@Composable
private fun Paired(name: String, onDone: () -> Unit) {
    val c = Link.colors
    Place(listOf("~", name), onDone, stringResource(R.string.paired_with, name), keys = { Action(stringResource(R.string.done), Modifier.weight(1f), icon = "check", onClick = onDone) }) {
        Box(Modifier.fillMaxWidth().padding(14.dp).height(230.dp).background(c.sel.c).border(1.dp, c.acc.c), Alignment.Center) { Icon("laptop", c.acc, 120, 1.2f) }
        Column(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp)) { Title(stringResource(R.string.paired_with, name), size = 22); T(stringResource(R.string.paired_more), 14, color = c.mut) }
    }
}

@Composable
private fun Ringing() {
    val context = LocalContext.current
    Place(listOf("~", laptopName()), null, stringResource(R.string.channel_ring)) {
        Column(Modifier.padding(14.dp), Arrangement.spacedBy(20.dp)) {
            Title(stringResource(R.string.ringing), size = 24)
            Action(stringResource(R.string.stop), Modifier.fillMaxWidth().height(220.dp), size = 20, icon = "ring") { context.startService(Intent(context, LinkService::class.java).setAction("quiet")) }
        }
    }
}

/** What Android still has to allow. Home shows the count, Settings shows all of it. */
private class Need(val icon: String, val name: Int, val more: Int, val on: Boolean, val ask: () -> Unit)

@SuppressLint("BatteryLife")
@Composable
private fun needs(): List<Need> {
    val context = LocalContext.current; var look by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { look++ }
    fun page(action: String) = context.startActivity(Intent(action, Uri.parse("package:${context.packageName}")))
    val many = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        look++; LinkService.start(context); if (Calls.allowed(context)) Calls.sendNow(context)
        // Android asks only twice. After that only its own page can change it.
        if (r.isNotEmpty() && r.values.any { !it }) page(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
    }
    val access = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, android.content.ComponentName(context, Notes::class.java).flattenToString())) }
    val battery = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    val alerts = Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    return remember(look, battery, alerts) { listOf(
        Need("home", R.string.background, R.string.background_more, battery) { page(if (battery) Settings.ACTION_APPLICATION_DETAILS_SETTINGS else Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) },
        Need("bell", R.string.alerts, R.string.alerts_more, alerts) { if (alerts || Build.VERSION.SDK_INT < 33) page(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) else many.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) },
        Need("laptop", R.string.notes_ask, R.string.notes_ask_more, Notes.allowed(context)) { access() },
        Need("bolt", R.string.roads_ask, R.string.roads_ask_more, Roads.allowed(context)) { if (Roads.allowed(context)) page(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) else many.launch(Roads.permissions()) },
        Need("call", R.string.calls_ask, R.string.calls_ask_more, Calls.allowed(context)) { if (Calls.allowed(context)) page(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) else many.launch(Calls.permissions) },
        Need("screen", R.string.over_ask, R.string.over_ask_more, Settings.canDrawOverlays(context)) { page(Settings.ACTION_MANAGE_OVERLAY_PERMISSION) },
    ) }
}
@Composable
fun Todo() {
    val left = needs().count { !it.on }
    if (left > 0) { Line("tune", stringResource(R.string.todo, items(left)), ">", endColor = Link.colors.acc, iconColor = Link.colors.acc) { Nav.at = "settings" }; Rule() }
}

@Composable
private fun SettingsPage() {
    val c = Link.colors; val laptop = Link.laptop ?: return; var removing by remember { mutableStateOf(false) }; val list = needs()
    Place(listOf("~", laptopName(), stringResource(R.string.f_settings)), { Nav.at = "" }, stringResource(R.string.version, LocalContext.current.let { it.packageManager.getPackageInfo(it.packageName, 0).versionName ?: "" }), keys = {
        if (removing) { Action(stringResource(R.string.cancel), Modifier.weight(1f), main = false) { removing = false }; Action(stringResource(R.string.remove_yes), Modifier.weight(1f), bad = true) { Link.remove() } }
        else Action(stringResource(R.string.remove), Modifier.weight(1f), bad = true) { removing = true }
    }) {
        Label(stringResource(R.string.channel_link)); Line("laptop", laptop.name, stringResource(Link.road), stringResource(R.string.key_is, laptop.fingerprint.take(8)), on = true)
        if (removing) Note(stringResource(R.string.remove_sure, laptop.name), c.bad)
        Label(stringResource(R.string.l_allowed), "${list.count { it.on }}/${list.size}")
        list.forEach { n -> Check(n.icon, stringResource(n.name), n.on, if (n.on) "" else stringResource(n.more), n.ask) }
        Label(stringResource(R.string.l_look)); Line("tune", stringResource(R.string.colors), stringResource(R.string.colors_more))
        Spacer(Modifier.height(10.dp))
    }
}
