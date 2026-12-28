package com.umedjon.dictationtj.updates

import android.content.Context
import android.os.Build
import com.umedjon.dictationtj.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Locale

const val UPDATE_REPO = "https://github.com/UMEDJON12/dictation-tj-updates/releases/"
const val UPDATE_JSON_URL = UPDATE_REPO + "latest/download/update.json"
const val UPDATE_CERT_SHA256 = "699a7b261f17e3f7387afe87aac8637823c60ee4737349ad5e8779d6e798e2d2"
const val MAX_UPDATE_APK = 256L * 1024 * 1024

data class UpdateInfo(
    val versionName: String,
    val versionCode: Long,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
    val minSdk: Int,
    val changelog: String,
    val changelogs: Map<String, String>,
    val rawJson: String,
    val certificateSha256: String,
) {
    fun notes(): String {
        val code = Locale.getDefault().language.lowercase(Locale.ROOT)
        return changelogs[code]?.takeIf { it.isNotBlank() }
            ?: changelogs["ru"]?.takeIf { it.isNotBlank() }
            ?: changelogs["en"]?.takeIf { it.isNotBlank() }
            ?: changelog
    }

    companion object {
        fun parse(
            json: String,
            installedCode: Long = BuildConfig.VERSION_CODE.toLong(),
            sdk: Int = Build.VERSION.SDK_INT,
        ): UpdateInfo? {
            val root = JSONObject(json)
            require(root.getString("packageName") == BuildConfig.APPLICATION_ID) {
                "Обновление предназначено для другого приложения"
            }
            val cert = root.getString("certificateSha256").lowercase(Locale.ROOT)
            require(cert == UPDATE_CERT_SHA256) {
                "Не совпадает подпись обновления"
            }
            val name = root.getString("versionName")
            val code = root.getLong("versionCode")
            val minSdk = root.optInt("minSdk", 26)
            require(name.matches(Regex("[0-9A-Za-z._-]{1,64}"))) {
                "Повреждено описание обновления"
            }
            if (code <= installedCode || (sdk > 0 && minSdk > sdk)) return null
            val apkUrl = root.getString("apkUrl")
            require(apkUrl == UPDATE_REPO + "download/v$name/DictationTJ-$name.apk") {
                "Недопустимый адрес APK"
            }
            val hash = root.getString("sha256").lowercase(Locale.ROOT)
            require(hash.matches(Regex("[0-9a-f]{64}"))) {
                "Повреждено описание обновления"
            }
            val size = root.getLong("size")
            require(size in 1..MAX_UPDATE_APK) {
                "Повреждено описание обновления"
            }
            val fallback = root.optString("changelog")
            val map = mutableMapOf<String, String>()
            root.optJSONObject("changelogs")?.let { notes ->
                for (lang in listOf("ru", "tg", "en")) {
                    notes.optString(lang).takeIf { it.isNotBlank() }?.let { map[lang] = it }
                }
            }
            return UpdateInfo(name, code, apkUrl, hash, size, minSdk, fallback, map, json, cert)
        }
    }
}

enum class UpdateStage { PREPARING, DOWNLOADING, VERIFYING, WAITING }

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val versionName: String) : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val stage: UpdateStage, val percent: Int) : UpdateState
    data class Installing(val info: UpdateInfo?) : UpdateState
    data class Failed(val reason: String, val info: UpdateInfo? = null) : UpdateState
    data class Installed(val versionName: String) : UpdateState
}

/** Compatibility facade used by Application startup and UpdateCheckWorker (zero push notifications). */
object Updates {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    fun initialize(context: Context) {
        AppUpdates.cleanupInstalled(context.applicationContext)
        val cached = AppUpdates.cachedSpec(context.applicationContext)
        if (cached != null) {
            _state.value = UpdateState.Available(cached)
        }
    }

    fun enqueueIfDue(context: Context) {
        // Auto-check happens cleanly on app entry and every 60s in foreground (SmartVoice TJ style),
        // without sending push/background "update available" notifications.
        AppUpdates.silentCacheRefreshIfDue(context.applicationContext)
    }

    suspend fun check(context: Context, manual: Boolean): UpdateState {
        return AppUpdates.silentCacheCheck(context.applicationContext).also { _state.value = it }
    }

    internal fun publish(state: UpdateState) {
        _state.value = state
    }

    internal fun cachedInfo(context: Context): UpdateInfo? =
        AppUpdates.cachedSpec(context.applicationContext)
}
