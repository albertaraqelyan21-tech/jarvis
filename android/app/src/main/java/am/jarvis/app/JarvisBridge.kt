package am.jarvis.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.DownloadManager
import android.app.NotificationManager
import android.app.SearchManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.SmsManager
import android.util.Base64
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import java.util.concurrent.ConcurrentHashMap
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Мост между веб-интерфейсом Jarvis и системой Android.
 * Все методы с @JavascriptInterface доступны из JS как window.Android.*
 */
class JarvisBridge(private val act: MainActivity) {

    private val ctx: Context = act.applicationContext
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    init {
        tts = TextToSpeech(ctx) { status -> ttsReady = status == TextToSpeech.SUCCESS }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = finish(id, true)
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = finish(id, false)
        })
    }

    private val synthCb = ConcurrentHashMap<String, Int>()

    /** Завершение синтеза: для файла отдаём WAV в JS (там на него накладывается эффект голограммы). */
    private fun finish(id: String?, ok: Boolean) {
        val cb = id?.let { synthCb.remove(it) }
        if (cb == null) { act.js("jarvisNative.onTtsDone()"); return }
        val f = File(ctx.cacheDir, "$id.wav")
        val b64 = if (ok && f.exists()) Base64.encodeToString(f.readBytes(), Base64.NO_WRAP) else ""
        f.delete()
        act.js("jarvisNative.onSynth($cb, ${q(b64)})")
    }

    private fun configure(lang: String, voiceName: String, pitch: Float, rate: Float) {
        val t = tts ?: return
        val loc = Locale.forLanguageTag(lang)
        t.language = loc
        runCatching {
            val vs = t.voices?.filter { it.locale.language == loc.language } ?: emptyList()
            (vs.firstOrNull { it.name == voiceName }
                ?: vs.filter { !it.isNetworkConnectionRequired }.maxByOrNull { it.quality }
                ?: vs.maxByOrNull { it.quality })?.let { t.voice = it }
        }
        t.setPitch(pitch)
        t.setSpeechRate(rate)
    }

    @JavascriptInterface
    fun voices(lang: String): String {
        val loc = Locale.forLanguageTag(lang)
        val arr = JSONArray()
        runCatching {
            tts?.voices?.filter { it.locale.language == loc.language }?.sortedBy { it.name }?.forEach {
                arr.put(JSONObject().put("name", it.name).put("q", it.quality).put("net", it.isNetworkConnectionRequired))
            }
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun synth(text: String, lang: String, voiceName: String, pitch: Float, rate: Float, cb: Int) {
        if (!ttsReady) { act.js("jarvisNative.onSynth($cb, '')"); return }
        configure(lang, voiceName, pitch, rate)
        val id = "syn$cb"
        synthCb[id] = cb
        val r = tts!!.synthesizeToFile(text, Bundle(), File(ctx.cacheDir, "$id.wav"), id)
        if (r != TextToSpeech.SUCCESS) { synthCb.remove(id); act.js("jarvisNative.onSynth($cb, '')") }
    }

    // ---------- Местоположение ----------

    @android.annotation.SuppressLint("MissingPermission")
    @JavascriptInterface
    fun location(cb: Int) {
        if (!has(Manifest.permission.ACCESS_COARSE_LOCATION) && !has(Manifest.permission.ACCESS_FINE_LOCATION)) {
            act.runOnUiThread { act.permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
            act.js("jarvisNative.onLocation($cb, '')"); return
        }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val send = { loc: Location? ->
            Thread {
                if (loc == null) { act.js("jarvisNative.onLocation($cb, '')"); return@Thread }
                var addr = ""
                runCatching {
                    @Suppress("DEPRECATION")
                    Geocoder(ctx, Locale.forLanguageTag("ru")).getFromLocation(loc.latitude, loc.longitude, 1)?.firstOrNull()?.let { a ->
                        val street = a.thoroughfare?.let { t -> t + (a.subThoroughfare?.let { " $it" } ?: "") }
                        addr = listOfNotNull(street, a.locality ?: a.subAdminArea, a.countryName).joinToString(", ")
                    }
                }
                act.js("jarvisNative.onLocation($cb, ${q(JSONObject().put("lat", loc.latitude).put("lon", loc.longitude).put("addr", addr).toString())})")
            }.start()
        }
        val last = lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
        if (last != null && System.currentTimeMillis() - last.time < 30 * 60_000) { send(last); return }
        if (Build.VERSION.SDK_INT >= 30) {
            val prov = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER).firstOrNull { lm.isProviderEnabled(it) }
            if (prov == null) { send(last); return }
            var done = false
            val cancel = android.os.CancellationSignal()
            lm.getCurrentLocation(prov, cancel, ctx.mainExecutor) { l -> if (!done) { done = true; send(l ?: last) } }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (!done) { done = true; cancel.cancel(); send(last) } }, 12_000)
        } else send(last)
    }

    // ---------- SOS фонариком ----------

    @Volatile private var sosRunning = false

    @JavascriptInterface
    fun sos(): String {
        if (sosRunning) { sosRunning = false; return "SOS остановлен" }
        sosRunning = true
        Thread {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = runCatching { cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } }.getOrNull()
            if (id == null) { sosRunning = false; return@Thread }
            val dot = 200L; val dash = 600L
            val pattern = listOf(dot, dot, dot, dash, dash, dash, dot, dot, dot)
            repeat(5) {
                for (d in pattern) {
                    if (!sosRunning) break
                    runCatching { cm.setTorchMode(id, true) }; Thread.sleep(d)
                    runCatching { cm.setTorchMode(id, false) }; Thread.sleep(200)
                }
                if (!sosRunning) return@repeat
                Thread.sleep(1200)
            }
            runCatching { cm.setTorchMode(id, false) }
            sosRunning = false
        }.start()
        return "Подаю сигнал SOS фонариком. Скажите «SOS» ещё раз, чтобы остановить"
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    private fun q(s: String) = JSONObject.quote(s)
    private fun start(i: Intent): Boolean = try {
        act.startActivity(i); true
    } catch (e: Exception) { false }

    @JavascriptInterface fun isNative() = true
    @JavascriptInterface fun ready() = act.runOnUiThread { act.onPageReady() }

    @JavascriptInterface
    fun requestPerms(): String {
        act.runOnUiThread { act.permLauncher.launch(act.permissions) }
        return "Запросил разрешения. Если окно не появилось — выдайте их в настройках приложения."
    }

    // ---------- Контакты, звонки, SMS ----------

    private data class Contact(val name: String, val number: String)

    private fun findContact(query: String): Contact? {
        val digits = query.filter { it.isDigit() || it == '+' }
        if (digits.length >= 3) return Contact(digits, digits)
        if (!has(Manifest.permission.READ_CONTACTS)) return null
        val q = query.lowercase(Locale.getDefault()).trim()
        val stems = listOf(q, q.dropLast(1), q.dropLast(2)).filter { it.length >= 2 }.distinct()
        val all = mutableListOf<Contact>()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { c -> while (c.moveToNext()) all += Contact(c.getString(0) ?: "", c.getString(1) ?: "") }
        // «маме» → «Мама», «Давиду» → «Давид»: сначала точное имя, потом начало любого слова, потом вхождение
        all.firstOrNull { it.name.lowercase() == q }?.let { return it }
        for (s in stems) all.firstOrNull { c -> c.name.lowercase().split(' ', '-').any { it.startsWith(s) } }?.let { return it }
        all.firstOrNull { it.name.lowercase().contains(q) }?.let { return it }
        return null
    }

    @JavascriptInterface
    fun contactNumber(name: String): String = findContact(name)?.number ?: ""

    @JavascriptInterface
    fun call(target: String): String {
        val c = findContact(target)
            ?: return if (!has(Manifest.permission.READ_CONTACTS)) "Нет доступа к контактам — выдайте разрешение"
            else "Не нашёл контакт «$target»"
        val uri = Uri.parse("tel:" + Uri.encode(c.number))
        val ok = if (has(Manifest.permission.CALL_PHONE)) start(Intent(Intent.ACTION_CALL, uri))
        else start(Intent(Intent.ACTION_DIAL, uri))
        return if (ok) "Звоню: ${c.name}" else "Не удалось позвонить"
    }

    @JavascriptInterface
    fun sms(target: String, text: String): String {
        val c = findContact(target) ?: return "Не нашёл контакт «$target»"
        if (!has(Manifest.permission.SEND_SMS)) {
            start(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + c.number)).putExtra("sms_body", text))
            return "Открыл SMS для ${c.name} — нажмите «Отправить»"
        }
        return try {
            @Suppress("DEPRECATION")
            val sm = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)!! else SmsManager.getDefault()
            sm.sendMultipartTextMessage(c.number, null, sm.divideMessage(text), null, null)
            "SMS отправлено: ${c.name}"
        } catch (e: Exception) { "Не удалось отправить SMS: ${e.message}" }
    }

    // ---------- Приложения ----------

    private val aliases = mapOf(
        "телеграм" to "telegram", "ютуб" to "youtube", "ватсап" to "whatsapp", "вотсап" to "whatsapp",
        "инстаграм" to "instagram", "тикток" to "tiktok", "камера" to "camera", "настройки" to "settings",
        "галерея" to "gallery", "фото" to "photos", "калькулятор" to "calculator", "часы" to "clock",
        "карты" to "maps", "хром" to "chrome", "браузер" to "chrome", "музыка" to "music", "почта" to "gmail",
        "вк" to "vk", "вконтакте" to "vk", "сообщения" to "messages", "телефон" to "dialer",
        "контакты" to "contacts", "календарь" to "calendar", "яндекс" to "yandex", "спотифай" to "spotify",
        "плей маркет" to "vending", "магазин" to "vending", "файлы" to "files", "заметки" to "notes"
    )

    @JavascriptInterface
    fun openApp(name: String): String {
        val q = name.lowercase().trim()
        val alt = aliases.entries.firstOrNull { q.contains(it.key) }?.value
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val hit = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: apps.firstOrNull { val l = it.loadLabel(pm).toString().lowercase(); l.contains(q) || (l.length > 2 && q.contains(l)) }
            ?: alt?.let { a -> apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(a) || it.activityInfo.packageName.contains(a) } }
            ?: return "Не нашёл приложение «$name»"
        val i = pm.getLaunchIntentForPackage(hit.activityInfo.packageName) ?: return "Не удалось открыть"
        return if (start(i)) "Открываю ${hit.loadLabel(pm)}" else "Не удалось открыть"
    }

    @JavascriptInterface
    fun openUrl(url: String): String =
        if (start(Intent(Intent.ACTION_VIEW, Uri.parse(url)))) "" else "Не удалось открыть ссылку"

    // ---------- Железо ----------

    @JavascriptInterface
    fun flashlight(on: Boolean): String = try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        cm.setTorchMode(id, on)
        if (on) "Фонарик включён" else "Фонарик выключен"
    } catch (e: Exception) { "Фонарик недоступен" }

    @JavascriptInterface
    fun setVolume(percent: Int): String {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (max * percent.coerceIn(0, 100) / 100f).toInt(), AudioManager.FLAG_SHOW_UI)
        return "Громкость $percent%"
    }

    @JavascriptInterface
    fun volumeStep(action: String): String {
        val (dir, times, msg) = when (action) {
            "up" -> Triple(AudioManager.ADJUST_RAISE, 2, "Громче")
            "down" -> Triple(AudioManager.ADJUST_LOWER, 2, "Тише")
            "mute" -> Triple(AudioManager.ADJUST_MUTE, 1, "Звук мультимедиа выключен")
            "unmute" -> Triple(AudioManager.ADJUST_UNMUTE, 1, "Звук мультимедиа включён")
            else -> return "Неизвестное действие"
        }
        repeat(times) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI) }
        return msg
    }

    private fun policyAccess(): Boolean {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.isNotificationPolicyAccessGranted) return true
        start(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        return false
    }

    @JavascriptInterface
    fun ringer(mode: String): String {
        if (mode != "normal" && !policyAccess()) return "Разрешите Jarvis доступ к режиму «Не беспокоить» (открыл настройки) и повторите"
        return try {
            when (mode) {
                "silent" -> { audio.ringerMode = AudioManager.RINGER_MODE_SILENT; "Беззвучный режим" }
                "vibrate" -> { audio.ringerMode = AudioManager.RINGER_MODE_VIBRATE; "Режим вибрации" }
                else -> { audio.ringerMode = AudioManager.RINGER_MODE_NORMAL; "Звук включён" }
            }
        } catch (e: SecurityException) {
            policyAccess(); "Разрешите Jarvis доступ к режиму «Не беспокоить» и повторите"
        }
    }

    @JavascriptInterface
    fun dnd(on: Boolean): String {
        if (!policyAccess()) return "Разрешите Jarvis доступ к режиму «Не беспокоить» (открыл настройки) и повторите"
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        return if (on) "«Не беспокоить» включён" else "«Не беспокоить» выключен"
    }

    private fun canWrite(): Boolean {
        if (Settings.System.canWrite(ctx)) return true
        start(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.packageName)))
        return false
    }

    @JavascriptInterface
    fun brightness(percent: Int): String {
        if (!canWrite()) return "Разрешите Jarvis изменять системные настройки (открыл экран разрешения) и повторите"
        val cr = ctx.contentResolver
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, (percent.coerceIn(1, 100) * 255 / 100).coerceIn(1, 255))
        return "Яркость ${percent.coerceIn(1, 100)}%"
    }

    @JavascriptInterface
    fun brightnessStep(dir: String): String {
        val cur = runCatching { Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(128) * 100 / 255
        return brightness(if (dir == "down") cur - 20 else cur + 20)
    }

    @JavascriptInterface
    fun selfie(): String {
        val i = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            .putExtra("android.intent.extras.CAMERA_FACING", 1)
            .putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
            .putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
        return if (start(i)) "Открываю фронтальную камеру" else "Камера недоступна"
    }

    @JavascriptInterface
    fun media(action: String): String {
        val code = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return "Неизвестное действие"
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return mapOf("play" to "Воспроизведение", "pause" to "Пауза / продолжить", "next" to "Следующий трек", "previous" to "Предыдущий трек")[action]!!
    }

    @JavascriptInterface
    fun playMusic(query: String): String {
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        if (i.resolveActivity(ctx.packageManager) != null && start(i)) return "Включаю: $query"
        openUrl("https://music.youtube.com/search?q=" + Uri.encode(query))
        return "Ищу в YouTube Music: $query"
    }

    @JavascriptInterface
    fun takePhoto(): String =
        if (start(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))) "Открываю камеру" else "Камера недоступна"

    // ---------- Время ----------

    @JavascriptInterface
    fun setAlarm(hour: Int, minute: Int, label: String): String {
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return if (start(i)) "Будильник на %02d:%02d".format(hour, minute) else "Нет приложения «Часы»"
    }

    @JavascriptInterface
    fun setTimer(seconds: Int, label: String): String {
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val m = seconds / 60; val s = seconds % 60
        return if (start(i)) "Таймер на ${if (m > 0) "$m мин " else ""}${if (s > 0) "$s с" else ""}".trim() else "Нет приложения «Часы»"
    }

    // ---------- Система ----------

    @JavascriptInterface
    fun system(action: String): String {
        val svc = JarvisAccessibilityService.instance
            ?: run {
                openSettings("accessibility")
                return "Включите «Jarvis — управление системой» в специальных возможностях и повторите. Если переключатель серый: Настройки → Приложения → Jarvis → ⋮ → «Разрешить ограниченные настройки»"
            }
        val a = when (action) {
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "lock" -> if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN else return "Нужен Android 9+"
            "screenshot" -> if (Build.VERSION.SDK_INT >= 28) AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT else return "Нужен Android 9+"
            else -> return "Неизвестное действие"
        }
        return if (svc.performGlobalAction(a)) "Готово" else "Система не выполнила действие"
    }

    @JavascriptInterface
    fun openSettings(section: String): String {
        val action = when (section) {
            "wifi" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
            "internet" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIRELESS_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "nfc" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_NFC else Settings.ACTION_NFC_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "assistant" -> Settings.ACTION_VOICE_INPUT_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return if (start(Intent(action))) "Открываю настройки" else if (start(Intent(Settings.ACTION_SETTINGS))) "Открываю настройки" else "Не удалось открыть настройки"
    }

    @JavascriptInterface
    fun status(): String {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "нет сети"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi‑Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "мобильная сеть"
            else -> "есть сеть"
        }
        val vol = audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return "Заряд $level%${if (charging) ", заряжается" else ""}. Интернет: $net. Громкость $vol%"
    }

    // ---------- Речь ----------

    @JavascriptInterface
    fun listen(lang: String, passive: Boolean) = act.runOnUiThread {
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            act.permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            act.js("jarvisNative.onSpeechError('нужен доступ к микрофону')"); return@runOnUiThread
        }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            if (passive) act.js("jarvisNative.onSpeechError('')") else dialogListen(lang)
            return@runOnUiThread
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(b: Bundle) {
                    val t = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    if (t.isBlank()) act.js("jarvisNative.onSpeechEnd()") else act.js("jarvisNative.onSpeech(${q(t)})")
                }
                override fun onPartialResults(b: Bundle) {
                    b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { act.js("jarvisNative.onPartial(${q(it)})") }
                }
                override fun onError(error: Int) {
                    val m = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ""
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "нет интернета"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "нет доступа к микрофону"
                        // Сервис занят или недоступен — пробуем системное окно распознавания
                        SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_SERVER,
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> { if (passive) "" else { dialogListen(lang); return } }
                        else -> "код $error"
                    }
                    act.js("jarvisNative.onSpeechError(${q(m)})")
                }
                override fun onEndOfSpeech() {}
                override fun onReadyForSpeech(p: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEvent(t: Int, p: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
        }
    }

    private fun dialogListen(lang: String) {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Слушаю…")
        try { act.speechLauncher.launch(i) } catch (e: Exception) {
            act.js("jarvisNative.onSpeechError('на телефоне нет распознавания речи — установите или обновите приложение Google')")
        }
    }

    @JavascriptInterface
    fun stopListen() = act.runOnUiThread { recognizer?.stopListening() }

    @JavascriptInterface
    fun speak(text: String, lang: String) {
        if (!ttsReady) { act.js("jarvisNative.onTtsDone()"); return }
        configure(lang, "", 0.85f, 0.95f)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis")
    }

    @JavascriptInterface
    fun paste(): String = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
    } catch (e: Exception) { "" }

    @JavascriptInterface
    fun stopSpeak() { tts?.stop() }

    // ---------- Сеть для ИИ-сервисов (без ограничений CORS) ----------

    @JavascriptInterface
    fun http(reqJson: String, id: Int) {
        Thread {
            val out = JSONObject()
            try {
                val req = JSONObject(reqJson)
                val conn = URL(req.getString("url")).openConnection() as HttpURLConnection
                conn.requestMethod = req.optString("method", "GET")
                conn.connectTimeout = 30_000
                conn.readTimeout = 180_000
                req.optJSONObject("headers")?.let { h -> h.keys().forEach { conn.setRequestProperty(it, h.getString(it)) } }
                if (conn.getRequestProperty("User-Agent") == null)
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}) JarvisApp/1.0")
                if (!req.isNull("body")) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(req.getString("body").toByteArray()) }
                }
                val code = conn.responseCode
                val bytes = (if (code >= 400) conn.errorStream else conn.inputStream)?.use { it.readBytes() } ?: ByteArray(0)
                out.put("status", code)
                out.put("type", conn.contentType ?: "")
                out.put("b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                conn.disconnect()
            } catch (e: Exception) {
                out.put("error", e.message ?: e.javaClass.simpleName)
            }
            act.js("jarvisNative.onHttp($id, ${q(out.toString())})")
        }.start()
    }

    // ---------- Сохранение файлов ----------

    @JavascriptInterface
    fun saveBase64(b64: String, mime: String, name: String): String = try {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        if (Build.VERSION.SDK_INT >= 29) {
            val (coll, dir) = when {
                mime.startsWith("image") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
                mime.startsWith("video") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
                mime.startsWith("audio") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MUSIC
                else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
            }
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/Jarvis")
            }
            val uri = ctx.contentResolver.insert(coll, cv) ?: error("нет доступа к хранилищу")
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            "Сохранено в $dir/Jarvis"
        } else {
            val f = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), name)
            f.writeBytes(bytes)
            "Сохранено: ${f.absolutePath}"
        }
    } catch (e: Exception) { "Не удалось сохранить: ${e.message}" }

    @JavascriptInterface
    fun download(url: String, name: String): String = try {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(DownloadManager.Request(Uri.parse(url))
            .setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Jarvis/$name"))
        "Скачиваю в «Загрузки/Jarvis»"
    } catch (e: Exception) { "Не удалось скачать: ${e.message}" }

    fun shutdown() {
        recognizer?.destroy()
        tts?.shutdown()
    }
}
