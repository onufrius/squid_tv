package ru.local.squidproxy

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ProxySettings(
    val protocol: String = "HTTP",
    val host: String = "",
    val port: Int = 3128,
    val username: String = "",
    val password: String = "",
    val noProxy: String = "localhost, 127.0.0.1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16",
    val perAppRoutingEnabled: Boolean = false,
    val tunneledApps: Set<String> = emptySet(),
    val dnsMode: DnsMode = DnsMode.NONE,
    val customDnsHost: String = "",
    val customDnsPort: Int = 443
)

data class ProxyProfile(
    val name: String,
    val settings: ProxySettings
)

data class SavedSettings(
    val proxy: ProxySettings,
    val profiles: List<ProxyProfile>,
    val activeProfileName: String? = null
)

internal fun SavedSettings.resolveActiveProfileName(): String? {
    val explicitlyActive = activeProfileName?.let { activeName ->
        profiles.firstOrNull { it.name.equals(activeName, ignoreCase = true) }?.name
    }
    if (explicitlyActive != null) return explicitlyActive
    if (profiles.size == 1) return profiles.single().name
    val matchingProfiles = profiles.filter { it.settings == proxy }
    return matchingProfiles.singleOrNull()?.name
}

internal fun SavedSettings.resolveActiveProfile(): ProxySettings? {
    val activeName = resolveActiveProfileName() ?: return null
    return profiles.firstOrNull { it.name.equals(activeName, ignoreCase = true) }?.settings
}

internal fun upsertProxyProfile(
    profiles: List<ProxyProfile>,
    name: String,
    settings: ProxySettings
): List<ProxyProfile> {
    val normalizedProfiles = normalizeProxyProfiles(profiles)
    val profileIndex = normalizedProfiles.indexOfFirst { it.name.equals(name, ignoreCase = true) }
    return if (profileIndex >= 0) {
        normalizedProfiles.toMutableList().apply {
            set(profileIndex, ProxyProfile(name, settings))
        }
    } else {
        normalizedProfiles + ProxyProfile(name, settings)
    }
}

internal fun normalizeProxyProfiles(profiles: List<ProxyProfile>): List<ProxyProfile> =
    buildList {
        profiles.forEach { profile ->
            val name = profile.name.trim()
            if (name.isNotEmpty()) {
                val existingIndex = indexOfFirst {
                    it.name.equals(name, ignoreCase = true)
                }
                val normalized = ProxyProfile(name, profile.settings)
                if (existingIndex >= 0) set(existingIndex, normalized) else add(normalized)
            }
        }
    }

internal fun encodeProxyProfiles(profiles: List<ProxyProfile>): JSONArray =
    JSONArray().apply {
        normalizeProxyProfiles(profiles).forEach { profile ->
            put(
                JSONObject()
                    .put("name", profile.name)
                    .put("settings", encodeProxySettings(profile.settings))
            )
        }
    }

internal fun decodeProxyProfiles(array: JSONArray?): List<ProxyProfile> =
    normalizeProxyProfiles(buildList {
        if (array == null) return@buildList
        for (index in 0 until array.length()) {
            val profile = array.optJSONObject(index) ?: continue
            val name = profile.optString("name").trim()
            val settings = profile.optJSONObject("settings") ?: continue
            if (name.isNotEmpty()) {
                add(ProxyProfile(name, decodeProxySettings(settings)))
            }
        }
    })

internal fun encodeProxySettings(settings: ProxySettings): JSONObject =
    JSONObject()
        .put("protocol", settings.protocol)
        .put("host", settings.host)
        .put("port", settings.port)
        .put("username", settings.username)
        .put("password", settings.password)
        .put("noProxy", settings.noProxy)
        .put("perAppRoutingEnabled", settings.perAppRoutingEnabled)
        .put("tunneledApps", JSONArray(settings.tunneledApps.sorted()))
        .put("dnsMode", settings.dnsMode.name)
        .put("customDnsHost", settings.customDnsHost)
        .put("customDnsPort", settings.customDnsPort)

internal fun decodeProxySettings(json: JSONObject): ProxySettings =
    ProxySettings(
        protocol = json.optString("protocol")
            .takeIf { it == "HTTP" || it == "HTTPS" || it == "SOCKS5" }
            ?: "HTTP",
        host = json.optString("host").trim(),
        port = json.optInt("port", 3128).coerceIn(1, 65535),
        username = json.optString("username"),
        password = json.optString("password"),
        noProxy = json.optString("noProxy", ProxySettings().noProxy),
        perAppRoutingEnabled = json.optBoolean("perAppRoutingEnabled", false),
        tunneledApps = json.optJSONArray("tunneledApps")?.let { apps ->
            buildSet {
                for (index in 0 until apps.length()) {
                    apps.optString(index).takeIf(String::isNotBlank)?.let(::add)
                }
            }
        } ?: emptySet(),
        dnsMode = DnsMode.fromStorage(json.optString("dnsMode", DnsMode.NONE.name)),
        customDnsHost = json.optString("customDnsHost").trim(),
        customDnsPort = json.optInt("customDnsPort", 443).coerceIn(1, 65535)
    )

internal fun selectProxyProfile(
        saved: SavedSettings,
        name: String
): SavedSettings? {
        val profile = saved.profiles.firstOrNull {
            it.name.equals(name, ignoreCase = true)
        } ?: return null
        return SavedSettings(
            proxy = profile.settings,
            profiles = normalizeProxyProfiles(saved.profiles),
            activeProfileName = profile.name
        )
}

internal fun updateActiveProxyProfile(
        saved: SavedSettings,
        settings: ProxySettings
): SavedSettings {
        val activeName = saved.resolveActiveProfileName()
        val profiles = if (activeName == null) {
            saved.profiles
        } else {
            upsertProxyProfile(saved.profiles, activeName, settings)
        }
        return SavedSettings(settings, normalizeProxyProfiles(profiles), activeName)
}

internal fun renameProxyProfile(
        saved: SavedSettings,
        oldName: String,
        newName: String,
        settings: ProxySettings
): SavedSettings? {
        val normalizedOldName = oldName.trim()
        val normalizedNewName = newName.trim()
        if (normalizedOldName.isEmpty() || normalizedNewName.isEmpty()) return null
        if (
            !normalizedOldName.equals(normalizedNewName, ignoreCase = true) &&
            saved.profiles.any { it.name.equals(normalizedNewName, ignoreCase = true) }
        ) return null
        val oldProfile = saved.profiles.firstOrNull {
            it.name.equals(normalizedOldName, ignoreCase = true)
        } ?: return null
        val updatedProfiles = saved.profiles
            .filterNot { it.name.equals(normalizedOldName, ignoreCase = true) }
            .let { upsertProxyProfile(it, normalizedNewName, settings) }
        val oldWasActive =
            saved.resolveActiveProfileName()?.equals(normalizedOldName, ignoreCase = true) == true
        val activeName = if (oldWasActive) normalizedNewName else saved.resolveActiveProfileName()
        val proxy = if (oldWasActive) {
            settings
        } else if (updatedProfiles.size == 1) {
            updatedProfiles.single().settings
        } else {
            oldProfile.settings.takeIf { oldProfile.settings == saved.proxy }
                ?: saved.proxy
        }
        return SavedSettings(
            proxy = proxy,
            profiles = normalizeProxyProfiles(updatedProfiles),
            activeProfileName = activeName
        )
}

class SavedSettingsCorruptException(cause: Throwable) : IOException(
    "Не удалось прочитать или расшифровать сохранённые настройки. Данные не удалены.",
    cause
)

private val Context.settingsDataStore by preferencesDataStore("squid_settings")
private val ENCRYPTED_SETTINGS = stringPreferencesKey("encrypted_settings")

object SettingsStore {
    private const val KEY_ALIAS = "squid_proxy_aes_key"
    private val storageMutex = Mutex()
    @Volatile private var cachedSavedSettings: SavedSettings? = null

    suspend fun load(context: Context): ProxySettings = loadAll(context).proxy

    suspend fun loadAll(context: Context): SavedSettings {
        cachedSavedSettings?.let { return it }
        val encoded = context.settingsDataStore.data.first()[ENCRYPTED_SETTINGS]
        if (encoded.isNullOrEmpty()) {
            return SavedSettings(ProxySettings(), emptyList()).also {
                cachedSavedSettings = it
            }
        }
        return try {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            if (bytes.size <= 12) throw GeneralSecurityException("Invalid encrypted settings")
            val iv = bytes.copyOfRange(0, 12)
            val ciphertext = bytes.copyOfRange(12, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getKey(), GCMParameterSpec(128, iv))
            val json = JSONObject(String(cipher.doFinal(ciphertext), Charsets.UTF_8))
            SavedSettings(
                proxy = readSettings(json),
                profiles = readProfiles(json.optJSONArray("profiles")),
                activeProfileName = json.optString("activeProfileName").trim()
                    .takeIf(String::isNotEmpty)
            ).also { cachedSavedSettings = it }
        } catch (exception: Exception) {
            throw SavedSettingsCorruptException(exception)
        }
    }

    suspend fun save(
        context: Context,
        settings: ProxySettings,
        profiles: List<ProxyProfile>? = null,
        activeProfileName: String? = null
    ) = storageMutex.withLock {
        saveLocked(context, settings, profiles, activeProfileName)
    }

    private suspend fun saveLocked(
        context: Context,
        settings: ProxySettings,
        profiles: List<ProxyProfile>? ,
        activeProfileName: String?
    ) = withContext(Dispatchers.IO) {
        val savedProfiles = profiles ?: loadAll(context).profiles
        val json = writeSettings(settings)
            .put("profiles", writeProfiles(savedProfiles))
            .put("activeProfileName", activeProfileName)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getKey())
        val iv = cipher.iv ?: throw GeneralSecurityException("Android Keystore did not provide an IV")
        val ciphertext = cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
        context.settingsDataStore.edit { preferences ->
            preferences[ENCRYPTED_SETTINGS] = encoded
        }
        cachedSavedSettings = SavedSettings(settings, normalizeProxyProfiles(savedProfiles), activeProfileName)
    }

    suspend fun saveProfile(
        context: Context,
        name: String,
        settings: ProxySettings,
        makeActive: Boolean = true
    ): List<ProxyProfile> = storageMutex.withLock {
        val normalizedName = name.trim()
        require(normalizedName.isNotEmpty()) { "Введите название профиля" }
        require(settings.host.trim().isNotEmpty()) { "Введите сервер перед сохранением профиля" }
        require(settings.port in 1..65535) { "Порт должен быть от 1 до 65535" }
        val saved = loadAll(context)
        val normalizedProfiles = normalizeProxyProfiles(saved.profiles)
        val updatedProfiles = upsertProxyProfile(normalizedProfiles, normalizedName, settings)
        val existingActiveName = saved.resolveActiveProfileName()
        val activeName = when {
            makeActive -> normalizedName
            updatedProfiles.size == 1 -> updatedProfiles.single().name
            else -> existingActiveName
        }
        val proxyToSave = when {
            makeActive -> settings
            updatedProfiles.size == 1 -> updatedProfiles.single().settings
            else -> saved.proxy
        }
        saveLocked(context, proxyToSave, updatedProfiles, activeName)
        val stored = loadAll(context)
        val storedProfile = stored.profiles.firstOrNull {
            it.name.equals(normalizedName, ignoreCase = true)
        } ?: throw IOException("Профиль не сохранился")
        require(storedProfile.settings == settings) { "Профиль сохранился с неполными настройками" }
        if (makeActive) {
            require(stored.resolveActiveProfileName() == storedProfile.name) {
                "Не удалось установить рабочий профиль"
            }
        }
        stored.profiles
    }

    suspend fun renameProfile(
        context: Context,
        oldName: String,
        newName: String,
        settings: ProxySettings
    ): List<ProxyProfile> = storageMutex.withLock {
        val saved = loadAll(context)
        val renamed = renameProxyProfile(saved, oldName, newName, settings)
            ?: throw IOException("Не удалось переименовать профиль")
        saveLocked(
            context,
            renamed.proxy,
            renamed.profiles,
            renamed.activeProfileName
        )
        val stored = loadAll(context)
        require(
            stored.profiles.any {
                it.name.equals(newName.trim(), ignoreCase = true) &&
                    it.settings == settings
            }
        ) { "Профиль не переименован" }
        stored.profiles
    }

    suspend fun activateProfile(
        context: Context,
        name: String
    ): ProxyProfile = storageMutex.withLock {
        val normalizedName = name.trim()
        require(normalizedName.isNotEmpty()) { "Профиль не выбран" }
        val saved = loadAll(context)
        val selected = selectProxyProfile(saved, normalizedName)
            ?: throw IOException("Профиль не найден")
        val profile = selected.profiles.first {
            it.name.equals(normalizedName, ignoreCase = true)
        }
        saveLocked(context, selected.proxy, selected.profiles, selected.activeProfileName)
        val stored = loadAll(context)
        require(stored.resolveActiveProfileName() == profile.name) {
            "Не удалось выбрать рабочий профиль"
        }
        require(stored.resolveActiveProfile() == profile.settings) {
            "Выбранный профиль был сохранён с неверными настройками"
        }
        profile
    }

    suspend fun deleteProfile(context: Context, name: String): List<ProxyProfile> =
        storageMutex.withLock {
        val saved = loadAll(context)
        val updatedProfiles = saved.profiles.filterNot {
            it.name.equals(name, ignoreCase = true)
        }
        val resolvedActiveName = saved.resolveActiveProfileName()
        val deletingActive = resolvedActiveName?.equals(name, ignoreCase = true) == true
        val activeProfileName = if (deletingActive) {
            updatedProfiles.firstOrNull()?.name
        } else {
            resolvedActiveName
        }
        val proxyToSave = if (updatedProfiles.size == 1) {
            updatedProfiles.single().settings
        } else if (updatedProfiles.isEmpty()) {
            ProxySettings()
        } else if (deletingActive) {
            updatedProfiles.firstOrNull()?.settings ?: saved.proxy
        } else {
            saved.proxy
        }
        saveLocked(context, proxyToSave, updatedProfiles, activeProfileName)
        updatedProfiles
    }

    private fun readSettings(json: JSONObject): ProxySettings =
        decodeProxySettings(json)

    private fun readProfiles(array: JSONArray?): List<ProxyProfile> =
        decodeProxyProfiles(array)

    private fun writeProfiles(profiles: List<ProxyProfile>): JSONArray =
        encodeProxyProfiles(profiles)

    private fun writeSettings(settings: ProxySettings): JSONObject =
        encodeProxySettings(settings)

    object ProxyConfigFile {
        private const val FORMAT_VERSION = 1
        private const val MAX_FILE_SIZE_BYTES = 1_048_576

        suspend fun export(context: Context, uri: Uri, settings: ProxySettings) =
            withContext(Dispatchers.IO) {
                val json = JSONObject()
                    .put("formatVersion", FORMAT_VERSION)
                    .put("protocol", settings.protocol)
                    .put("host", settings.host)
                    .put("port", settings.port)
                    .put("username", settings.username)
                    .put("noProxy", settings.noProxy)
                    .put("perAppRoutingEnabled", settings.perAppRoutingEnabled)
                    .put("tunneledApps", JSONArray(settings.tunneledApps.sorted()))
                    .put("dnsMode", settings.dnsMode.name)
                    .put("customDnsHost", settings.customDnsHost)
                    .put("customDnsPort", settings.customDnsPort)
                val output = context.contentResolver.openOutputStream(uri, "wt")
                    ?: throw IOException("Не удалось открыть файл для записи")
                output.use {
                    it.write(json.toString(2).toByteArray(Charsets.UTF_8))
                }
            }

        suspend fun import(context: Context, uri: Uri): ProxySettings = withContext(Dispatchers.IO) {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Не удалось открыть файл для чтения")
            val bytes = input.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_FILE_SIZE_BYTES) {
                        throw IOException("Файл конфигурации слишком большой")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            decode(bytes)
        }

        private fun decode(bytes: ByteArray): ProxySettings {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            require(json.optInt("formatVersion", -1) == FORMAT_VERSION) {
                "Неподдерживаемый формат файла конфигурации"
            }
            val protocol = json.getString("protocol")
            require(protocol == "HTTP" || protocol == "HTTPS" || protocol == "SOCKS5") {
                "Неизвестный протокол прокси"
            }
            val port = json.getInt("port")
            require(port in 1..65535) {
                "Порт должен быть от 1 до 65535"
            }
            val dnsModeValue = json.optString("dnsMode", DnsMode.NONE.name)
            val dnsMode = if (dnsModeValue == "PROFILE_PROXY") DnsMode.NONE else
                DnsMode.entries.firstOrNull { it.name == dnsModeValue }
                ?: throw IllegalArgumentException("Неизвестный режим DNS")
            val customDnsHost = json.optString("customDnsHost").trim()
            val customDnsPort = json.optInt("customDnsPort", 443)
            if (dnsMode == DnsMode.CUSTOM) {
                require(isValidDohHost(customDnsHost)) {
                    "Укажите корректный адрес DoH-сервера"
                }
                require(customDnsPort in 1..65535) {
                    "Порт DoH-сервера должен быть от 1 до 65535"
                }
            }
            val apps = json.optJSONArray("tunneledApps")?.let { array ->
                buildSet {
                    for (index in 0 until array.length()) {
                        add(array.getString(index))
                    }
                }
            } ?: emptySet()
            return ProxySettings(
                protocol = protocol,
                host = json.getString("host").trim(),
                port = port,
                username = json.getString("username"),
                password = "",
                noProxy = json.optString("noProxy", ProxySettings().noProxy),
                perAppRoutingEnabled = json.optBoolean("perAppRoutingEnabled", false),
                tunneledApps = apps,
                dnsMode = dnsMode,
                customDnsHost = customDnsHost,
                customDnsPort = customDnsPort.coerceIn(1, 65535)
            )
        }
    }

    suspend fun reset(context: Context) = storageMutex.withLock {
        withContext(Dispatchers.IO) {
        context.settingsDataStore.edit { it.remove(ENCRYPTED_SETTINGS) }
        cachedSavedSettings = SavedSettings(ProxySettings(), emptyList())
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (containsAlias(KEY_ALIAS)) deleteEntry(KEY_ALIAS)
        }
        }
    }

    private fun getKey(): SecretKey {
        val androidKeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = androidKeyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val keyGenerator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        keyGenerator.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGenerator.generateKey()
    }
}
