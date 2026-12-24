package com.way4skydive.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.store by preferencesDataStore("model")

class SettingsRepository(context: Context) {
    private val store = context.applicationContext.store
    private val preset = stringPreferencesKey("preset")
    private val protocol = stringPreferencesKey("protocol")
    private val url = stringPreferencesKey("url")
    private val token = stringPreferencesKey("encryptedKey")
    private val model = stringPreferencesKey("model")
    private val steps = intPreferencesKey("steps")
    private val delay = longPreferencesKey("delay")
    private val intentFilter = booleanPreferencesKey("requireCommandIntent")
    private val guard = booleanPreferencesKey("guard")
    private val http = booleanPreferencesKey("http")

    private val tokens = intPreferencesKey("maxTokens")
    private val fast = booleanPreferencesKey("fast")
    private val cloud = booleanPreferencesKey("cloud")
    private val asrUrl = stringPreferencesKey("asrUrl")
    private val asrModel = stringPreferencesKey("asrModel")
    private val asrToken = stringPreferencesKey("asrEncryptedKey")
    private val share = booleanPreferencesKey("share")
    private val asrHttp = booleanPreferencesKey("asrHttp")

    private val stream = booleanPreferencesKey("duplex")
    private val video = booleanPreferencesKey("video")
    private val fps = intPreferencesKey("fps")
    private val inference = stringPreferencesKey("inference")
    private val concurrent = intPreferencesKey("concurrent")
    private val interval = longPreferencesKey("interval")
    private val legacyCap = intPreferencesKey("cap")
    private val cap = intPreferencesKey("tokenCap")
    private val mode = stringPreferencesKey("mode")
    private val speak = booleanPreferencesKey("speak")

    private val key by lazy {
        val alias = "way4skydive.model"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }

    private fun encrypt(secret: String, endpoint: String) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key)
        updateAAD(endpoint.toByteArray())
        Base64.encodeToString(iv + doFinal(secret.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String, endpoint: String): String {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            updateAAD(endpoint.toByteArray())
            doFinal(bytes, 12, bytes.size - 12).decodeToString()
        }
    }

    val configFlow: Flow<ModelConfig> = store.data.map { p ->
        val d = ModelConfig()
        val endpoint = p[url] ?: d.baseUrl
        val address = p[asrUrl] ?: d.asr.baseUrl
        val secret = p[asrToken]?.let { runCatching { decrypt(it, "asr:$address") }.getOrNull() }
        ModelConfig(
            p[preset] ?: d.presetId,
            p[protocol]?.let(ApiProtocol::valueOf) ?: d.protocol,
            endpoint, p[token]?.let { runCatching { decrypt(it, endpoint) }.getOrDefault("") }.orEmpty(),
            p[model] ?: d.modelId, p[steps]?.takeIf { it >= 0 } ?: d.maxSteps, p[delay] ?: d.stepDelayMs,
            p[guard] ?: d.safetyGuardEnabled, p[http] ?: false,
            p[tokens] ?: d.maxTokens, p[fast] ?: false,
            AsrConfig(p[cloud] == true && (p[asrToken] == null || secret != null), address,
                p[asrModel] ?: d.asr.modelId, secret.orEmpty(), p[share] == true, p[asrHttp] == true),
            DuplexConfig(p[stream] ?: true, p[video] == true, p[fps] ?: 5,
                p[inference]?.let(InferenceMode::valueOf) ?: InferenceMode.ADAPTIVE_MULTI_FRAME,
                p[concurrent] ?: 1, p[interval] ?: 1000L, readTokenCap(p[cap], p[legacyCap]),
                p[mode]?.let(ExecutionMode::valueOf) ?: ExecutionMode.DRIVE, p[speak] == true),
            requireCommandIntent = p[intentFilter] ?: d.requireCommandIntent
        ).resolvePreset()
    }

    suspend fun saveConfig(c: ModelConfig) {
        c.validate()
        val a = c.asr
        if (a.cloud) a.credential(c)
        store.edit {
            it[preset] = c.presetId
            it[protocol] = c.protocol.name
            it[url] = c.baseUrl
            it[token] = encrypt(c.apiKey, c.baseUrl)
            it[tokens] = c.maxTokens
            it[fast] = c.fastMode
            with(c.duplex) {
                it[stream] = enabled
                it[this@SettingsRepository.video] = this.video
                it[fps] = captureFps
                it[inference] = duplexInferenceMode.name
                it[concurrent] = maxInFlight
                it[interval] = minDispatchIntervalMs
                it.remove(legacyCap)
                it[cap] = tokenCap
                it[mode] = execution.name
                it[this@SettingsRepository.speak] = this.speak
            }
            it[cloud] = a.cloud
            it[asrUrl] = a.baseUrl
            it[asrModel] = a.modelId
            it[share] = a.shareKey && a.apiKey.isBlank()
            it[asrHttp] = a.allowHttp
            if (a.apiKey.isBlank()) it.remove(asrToken)
            else it[asrToken] = encrypt(a.apiKey, "asr:${a.baseUrl}")
            it[model] = c.modelId
            it[steps] = c.maxSteps
            it[delay] = c.stepDelayMs
            it[guard] = c.safetyGuardEnabled
            it[intentFilter] = c.requireCommandIntent
            it[http] = c.allowHttp
        }
    }

    suspend fun clear() { store.edit { it.clear() } }
}
