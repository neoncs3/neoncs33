package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.net.HttpURLConnection
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.io.IOException
import javax.net.ssl.SSLException
import java.util.UUID

internal data class XtreamProfile(
    val id: String,
    val name: String,
    val server: String,
    val username: String,
    val password: String
)

internal object XtreamProfileStore {
    private const val PREFS = "neon_xtream_iptv_profiles"
    private const val PROFILES_KEY = "profiles"
    private const val ACTIVE_KEY = "active_profile"

    @Volatile private var applicationContext: Context? = null

    fun initialize(context: Context) {
        applicationContext = context.applicationContext
    }

    fun context(): Context = applicationContext
        ?: throw IllegalStateException("Xtream IPTV profilleri henüz başlatılmadı.")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): List<XtreamProfile> {
        val raw = prefs(context).getString(PROFILES_KEY, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = item.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val server = item.optString("server").takeIf { it.isNotBlank() } ?: continue
                    val username = item.optString("username").takeIf { it.isNotBlank() } ?: continue
                    val password = item.optString("password").takeIf { it.isNotBlank() } ?: continue
                    add(XtreamProfile(id, name, server, username, password))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun activeId(context: Context): String? =
        prefs(context).getString(ACTIVE_KEY, null)

    fun active(context: Context): XtreamProfile? {
        val profiles = all(context)
        val activeId = activeId(context)
        return profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    }

    fun byId(context: Context, id: String): XtreamProfile? =
        all(context).firstOrNull { it.id == id }

    fun save(context: Context, profiles: List<XtreamProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("server", profile.server)
                    .put("username", profile.username)
                    .put("password", profile.password)
            )
        }
        prefs(context).edit().putString(PROFILES_KEY, array.toString()).apply()
    }

    fun setActive(context: Context, id: String) {
        prefs(context).edit().putString(ACTIVE_KEY, id).apply()
    }

    fun delete(context: Context, id: String) {
        val remaining = all(context).filterNot { it.id == id }
        save(context, remaining)
        if (activeId(context) == id) {
            prefs(context).edit()
                .putString(ACTIVE_KEY, remaining.firstOrNull()?.id)
                .apply()
        }
    }

    /**
     * Accept both common Xtream forms:
     * 1) http://host:port?username=USER&password=PASS
     * 2) http://host/USER/PASS
     */
    fun credentialsFromUrl(raw: String): Pair<String?, String?> {
        return runCatching {
            val value = raw.trim().let { if (it.contains("://")) it else "http://$it" }
            val uri = URI(value)
            val queryValues = uri.rawQuery.orEmpty()
                .split("&")
                .filter { it.isNotBlank() }
                .associate { part ->
                    URLDecoder.decode(part.substringBefore("="), "UTF-8") to
                        URLDecoder.decode(part.substringAfter("=", ""), "UTF-8")
                }

            val queryUser = queryValues["username"]?.takeIf { it.isNotBlank() }
            val queryPassword = queryValues["password"]?.takeIf { it.isNotBlank() }
            if (queryUser != null && queryPassword != null) {
                return@runCatching queryUser to queryPassword
            }

            val pathParts = uri.rawPath.orEmpty()
                .split("/")
                .filter { it.isNotBlank() }
            if (pathParts.size >= 2) {
                val last = URLDecoder.decode(pathParts[pathParts.lastIndex], "UTF-8")
                val previous = URLDecoder.decode(pathParts[pathParts.lastIndex - 1], "UTF-8")
                if (previous.isNotBlank() && last.isNotBlank() &&
                    !previous.endsWith(".php", true) && !last.endsWith(".php", true)
                ) {
                    return@runCatching previous to last
                }
            }

            null to null
        }.getOrDefault(null to null)
    }

    fun normalizeServer(raw: String): String? {
        var value = raw.trim()
        if (value.isBlank()) return null
        if (!value.contains("://")) value = "http://$value"
        value = value.substringBefore("#").substringBefore("?").trimEnd('/')

        return runCatching {
            val uri = URI(value)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in setOf("http", "https") ||
                uri.host.isNullOrBlank() ||
                uri.rawUserInfo != null
            ) {
                return null
            }

            var path = uri.path.orEmpty().trimEnd('/')
            val lowerPath = path.lowercase()
            when {
                lowerPath.endsWith("/player_api.php") ->
                    path = path.dropLast("/player_api.php".length)
                lowerPath.endsWith("/get.php") ->
                    path = path.dropLast("/get.php".length)
                else -> {
                    val credentials = credentialsFromUrl(value)
                    val parts = uri.rawPath.orEmpty().split("/").filter { it.isNotBlank() }
                    if (credentials.first != null && credentials.second != null &&
                        parts.size >= 2
                    ) {
                        path = "/" + parts.dropLast(2).joinToString("/")
                        if (path == "/") path = ""
                    }
                }
            }

            URI(scheme, null, uri.host, uri.port, path.trimEnd('/'), null, null)
                .toASCIIString()
                .trimEnd('/')
        }.getOrNull()
    }
}

internal object XtreamProfileSettings {
    fun show(context: Context) {
        val profiles = XtreamProfileStore.all(context)
        val activeId = XtreamProfileStore.activeId(context)
        val labels = profiles.map { profile ->
            val marker = if (profile.id == activeId) "✓ " else ""
            val host = runCatching { URI(profile.server).host }.getOrNull().orEmpty()
            "$marker${profile.name}  •  $host"
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Xtream IPTV • Profiller")
            .setItems(labels) { _, index ->
                profiles.getOrNull(index)?.let { showProfileActions(context, it) }
            }
            .setPositiveButton("Profil Ekle") { _, _ ->
                showEditor(context, null)
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showProfileActions(context: Context, profile: XtreamProfile) {
        val options = arrayOf(
            if (XtreamProfileStore.activeId(context) == profile.id) "Aktif profil (seçili)" else "Bu profili aktif et",
            "Profili düzenle",
            "Profili sil",
            "Bağlantıyı test et"
        )

        AlertDialog.Builder(context)
            .setTitle(profile.name)
            .setItems(options) { _, index ->
                when (index) {
                    0 -> {
                        XtreamProfileStore.setActive(context, profile.id)
                        Toast.makeText(context, "Aktif profil: ${profile.name}", Toast.LENGTH_SHORT).show()
                        show(context)
                    }
                    1 -> showEditor(context, profile)
                    2 -> confirmDelete(context, profile)
                    3 -> testConnection(context, profile)
                }
            }
            .setNegativeButton("Geri") { _, _ -> show(context) }
            .show()
    }


    private fun testConnection(context: Context, profile: XtreamProfile) {
        Toast.makeText(context, "Giriş ve IPTV kanal listeleri kontrol ediliyor...", Toast.LENGTH_SHORT).show()
        Thread({
            val result = try {
                val credentials = "username=${URLEncoder.encode(profile.username, "UTF-8")}" +
                    "&password=${URLEncoder.encode(profile.password, "UTF-8")}"

                fun request(action: String?): String {
                    val suffix = if (action.isNullOrBlank()) "" else "&action=${URLEncoder.encode(action, "UTF-8")}"
                    val endpoint = profile.server.trimEnd('/') + "/player_api.php?$credentials$suffix"
                    val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 10000
                        readTimeout = 15000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                        setRequestProperty("Accept", "application/json, text/plain, */*")
                    }
                    return try {
                        val code = connection.responseCode
                        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                        if (code !in 200..299) {
                            val safeBody = body
                                .replace(profile.username, "[kullanıcı]", ignoreCase = true)
                                .replace(profile.password, "[şifre]", ignoreCase = true)
                                .replace(Regex("\\s+"), " ")
                                .trim()
                                .take(180)
                            val endpointName = if (action.isNullOrBlank()) {
                                "Giriş isteği"
                            } else {
                                action
                            }
                            throw IllegalStateException(
                                "$endpointName HTTP $code yanıtı verdi." +
                                    if (safeBody.isNotBlank()) " Sunucu yanıtı: $safeBody" else ""
                            )
                        }
                        body
                    } finally {
                        connection.disconnect()
                    }
                }

                val loginBody = request(null).removePrefix("\uFEFF")
                val login = runCatching { JSONObject(loginBody) }.getOrElse {
                    throw IllegalStateException("Giriş yanıtı Xtream JSON değil; sunucu adresini kontrol et.")
                }
                val info = login.optJSONObject("user_info")
                    ?: throw IllegalStateException("Sunucu giriş yaptı ancak user_info alanı göndermedi.")
                val auth = info.opt("auth")?.toString()
                    ?: throw IllegalStateException("Sunucu auth bilgisi göndermedi; kullanıcı doğrulanamadı.")
                if (auth == "0" || auth.equals("false", true)) {
                    throw IllegalStateException("Kullanıcı adı veya şifre sunucu tarafından reddedildi.")
                }
                val accountStatus = info.optString("status", "").lowercase()
                if (accountStatus in setOf("disabled", "expired", "banned", "inactive", "blocked")) {
                    throw IllegalStateException("IPTV hesabı aktif değil: $accountStatus.")
                }

                fun countArray(raw: String, action: String): Int {
                    val root = runCatching { JSONArray(raw) }.getOrNull()
                    if (root != null) return root.length()
                    val objectRoot = runCatching { JSONObject(raw) }.getOrNull()
                        ?: throw IllegalStateException("$action JSON liste döndürmedi.")
                    val keys = when (action) {
                        "get_live_categories" -> listOf("categories", "data", "results", "result", "items")
                        else -> listOf("streams", "live_streams", "channels", "data", "results", "result", "items")
                    }
                    for (key in keys) {
                        objectRoot.optJSONArray(key)?.let { return it.length() }
                        objectRoot.optJSONObject("data")?.optJSONArray(key)?.let { return it.length() }
                    }
                    val msg = objectRoot.optString("message").ifBlank { objectRoot.optString("error") }
                    throw IllegalStateException(
                        msg.ifBlank { "$action yanıtında kanal/kategori listesi bulunamadı." }
                    )
                }

                val categoriesCount = countArray(request("get_live_categories"), "get_live_categories")
                val channelsCount = countArray(request("get_live_streams"), "get_live_streams")
                if (channelsCount == 0) {
                    throw IllegalStateException("Giriş başarılı; ancak sunucu get_live_streams ile hiç kanal göndermedi.")
                }
                "Giriş başarılı. Canlı kategori: $categoriesCount, kanal: $channelsCount. Ana sayfa API'si yanıt veriyor."
            } catch (_: UnknownHostException) {
                "Sunucu adresi bulunamadı. URL veya DNS hatalı."
            } catch (_: SocketTimeoutException) {
                "Sunucu zamanında yanıt vermedi."
            } catch (_: SSLException) {
                "HTTPS sertifika hatası. Sağlayıcının verdiği http/https adresini kontrol et."
            } catch (error: IllegalStateException) {
                error.message ?: "IPTV bağlantısı doğrulanamadı."
            } catch (_: IOException) {
                "Sunucuya ağ bağlantısı kurulamadı."
            } catch (error: Exception) {
                "Bağlantı testi başarısız: ${error.javaClass.simpleName}."
            }

            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, result, Toast.LENGTH_LONG).show()
            }
        }, "XtreamConnectionTest").apply {
            isDaemon = true
            start()
        }
    }

    private fun confirmDelete(context: Context, profile: XtreamProfile) {
        AlertDialog.Builder(context)
            .setTitle("Profil silinsin mi?")
            .setMessage("\"${profile.name}\" hesabı ve cihazda saklanan giriş bilgileri silinecek.")
            .setPositiveButton("Sil") { _, _ ->
                XtreamProfileStore.delete(context, profile.id)
                Toast.makeText(context, "Profil silindi", Toast.LENGTH_SHORT).show()
                show(context)
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun showEditor(context: Context, existing: XtreamProfile?) {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }

        fun addField(hintText: String, value: String, inputTypeValue: Int): EditText {
            val field = EditText(context).apply {
                hint = hintText
                setText(value)
                inputType = inputTypeValue
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            content.addView(field)
            return field
        }

        val nameField = addField(
            "Profil adı (ör. Ev / Spor)",
            existing?.name.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        )
        val serverField = addField(
            "Sunucu URL'si (ör. http://sunucu:8080)",
            existing?.server.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val usernameField = addField(
            "Kullanıcı adı",
            existing?.username.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
        )
        val passwordField = addField(
            "Şifre",
            existing?.password.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )

        val scroll = ScrollView(context).apply {
            addView(content)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Yeni IPTV Profili" else "Profili Düzenle")
            .setView(scroll)
            .setPositiveButton("Kaydet", null)
            .setNegativeButton("İptal", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val profileName = nameField.text.toString().trim()
                val rawServer = serverField.text.toString()
                val embeddedCredentials = XtreamProfileStore.credentialsFromUrl(rawServer)
                val server = XtreamProfileStore.normalizeServer(rawServer)
                val username = usernameField.text.toString().trim()
                    .ifBlank { embeddedCredentials.first.orEmpty() }
                val password = passwordField.text.toString()
                    .ifBlank { embeddedCredentials.second.orEmpty() }

                val error = when {
                    profileName.isBlank() -> "Profil adı gir."
                    server == null -> "Geçerli bir http:// veya https:// sunucu adresi gir."
                    username.isBlank() -> "Kullanıcı adı gir."
                    password.isBlank() -> "Şifre gir."
                    else -> null
                }

                if (error != null) {
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                val saved = XtreamProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = profileName,
                    server = server!!,
                    username = username,
                    password = password
                )
                val profiles = XtreamProfileStore.all(context).toMutableList()
                val oldIndex = profiles.indexOfFirst { it.id == saved.id }
                if (oldIndex >= 0) profiles[oldIndex] = saved else profiles.add(saved)
                XtreamProfileStore.save(context, profiles)

                if (XtreamProfileStore.activeId(context).isNullOrBlank()) {
                    XtreamProfileStore.setActive(context, saved.id)
                }

                dialog.dismiss()
                Toast.makeText(context, "Profil kaydedildi", Toast.LENGTH_SHORT).show()
                show(context)
            }
        }
        dialog.show()
    }
}
