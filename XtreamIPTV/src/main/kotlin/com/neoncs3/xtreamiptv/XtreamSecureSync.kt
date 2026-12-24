package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object XtreamSecureSync {
    private const val PREFS = "neon_xtream_secure_sync"
    private const val CONFIG_KEY = "encrypted_config"
    private const val PIN_SALT_KEY = "pin_salt"
    private const val PIN_HASH_KEY = "pin_hash"
    private const val LAST_SYNC_KEY = "last_sync_at"
    private const val LOCAL_MODIFIED_KEY = "local_modified_at"
    private const val AUTO_SYNC_KEY = "auto_sync"
    private const val KEY_ALIAS = "neon_xtream_secure_sync_v1"
    private const val ITERATIONS = 240_000
    private const val PIN_ITERATIONS = 120_000

    private data class Config(
        val apiKey: String,
        val projectId: String,
        val email: String,
        val refreshToken: String,
        val passphrase: String
    )
    private data class Tokens(val idToken: String, val refreshToken: String, val uid: String)
    private data class Vault(val payload: String, val salt: String, val iv: String, val updatedAt: Long)

    private val main = Handler(Looper.getMainLooper())
    private var failures = 0
    private var blockedUntil = 0L
    private var pendingAutoSync: Runnable? = null

    /** High-contrast focus border for Android TV remote navigation. */
    private fun tvFocusFrame(
        context: Context,
        view: View,
        normalFill: Int = 0xFF1C1C20.toInt(),
        normalBorder: Int = 0xFF2B2C30.toInt()
    ) {
        view.isFocusable = true
        fun draw(focused: Boolean) {
            val border = if (focused) 0xFFE9EAEE.toInt() else normalBorder
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * context.resources.displayMetrics.density
                setColor(if (focused) 0xFF3D50FA.toInt() else normalFill)
                setStroke(
                    (context.resources.displayMetrics.density * if (focused) 3 else 1).toInt(),
                    border
                )
            }
        }
        view.setOnFocusChangeListener { _, focused -> draw(focused) }
        draw(view.hasFocus())
    }

    fun markLocalChanged(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong(LOCAL_MODIFIED_KEY, System.currentTimeMillis()).apply()
        if (prefs.getBoolean(AUTO_SYNC_KEY, false)) {
            pendingAutoSync?.let { main.removeCallbacks(it) }
            val task = Runnable { autoSyncOnOpen(app) }
            pendingAutoSync = task
            main.postDelayed(task, 2_500L)
        }
    }
    private const val LOCAL_VALUE_PREFIX = "NEONSEC1:"

    /**
     * Migrate plaintext profile/M3U values to Android Keystore-backed AES-GCM
     * the first time they are read. Old app data remains readable during upgrade.
     */
    fun readProtectedPreference(context: Context, prefsName: String, key: String, defaultValue: String): String {
        val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val stored = prefs.getString(key, null) ?: return defaultValue
        if (!stored.startsWith(LOCAL_VALUE_PREFIX)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching { protectLocalValue(context, stored) }.onSuccess { protected ->
                    prefs.edit().putString(key, protected).apply()
                }
            }
            return stored
        }
        val packed = unb64(stored.removePrefix(LOCAL_VALUE_PREFIX))
        if (packed.size < 13) throw IllegalStateException("Yerel IPTV kaydı bozuk; mevcut kayıt korunuyor.")
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, localKey(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
            doFinal(packed.copyOfRange(12, packed.size))
        }
        return String(plain, StandardCharsets.UTF_8)
    }

    fun writeProtectedPreference(context: Context, prefsName: String, key: String, value: String) {
        val stored = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { protectLocalValue(context, value) }.getOrDefault(value)
        } else value
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit().putString(key, stored).apply()
    }

    private fun protectLocalValue(context: Context, value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, localKey())
        val packed = cipher.iv + cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        return LOCAL_VALUE_PREFIX + b64(packed)
    }


    fun requirePin(context: Context, onUnlocked: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Toast.makeText(context, "Güvenli eşitleme için Android 6.0 veya üzeri gerekir.", Toast.LENGTH_LONG).show()
            return
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val hash = prefs.getString(PIN_HASH_KEY, null)
        if (hash.isNullOrBlank()) createPin(context, onUnlocked)
        else promptPin(context, prefs.getString(PIN_SALT_KEY, "").orEmpty(), hash, onUnlocked)
    }

    private fun createPin(context: Context, onUnlocked: () -> Unit) {
        val box = vertical(context)
        box.addView(label(context, "IPTV profillerini korumak için 6–8 haneli bir PIN belirle."))
        val first = input(context, "Yeni PIN", true)
        val second = input(context, "PIN tekrar", true)
        box.addView(first)
        box.addView(second)
        val dialog = AlertDialog.Builder(context).setTitle("Neon Secure • PIN oluştur")
            .setView(box).setNegativeButton("Vazgeç", null).setPositiveButton("Kaydet", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = first.text.toString()
                if (!value.matches(Regex("\\d{6,8}")) || value != second.text.toString()) {
                    Toast.makeText(context, "PIN 6–8 rakam olmalı ve iki alan eşleşmeli.", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val hash = derive(value, salt, PIN_ITERATIONS)
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(PIN_SALT_KEY, b64(salt)).putString(PIN_HASH_KEY, b64(hash)).apply()
                dialog.dismiss()
                onUnlocked()
            }
        }
        XtreamDialogTheme.show(context, dialog)
    }

    private fun promptPin(context: Context, salt: String, expected: String, onUnlocked: () -> Unit) {
        if (System.currentTimeMillis() < blockedUntil) {
            Toast.makeText(context, "Çok fazla hatalı PIN. Biraz sonra tekrar dene.", Toast.LENGTH_LONG).show()
            return
        }
        val box = vertical(context)
        box.addView(label(context, "Xtream IPTV profillerini açmak için PIN kodunu gir."))
        val pin = input(context, "PIN", true)
        box.addView(pin)
        val dialog = AlertDialog.Builder(context).setTitle("Neon Secure • Kilitli")
            .setView(box).setNegativeButton("Kapat", null).setPositiveButton("Aç", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val valid = runCatching {
                    constantEquals(derive(pin.text.toString(), unb64(salt), PIN_ITERATIONS), unb64(expected))
                }.getOrDefault(false)
                if (!valid) {
                    failures++
                    if (failures >= 5) {
                        failures = 0
                        blockedUntil = System.currentTimeMillis() + 30_000L
                        dialog.dismiss()
                        Toast.makeText(context, "PIN kilidi 30 saniye devreye girdi.", Toast.LENGTH_LONG).show()
                    } else {
                        pin.setText("")
                        Toast.makeText(context, "PIN yanlış. Kalan deneme: " + (5 - failures), Toast.LENGTH_SHORT).show()
                    }
                    return@setOnClickListener
                }
                failures = 0
                blockedUntil = 0L
                dialog.dismiss()
                onUnlocked()
            }
        }
        XtreamDialogTheme.show(context, dialog)
    }

    fun showSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Toast.makeText(context, "Güvenli eşitleme için Android 6.0 veya üzeri gerekir.", Toast.LENGTH_LONG).show()
            return
        }
        val old = runCatching { loadConfig(context) }.getOrNull()
        val box = vertical(context)
        box.addView(label(context, "Kendi sunucun gerekmez. Firebase projesini bir kez oluşturacağız; IPTV bilgileri buluta gitmeden önce cihazda şifrelenir."))
        box.addView(label(context, "Firebase Project ID"))
        val project = input(context, "ör. neon-iptv-sync", false).apply { setText(old?.projectId.orEmpty()) }
        box.addView(project)
        box.addView(label(context, "Firebase Web API Key"))
        val apiKey = input(context, "Firebase Web API Key", false).apply { setText(old?.apiKey.orEmpty()) }
        box.addView(apiKey)
        box.addView(label(context, "Firebase Authentication e-posta"))
        val email = input(context, "E-posta", false).apply { setText(old?.email.orEmpty()) }
        box.addView(email)
        box.addView(label(context, "Firebase hesap parolası (ilk girişte gerekir)"))
        val password = input(context, "Hesap parolası", true)
        box.addView(password)
        box.addView(label(context, "Ortak eşitleme parolası (en az 12 karakter; iki cihazda aynı olmalı)"))
        val secret = input(context, "Şifreleme parolası", true).apply { setText(old?.passphrase.orEmpty()) }
        box.addView(secret)
        val auto = CheckBox(context).apply {
            text = "Ayarlar açıldığında otomatik eşitle"
            setTextColor(0xFFE9EAEE.toInt())
            isChecked = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(AUTO_SYNC_KEY, false)
            tvFocusFrame(context, this, 0xFF1C1C20.toInt(), 0xFF2B2C30.toInt())
        }
        box.addView(auto)
        box.addView(label(context, "Firebase'de Email/Password girişini aç, Cloud Firestore oluştur ve güvenlik kurallarını sadece oturum açan kullanıcının kendi UID kaydına izin verecek şekilde ayarla."))
        val scroll = ScrollView(context).apply { isFillViewport = true; addView(box, ViewGroup.LayoutParams(-1, -2)) }
        val dialog = AlertDialog.Builder(context).setTitle("Neon Secure Sync").setView(scroll)
            .setNegativeButton("Kapat", null).setNeutralButton("Buluttan Al", null)
            .setPositiveButton("Buluta Gönder", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let {
                tvFocusFrame(context, it, 0xFF2B2C30.toInt(), 0xFF2B2C30.toInt())
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.let {
                tvFocusFrame(context, it, 0xFF2B2C30.toInt(), 0xFF2B2C30.toInt())
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.let {
                tvFocusFrame(context, it, 0xFF2B2C30.toInt(), 0xFF2B2C30.toInt())
            }
            fun execute(upload: Boolean) {
                val projectId = project.text.toString().trim()
                val key = apiKey.text.toString().trim()
                val mail = email.text.toString().trim()
                val passphrase = secret.text.toString()
                if (!projectId.matches(Regex("[a-z0-9][a-z0-9-]{4,62}")) ||
                    key.length < 20 || !mail.contains("@") || passphrase.length < 12
                ) {
                    Toast.makeText(context, "Project ID, Web API Key, e-posta ve en az 12 karakterli eşitleme parolası gerekli.", Toast.LENGTH_LONG).show()
                    return
                }
                val config = Config(key, projectId, mail, old?.refreshToken.orEmpty(), passphrase)
                runCatching { saveConfig(context, config) }.onFailure {
                    Toast.makeText(context, it.message ?: "Güvenli ayarlar kaydedilemedi.", Toast.LENGTH_LONG).show()
                    return
                }
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(AUTO_SYNC_KEY, auto.isChecked).apply()
                dialog.dismiss()
                startSync(context, config, password.text.toString().takeIf { it.isNotBlank() }, upload)
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { execute(true) }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { execute(false) }
        }
        XtreamDialogTheme.show(context, dialog)
        dialog.window?.setLayout(
            (context.resources.displayMetrics.widthPixels * .94f).toInt().coerceAtMost(dp(context, 680)),
            (context.resources.displayMetrics.heightPixels * .88f).toInt()
        )
    }

    private fun startSync(context: Context, config: Config, password: String?, upload: Boolean) {
        Toast.makeText(context, if (upload) "Şifreli IPTV kasası buluta gönderiliyor..." else "Şifreli IPTV kasası indiriliyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = runCatching {
                val tokens = authenticate(context, config, password)
                if (upload) {
                    val summary = uploadVault(context, config, tokens)
                    "Buluta gönderildi: ${summary.profileCount} IPTV profili, ${summary.playlistCount} M3U listesi ve ${summary.channelCount} kanal."
                } else {
                    val remote = readVault(config, tokens)
                        ?: throw IllegalStateException("Bulutta kayıt yok. Önce profillerin bulunduğu telefondan 'Buluta Gönder' işlemini yap.")
                    val summary = downloadVault(context, config, remote)
                    "Buluttan alındı: ${summary.profileCount} IPTV profili, ${summary.playlistCount} M3U listesi ve ${summary.channelCount} kanal."
                }
            }
            main.post {
                Toast.makeText(context, result.fold({ it }, { it.message ?: "Eşitleme başarısız." }), Toast.LENGTH_LONG).show()
            }
        }, "XtreamSecureSync").apply { isDaemon = true; start() }
    }

    fun autoSyncOnOpen(context: Context) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(AUTO_SYNC_KEY, false)) return
        val config = runCatching { loadConfig(app) }.getOrNull() ?: return
        Thread({
            runCatching {
                val tokens = authenticate(app, config, null)
                val remote = readVault(config, tokens)
                if (remote == null) {
                    uploadVault(app, config, tokens)
                    return@runCatching
                }
                val last = prefs.getLong(LAST_SYNC_KEY, 0L)
                val local = prefs.getLong(LOCAL_MODIFIED_KEY, 0L)
                when {
                    local > last && remote.updatedAt > last -> {
                        if (local > remote.updatedAt) uploadVault(app, config, tokens)
                        else downloadVault(app, config, remote)
                    }
                    local > last -> uploadVault(app, config, tokens)
                    remote.updatedAt > last -> downloadVault(app, config, remote)
                }
            }
        }, "XtreamSecureAutoSync").apply { isDaemon = true; start() }
    }

    private fun authenticate(context: Context, config: Config, password: String?): Tokens {
        if (config.refreshToken.isNotBlank()) {
            val refreshed = runCatching {
                val r = postForm(
                    "https://securetoken.googleapis.com/v1/token?key=" + enc(config.apiKey),
                    "grant_type=refresh_token&refresh_token=" + enc(config.refreshToken)
                )
                Tokens(r.getString("access_token"), r.optString("refresh_token", config.refreshToken), r.getString("user_id"))
            }.getOrNull()
            if (refreshed != null) {
                saveConfig(context, config.copy(refreshToken = refreshed.refreshToken))
                return refreshed
            }
        }
        if (password.isNullOrBlank()) throw IllegalStateException("Firebase ilk giriş parolası gerekli. Eşitleme ekranına girip hesap parolanı yaz.")
        val r = postJson(
            "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=" + enc(config.apiKey),
            JSONObject().put("email", config.email).put("password", password).put("returnSecureToken", true)
        )
        val tokens = Tokens(r.getString("idToken"), r.getString("refreshToken"), r.getString("localId"))
        saveConfig(context, config.copy(refreshToken = tokens.refreshToken))
        return tokens
    }

    private fun uploadVault(context: Context, config: Config, tokens: Tokens): XtreamBackupStore.Summary {
        val backup = XtreamBackupStore.create(context)
        val summary = XtreamBackupStore.inspect(backup)
        if (summary.profileCount + summary.playlistCount + summary.channelCount == 0) {
            throw IllegalStateException(
                "Yerel IPTV yedeği boş görünüyor. Güvenlik için Firebase'deki mevcut yedek değiştirilmedi."
            )
        }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = encrypt(backup.toByteArray(StandardCharsets.UTF_8), config.passphrase, salt, iv)
        val stamp = System.currentTimeMillis()
        val body = JSONObject().put("fields", JSONObject()
            .put("payload", JSONObject().put("stringValue", b64(cipher)))
            .put("salt", JSONObject().put("stringValue", b64(salt)))
            .put("iv", JSONObject().put("stringValue", b64(iv)))
            .put("updatedAt", JSONObject().put("integerValue", stamp.toString()))
            .put("schema", JSONObject().put("integerValue", "1")))
        val result = requestRaw(documentUrl(config, tokens.uid), "PATCH", body.toString(), tokens.idToken)
        if (result.first !in 200..299) throw firebaseError(result.second, result.first)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(LAST_SYNC_KEY, stamp).putLong(LOCAL_MODIFIED_KEY, 0L).apply()
        return summary
    }

    private fun readVault(config: Config, tokens: Tokens): Vault? {
        val result = requestRaw(documentUrl(config, tokens.uid), "GET", null, tokens.idToken)
        if (result.first == 404) return null
        if (result.first !in 200..299) throw firebaseError(result.second, result.first)
        val fields = JSONObject(result.second).optJSONObject("fields")
            ?: throw IllegalStateException("Bulut kaydı beklenen biçimde değil.")
        fun field(name: String): String {
            val item = fields.optJSONObject(name) ?: return ""
            return item.optString("stringValue").ifBlank { item.optString("integerValue") }
        }
        val payload = field("payload")
        val salt = field("salt")
        val iv = field("iv")
        if (payload.isBlank() || salt.isBlank() || iv.isBlank()) throw IllegalStateException("Buluttaki kasa eksik veya desteklenmeyen biçimde.")
        return Vault(payload, salt, iv, field("updatedAt").toLongOrNull() ?: 0L)
    }

    private fun downloadVault(context: Context, config: Config, vault: Vault): XtreamBackupStore.Summary {
        val plain = decrypt(unb64(vault.payload), config.passphrase, unb64(vault.salt), unb64(vault.iv))
            .toString(StandardCharsets.UTF_8)
        val summary = XtreamBackupStore.inspect(plain)
        if (summary.profileCount + summary.playlistCount + summary.channelCount == 0) {
            throw IllegalStateException(
                "Firebase'deki yedek boş: profil, M3U listesi veya kanal bulunamadı. Cihazdaki kayıtlar korunmak için geri yüklenmedi."
            )
        }
        XtreamBackupStore.restore(context, plain)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(LAST_SYNC_KEY, vault.updatedAt).putLong(LOCAL_MODIFIED_KEY, 0L).apply()
        return summary
    }

    private fun documentUrl(config: Config, uid: String): String =
        "https://firestore.googleapis.com/v1/projects/" + enc(config.projectId) +
            "/databases/(default)/documents/users/" + enc(uid) + "/vault/current?key=" + enc(config.apiKey)

    private fun requestRaw(url: String, method: String, body: String?, token: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.setRequestProperty("Accept", "application/json")
        if (token.isNotBlank()) c.setRequestProperty("Authorization", "Bearer " + token)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            if (body != null) c.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            return code to (stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty())
        } finally { c.disconnect() }
    }

    private fun postJson(url: String, body: JSONObject): JSONObject {
        val result = requestRaw(url, "POST", body.toString(), "")
        if (result.first !in 200..299) throw firebaseError(result.second, result.first)
        return JSONObject(result.second)
    }

    private fun postForm(url: String, body: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15_000
        c.readTimeout = 20_000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        try {
            c.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw firebaseError(text, code)
            return JSONObject(text)
        } finally { c.disconnect() }
    }

    private fun firebaseError(body: String, code: Int): IllegalStateException {
        val message = runCatching { JSONObject(body).optJSONObject("error")?.optString("message").orEmpty() }.getOrDefault("")
        val friendly = when {
            "EMAIL_NOT_FOUND" in message -> "Firebase hesabı bulunamadı."
            "INVALID_PASSWORD" in message || "INVALID_LOGIN_CREDENTIALS" in message -> "Firebase e-posta veya parolası yanlış."
            "API_KEY_INVALID" in message -> "Firebase Web API Key geçersiz."
            "PROJECT_NOT_FOUND" in message -> "Firebase Project ID bulunamadı."
            "PERMISSION_DENIED" in message || code == 403 -> "Firestore güvenlik kuralları erişim izni vermedi."
            code == 404 -> "Bulutta kayıt bulunamadı."
            code == 429 -> "Firebase geçici istek sınırına ulaştı. Daha sonra tekrar dene."
            else -> "Firebase bağlantı hatası (" + code + "): " + message.ifBlank { "Sunucu yanıt vermedi." }
        }
        return IllegalStateException(friendly)
    }

    private fun encrypt(data: ByteArray, passphrase: String, salt: ByteArray, iv: ByteArray): ByteArray {
        val key = SecretKeySpec(derive(passphrase, salt, ITERATIONS), "AES")
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)); doFinal(data)
        }
    }

    private fun decrypt(data: ByteArray, passphrase: String, salt: ByteArray, iv: ByteArray): ByteArray {
        val key = SecretKeySpec(derive(passphrase, salt, ITERATIONS), "AES")
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)); doFinal(data)
        }
    }

    private fun derive(value: String, salt: ByteArray, rounds: Int): ByteArray {
        val spec = PBEKeySpec(value.toCharArray(), salt, rounds, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }

    private fun localKey(): SecretKey {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) throw IllegalStateException("Android 6.0 veya üzeri gerekli.")
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    private fun saveConfig(context: Context, config: Config) {
        val json = JSONObject().put("apiKey", config.apiKey).put("projectId", config.projectId)
            .put("email", config.email).put("refreshToken", config.refreshToken)
            .put("passphrase", config.passphrase).toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, localKey())
        val packed = cipher.iv + cipher.doFinal(json.toByteArray(StandardCharsets.UTF_8))
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(CONFIG_KEY, b64(packed)).apply()
    }

    private fun loadConfig(context: Context): Config? {
        val packedText = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(CONFIG_KEY, null) ?: return null
        val packed = unb64(packedText)
        if (packed.size < 13) return null
        val plain = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, localKey(), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
            doFinal(packed.copyOfRange(12, packed.size))
        }.toString(StandardCharsets.UTF_8)
        val j = JSONObject(plain)
        return Config(j.optString("apiKey"), j.optString("projectId"), j.optString("email"),
            j.optString("refreshToken"), j.optString("passphrase"))
    }

    private fun constantEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }
    private fun b64(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP)
    private fun unb64(value: String): ByteArray = Base64.decode(value, Base64.DEFAULT)
    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun vertical(context: Context) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 18), dp(context, 12), dp(context, 18), dp(context, 12))
        setBackgroundColor(0xFF111111.toInt())
    }
    private fun label(context: Context, value: String) = TextView(context).apply {
        text = value; textSize = 13f; setTextColor(0xFF9BA0A4.toInt())
        setPadding(dp(context, 2), dp(context, 8), dp(context, 2), dp(context, 5))
    }
    private fun input(context: Context, hintText: String, secret: Boolean) = EditText(context).apply {
        hint = hintText; textSize = 15f; setSingleLine(true)
        setTextColor(0xFFE9EAEE.toInt()); setHintTextColor(0xFF9BA0A4.toInt())
        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        inputType = if (secret) android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            else android.text.InputType.TYPE_CLASS_TEXT
        backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF3D50FA.toInt())
        tvFocusFrame(context, this, 0xFF1C1C20.toInt(), 0xFF2B2C30.toInt())
        layoutParams = LinearLayout.LayoutParams(-1, dp(context, 48)).apply { bottomMargin = dp(context, 5) }
    }
    private fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
