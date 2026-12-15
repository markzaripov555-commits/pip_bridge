package app.pipbridge

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Единственный экран: статус, пять шагов настройки, управление и журнал, который можно скопировать и прислать. */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var toggle: Button
    private lateinit var emojiBtn: Button
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }

        fun label(s: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            text = s
            textSize = size
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, dp(6))
        }.also { root.addView(it) }

        fun button(s: String, action: () -> Unit) = Button(this).apply {
            text = s
            isAllCaps = false
            setOnClickListener { action() }
        }.also { root.addView(it) }

        label("Pip Bridge", 22f, true)
        label("Уведомления и музыка с Android на брелок Pip. Пройди шаги сверху вниз.")
        status = label("", 14f)

        button("1. Разрешить Bluetooth и уведомления") { askPermissions() }
        button("2. Спарить Pip в настройках Bluetooth") { openBluetoothSettings() }
        button("3. Выбрать Pip из спаренных") { pickDevice() }
        button("4. Разрешить доступ к уведомлениям") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        label("Если переключатель серый и написано «ограничено»: «Настройки приложения» (кнопка ниже) → три точки сверху → «Разрешить ограниченные настройки». Потом снова шаг 4.", 13f)
        button("5. Не усыплять приложение (батарея)") { batteryOptOut() }
        label("На Xiaomi, Huawei, Oppo, Vivo, Samsung ещё включи «Автозапуск» и «Без ограничений» в настройках этого приложения.", 13f)
        button("Настройки приложения") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        label("Управление", 17f, true)
        toggle = button("Включить мост") { toggleBridge() }
        button("Отправить тестовое уведомление на Pip") {
            PipBridge.sendTest()
            toast("Отправляю…")
        }
        button("Выбрать приложения для пересылки") { pickApps() }
        emojiBtn = button("") { cycleEmoji() }
        label("Экран брелока не рисует цветные смайлы, поэтому по умолчанию они пересылаются текстом: 😂 → XD, ❤ → <3, 👍 → +1. Действует на новые уведомления и названия треков.", 13f)

        label("Журнал", 17f, true)
        logView = label("", 11f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        button("Скопировать журнал") {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Pip Bridge log", PipBridge.logText()))
            toast("Журнал скопирован")
        }

        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        ui.post(tick)
    }

    override fun onPause() {
        ui.removeCallbacks(tick)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (PipBridge.isEnabled(this)) startBridge()
        refresh()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun listenerOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return s.split(':').any { it.startsWith("$packageName/") }
    }

    private fun refresh() {
        val ad = getSystemService(BluetoothManager::class.java)?.adapter
        val addr = PipBridge.deviceAddress(this)
        val name = try {
            if (addr != null && PipBridge.hasConnectPermission(this) && ad != null) ad.getRemoteDevice(addr).name else null
        } catch (e: Exception) {
            null
        }
        val perm = PipBridge.hasConnectPermission(this)
        val link = when {
            PipBridge.ready -> "готово, уведомления идут"
            PipBridge.linked() -> "соединён, жду подписку брелока"
            else -> "нет связи"
        }
        status.text = buildString {
            append("Мост: ").append(if (PipBridge.isEnabled(this@MainActivity)) "включён" else "выключен").append('\n')
            append("Разрешение Bluetooth: ").append(if (perm) "есть" else "нет (шаг 1)").append('\n')
            append("Bluetooth: ").append(if (ad?.isEnabled == true) "включён" else "выключен").append('\n')
            append("Брелок: ").append(if (addr == null) "не выбран (шаг 3)" else "${name ?: "?"}  $addr").append('\n')
            append("Доступ к уведомлениям: ").append(if (listenerOn()) "есть" else "нет (шаг 4)").append('\n')
            append("Связь: ").append(link).append('\n')
            append("Музыка: ").append(Music.status).append('\n')
            append("Отправлено: ").append(PipBridge.sent)
        }
        toggle.text = if (PipBridge.isEnabled(this)) "Выключить мост" else "Включить мост"
        emojiBtn.text = when (PipBridge.emojiMode(this)) {
            Emoji.MODE_STRIP -> "Смайлы: убирать"
            Emoji.MODE_RAW -> "Смайлы: как есть (опыт)"
            else -> "Смайлы: текстом"
        }
        logView.text = PipBridge.logText()
    }

    /** Смайлы: текстом → убирать → как есть (чтобы проверить, что нарисует сам брелок) → снова текстом. */
    private fun cycleEmoji() {
        val next = when (PipBridge.emojiMode(this)) {
            Emoji.MODE_TEXT -> Emoji.MODE_STRIP
            Emoji.MODE_STRIP -> Emoji.MODE_RAW
            else -> Emoji.MODE_TEXT
        }
        PipBridge.setEmojiMode(this, next)
        toast(
            when (next) {
                Emoji.MODE_STRIP -> "Смайлы будут убираться"
                Emoji.MODE_RAW -> "Смайлы уйдут как есть: брелок может не нарисовать их"
                else -> "Смайлы будут текстом: XD, <3, +1"
            }
        )
        refresh()
    }

    private fun askPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) need.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        need.add(Manifest.permission.ANSWER_PHONE_CALLS)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) toast("Разрешения уже выданы") else requestPermissions(missing.toTypedArray(), 1)
    }

    private fun openBluetoothSettings() {
        toast("Включи Pip и найди в списке «Pip». Коды на экранах должны совпасть.")
        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
    }

    private fun pickDevice() {
        if (!PipBridge.hasConnectPermission(this)) {
            toast("Сначала шаг 1")
            return
        }
        val ad = getSystemService(BluetoothManager::class.java)?.adapter
        val list = (ad?.bondedDevices?.toList() ?: emptyList()).sortedBy { if (it.name?.startsWith("Pip") == true) 0 else 1 }
        if (list.isEmpty()) {
            toast("Спаренных устройств нет. Сначала шаг 2")
            return
        }
        val names = list.map { "${it.name ?: "?"}   ${it.address}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Какое из них Pip?")
            .setItems(names) { _, i ->
                PipBridge.selectDevice(this, list[i].address)
                startBridge()
                refresh()
            }
            .show()
    }

    private fun batteryOptOut() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Уже без ограничений")
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun startBridge() {
        PipBridge.setEnabled(this, true)
        if (PipBridge.hasConnectPermission(this)) PipService.start(this)
        PipBridge.start(this)
    }

    private fun toggleBridge() {
        if (PipBridge.isEnabled(this)) {
            PipBridge.setEnabled(this, false)
            PipService.stop(this)
            PipBridge.stop()
        } else {
            if (PipBridge.deviceAddress(this) == null) {
                toast("Сначала шаги 1–3")
                return
            }
            startBridge()
        }
        refresh()
    }

    @Suppress("DEPRECATION")
    private fun pickApps() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
        val blocked = PipBridge.blocked(this).toMutableSet()
        val checked = BooleanArray(apps.size) { apps[it].first !in blocked }
        AlertDialog.Builder(this)
            .setTitle("Пересылать уведомления из:")
            .setMultiChoiceItems(apps.map { it.second }.toTypedArray(), checked) { _, which, isChecked ->
                if (isChecked) blocked.remove(apps[which].first) else blocked.add(apps[which].first)
            }
            .setPositiveButton("Готово") { _, _ -> PipBridge.setBlocked(this, blocked) }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
