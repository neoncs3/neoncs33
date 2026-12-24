package com.neoncs3.xtreamiptv

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * One-time phone -> Android TV transfer over the same trusted Wi-Fi network.
 * The browser only transports an AES-GCM encrypted backup; credentials are never
 * posted as clear text. The listener expires automatically and accepts one upload.
 */
internal object XtreamLanPairing {
    private const val PIN_LENGTH = 14
    private const val KDF_ROUNDS = 260_000
    private const val ENVELOPE_FORMAT = "NeonXtreamLanTransfer"
    private const val AAD = "NeonXtreamLanTransfer:v1"
    private const val MAX_UPLOAD_BYTES = 8 * 1024 * 1024
    private const val SESSION_MS = 180_000L
    private const val MAX_UPLOAD_ATTEMPTS = 5
    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private data class ReceivedBackup(
        val raw: String,
        val summary: XtreamBackupStore.Summary
    )

    /** Called on the phone: make a PIN-encrypted export and return its clipboard text. */
    fun createEncryptedBackup(context: Context, enteredPin: String): String {
        val pin = normalizePin(enteredPin)
        val backup = XtreamBackupStore.create(context)
        val summary = XtreamBackupStore.inspect(backup)
        require(summary.profileCount > 0) {
            "Telefonda aktarılacak IPTV profili bulunamadı. Önce bir profil ekle."
        }

        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val key = derive(pin, salt)
        val encrypted = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                updateAAD(AAD.toByteArray(StandardCharsets.UTF_8))
                doFinal(backup.toByteArray(StandardCharsets.UTF_8))
            }
        } finally {
            key.fill(0)
        }

        return JSONObject()
            .put("format", ENVELOPE_FORMAT)
            .put("version", 1)
            .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("ciphertext", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .toString()
    }

    /** Called on the TV: open a short-lived receiver and display a local URL and one-time code. */
    fun show(context: Context) {
        val address = findLanAddress()
        if (address == null) {
            Toast.makeText(
                context,
                "Aynı Wi-Fi ağındaki TV adresi bulunamadı. TV'nin Wi-Fi/Ethernet bağlantısını kontrol et.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val pin = buildString(PIN_LENGTH) {
            repeat(PIN_LENGTH) { append(random.nextInt(10)) }
        }
        val listener = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0), 4)
                soTimeout = 1_000
            }
        } catch (error: Exception) {
            Toast.makeText(
                context,
                "TV aktarım sunucusu başlatılamadı: " + (error.message ?: "Ağ hatası"),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val link = "http://" + address + ":" + listener.localPort + "/pair"
        val active = AtomicBoolean(true)
        val completed = AtomicBoolean(false)
        val attempts = AtomicInteger(0)
        lateinit var dialog: AlertDialog
        val timeout = Runnable {
            if (active.get() && !completed.get()) {
                Toast.makeText(context, "Telefon aktarım kodunun süresi doldu.", Toast.LENGTH_LONG).show()
                if (dialog.isShowing) dialog.dismiss()
            }
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(context, 22), dp(context, 18), dp(context, 22), dp(context, 12))
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 18).toFloat()
                setColor(Color.rgb(17, 17, 17))
                setStroke(dp(context, 1), Color.rgb(43, 44, 48))
            }
        }
        content.addView(TextView(context).apply {
            text = "TELEFONDAN TV'YE GÜVENLİ AKTARIM"
            textSize = 17f
            setTextColor(Color.rgb(61, 80, 250))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(TextView(context).apply {
            text = "Telefon ve TV aynı Wi-Fi ağında olmalı. Telefonda tarayıcının adres çubuğuna aşağıdaki TV adresini yaz."
            textSize = 13f
            setTextColor(Color.rgb(233, 234, 238))
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 10), 0, dp(context, 12))
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(TextView(context).apply {
            text = link
            textSize = 18f
            setTextColor(Color.rgb(233, 234, 238))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(dp(context, 8), dp(context, 15), dp(context, 8), dp(context, 15))
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 10).toFloat()
                setColor(Color.rgb(22, 22, 22))
                setStroke(dp(context, 2), Color.rgb(61, 80, 250))
            }
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(TextView(context).apply {
            text = "TEK KULLANIMLIK 14 RAKAMLI KOD"
            textSize = 11f
            setTextColor(Color.rgb(155, 160, 164))
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 12), 0, dp(context, 3))
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(TextView(context).apply {
            text = pin.chunked(4).joinToString(" ")
            textSize = 22f
            letterSpacing = 0.12f
            setTextColor(Color.rgb(233, 234, 238))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(-1, -2))

        content.addView(TextView(context).apply {
            text = "Telefonda XtreamIPTV > Yedekleme / Geri Yükleme > “Telefonla TV'ye gönder • Şifreli yedek” seçeneğini aç ve bu kodu gir. Şifreli yedek panoya kopyalanır. Sonra telefondaki tarayıcıda yukarıdaki TV adresini açıp yedeği yapıştır ve gönder.\n\nKod 3 dakika geçerlidir. Beş yanlış denemeden sonra aktarım kapanır. TV'deki kayıtlar yalnızca ekrandaki son onaydan sonra değişir."
            textSize = 12f
            setTextColor(Color.rgb(155, 160, 164))
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 10), 0, dp(context, 4))
        }, LinearLayout.LayoutParams(-1, -2))

        dialog = AlertDialog.Builder(context)
            .setView(content)
            .setNegativeButton("Kapat", null)
            .create()
        dialog.setOnDismissListener {
            main.removeCallbacks(timeout)
            if (active.compareAndSet(true, false)) {
                runCatching { listener.close() }
            }
        }
        dialog.setOnShowListener {
            dialog.window?.setLayout(dp(context, 510), ViewGroup.LayoutParams.WRAP_CONTENT)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
            }
        }
        XtreamDialogTheme.show(context, dialog)
        main.postDelayed(timeout, SESSION_MS)

        Thread({
            while (active.get() && !completed.get() && attempts.get() <= MAX_UPLOAD_ATTEMPTS) {
                val received = try {
                    listener.accept().use { socket ->
                        handleRequest(socket, pin, attempts)
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    null
                } catch (_: java.net.SocketException) {
                    null
                } catch (_: Exception) {
                    null
                }

                if (received != null && completed.compareAndSet(false, true)) {
                    active.set(false)
                    runCatching { listener.close() }
                    main.post {
                        main.removeCallbacks(timeout)
                        if (dialog.isShowing) dialog.dismiss()
                        confirmRestore(context, received)
                    }
                }
            }
            runCatching { listener.close() }
        }, "NeonXtreamLanReceiver").apply {
            isDaemon = true
            start()
        }
    }

    private fun confirmRestore(context: Context, received: ReceivedBackup) {
        val currentCount = runCatching { XtreamProfileStore.all(context).size }.getOrDefault(0)
        val summary = received.summary
        val message = "Telefondan gelen şifreli yedek doğrulandı.\n\n" +
            "IPTV profili: " + summary.profileCount + "\n" +
            "M3U listesi: " + summary.playlistCount + "\n" +
            "M3U kanalı: " + summary.channelCount + "\n" +
            "Gizli kategori tercihi: " + summary.hiddenCategoryCount + "\n\n" +
            "Bu TV'de şu anda " + currentCount + " IPTV profili var. Devam edersen TV'deki mevcut IPTV profilleri, M3U kayıtları ve kategori tercihleri telefon yedeğindekilerle değiştirilecek."
        AlertDialog.Builder(context)
            .setTitle("Telefon yedeği alındı")
            .setMessage(message)
            .setPositiveButton("TV'ye Aktar") { _, _ ->
                try {
                    XtreamBackupStore.restore(context, received.raw)
                    Toast.makeText(context, "Telefon yedeği TV'ye aktarıldı.", Toast.LENGTH_LONG).show()
                    XtreamProfileSettings.show(context)
                } catch (error: Exception) {
                    Toast.makeText(
                        context,
                        error.message ?: "Yedek TV'ye aktarılamadı.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("Vazgeç", null)
            .create().also { XtreamDialogTheme.show(context, it) }
    }

    private fun handleRequest(socket: Socket, pin: String, attempts: AtomicInteger): ReceivedBackup? {
        socket.soTimeout = 10_000
        if (!socket.inetAddress.isSiteLocalAddress) {
            sendResponse(socket, 403, "Bu aktarım yalnızca yerel ağdan kullanılabilir.")
            return null
        }

        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readHttpLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            sendResponse(socket, 400, "Geçersiz istek.")
            return null
        }

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readHttpLine(input) ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase(Locale.ROOT)] =
                    line.substring(separator + 1).trim()
            }
        }

        val method = parts[0].uppercase(Locale.ROOT)
        val path = parts[1].substringBefore('?')
        if (method == "GET" && (path == "/pair" || path == "/")) {
            sendResponse(socket, 200, pageHtml(), "text/html; charset=utf-8")
            return null
        }
        if (method != "POST" || path != "/upload") {
            sendResponse(socket, 404, "Sayfa bulunamadı.")
            return null
        }

        if (attempts.incrementAndGet() > MAX_UPLOAD_ATTEMPTS) {
            sendResponse(socket, 429, "Yanlış deneme sınırına ulaşıldı. TV'den yeni aktarım başlat.")
            return null
        }

        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            sendResponse(socket, 411, "Bu aktarım biçimi desteklenmiyor.")
            return null
        }
        val length = headers["content-length"]?.toIntOrNull()
        if (length == null || length <= 0) {
            sendResponse(socket, 400, "Şifreli yedek verisi bulunamadı.")
            return null
        }
        if (length > MAX_UPLOAD_BYTES) {
            sendResponse(socket, 413, "Yedek dosyası çok büyük.")
            return null
        }

        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count <= 0) {
                sendResponse(socket, 400, "Yedek verisi eksik geldi.")
                return null
            }
            offset += count
        }

        return try {
            val envelope = String(body, StandardCharsets.UTF_8)
            val raw = decryptBackup(envelope, pin)
            val summary = XtreamBackupStore.inspect(raw)
            require(summary.profileCount > 0) {
                "Yedekte IPTV profili bulunamadı; TV'deki veriler değiştirilmedi."
            }
            sendResponse(socket, 200, "Şifreli yedek doğrulandı. TV ekranındaki onayı bekle.")
            ReceivedBackup(raw, summary)
        } catch (error: Exception) {
            val message = error.message ?: "Şifreli yedek açılamadı."
            sendResponse(socket, 400, message.take(240))
            null
        }
    }

    private fun decryptBackup(envelopeText: String, pinInput: String): String {
        require(envelopeText.length <= MAX_UPLOAD_BYTES) { "Şifreli yedek dosyası çok büyük." }
        val pin = normalizePin(pinInput)
        val trimmedEnvelope = envelopeText.trim()
        require(trimmedEnvelope.startsWith("{")) {
            "Bu alana 14 haneli TV kodunu değil, telefonda oluşturulan uzun ŞİFRELİ YEDEK metnini yapıştır. TV kodu CloudStream uygulamasındaki alana girilir."
        }
        val envelope = try {
            JSONObject(trimmedEnvelope)
        } catch (_: Exception) {
            throw IllegalArgumentException("Şifreli yedek metni okunamadı. Telefonda kodu CloudStream'e girip oluşturulan metni yeniden kopyala.")
        }
        require(envelope.optString("format") == ENVELOPE_FORMAT && envelope.optInt("version") == 1) {
            "Bu dosya Neon Xtream şifreli aktarım yedeği değil."
        }
        val salt = Base64.decode(envelope.getString("salt"), Base64.DEFAULT)
        val iv = Base64.decode(envelope.getString("iv"), Base64.DEFAULT)
        val ciphertext = Base64.decode(envelope.getString("ciphertext"), Base64.DEFAULT)
        require(salt.size == 16 && iv.size == 12 && ciphertext.size in 17..MAX_UPLOAD_BYTES) {
            "Şifreli yedek yapısı bozuk."
        }

        val key = derive(pin, salt)
        val plain = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                updateAAD(AAD.toByteArray(StandardCharsets.UTF_8))
                doFinal(ciphertext)
            }
        } finally {
            key.fill(0)
        }
        return String(plain, StandardCharsets.UTF_8)
    }

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, KDF_ROUNDS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun normalizePin(value: String): String {
        val pin = value.filterNot(Char::isWhitespace)
        require(pin.length == PIN_LENGTH && pin.all(Char::isDigit)) {
            "TV'de görünen 14 rakamlı aktarım kodunu eksiksiz gir."
        }
        return pin
    }

    private fun findLanAddress(): String? {
        return runCatching {
            val candidates = Collections.list(NetworkInterface.getNetworkInterfaces())
                .filter { it.isUp && !it.isLoopback }
                .flatMap { network ->
                    Collections.list(network.inetAddresses)
                        .filterIsInstance<Inet4Address>()
                        .filter {
                            it.isSiteLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress
                        }
                        .map { network.name.lowercase(Locale.ROOT) to it.hostAddress }
                }
                .sortedBy { (name, _) ->
                    when {
                        name.startsWith("wlan") || name.startsWith("wifi") -> 0
                        name.startsWith("eth") || name.startsWith("en") -> 1
                        else -> 2
                    }
                }
            candidates.firstOrNull()?.second
        }.getOrNull()
    }

    private fun readHttpLine(input: InputStream): String? {
        val output = ByteArrayOutputStream()
        while (output.size() <= 8_192) {
            val value = input.read()
            if (value == -1) return if (output.size() == 0) null else output.toString("US-ASCII")
            if (value == 10) return output.toString("US-ASCII")
            if (value != 13) output.write(value)
        }
        throw IllegalArgumentException("HTTP başlığı çok uzun.")
    }

    private fun sendResponse(
        socket: Socket,
        status: Int,
        message: String,
        contentType: String = "text/plain; charset=utf-8"
    ) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        val body = message.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 " + status + " " + reason + "\r\n" +
            "Content-Type: " + contentType + "\r\n" +
            "Content-Length: " + body.size + "\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            socket.getOutputStream().apply {
                write(headers.toByteArray(StandardCharsets.US_ASCII))
                write(body)
                flush()
            }
        }
    }

    private fun pageHtml(): String = """
<!doctype html>
<html lang="tr">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>Neon Xtream - Telefon aktarımı</title>
<style>
*{box-sizing:border-box}body{margin:0;padding:22px;background:#111111;color:#E9EAEE;font-family:Arial,sans-serif}
main{max-width:620px;margin:0 auto;background:#1C1C20;border:1px solid #2B2C30;border-radius:18px;padding:22px}
h1{font-size:22px;color:#3D50FA;margin:0 0 12px}p{line-height:1.55;color:#9BA0A4}
textarea{width:100%;min-height:220px;background:#161616;color:#E9EAEE;border:2px solid #2B2C30;border-radius:12px;padding:13px;font-size:14px;resize:vertical}
button{width:100%;border:0;border-radius:12px;padding:15px;margin-top:12px;font-size:16px;font-weight:bold;background:#3D50FA;color:#FFFFFF}
button.secondary{background:#2B2C30;color:#E9EAEE}button:disabled{opacity:.55}
#status{min-height:26px;color:#3D50FA;font-weight:bold}
.note{font-size:13px;color:#9BA0A4}
</style>
</head>
<body>
<main>
<h1>Telefon yedeğini TV'ye gönder</h1>
<p><b>1.</b> Önce telefondaki CloudStream uygulamasında <b>XtreamIPTV → Yedekleme / Geri Yükleme → Telefonla TV'ye gönder • Şifreli yedek</b> seçeneğini aç. TV'deki 14 rakamlı kodu <b>CloudStream içindeki kutuya</b> yaz. Şifreli yedek otomatik olarak panoya kopyalanır.</p>
<p><b>2.</b> Şimdi aşağıdaki alana 14 rakamlı kodu değil, panoya kopyalanan <b>uzun şifreli yedek metnini</b> yapıştır. Ardından Gönder'e dokun.</p>
<textarea id="backup" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="Panodaki şifreli yedeği buraya yapıştır"></textarea>
<button class="secondary" id="paste" type="button">Panodan Yapıştır</button>
<button id="send" type="button">Şifreli Yedeği TV'ye Gönder</button>
<p id="status" role="status"></p>
<p class="note">Aktarım yalnızca aynı yerel ağdaki TV'ye yapılır. Kod 3 dakika geçerlidir ve beş yanlış denemede kapanır. TV'deki mevcut kayıtlar, TV ekranında onay vermeden değiştirilmez.</p>
</main>
<script>
(function(){
 const area=document.getElementById('backup');
 const status=document.getElementById('status');
 const send=document.getElementById('send');
 document.getElementById('paste').addEventListener('click',async function(){
   try{area.value=await navigator.clipboard.readText();status.textContent='Pano içeriği eklendi.';}
   catch(e){status.textContent='Otomatik pano izni yok. Alana basılı tutup Yapıştır seç.';}
 });
 send.addEventListener('click',async function(){
   const value=area.value.trim();
   if(!value){status.textContent='Önce telefonda oluşturulan şifreli yedeği yapıştır.';return;}
   if(/^\\d{14}$/.test(value)){status.textContent='Bu 14 haneli TV kodu. Kodu tarayıcıya değil, telefondaki CloudStream uygulamasının kod kutusuna gir. Sonra panoya kopyalanan uzun şifreli metni buraya yapıştır.';return;}
   let envelope;
   try{envelope=JSON.parse(value);}catch(e){status.textContent='Yapıştırılan metin şifreli yedek biçiminde değil. Telefonda şifreli yedeği yeniden oluşturup kopyala.';return;}
   if(!envelope||envelope.format!=='NeonXtreamLanTransfer'||envelope.version!==1||!envelope.ciphertext){status.textContent='Bu metin Neon Xtream şifreli aktarım yedeği değil. 14 haneli kodu değil, oluşturulan şifreli metni yapıştır.';return;}
   if(value.length>8388608){status.textContent='Yedek çok büyük.';return;}
   send.disabled=true;status.textContent='Şifreli yedek TV’ye gönderiliyor...';
   try{
     const response=await fetch('/upload',{method:'POST',headers:{'Content-Type':'text/plain;charset=utf-8'},body:value,cache:'no-store'});
     const result=await response.text();
     if(!response.ok)throw new Error(result||'Aktarım başarısız.');
     status.textContent='Aktarım tamamlandı. TV ekranındaki onayı bekle.';
     area.value='';
   }catch(error){status.textContent=error.message||'Bağlantı kurulamadı. TV ve telefonun aynı Wi-Fi ağında olduğunu kontrol et.';send.disabled=false;}
 });
})();
</script>
</body>
</html>
""".trimIndent()

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
