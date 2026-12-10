package com.example.gardefou

import android.app.Activity
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// ───────────────────────── État de l'UI ─────────────────────────

class Model(val store: Store) {
    var blocked by mutableStateOf(store.blockedApps)
    var limits by mutableStateOf(store.limits)
    var categories by mutableStateOf(store.categories)
    var domains by mutableStateOf(store.domains)
    var vpn by mutableStateOf(store.vpn)
    var strict by mutableStateOf(store.strict)
    var tick by mutableStateOf(0) // incrémenté à chaque retour dans l'app (rafraîchit les autorisations)

    fun setBlocked(pkg: String, on: Boolean) {
        blocked = if (on) blocked + pkg else blocked - pkg
        store.blockedApps = blocked
    }

    fun setLimit(pkg: String, minutes: Int) {
        limits = if (minutes > 0) limits + (pkg to minutes) else limits - pkg
        store.limits = limits
    }

    fun setCategory(id: String, on: Boolean) {
        categories = if (on) categories + id else categories - id
        store.categories = categories
    }

    fun addDomain(raw: String) {
        val d = raw.trim().lowercase().removePrefix("https://").removePrefix("http://")
            .removePrefix("www.").substringBefore('/')
        if (d.contains('.')) {
            domains = domains + d
            store.domains = domains
        }
    }

    fun removeDomain(d: String) {
        domains = domains - d
        store.domains = domains
    }

    fun setVpn(on: Boolean) {
        vpn = on
        store.vpn = on
    }

    fun enableStrict(pin: String) {
        store.setPin(pin)
        store.strict = true
        strict = true
    }

    fun disableStrict(pin: String): Boolean {
        if (!store.checkPin(pin)) return false
        store.strict = false
        strict = false
        return true
    }
}

// ───────────────────────── Activity ─────────────────────────

class MainActivity : ComponentActivity() {
    private lateinit var model: Model

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = Model(Store(this))
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContent { MaterialTheme { Root(model) } }
    }

    override fun onResume() {
        super.onResume()
        model.tick++
        if (model.vpn && VpnService.prepare(this) == null) startVpn(this)
    }
}

fun startVpn(ctx: Context) {
    ContextCompat.startForegroundService(ctx, Intent(ctx, DnsVpnService::class.java))
}

// ───────────────────────── Écrans ─────────────────────────

@Composable
fun Root(m: Model) {
    var tab by remember { mutableStateOf(0) }
    Scaffold(
        bottomBar = {
            NavigationBar {
                listOf("📱" to "Apps", "🌐" to "Sites", "⚙️" to "Réglages").forEachIndexed { i, (icon, label) ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Text(icon) },
                        label = { Text(label) }
                    )
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> AppsScreen(m)
                1 -> SitesScreen(m)
                else -> SettingsScreen(m)
            }
        }
    }
}

@Composable
fun LockedBanner() {
    Card(Modifier.fillMaxWidth().padding(12.dp)) {
        Text(
            "🔒 Mode strict actif : tu peux ajouter des restrictions, pas en retirer.",
            Modifier.padding(12.dp)
        )
    }
}

// ── Apps ──

data class AppItem(val pkg: String, val label: String, val icon: Drawable)

private val PROTECTED = setOf(
    "com.android.settings", "com.android.dialer", "com.google.android.dialer",
    "com.samsung.android.dialer", "com.samsung.android.incallui", "com.android.emergency"
)

fun loadApps(ctx: Context): List<AppItem> {
    val pm = ctx.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(intent, 0)
        .filter { it.activityInfo.packageName != ctx.packageName && it.activityInfo.packageName !in PROTECTED }
        .distinctBy { it.activityInfo.packageName }
        .map { AppItem(it.activityInfo.packageName, it.loadLabel(pm).toString(), it.loadIcon(pm)) }
        .sortedBy { it.label.lowercase() }
}

@Composable
fun AppsScreen(m: Model) {
    val ctx = LocalContext.current
    val apps by produceState(emptyList<AppItem>()) {
        value = withContext(Dispatchers.IO) { loadApps(ctx) }
    }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<AppItem?>(null) }

    Column(Modifier.fillMaxSize()) {
        if (m.strict) LockedBanner()
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Rechercher une application") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(12.dp)
        )
        LazyColumn(Modifier.weight(1f)) {
            items(apps.filter { it.label.contains(query, ignoreCase = true) }, key = { it.pkg }) { app ->
                val isBlocked = app.pkg in m.blocked
                val limit = m.limits[app.pkg]
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val bmp = remember(app.pkg) { app.icon.toBitmap(96, 96).asImageBitmap() }
                    Image(bmp, null, Modifier.size(40.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(app.label)
                        TextButton(onClick = { editing = app }) {
                            Text(if (limit != null) "Limite : $limit min/jour" else "Ajouter une limite")
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Switch(
                            checked = isBlocked,
                            onCheckedChange = { m.setBlocked(app.pkg, it) },
                            enabled = !(m.strict && isBlocked)
                        )
                        Text("Bloquer", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
    editing?.let { LimitDialog(it, m) { editing = null } }
}

@Composable
fun LimitDialog(app: AppItem, m: Model, onClose: () -> Unit) {
    val existing = m.limits[app.pkg]
    var text by remember { mutableStateOf(existing?.toString() ?: "") }
    val minutes = text.toIntOrNull()
    val valid = minutes != null && minutes > 0 && (!m.strict || existing == null || minutes <= existing)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Limite pour ${app.label}") },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit) },
                    label = { Text("Minutes par jour") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                if (m.strict && existing != null) {
                    Text("Mode strict : la limite ne peut que diminuer.", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { m.setLimit(app.pkg, minutes!!); onClose() }) { Text("Enregistrer") }
        },
        dismissButton = {
            Row {
                if (existing != null && !m.strict) {
                    TextButton(onClick = { m.setLimit(app.pkg, 0); onClose() }) { Text("Supprimer") }
                }
                TextButton(onClick = onClose) { Text("Annuler") }
            }
        }
    )
}

// ── Sites ──

@Composable
fun SitesScreen(m: Model) {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            startVpn(ctx)
            m.setVpn(true)
        }
    }
    var newDomain by remember { mutableStateOf("") }

    LazyColumn(
        Modifier.fillMaxSize().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (m.strict) item { LockedBanner() }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Filtrage des sites", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "VPN local : filtre les noms de domaine dans tous les navigateurs et apps.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(
                    checked = m.vpn,
                    enabled = !(m.strict && m.vpn),
                    onCheckedChange = { on ->
                        if (on) {
                            val i = VpnService.prepare(ctx)
                            if (i != null) launcher.launch(i) else { startVpn(ctx); m.setVpn(true) }
                        } else {
                            ctx.startService(Intent(ctx, DnsVpnService::class.java).setAction(DnsVpnService.STOP))
                            m.setVpn(false)
                        }
                    }
                )
            }
        }
        item { Text("Catégories", style = MaterialTheme.typography.titleMedium) }
        items(Categories.all) { c ->
            val on = c.id in m.categories
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(c.label)
                    Text(c.hint, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = on, enabled = !(m.strict && on), onCheckedChange = { m.setCategory(c.id, it) })
            }
        }
        item { Text("Sites personnalisés", style = MaterialTheme.typography.titleMedium) }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newDomain,
                    onValueChange = { newDomain = it },
                    label = { Text("exemple.com") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Button(onClick = { m.addDomain(newDomain); newDomain = "" }) { Text("Ajouter") }
            }
        }
        items(m.domains.sorted()) { d ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(d, Modifier.weight(1f))
                TextButton(enabled = !m.strict, onClick = { m.removeDomain(d) }) { Text("Retirer") }
            }
        }
    }
}

// ── Réglages : autorisations + mode strict ──

fun adminComponent(ctx: Context) = ComponentName(ctx, AdminReceiver::class.java)

fun isAccessibilityOn(ctx: Context): Boolean {
    val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        ?: return false
    val cn = ComponentName(ctx, GuardService::class.java)
    return enabled.split(':').any {
        it.equals(cn.flattenToString(), true) || it.equals(cn.flattenToShortString(), true)
    }
}

fun hasUsageAccess(ctx: Context): Boolean {
    val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    return ops.unsafeCheckOpNoThrow(
        AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName
    ) == AppOpsManager.MODE_ALLOWED
}

fun isAdmin(ctx: Context): Boolean =
    (ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).isAdminActive(adminComponent(ctx))

@Composable
fun PermRow(title: String, desc: String, ok: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(desc, style = MaterialTheme.typography.bodySmall)
        }
        if (ok) Text("✅") else Button(onClick = onClick) { Text("Autoriser") }
    }
}

@Composable
fun SettingsScreen(m: Model) {
    val ctx = LocalContext.current
    val a11y = remember(m.tick) { isAccessibilityOn(ctx) }
    val usage = remember(m.tick) { hasUsageAccess(ctx) }
    val admin = remember(m.tick) { isAdmin(ctx) }
    var pinDialog by remember { mutableStateOf(false) }
    val ready = a11y && usage && admin

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Autorisations", style = MaterialTheme.typography.titleMedium)
        PermRow("Accessibilité", "Détecte l'app ouverte pour la bloquer.", a11y) {
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        PermRow("Accès aux statistiques d'utilisation", "Mesure le temps passé dans chaque app.", usage) {
            ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        PermRow("Administrateur de l'appareil", "Empêche la désinstallation en mode strict.", admin) {
            ctx.startActivity(
                Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent(ctx))
                    .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Empêche la désinstallation de Garde-Fou en mode strict.")
            )
        }

        Spacer(Modifier.height(24.dp))
        Text("Mode strict", style = MaterialTheme.typography.titleMedium)
        Text(
            if (m.strict)
                "Actif : impossible de débloquer une app, retirer une limite ou couper le filtre sans le code PIN. " +
                    "Les écrans Réglages / désinstallation qui concernent Garde-Fou sont refermés automatiquement."
            else
                "Une fois activé, il faudra le code PIN pour tout assouplir. Astuce : fais choisir le code par " +
                    "quelqu'un de confiance, sans que tu le saches.",
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(Modifier.height(8.dp))
        Button(enabled = m.strict || ready, onClick = { pinDialog = true }) {
            Text(if (m.strict) "Désactiver (code PIN)" else "Activer le mode strict")
        }
        if (!m.strict && !ready) {
            Text("Accorde d'abord les trois autorisations ci-dessus.", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (pinDialog) PinDialog(enable = !m.strict, m = m) { pinDialog = false }
}

@Composable
fun PinDialog(enable: Boolean, m: Model, onClose: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val keyboard = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (enable) "Choisir un code PIN" else "Entrer le code PIN") },
        text = {
            Column {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit) },
                    label = { Text("Code PIN (4 à 8 chiffres)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = keyboard
                )
                if (enable) {
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { confirm = it.filter(Char::isDigit) },
                        label = { Text("Confirmer le code") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = keyboard
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (enable) {
                    when {
                        pin.length !in 4..8 -> error = "Le code doit faire 4 à 8 chiffres."
                        pin != confirm -> error = "Les deux codes ne correspondent pas."
                        else -> { m.enableStrict(pin); onClose() }
                    }
                } else if (m.disableStrict(pin)) onClose() else error = "Code incorrect."
            }) { Text("Valider") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Annuler") } }
    )
}
