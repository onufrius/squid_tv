package ru.local.shmel_tv

import android.content.Context
import android.util.Base64
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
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
    val perAppRoutingEnabled: Boolean = false,
    val tunneledApps: Set<String> = emptySet()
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
        .put("perAppRoutingEnabled", settings.perAppRoutingEnabled)
        .put("tunneledApps", JSONArray(settings.tunneledApps.sorted()))

internal fun decodeProxySettings(json: JSONObject): ProxySettings =
    ProxySettings(
        protocol = json.optString("protocol")
            .takeIf { it == "HTTP" || it == "HTTPS" || it == "SOCKS5" }
            ?: "HTTP",
        host = json.optString("host").trim(),
        port = json.optInt("port", 3128).coerceIn(1, 65535),
        username = json.optString("username"),
        password = json.optString("password"),
        perAppRoutingEnabled = json.optBoolean("perAppRoutingEnabled", false),
        tunneledApps = json.optJSONArray("tunneledApps")?.let { apps ->
            buildSet {
                for (index in 0 until apps.length()) {
                    apps.optString(index).takeIf(String::isNotBlank)?.let(::add)
                }
            }
        } ?: emptySet()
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

private val Context.settingsDataStore by preferencesDataStore("shmel_tv_settings")
private val ENCRYPTED_SETTINGS = stringPreferencesKey("encrypted_settings")

object SettingsStore {
    private const val KEY_ALIAS = "shmel_tv_aes_key"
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
