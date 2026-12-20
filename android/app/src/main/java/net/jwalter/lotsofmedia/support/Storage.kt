package net.jwalter.lotsofmedia.support

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** App settings (UserDefaults) and secrets (the iOS Keychain), set up once at launch. */
object Storage {
    lateinit var defaults: SharedPreferences
        private set
    private lateinit var secrets: SharedPreferences

    fun init(context: Context) {
        if (::defaults.isInitialized) return
        defaults = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        secrets = runCatching {
            val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                context, "keychain", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            // A keystore that can't be opened (restored backup on another device): start over.
            context.deleteSharedPreferences("keychain")
            context.getSharedPreferences("keychain_fallback", Context.MODE_PRIVATE)
        }
    }

    /** For unit tests: in-memory stores. */
    fun initForTests(defaults: SharedPreferences, secrets: SharedPreferences) {
        this.defaults = defaults
        this.secrets = secrets
    }

    fun secret(key: String): String? = secrets.getString(key, null)
    fun setSecret(key: String, value: String?) {
        secrets.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }

    fun string(key: String): String? = defaults.getString(key, null)
    fun setString(key: String, value: String?) {
        defaults.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
    fun bool(key: String, default: Boolean = false) = defaults.getBoolean(key, default)
    fun setBool(key: String, value: Boolean) = defaults.edit().putBoolean(key, value).apply()
}
