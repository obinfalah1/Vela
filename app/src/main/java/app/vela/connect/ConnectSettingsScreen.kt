package app.vela.connect

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.vela.ui.settings.GroupDivider
import app.vela.ui.settings.Hint
import app.vela.ui.settings.PageIntro
import app.vela.ui.settings.SettingsGroup
import app.vela.ui.settings.SettingsScaffold
import app.vela.ui.settings.ToggleRow
import io.nayuki.qrcodegen.QrCode
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/** Settings > Vela Connect: turn the receiver on, pair the iPhone, see what the car can do. */
@Composable
internal fun ConnectSettingsScreen(onBack: () -> Unit) {
    val c = LocalContext.current
    ConnectRuntime.init(c)
    var enabled by remember { mutableStateOf(ConnectPrefs.enabled(c)) }
    var autoNav by remember { mutableStateOf(ConnectPrefs.autoNav(c)) }
    var tick by remember { mutableIntStateOf(0) }
    var pairingQr by remember { mutableStateOf<String?>(null) }
    var pairedNote by remember { mutableStateOf<String?>(null) }
    var confirmRevoke by remember { mutableStateOf(false) }
    val paired by ConnectRuntime.pairedEvents.collectAsState()

    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    LaunchedEffect(paired) {
        if (paired > 0 && pairingQr != null) { pairingQr = null; pairedNote = "iPhone paired. You can send destinations now." }
    }
    // The window closes by itself after two minutes: so does the code on screen.
    if (pairingQr != null && !ConnectRuntime.engine.pairingActive() && tick >= 0) pairingQr = null

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) { ConnectPrefs.setEnabled(c, true); enabled = true; ConnectService.start(c) }
        else ConnectLog.i("settings: Bluetooth permission refused")
    }
    fun setEnabled(on: Boolean) {
        if (on && !ConnectPermissions.granted(c)) { permLauncher.launch(ConnectPermissions.needed() + notificationPerm()); return }
        ConnectPrefs.setEnabled(c, on); enabled = on
        if (on) ConnectService.start(c) else ConnectService.stop(c)
    }

    SettingsScaffold("Vela Connect", onBack) { topRow ->
        Spacer(Modifier.height(4.dp))
        PageIntro("Send destinations from your iPhone straight to this car over Bluetooth. No internet, account or server is used. Share a location on the iPhone with Send to Vela and navigation starts here by itself.")
        SettingsGroup {
            ToggleRow("Enable Vela Connect", enabled, ::setEnabled, hint = "Keeps a low-power Bluetooth receiver running, also when Vela is in the background.", switchModifier = topRow)
            GroupDivider()
            ToggleRow("Start navigation automatically", autoNav, { ConnectPrefs.setAutoNav(c, it); autoNav = it },
                hint = "Off: the route is shown and waits for Start.")
        }

        SettingsGroup(title = "Paired iPhone") {
            val p = remember(paired, tick / 5) { ConnectRuntime.engine.let { ConnectStore(c).load() } }
            Hint(if (p == null) "No iPhone paired." else "${p.phoneName}, paired ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(p.pairedAtMs))}")
            pairedNote?.let { Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
            Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(enabled = enabled && ConnectRuntime.bleRunning(), onClick = {
                    val w = ConnectRuntime.engine.openPairing()
                    pairingQr = ConnectRuntime.engine.qrText(w); pairedNote = null
                }) { Text(if (p == null) "Pair iPhone" else "Pair a new iPhone") }
                if (p != null) OutlinedButton(onClick = { confirmRevoke = true }) { Text("Revoke pairing") }
            }
            if (!enabled) Hint("Turn on Vela Connect first.")
        }

        pairingQr?.let { qr ->
            val w = ConnectRuntime.engine.window
            val left = ((w?.expiresAtMs ?: 0) - System.currentTimeMillis()).coerceAtLeast(0) / 1000
            SettingsGroup(title = "Scan with Vela Connect on your iPhone") {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    QrImage(qr, Modifier.widthIn(max = 460.dp).fillMaxWidth().aspectRatio(1f))
                }
                Hint("Single-use code, valid for $left more seconds. It holds no permanent key. Scan it only while parked.")
                Row(Modifier.padding(16.dp, 4.dp)) {
                    TextButton(onClick = { ConnectRuntime.engine.closePairing(); pairingQr = null }) { Text("Cancel pairing") }
                }
            }
        }

        SettingsGroup(title = "Status") {
            tick.let { }
            val s = ConnectBle.Status
            StatusLine("Bluetooth", if (!enabled) "receiver off" else if (s.adapterOn) "on" else "off or unavailable")
            StatusLine("BLE peripheral (advertising)", when {
                !enabled -> "off"
                s.advertising -> "advertising"
                s.connectedPhone != null -> "paused while the iPhone is connected"
                s.advertiserAvailable == false -> "not supported by this head unit"
                s.advertiseError != null -> "failed: ${s.advertiseError}"
                else -> "starting"
            })
            StatusLine("GATT server", when (s.gattServerOpened) { true -> "open"; false -> "could not open"; null -> "not started" })
            StatusLine("iPhone link", s.connectedPhone ?: "not connected")
            StatusLine("Bluetooth permission", if (ConnectPermissions.granted(c)) "granted" else "not granted")
            StatusLine("Come to the front by itself", if (ConnectPermissions.canDrawOverlays(c)) "allowed" else "not allowed (a notification is used)")
            if (!ConnectPermissions.canDrawOverlays(c) && Build.VERSION.SDK_INT >= 23) {
                Row(Modifier.padding(16.dp, 4.dp)) {
                    OutlinedButton(onClick = {
                        runCatching { c.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }) { Text("Allow display over other apps") }
                }
                Hint("Lets Vela open over another app when a destination arrives. Without it, the car shows a notification to tap.")
            }
            Row(Modifier.padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(enabled = enabled, onClick = { ConnectLog.i("settings: Bluetooth test (restart receiver)"); ConnectService.start(c, restart = true) }) { Text("Test Bluetooth") }
            }
            Hint("Test Bluetooth restarts the receiver and refreshes the lines above. To test the whole path, use Test Connection in the iPhone app.")
        }

        SettingsGroup(title = "Last received destination") {
            val last = remember(tick / 2) { ConnectPrefs.last(c) }
            if (last == null) Hint("None yet.")
            else Hint("${last.first}\n${last.second.lowercase().replace('_', ' ')} at ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(last.third))}")
        }

        SettingsGroup(title = "Diagnostics") {
            Hint("The log records events and errors only: no keys, coordinates or place names.")
            Row(Modifier.padding(16.dp, 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = {
                    val text = "Vela Connect log\nDevice: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
                        "App: ${ConnectRuntime.versionName}\nBLE multi-advertisement: ${ConnectBle.Status.multiAdvertisement}\n\n" + ConnectLog.text()
                    runCatching { c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text("Share log") }
                TextButton(onClick = { ConnectLog.clear() }) { Text("Clear log") }
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (confirmRevoke) AlertDialog(
        onDismissRequest = { confirmRevoke = false },
        title = { Text("Revoke pairing?") },
        text = { Text("The iPhone can no longer send destinations until it is paired again here.") },
        confirmButton = { TextButton(onClick = { ConnectRuntime.engine.revoke(); ConnectPrefs.clearLast(c); confirmRevoke = false; tick++ }) { Text("Revoke") } },
        dismissButton = { TextButton(onClick = { confirmRevoke = false }) { Text("Cancel") } },
    )
}

private fun notificationPerm(): Array<String> =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyArray()

@Composable
private fun StatusLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.padding(horizontal = 8.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A QR code drawn black on white with a quiet zone, whatever the theme. */
@Composable
private fun QrImage(text: String, modifier: Modifier) {
    val qr = remember(text) { QrCode.encodeText(text, QrCode.Ecc.MEDIUM) }
    Canvas(modifier.clip(RoundedCornerShape(16.dp)).background(Color.White)) {
        val border = 4
        val cells = qr.size + border * 2
        val cell = size.minDimension / cells
        for (y in 0 until qr.size) for (x in 0 until qr.size) {
            if (qr.getModule(x, y)) drawRect(Color.Black, Offset((x + border) * cell, (y + border) * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}
