package com.shynivr.pico.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Simple SharedPreferences-backed configuration store.
 *
 * SharedPreferences is NOT multi-process safe, and MainActivity (main process) and
 * VrPlayerActivity (:vr process) both persist preferences. Account credentials live in
 * [PREF_NAME] (written only by the main process) while player preferences live in a
 * separate [PREF_NAME_PLAYER] file, so the :vr process can never clobber the auth token,
 * password, or server URL with a stale snapshot.
 */
object PrefsStore {
    private const val PREF_NAME = "shyni_vr_prefs"
    private const val PREF_NAME_PLAYER = "shyni_vr_player_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_TOKEN = "auth_token"
    private const val KEY_TOKEN_OWNER = "auth_token_owner"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_VR_PREFS = "vr_prefs_json"
    private const val KEY_PLAYER_PKG = "preferred_player_pkg"
    private const val KEY_PLAYER_ACT = "preferred_player_act"
    private const val KEY_PLAYER_LABEL = "preferred_player_label"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var appContext: Context
    private lateinit var prefs: SharedPreferences
    private var playerPrefsRef: SharedPreferences? = null

    private val playerPrefs: SharedPreferences
        get() = playerPrefsRef ?: appContext
            .getSharedPreferences(PREF_NAME_PLAYER, Context.MODE_PRIVATE)
            .also { playerPrefsRef = it }

    fun init(context: Context) {
        if (!::prefs.isInitialized) {
            appContext = context.applicationContext
            prefs = appContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_DEVICE_ID, null).isNullOrBlank()) {
                prefs.edit().putString(KEY_DEVICE_ID, "pico-${UUID.randomUUID()}").apply()
            }
            if (prefs.getString(KEY_DEVICE_NAME, null).isNullOrBlank()) {
                prefs.edit().putString(KEY_DEVICE_NAME, "PICO VR (${android.os.Build.MODEL})").apply()
            }
        }
    }

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "")?.trim()?.trimEnd('/').orEmpty()
        set(value) = prefs.edit().putString(KEY_SERVER_URL, value.trim().trimEnd('/')).apply()

    var username: String
        get() = prefs.getString(KEY_USERNAME, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_USERNAME, value.trim()).apply()

    var password: String
        get() = prefs.getString(KEY_PASSWORD, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PASSWORD, value).apply()

    var authToken: String
        get() = prefs.getString(KEY_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TOKEN, value).apply()

    var authTokenOwner: String
        get() = prefs.getString(KEY_TOKEN_OWNER, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TOKEN_OWNER, value).apply()

    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, "pico-unknown").orEmpty()

    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, "PICO VR").orEmpty()
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value.trim()).apply()

    val currentOwnerKey: String
        get() = "${serverUrl.lowercase()}\n$username"

    val hasServerConfig: Boolean
        get() = serverUrl.isNotEmpty() && username.isNotEmpty()

    fun saveServer(profile: ServerProfile) {
        val changed = profile.trimmedUrl.lowercase() != serverUrl.lowercase() || profile.username.trim() != username
        prefs.edit().apply {
            putString(KEY_SERVER_URL, profile.trimmedUrl)
            putString(KEY_USERNAME, profile.username.trim())
            putString(KEY_PASSWORD, profile.password)
            if (changed) {
                putString(KEY_TOKEN, "")
                putString(KEY_TOKEN_OWNER, "")
            }
        }.apply()
    }

    fun getServerProfile(): ServerProfile = ServerProfile(
        url = serverUrl,
        username = username,
        password = password
    )

    fun saveVrPrefs(vr: VrPreferences) {
        playerPrefs.edit().putString(KEY_VR_PREFS, json.encodeToString(vr)).apply()
    }

    fun loadVrPrefs(): VrPreferences {
        // One-time migration from the legacy location (account prefs file).
        val raw = playerPrefs.getString(KEY_VR_PREFS, null)
            ?: prefs.getString(KEY_VR_PREFS, null)?.also {
                playerPrefs.edit().putString(KEY_VR_PREFS, it).apply()
            }
            ?: return VrPreferences()
        return runCatching { json.decodeFromString<VrPreferences>(raw) }.getOrDefault(VrPreferences())
    }

    var preferredPlayerPkg: String
        get() = prefs.getString(KEY_PLAYER_PKG, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PLAYER_PKG, value).apply()

    var preferredPlayerActivity: String
        get() = prefs.getString(KEY_PLAYER_ACT, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PLAYER_ACT, value).apply()

    var preferredPlayerLabel: String
        get() = prefs.getString(KEY_PLAYER_LABEL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_PLAYER_LABEL, value).apply()

    fun savePreferredPlayer(pkg: String, activity: String, label: String) {
        prefs.edit()
            .putString(KEY_PLAYER_PKG, pkg)
            .putString(KEY_PLAYER_ACT, activity)
            .putString(KEY_PLAYER_LABEL, label)
            .apply()
    }

    fun clearPreferredPlayer() {
        prefs.edit()
            .remove(KEY_PLAYER_PKG)
            .remove(KEY_PLAYER_ACT)
            .remove(KEY_PLAYER_LABEL)
            .apply()
    }
}
