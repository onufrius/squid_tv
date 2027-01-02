package ru.local.shmel_tv

import android.content.Context
import android.content.Intent
import android.app.ActivityManager
import android.net.VpnService
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.text.format.Formatter
import android.util.AtomicFile
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
private const val INSTALLED_APPS_CACHE_FILE = "installed_apps_cache.json"

internal fun shouldWarnAboutBackgroundRestriction(
    isBackgroundRestricted: Boolean,
    isIgnoringBatteryOptimizations: Boolean
): Boolean = isBackgroundRestricted && !isIgnoringBatteryOptimizations

internal val SETTINGS_TABS = listOf("Сеть", "Приложения")

@Composable
private fun SettingsSectionHeader(title: String) {
    Column {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
    }
}



@Composable
fun ProfilesScreen(onBack: () -> Unit, onOpenSettings: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onBack)

    var profiles by remember { mutableStateOf(emptyList<ProxyProfile>()) }
    var activeProfileName by remember { mutableStateOf<String?>(null) }
    var profileName by remember { mutableStateOf("") }
    var protocol by remember { mutableStateOf("HTTP") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("3128") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var showProfileEditor by remember { mutableStateOf(false) }
    var editingOriginalName by remember { mutableStateOf<String?>(null) }
    var editorProtocol by remember { mutableStateOf("HTTP") }

    fun reload() {
        scope.launch {
            try {
                val saved = SettingsStore.loadAll(context)
                profiles = normalizeProxyProfiles(saved.profiles)
                activeProfileName = saved.resolveActiveProfileName()
                TunnelState.activeProfileName.value = activeProfileName
                loaded = true
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                error = "Не удалось загрузить профили: " +
                    (exception.localizedMessage ?: exception.javaClass.simpleName)
            }
        }
    }

    LaunchedEffect(Unit) { reload() }

    fun openProfileEditor(profile: ProxyProfile? = null) {
        editingOriginalName = profile?.name
        profileName = profile?.name.orEmpty()
        editorProtocol = profile?.settings?.protocol ?: "HTTP"
        host = profile?.settings?.host.orEmpty()
        port = (profile?.settings?.port ?: 3128).toString()
        username = profile?.settings?.username.orEmpty()
        password = profile?.settings?.password.orEmpty()
        message = ""
        error = ""
        showProfileEditor = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Профили", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onBack) { Text("Назад") }
        }
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = { openProfileEditor() },
            enabled = loaded && !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Добавить профиль")
        }
        if (error.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(error, color = MaterialTheme.colorScheme.error)
        }
        if (message.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(message)
        }
        Spacer(Modifier.height(12.dp))
        if (profiles.isEmpty()) {
            Text("Сохранённых профилей пока нет.", style = MaterialTheme.typography.bodySmall)
        } else {
            profiles.forEach { profile ->
                val isActive =
                    activeProfileName?.equals(profile.name, ignoreCase = true) == true
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = Color.Transparent
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                        Text(
                            profile.name,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1
                        )
                            Text(
                                "${profile.settings.protocol} · ${profile.settings.host}:${profile.settings.port}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!isActive) {
                                TextButton(
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            try {
                                                SettingsStore.activateProfile(context, profile.name)
                                                reload()
                                                message = "Профиль установлен рабочим."
                                                error = ""
                                            } catch (exception: CancellationException) {
                                                throw exception
                                            } catch (exception: Exception) {
                                                error = "Не удалось выбрать профиль: " +
                                                    (exception.localizedMessage ?: exception.javaClass.simpleName)
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    enabled = !busy,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                                ) {
                                    Text("Выбрать")
                                }
                            }
                            TextButton(
                                onClick = { onOpenSettings(profile.name) },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            ) {
                                Text("Настройки")
                            }
                            TextButton(
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        try {
                                            profiles = SettingsStore.deleteProfile(context, profile.name)
                                            val refreshed = SettingsStore.loadAll(context)
                                            activeProfileName = refreshed.resolveActiveProfileName()
                                            TunnelState.activeProfileName.value = activeProfileName
                                            message = "Профиль удалён."
                                            error = ""
                                        } catch (exception: CancellationException) {
                                            throw exception
                                        } catch (exception: Exception) {
                                            error = "Не удалось удалить профиль: " +
                                                (exception.localizedMessage ?: exception.javaClass.simpleName)
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                            ) {
                                Text("Удалить")
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { showResetConfirmation = true },
            enabled = loaded && !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Сбросить данные")
        }
        if (showResetConfirmation) {
            AlertDialog(
                onDismissRequest = { showResetConfirmation = false },
                title = { Text("Сбросить сохранённые данные?") },
                text = { Text("Будут удалены настройки прокси, пароли и все профили.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    SettingsStore.reset(context)
                                    profiles = emptyList()
                                    activeProfileName = null
                                    TunnelState.activeProfileName.value = null
                                    showResetConfirmation = false
                                    message = "Настройки и профили сброшены."
                                    error = ""
                                } catch (exception: CancellationException) {
                                    throw exception
                                } catch (exception: Exception) {
                                    error = "Не удалось сбросить данные: " +
                                        (exception.localizedMessage ?: exception.javaClass.simpleName)
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    ) { Text("Сбросить") }
                },
                dismissButton = {
                    TextButton(onClick = { showResetConfirmation = false }) {
                        Text("Отмена")
                    }
                }
            )
        }

        if (showProfileEditor) {
            AlertDialog(
                onDismissRequest = { showProfileEditor = false },
                title = {
                    Text(if (editingOriginalName == null) "Новый профиль" else "Редактировать профиль")
                },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "Измените название профиля или его параметры подключения.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = profileName,
                            onValueChange = { profileName = it },
                            label = { Text("Название профиля") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Протокол")
                            listOf("HTTP", "HTTPS", "SOCKS5").forEach { item ->
                                FilterChip(
                                    selected = editorProtocol == item,
                                    onClick = { editorProtocol = item },
                                    label = { Text(item) }
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = host,
                                onValueChange = { host = it },
                                label = { Text("Сервер") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = port,
                                onValueChange = { port = it.filter(Char::isDigit).take(5) },
                                label = { Text("Порт") },
                                modifier = Modifier.weight(1f),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = username,
                                onValueChange = { username = it },
                                label = { Text("Имя пользователя") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = password,
                                onValueChange = { password = it },
                                label = { Text("Пароль") },
                                modifier = Modifier.weight(1f),
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true
                            )
                        }
                        if (error.isNotBlank()) {
                            Text(
                                error,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val portNumber = port.toIntOrNull()
                            val name = profileName.trim()
                            when {
                                name.isEmpty() -> error = "Введите название профиля"
                                host.trim().isEmpty() -> error = "Введите сервер"
                                portNumber == null || portNumber !in 1..65535 ->
                                    error = "Порт должен быть от 1 до 65535"
                                username.isBlank() != password.isBlank() ->
                                    error = "Заполните оба поля или оставьте их пустыми"
                                else -> {
                                    busy = true
                                    scope.launch {
                                        try {
                                            val saved = SettingsStore.loadAll(context)
                                            val existing = saved.profiles.firstOrNull {
                                                it.name.equals(editingOriginalName.orEmpty(), ignoreCase = true)
                                            }
                                            val settings = existing?.settings?.copy(
                                                protocol = editorProtocol,
                                                host = host.trim(),
                                                port = portNumber,
                                                username = username,
                                                password = password
                                            ) ?: ProxySettings(
                                                protocol = editorProtocol,
                                                host = host.trim(),
                                                port = portNumber,
                                                username = username,
                                                password = password
                                            )
                                            if (editingOriginalName != null &&
                                                !editingOriginalName!!.equals(name, ignoreCase = true)
                                            ) {
                                                profiles = SettingsStore.renameProfile(
                                                    context,
                                                    editingOriginalName!!,
                                                    name,
                                                    settings
                                                )
                                            } else {
                                                profiles = SettingsStore.saveProfile(
                                                    context,
                                                    name,
                                                    settings,
                                                    makeActive = false
                                                )
                                            }
                                            val refreshed = SettingsStore.loadAll(context)
                                            profiles = refreshed.profiles
                                            activeProfileName = refreshed.resolveActiveProfileName()
                                            TunnelState.activeProfileName.value = activeProfileName
                                            showProfileEditor = false
                                            message = "Профиль сохранён."
                                            error = ""
                                        } catch (exception: CancellationException) {
                                            throw exception
                                        } catch (exception: Exception) {
                                            error = "Не удалось сохранить профиль: " +
                                                (exception.localizedMessage ?: exception.javaClass.simpleName)
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            }
                        },
                        enabled = !busy
                    ) {
                        Text("Сохранить")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showProfileEditor = false },
                        enabled = !busy
                    ) {
                        Text("Отмена")
                    }
                }
            )
        }
    }
}

internal data class SelectableApp(
    val packageName: String,
    val label: String
)

internal data class InstalledAppsSnapshot(
    val apps: List<SelectableApp> = emptyList(),
    val isLoaded: Boolean = false,
    val isRefreshing: Boolean = false,
    val error: String = ""
)

internal object InstalledAppsCache {
    val state = MutableStateFlow(InstalledAppsSnapshot())
    private val lock = Any()
    private var scanInProgress = false

    suspend fun preload(context: Context) {
        val shouldScan = synchronized(lock) {
            if (state.value.isLoaded || scanInProgress) {
                false
            } else {
                scanInProgress = true
                true
            }
        }
        if (!shouldScan) return

        try {
            val cachedApps = withContext(Dispatchers.IO) { readCache(context) }
            if (cachedApps != null) {
                state.value = InstalledAppsSnapshot(
                    apps = cachedApps,
                    isLoaded = true,
                    isRefreshing = true
                )
            }
            val apps = withContext(Dispatchers.IO) {
                val packageManager = context.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                packageManager.queryIntentActivities(launcherIntent, 0)
                    .mapNotNull { resolveInfo ->
                        val activityInfo = resolveInfo.activityInfo ?: return@mapNotNull null
                        val packageName = activityInfo.packageName
                        if (packageName == context.packageName) return@mapNotNull null
                        packageName to resolveInfo
                    }
                    .distinctBy { it.first }
                    .map { (packageName, resolveInfo) ->
                        SelectableApp(
                            packageName = packageName,
                            label = resolveInfo.loadLabel(packageManager).toString()
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }
            if (apps != cachedApps) {
                withContext(Dispatchers.IO) { writeCache(context, apps) }
            }
            state.value = InstalledAppsSnapshot(apps = apps, isLoaded = true)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            state.value = state.value.copy(
                isLoaded = true,
                isRefreshing = false,
                error = exception.localizedMessage ?: exception.javaClass.simpleName
            )
        } finally {
            synchronized(lock) {
                scanInProgress = false
            }
        }
    }

    private fun readCache(context: Context): List<SelectableApp>? {
        val cache = AtomicFile(File(context.cacheDir, INSTALLED_APPS_CACHE_FILE))
        if (!cache.baseFile.exists()) return null
        return try {
            val json = JSONArray(cache.openRead().bufferedReader().use { it.readText() })
            buildList {
                for (index in 0 until json.length()) {
                    val item = json.getJSONObject(index)
                    add(
                        SelectableApp(
                            packageName = item.getString("packageName"),
                            label = item.getString("label")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            Log.w("InstalledAppsCache", "Discarding unreadable installed-app cache")
            null
        }
    }

    private fun writeCache(context: Context, apps: List<SelectableApp>) {
        val cache = AtomicFile(File(context.cacheDir, INSTALLED_APPS_CACHE_FILE))
        val json = JSONArray().apply {
            apps.forEach { app ->
                put(
                    JSONObject()
                        .put("packageName", app.packageName)
                        .put("label", app.label)
                )
            }
        }
        var output: FileOutputStream? = null
        try {
            output = cache.startWrite()
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            cache.finishWrite(output)
        } catch (exception: Exception) {
            output?.let(cache::failWrite)
            throw exception
        }
    }
}

fun startVpnService(context: Context) {
    val intent = Intent(context, ProxyVpnService::class.java)
    context.startForegroundService(intent)
}

fun stopVpnService(context: Context) {
    val intent = Intent(context, ProxyVpnService::class.java)
        .setAction(ProxyVpnService.ACTION_STOP)
    context.startService(intent)
}

suspend fun stopVpnServiceAndWait(context: Context) = coroutineScope {
    val stopped = async(start = CoroutineStart.UNDISPATCHED) {
        TunnelState.stopCompleted.first()
    }
    stopVpnService(context)
    if (withTimeoutOrNull(15_000) { stopped.await() } == null) {
        throw IllegalStateException("VPN shutdown timed out")
    }
}

@Composable
fun MainScreen(onOpenSettings: () -> Unit, activity: MainActivity) {
    val state by TunnelState.status.collectAsStateWithLifecycle()
    val lastErrorMessage by TunnelState.lastErrorMessage.collectAsStateWithLifecycle()
    val isRunning by TunnelState.isRunning.collectAsStateWithLifecycle()
    val traffic by TunnelState.traffic.collectAsStateWithLifecycle()
    val dnsStatus by TunnelState.dnsStatus.collectAsStateWithLifecycle()
    val tunnelConnectionStatus by TunnelState.tunnelConnectionStatus.collectAsStateWithLifecycle()
    val tunRouteStatus by TunnelState.tunRouteStatus.collectAsStateWithLifecycle()
    val context = activity
    val scope = rememberCoroutineScope()
    var exitError by remember { mutableStateOf("") }
    var startError by remember { mutableStateOf("") }
    var ipRefreshToken by remember { mutableIntStateOf(0) }
    var isRefreshingIps by remember { mutableStateOf(false) }
    var localIp by remember { mutableStateOf("Загрузка…") }
    var publicIpDirect by remember { mutableStateOf("Загрузка…") }
    var publicIpViaVpn by remember { mutableStateOf("Загрузка…") }
    val activeProfileName by TunnelState.activeProfileName.collectAsStateWithLifecycle()
    var showBatteryOptimizationWarning by remember { mutableStateOf(false) }
    var openAppDetailsForBackgroundRestriction by remember { mutableStateOf(false) }

    lastErrorMessage?.let { message ->
        val pages = remember(message) { paginateErrorMessage(message) }
        var page by remember(message) { mutableIntStateOf(0) }
        AlertDialog(
            onDismissRequest = { TunnelState.lastErrorMessage.value = null },
            title = { Text("Ошибка VPN") },
            text = {
                Text(
                    text = pages[page],
                    modifier = Modifier.heightIn(min = 96.dp)
                )
            },
            confirmButton = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (pages.size > 1) {
                        TextButton(
                            onClick = { page-- },
                            enabled = page > 0
                        ) {
                            Text("Назад")
                        }
                        Text("${page + 1}/${pages.size}")
                        TextButton(
                            onClick = { page++ },
                            enabled = page < pages.lastIndex
                        ) {
                            Text("Далее")
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { TunnelState.lastErrorMessage.value = null }) {
                    Text("Закрыть")
                }
            }
        )
    }

    LaunchedEffect(context) {
        val powerManager = context.getSystemService(PowerManager::class.java)
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val backgroundRestricted = activityManager?.isBackgroundRestricted == true
        val ignoringBatteryOptimizations =
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        openAppDetailsForBackgroundRestriction = backgroundRestricted
        showBatteryOptimizationWarning = shouldWarnAboutBackgroundRestriction(
            backgroundRestricted,
            ignoringBatteryOptimizations
        )
    }

    if (showBatteryOptimizationWarning) {
        AlertDialog(
            onDismissRequest = { showBatteryOptimizationWarning = false },
            title = { Text("Не отключайте Shmel_TV в фоне") },
            text = {
                Text(
                    "Android может остановить приложение в режиме экономии батареи или при очистке приложения из списка недавних. " +
                        "Разрешите работу без ограничений для стабильного VPN-соединения."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBatteryOptimizationWarning = false
                        try {
                            val action = if (openAppDetailsForBackgroundRestriction) {
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                            } else {
                                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                            }
                            val intent = if (openAppDetailsForBackgroundRestriction) {
                                Intent(action, Uri.fromParts("package", context.packageName, null))
                            } else {
                                Intent(action)
                            }
                            activity.startActivity(intent)
                        } catch (_: Exception) {
                            activity.startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", context.packageName, null)
                                )
                            )
                        }
                    }
                ) {
                    Text("Открыть настройки")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatteryOptimizationWarning = false }) {
                    Text("Позже")
                }
            }
        )
    }

    LaunchedEffect(context) {
        try {
            TunnelState.activeProfileName.value =
                SettingsStore.loadAll(context).resolveActiveProfileName()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.e("MainScreen", "Failed to get active profile name", exception)
        }
    }

    LaunchedEffect(state.status, isRunning) {
        if (isRunning && state.status == "Подключено") {
            ipRefreshToken++
        }
    }

    LaunchedEffect(ipRefreshToken) {
        isRefreshingIps = true
        try {
            localIp = try {
                withContext(Dispatchers.IO) {
                    IpAddressLookup.localIp(context) ?: "Недоступен"
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("MainScreen", "Failed to get local IP", exception)
                "Недоступен"
            }
            publicIpDirect = try {
                withContext(Dispatchers.IO) { IpAddressLookup.publicIpDirect() }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("MainScreen", "Failed to get public IP without VPN", exception)
                "Недоступен"
            }
            publicIpViaVpn = when {
                !isRunning -> "VPN выключен"
                state.status != "Подключено" -> "VPN не подключён"
                else -> try {
                    withContext(Dispatchers.IO) {
                        IpAddressLookup.publicIpViaProxy(SettingsStore.load(context))
                    }
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: Exception) {
                    Log.e("MainScreen", "Failed to get public IP through VPN", exception)
                    "Недоступен"
                }
            }
        } finally {
            isRefreshingIps = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(state.status)
            Spacer(Modifier.width(8.dp))
            Text(state.status, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.weight(1f))
            Text(
                text = "v${BuildConfig.VERSION_NAME}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall
            )
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onOpenSettings) { Text("Профили") }
        }
        Spacer(Modifier.height(12.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = Color.Transparent
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("IP-адреса", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Рабочий профиль: ${activeProfileName ?: "не выбран"}",
                    style = MaterialTheme.typography.bodyMedium
                )
                IpAddressRow("Локальный IP", localIp)
                IpAddressRow("Публичный IP без VPN", publicIpDirect)
                IpAddressRow("Публичный IP с VPN", publicIpViaVpn)
                Text(
                    "DNS приложений: $dnsStatus",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Маршруты TUN: $tunRouteStatus",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "TCP приложений: $tunnelConnectionStatus",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Публичный IP проверяется через api.ipify.org.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = { ipRefreshToken++ },
                    enabled = !isRefreshingIps
                ) {
                    Text(if (isRefreshingIps) "Обновляем IP…" else "Обновить IP")
                }
            }
        }
        Spacer(Modifier.weight(1f))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val isOff = !isRunning
            Button(
                onClick = {
                    if (isOff) {
                        scope.launch {
                            startError = ""
                            try {
                                val saved = SettingsStore.loadAll(activity)
                                val activeProfile = saved.resolveActiveProfile()
                                if (activeProfile == null || activeProfile.host.isBlank()) {
                                    onOpenSettings()
                                    return@launch
                                }
                                val prepareIntent = VpnService.prepare(activity)
                                if (prepareIntent != null) {
                                    activity.requestVpnPermission(prepareIntent)
                                } else {
                                    startVpnService(activity)
                                }
                            } catch (exception: CancellationException) {
                                throw exception
                            } catch (exception: Exception) {
                                Log.e("MainScreen", "Failed to start VPN", exception)
                                startError = "Не удалось запустить VPN: " +
                                    (exception.localizedMessage ?: exception.javaClass.simpleName)
                            }
                        }
                    } else {
                        stopVpnService(context)
                    }
                },
                enabled = isRunning || state.status != "Проверка...",
                modifier = Modifier.widthIn(min = 220.dp)
            ) {
                Text(if (isOff) "Подключить" else "Отключить")
            }
            if (startError.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(startError, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    scope.launch {
                        exitError = ""
                        try {
                            stopVpnServiceAndWait(activity)
                            activity.finishAndRemoveTask()
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: Exception) {
                            Log.e("MainScreen", "Failed to stop VPN before exit", exception)
                            exitError = "Не удалось отключить VPN. Приложение осталось открытым."
                        }
                    }
                },
                modifier = Modifier.widthIn(min = 220.dp)
            ) {
                Text("Выйти из приложения")
            }
            if (exitError.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(exitError, color = MaterialTheme.colorScheme.error)
            }
            if (state.reason.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    state.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (isRunning) {
                Spacer(Modifier.height(16.dp))
                Text("Трафик за текущую сессию")
                Text(
                    "Отправлено: ${Formatter.formatShortFileSize(context, traffic.uploadedBytes)} · " +
                        "Получено: ${Formatter.formatShortFileSize(context, traffic.downloadedBytes)}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun IpAddressRow(label: String, address: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(8.dp))
        Text(
            address,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun StatusDot(status: String) {
    val color = when (status) {
        "Подключено" -> Color(0xFF2E7D32)
        "Проверка..." -> Color(0xFFF9A825)
        "Ошибка авторизации (407)", "Нет связи с прокси",
        "Ошибка настроек приложений", "Ошибка запуска VPN",
        "Ошибка прокси (403)" -> Color(0xFFC62828)
        else -> if (status.startsWith("Ошибка прокси")) Color(0xFFC62828) else Color(0xFF757575)
    }
    Spacer(
        Modifier
            .size(10.dp)
            .background(color, shape = MaterialTheme.shapes.extraLarge)
    )
}

@Composable
fun SettingsScreen(
    onSaved: () -> Unit,
    onBack: () -> Unit,
    initialProfileName: String? = null,
    initialSettingsTab: Int = 0
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val installedApps by InstalledAppsCache.state.collectAsStateWithLifecycle()
    BackHandler(onBack = onBack)
    var loaded by remember { mutableStateOf(false) }
    var settingsLoadFailed by remember { mutableStateOf(false) }
    var showSettingsResetConfirmation by remember { mutableStateOf(false) }
    var resettingSettings by remember { mutableStateOf(false) }
    var protocol by remember { mutableStateOf("HTTP") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("3128") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var profiles by remember { mutableStateOf(emptyList<ProxyProfile>()) }
    var profileName by remember { mutableStateOf("") }
    var editingProfileName by remember(initialProfileName) {
        mutableStateOf(initialProfileName)
    }
    var activeProfileName by remember { mutableStateOf<String?>(null) }
    var profileMessage by remember { mutableStateOf("") }
    var profilesBusy by remember { mutableStateOf(false) }
    var diagnosticLoading by remember { mutableStateOf(false) }
    var diagnosticResult by remember { mutableStateOf<ProxyHealthCheckResult?>(null) }
    var perAppRoutingEnabled by remember { mutableStateOf(false) }
    var tunneledApps by remember { mutableStateOf(emptySet<String>()) }
    var passwordVisible by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var selectedSettingsTab by remember(initialSettingsTab) {
        mutableIntStateOf(initialSettingsTab)
    }
    val settingsTabs = SETTINGS_TABS

    LaunchedEffect(Unit) {
        try {
            val saved = SettingsStore.loadAll(context)
            val resolvedActiveName = saved.resolveActiveProfileName()
            val targetName = initialProfileName?.let { name ->
                saved.profiles.firstOrNull { it.name.equals(name, ignoreCase = true) }?.name
            } ?: resolvedActiveName
            editingProfileName = targetName
            val settings = targetName?.let { name ->
                saved.profiles.firstOrNull { it.name.equals(name, ignoreCase = true) }?.settings
            } ?: ProxySettings(
                protocol = "HTTP",
                host = "",
                port = 3128,
                username = "",
                password = "",
                perAppRoutingEnabled = false,
                tunneledApps = emptySet()
            )
            protocol = settings.protocol
            host = settings.host
            port = if (targetName == null) "" else settings.port.toString()
            username = settings.username
            password = settings.password
            perAppRoutingEnabled = settings.perAppRoutingEnabled
            tunneledApps = settings.tunneledApps
            profiles = saved.profiles
            activeProfileName = saved.resolveActiveProfileName()
            TunnelState.activeProfileName.value = activeProfileName
            profileName = targetName.orEmpty()
            loaded = true
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            Log.e("SettingsScreen", "Failed to load proxy settings", exception)
            error = "Не удалось загрузить настройки: " +
                (exception.localizedMessage ?: exception.javaClass.simpleName)
            settingsLoadFailed = exception is SavedSettingsCorruptException
        }
    }

    LaunchedEffect(selectedSettingsTab, profilesBusy) {
        if (selectedSettingsTab == 0 && !profilesBusy && loaded) {
            try {
                val saved = SettingsStore.loadAll(context)
                profiles = normalizeProxyProfiles(saved.profiles)
                activeProfileName = saved.resolveActiveProfileName()
                TunnelState.activeProfileName.value = activeProfileName
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("SettingsScreen", "Failed to reload proxy profiles", exception)
            }
        }
    }

    fun resetSavedSettings() {
        resettingSettings = true
        scope.launch {
            try {
                SettingsStore.reset(context)
                protocol = "HTTP"
                host = ""
                port = ""
                username = ""
                password = ""
                perAppRoutingEnabled = false
                tunneledApps = emptySet()
                profiles = emptyList()
                activeProfileName = null
                TunnelState.activeProfileName.value = null
                profileName = ""
                settingsLoadFailed = false
                loaded = true
                error = ""
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("SettingsScreen", "Failed to reset saved proxy settings", exception)
                error = "Не удалось сбросить настройки: " +
                    (exception.localizedMessage ?: exception.javaClass.simpleName)
            } finally {
                resettingSettings = false
                showSettingsResetConfirmation = false
            }
        }
    }

    fun currentProxySettings(portNumber: Int? = port.toIntOrNull(), passwordValue: String = password) =
        ProxySettings(
            protocol = protocol,
            host = host.trim(),
            port = portNumber ?: 3128,
            username = username,
            password = passwordValue,
            perAppRoutingEnabled = perAppRoutingEnabled,
            tunneledApps = tunneledApps
        )

    fun applyProfile(profile: ProxyProfile) {
        profilesBusy = true
        scope.launch {
            try {
                val activated = SettingsStore.activateProfile(context, profile.name)
                val activatedSettings = activated.settings
                protocol = activatedSettings.protocol
                host = activatedSettings.host
                port = activatedSettings.port.toString()
                username = activatedSettings.username
                password = activatedSettings.password
                perAppRoutingEnabled = activatedSettings.perAppRoutingEnabled
                tunneledApps = activatedSettings.tunneledApps
                profileName = profile.name
                activeProfileName = profile.name
                TunnelState.activeProfileName.value = profile.name
                diagnosticResult = null
                profileMessage = "Профиль выбран и сохранён как рабочий."
                error = ""
                if (TunnelState.isRunning.value) startVpnService(context)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("SettingsScreen", "Failed to activate proxy profile", exception)
                error = "Не удалось активировать профиль: " +
                    (exception.localizedMessage ?: exception.javaClass.simpleName)
            } finally {
                profilesBusy = false
            }
        }
    }

    fun editProfile(profile: ProxyProfile) {
        val settings = profile.settings
        protocol = settings.protocol
        host = settings.host
        port = settings.port.toString()
        username = settings.username
        password = settings.password
        perAppRoutingEnabled = settings.perAppRoutingEnabled
        tunneledApps = settings.tunneledApps
        profileName = profile.name
        diagnosticResult = null
        profileMessage = "Профиль загружен для редактирования. Рабочий профиль не изменён."
        error = ""
    }

    fun saveCurrentProfile() {
        val portNumber = port.trim().toIntOrNull() ?: if (port.isBlank()) 3128 else null
        when {
            profileName.isBlank() -> error = "Введите название профиля"
            host.isBlank() -> error = "Введите сервер перед сохранением профиля"
            portNumber == null || portNumber !in 1..65535 ->
                error = "Порт должен быть от 1 до 65535"
            username.isBlank() != password.isBlank() ->
                error = "Заполните оба поля или оставьте логин и пароль пустыми"
            perAppRoutingEnabled && tunneledApps.isEmpty() ->
                error = "Выберите хотя бы одно приложение или выключите режим"
            else -> {
                val normalizedName = profileName.trim()
                val settingsToSave = currentProxySettings(portNumber)
                val previousProfiles = profiles
                profiles = upsertProxyProfile(profiles, normalizedName, settingsToSave)
                profilesBusy = true
                scope.launch {
                    try {
                        profiles = SettingsStore.saveProfile(
                            context,
                            normalizedName,
                            settingsToSave,
                            makeActive = false
                        )
                        profiles = SettingsStore.loadAll(context).profiles
                        profileName = normalizedName
                        profileMessage = "Профиль сохранён."
                        error = ""
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: Exception) {
                        profiles = previousProfiles
                        Log.e("SettingsScreen", "Failed to save proxy profile", exception)
                        error = "Не удалось сохранить профиль: " +
                            (exception.localizedMessage ?: exception.javaClass.simpleName)
                    } finally {
                        profilesBusy = false
                    }
                }
            }
        }
    }

    fun deleteProxyProfile(name: String) {
        profilesBusy = true
        scope.launch {
            try {
                profiles = SettingsStore.deleteProfile(context, name)
                if (activeProfileName?.equals(name, ignoreCase = true) == true) {
                    activeProfileName = null
                    protocol = "HTTP"
                    host = ""
                    port = ""
                    username = ""
                    password = ""
                    perAppRoutingEnabled = false
                    tunneledApps = emptySet()
                    profileName = ""
                }
                if (TunnelState.activeProfileName.value?.equals(name, ignoreCase = true) == true) {
                    TunnelState.activeProfileName.value = null
                }
                profileMessage = "Профиль удалён."
                error = ""
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("SettingsScreen", "Failed to delete proxy profile", exception)
                error = "Не удалось удалить профиль: " +
                    (exception.localizedMessage ?: exception.javaClass.simpleName)
            } finally {
                profilesBusy = false
            }
        }
    }

    fun runProxyDiagnostic() {
        val portNumber = port.toIntOrNull()
        when {
            host.isBlank() -> diagnosticResult =
                ProxyHealthCheckResult("Проверка не выполнена", "Введите адрес прокси")
            portNumber == null || portNumber !in 1..65535 -> diagnosticResult =
                ProxyHealthCheckResult("Проверка не выполнена", "Порт должен быть от 1 до 65535")
            username.isBlank() != password.isBlank() -> diagnosticResult =
                ProxyHealthCheckResult("Проверка не выполнена", "Заполните оба поля авторизации")
            else -> {
                val settingsToCheck = currentProxySettings(portNumber)
                scope.launch {
                    diagnosticLoading = true
                    diagnosticResult = null
                    try {
                        diagnosticResult = withContext(Dispatchers.IO) {
                            val youtubeConnect = ProxyBridge.healthCheck(
                                settingsToCheck,
                                protectSocket = { true },
                                targetHost = "www.youtube.com",
                                targetPort = 443
                            )
                            if (youtubeConnect.status != "Подключено") {
                                return@withContext youtubeConnect.copy(
                                    reason = "TCP CONNECT к www.youtube.com:443: " +
                                        youtubeConnect.reason
                                )
                            }
                            val publicIp = IpAddressLookup.publicIpViaProxy(settingsToCheck)
                            ProxyHealthCheckResult(
                                "Подключено",
                                "TCP CONNECT к YouTube и проверка через прокси успешны. " +
                                    "Публичный IP: $publicIp. UDP/QUIC и работу самого приложения " +
                                    "эта проверка не подтверждает."
                            )
                        }
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: Exception) {
                        Log.e("SettingsScreen", "Proxy diagnostics failed", exception)
                        diagnosticResult = ProxyHealthCheckResult(
                            "Нет связи с прокси",
                            exception.localizedMessage ?: exception.javaClass.simpleName
                        )
                    } finally {
                        diagnosticLoading = false
                    }
                }
            }
        }
    }

    fun saveSettings(portNumber: Int) {
        scope.launch {
            try {
                val settingsToSave = currentProxySettings(portNumber)
                val desiredName = profileName.trim()
                if (desiredName.isEmpty()) {
                    error = "Введите название профиля"
                }
                val latestSaved = SettingsStore.loadAll(context)
                val originalName = editingProfileName
                    ?: activeProfileName
                var targetName = originalName
                if (desiredName.isEmpty()) {
                    error = "Введите название профиля"
                } else {
                    targetName = if (originalName != null &&
                        !originalName.equals(desiredName, ignoreCase = true)
                    ) {
                        val renamedProfiles = SettingsStore.renameProfile(
                            context,
                            originalName,
                            desiredName,
                            settingsToSave
                        )
                        editingProfileName = desiredName
                        profileName = desiredName
                        profiles = renamedProfiles
                        if (activeProfileName?.equals(originalName, ignoreCase = true) == true) {
                            activeProfileName = desiredName
                            TunnelState.activeProfileName.value = desiredName
                        }
                        val refreshed = SettingsStore.loadAll(context)
                        profiles = refreshed.profiles
                        val vpnRunning = TunnelState.isRunning.value
                        if (vpnRunning && activeProfileName?.equals(desiredName, ignoreCase = true) == true) {
                            startVpnService(context)
                        }
                        desiredName
                    } else {
                        originalName
                    }
                }
                if (targetName != null &&
                    originalName != null &&
                    originalName.equals(desiredName, ignoreCase = true)
                ) {
                    val updatedProfiles = normalizeProxyProfiles(
                        latestSaved.profiles.map { profile ->
                            if (profile.name.equals(targetName, ignoreCase = true)) {
                                profile.copy(settings = settingsToSave)
                            } else {
                                profile
                            }
                        }
                    )
                    profiles = updatedProfiles
                    val targetIsActive =
                        targetName.equals(activeProfileName, ignoreCase = true)
                    SettingsStore.save(
                        context,
                        if (targetIsActive) settingsToSave else latestSaved.proxy,
                        updatedProfiles,
                        activeProfileName
                    )
                    val vpnRunning = TunnelState.isRunning.value
                    if (vpnRunning && targetIsActive) startVpnService(context)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                Log.e("SettingsScreen", "Failed to save proxy settings", exception)
                val detail = exception.localizedMessage ?: exception.javaClass.simpleName
                error = "Не удалось сохранить настройки: $detail"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Настройки", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onBack) {
                Text("Назад")
            }
        }
        if (settingsLoadFailed) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Сохранённые данные не удалены. Если продолжить без восстановления невозможно, " +
                    "можно сбросить настройки и профили.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedButton(
                onClick = { showSettingsResetConfirmation = true },
                enabled = !resettingSettings,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (resettingSettings) "Сбрасываем…" else "Сбросить настройки и профили")
            }
        }
        if (showSettingsResetConfirmation) {
            AlertDialog(
                onDismissRequest = { showSettingsResetConfirmation = false },
                title = { Text("Сбросить сохранённые данные?") },
                text = {
                    Text("Будут удалены настройки прокси, пароли и все профили. Это действие нельзя отменить.")
                },
                confirmButton = {
                    TextButton(
                        onClick = ::resetSavedSettings,
                        enabled = !resettingSettings
                    ) {
                        Text("Сбросить")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showSettingsResetConfirmation = false },
                        enabled = !resettingSettings
                    ) {
                        Text("Отмена")
                    }
                }
            )
        }
        Spacer(Modifier.height(16.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = Color.Transparent
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                if (editingProfileName?.isNotBlank() == true &&
                    editingProfileName?.equals(activeProfileName, ignoreCase = true) == true &&
                    activeProfileName?.isNotBlank() == true
                ) {
                    Text("Рабочий профиль", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedTextField(
                    value = profileName,
                    onValueChange = { profileName = it },
                    label = { Text("Название профиля") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        ScrollableTabRow(
            selectedTabIndex = selectedSettingsTab,
            modifier = Modifier.fillMaxWidth(),
            edgePadding = 0.dp,
            containerColor = Color.Transparent
        ) {
            settingsTabs.forEachIndexed { index, title ->
                Tab(
                    selected = selectedSettingsTab == index,
                    onClick = { selectedSettingsTab = index },
                    modifier = Modifier
                        .widthIn(min = 88.dp)
                        .heightIn(min = 48.dp),
                    text = {
                        Text(
                            title,
                            maxLines = 1,
                            style = MaterialTheme.typography.labelLarge,
                            textAlign = TextAlign.Center
                        )
                    }
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        if (selectedSettingsTab == 0) {
        Text("Протокол")
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = protocol == "HTTP",
                onClick = {
                    if (protocol == "SOCKS5" && port == "1080") port = "3128"
                    protocol = "HTTP"
                    diagnosticResult = null
                },
                label = { Text("HTTP") }
            )
            FilterChip(
                selected = protocol == "HTTPS",
                onClick = {
                    if (protocol == "SOCKS5" && port == "1080") port = "3128"
                    protocol = "HTTPS"
                    diagnosticResult = null
                },
                label = { Text("HTTPS") }
            )
            FilterChip(
                selected = protocol == "SOCKS5",
                onClick = {
                    if (port == "3128") port = "1080"
                    protocol = "SOCKS5"
                    diagnosticResult = null
                },
                label = { Text("SOCKS5") }
            )
        }
        if (protocol == "SOCKS5") {
            Text(
                "Через TCP CONNECT передаются TCP-соединения. QUIC на UDP/443 отклоняется, чтобы " +
                    "приложения могли перейти на TCP; прочий UDP и TLS-обёртка до SOCKS5-сервера " +
                    "не поддерживаются. Учётные данные передаются без шифрования.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            Text(
                "Через HTTP/HTTPS-прокси передаётся TCP. QUIC на UDP/443 отклоняется, чтобы " +
                    "приложения, например YouTube, перешли на TCP через прокси. Другой UDP-трафик " +
                    "не поддерживается.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        }
        if (selectedSettingsTab == 0) {
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = host,
            onValueChange = {
                host = it
                diagnosticResult = null
            },
            label = { Text("Сервер") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = port,
            onValueChange = {
                port = it.filter(Char::isDigit).take(5)
                diagnosticResult = null
            },
            label = { Text("Порт") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = username,
            onValueChange = {
                username = it
                diagnosticResult = null
            },
            label = { Text("Имя пользователя") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = password,
            onValueChange = {
                password = it
                diagnosticResult = null
            },
            label = { Text("Пароль") },
            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                TextButton(onClick = { passwordVisible = !passwordVisible }) {
                    Text(if (passwordVisible) "Скрыть" else "Показать")
                }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = ::runProxyDiagnostic,
            enabled = loaded && !diagnosticLoading,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (diagnosticLoading) "Проверяем подключение…" else "Проверить подключение к прокси")
        }
        diagnosticResult?.let { result ->
            Text(
                text = if (result.reason.isBlank()) result.status else "${result.status}: ${result.reason}",
                style = MaterialTheme.typography.bodySmall,
                color = if (result.status == "Подключено") {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
        }
        }
        if (selectedSettingsTab == 1) {
        Spacer(Modifier.height(16.dp))
        Text("Маршрутизация по приложениям", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Раздельная маршрутизация по приложениям")
                Text(
                    if (perAppRoutingEnabled) {
                        "Через VPN идут только выбранные приложения"
                    } else {
                        "Через VPN идут все приложения"
                    },
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(
                checked = perAppRoutingEnabled,
                onCheckedChange = {
                    perAppRoutingEnabled = it
                    error = ""
                },
                enabled = loaded
            )
        }
        Text(
            "После сохранения активный VPN переподключится автоматически",
            style = MaterialTheme.typography.bodySmall
        )
        if (perAppRoutingEnabled) {
            Spacer(Modifier.height(8.dp))
            Text("Туннелировать приложения")
            when {
                !installedApps.isLoaded -> Text(
                    "Загружаем список приложений…",
                    style = MaterialTheme.typography.bodySmall
                )
                installedApps.apps.isEmpty() -> Text(
                    installedApps.error.ifBlank {
                        "Не удалось найти приложения с ярлыками запуска"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (installedApps.error.isNotBlank()) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                else -> {
                    val availableApps = installedApps.apps
                    if (installedApps.error.isNotBlank()) {
                        Text(
                            "Не удалось обновить список: ${installedApps.error}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (installedApps.isRefreshing) {
                        Text(
                            "Обновляем список в фоне…",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    val allAppsSelected = availableApps.all { it.packageName in tunneledApps }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = allAppsSelected,
                            onCheckedChange = { checked ->
                                tunneledApps = if (checked) {
                                    availableApps.mapTo(mutableSetOf()) { it.packageName }
                                } else {
                                    emptySet()
                                }
                                error = ""
                            }
                        )
                        Text("Выбрать все")
                    }
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 360.dp)
                    ) {
                        items(availableApps, key = SelectableApp::packageName) { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = app.packageName in tunneledApps,
                                    onCheckedChange = { checked ->
                                        tunneledApps = if (checked) {
                                            tunneledApps + app.packageName
                                        } else {
                                            tunneledApps - app.packageName
                                        }
                                        error = ""
                                    }
                                )
                                Column {
                                    Text(app.label)
                                    Text(
                                        app.packageName,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        }
        Spacer(Modifier.height(12.dp))
        if (error.isNotBlank()) {
            Text(error, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(4.dp))
        }
        Button(
            onClick = {
                val portNumber = port.toIntOrNull()
                error = when {
                    host.trim().isEmpty() -> "Введите сервер"
                    portNumber == null || portNumber !in 1..65535 -> "Порт должен быть от 1 до 65535"
                    username.isBlank() != password.isBlank() ->
                        "Заполните оба поля или оставьте логин и пароль пустыми"
                    perAppRoutingEnabled && tunneledApps.isEmpty() ->
                        "Выберите хотя бы одно приложение или выключите режим"
                    else -> ""
                }
                if (error.isEmpty()) {
                    saveSettings(portNumber!!)
                }
            },
            enabled = loaded && !profilesBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Сохранить")
        }
    }
}
