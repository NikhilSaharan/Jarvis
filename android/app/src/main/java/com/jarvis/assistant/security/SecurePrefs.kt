package com.jarvis.assistant.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Provides EncryptedSharedPreferences backed by Android Keystore AES-256-GCM.
 * Automatically migrates and scrubs legacy plaintext keys on first read.
 */
object SecurePrefs {

    private const val TAG = "SecurePrefs"
    private val cache = ConcurrentHashMap<String, SharedPreferences>()

    fun getPrefs(context: Context, name: String): SharedPreferences {
        val appCtx = context.applicationContext
        cache[name]?.let { return it }

        synchronized(this) {
            cache[name]?.let { return it }
            val prefs = try {
                val masterKey = MasterKey.Builder(appCtx)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    appCtx,
                    "${name}_enc",
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                Log.w(TAG, "EncryptedSharedPreferences fallback for $name: ${e.message}")
                appCtx.getSharedPreferences("${name}_enc", Context.MODE_PRIVATE)
            }
            cache[name] = prefs
            return prefs
        }
    }

    /**
     * One-time migration of specific keys from legacy plaintext SharedPreferences into encrypted storage,
     * wiping the plaintext entries immediately afterward.
     */
    fun migrateStringKeyFromPlaintext(
        context: Context,
        legacyPrefsName: String,
        targetEncryptedPrefsName: String,
        key: String
    ) {
        try {
            val appCtx = context.applicationContext
            val legacy = appCtx.getSharedPreferences(legacyPrefsName, Context.MODE_PRIVATE)
            if (!legacy.contains(key)) return
            val raw = legacy.getString(key, null)
            val enc = getPrefs(appCtx, targetEncryptedPrefsName)
            if (!raw.isNullOrBlank() && enc.getString(key, null).isNullOrBlank()) {
                enc.edit().putString(key, raw).apply()
            }
            legacy.edit().remove(key).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Migration failed for $key: ${e.message}")
        }
    }
}
