package app.pipbridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.SystemClock
import android.telecom.TelecomManager
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Вся Bluetooth-логика. Телефон здесь изображает iPhone: поднимает GATT-сервер с сервисами ANCS (уведомления),
 * AMS (музыка) и CTS (время), подключается к брелку как центральное устройство, а брелок сам читает у него
 * уведомления и музыку точно так же, как читал бы у iPhone. Прошивку менять не нужно.
 *
 * Весь изменяемый state живёт в одном потоке (handler `h`), поэтому без блокировок.
 */
@SuppressLint("MissingPermission")
object PipBridge {
    private const val TAG = "PipBridge"

    // Громкость музыки изменилась (кнопками телефона или с брелка). Это системное сообщение, подделать его приложению нельзя.
    private const val VOLUME_ACTION = "android.media.VOLUME_CHANGED_ACTION"
    private const val VOLUME_STREAM_EXTRA = "android.media.EXTRA_VOLUME_STREAM_TYPE"

    private const val PL_INFO_KEY = Ams.ENT_PLAYER * 16 + Ams.PL_INFO

    private val U_ANCS: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    private val U_NS: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
    private val U_CP: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
    private val U_DS: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")
    private val U_AMS: UUID = UUID.fromString("89D3502B-0F36-433A-8EF4-C502AD55F8DC")
    private val U_AMS_RC: UUID = UUID.fromString("9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2")
    private val U_AMS_EU: UUID = UUID.fromString("2F7CABCE-808D-411F-9A0C-BB92BA96C102")
    private val U_AMS_EA: UUID = UUID.fromString("C6B2F38C-23AB-46D8-A6AB-A3A870BBD5D7")
    private val U_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val U_CTS: UUID = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
    private val U_CTS_TIME: UUID = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")
    private val U_CTS_LOCAL: UUID = UUID.fromString("00002a0f-0000-1000-8000-00805f9b34fb")

    /** Уведомление, подготовленное к отправке на брелок. */
    class Item(
        val uid: Int, val key: String, val pkg: String, val app: String,
        val title: String, val text: String, val category: Int, val quiet: Boolean,
        val time: Long, val sig: Int
    )

    private class Out(val ch: BluetoothGattCharacteristic, val data: ByteArray)
    private class CpResult(val status: Int, val ds: ByteArray?)

    /** Словарь ограниченного размера: при переполнении уходит запись, к которой дольше всех не обращались. */
    private class Lru<K, V>(private val cap: Int) : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > cap
    }

    // ---------- настройки ----------
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("pip", Context.MODE_PRIVATE)
    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("enabled", on).apply()
    fun deviceAddress(ctx: Context): String? = prefs(ctx).getString("addr", null)
    fun blocked(ctx: Context): Set<String> = prefs(ctx).getStringSet("blocked", emptySet()) ?: emptySet()
    fun setBlocked(ctx: Context, s: Set<String>) = prefs(ctx).edit().putStringSet("blocked", HashSet(s)).apply()
    fun isBlocked(ctx: Context, pkg: String): Boolean =
        pkg == "android" || pkg == "com.android.systemui" || pkg in blocked(ctx)

    /** Что делать со смайлами: Emoji.MODE_TEXT (по умолчанию), MODE_STRIP или MODE_RAW. */
    fun emojiMode(ctx: Context): Int {
        val m = prefs(ctx).getInt("emoji", Emoji.MODE_TEXT)
        return if (m == Emoji.MODE_STRIP || m == Emoji.MODE_RAW) m else Emoji.MODE_TEXT
    }

    fun setEmojiMode(ctx: Context, mode: Int) = prefs(ctx).edit().putInt("emoji", mode).apply()

    fun hasConnectPermission(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun adapter(ctx: Context): BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter

    // ---------- журнал ----------
    private val logBuf = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun log(msg: String) {
        Log.i(TAG, msg)
        synchronized(logBuf) {
            logBuf.addLast(stamp.format(Date()) + "  " + msg)
            while (logBuf.size > 150) logBuf.removeFirst()
        }
    }

    fun logText(): String = synchronized(logBuf) { logBuf.joinToString("\n") }

    // ---------- состояние ----------
    private val thread = HandlerThread("pip-bridge").apply { start() }

    // Любая неожиданная ошибка в этом потоке попадает в журнал, а не роняет всё приложение вместе со связью с брелоком.
    private val h = object : Handler(thread.looper) {
        override fun dispatchMessage(msg: Message) {
            try {
                super.dispatchMessage(msg)
            } catch (e: Exception) {
                log("ошибка в потоке моста: $e")
            }
        }
    }

    @Volatile private var app: Context? = null
    @Volatile var onState: (() -> Unit)? = null

    private var server: BluetoothGattServer? = null
    private var client: BluetoothGatt? = null
    @Volatile private var peer: BluetoothDevice? = null
    private var nsChar: BluetoothGattCharacteristic? = null
    private var dsChar: BluetoothGattCharacteristic? = null
    private var rcChar: BluetoothGattCharacteristic? = null
    private var euChar: BluetoothGattCharacteristic? = null
    private val pendingServices = ArrayDeque<BluetoothGattService>()

    @Volatile var clientUp = false
        private set
    @Volatile var serverUp = false
        private set
    @Volatile var ready = false
        private set
    @Volatile var sent = 0
        private set

    private var nsOn = false
    private var dsOn = false
    private var rcOn = false // брелок подписан на кнопки плеера
    private var euOn = false // брелок подписан на данные о музыке
    private var mtu = 23
    private var backoff = 2000L

    // музыка: за чем следит брелок и что ему уже отправлено
    private val amsReg = HashMap<Int, List<Int>>()
    private val amsSent = HashMap<Int, String>()
    private var eaEntity = -1
    private var eaAttr = -1
    private var infoState = -1
    private var infoRate = 0f
    private var infoElapsed = 0.0
    private var infoAt = 0L

    private var lastForeignLog = 0L

    private val uidGen = AtomicInteger((System.currentTimeMillis() / 1000).toInt())
    fun nextUid(): Int = uidGen.incrementAndGet()

    private val items = Lru<Int, Item>(300)
    private val uidByKey = Lru<String, Int>(300)
    private val sigByKey = Lru<String, Int>(300)
    private val flood = Lru<String, LongArray>(64)
    private val backlog = ArrayDeque<Item>()

    private val outq = ArrayDeque<Out>()
    private var sending = false

    fun linked(): Boolean = clientUp || serverUp

    private fun notifyState() {
        try { onState?.invoke() } catch (e: Exception) { Log.w(TAG, e) }
    }

    private fun isPip(d: BluetoothDevice): Boolean {
        val a = app?.let { deviceAddress(it) } ?: return false
        return a.equals(d.address, ignoreCase = true)
    }

    /**
     * Проверка, что к мосту обращается именно выбранный брелок. GATT-сервер телефона виден любому устройству,
     * которое к нему подключится, поэтому чужим ничего не отдаём, команды не принимаем, а само соединение разрываем.
     */
    private fun authorized(d: BluetoothDevice): Boolean {
        if (isPip(d)) return true
        val now = SystemClock.elapsedRealtime()
        if (now - lastForeignLog > 10_000L) {
            lastForeignLog = now
            log("к мосту обратилось чужое устройство, отключаю")
        }
        try { server?.cancelConnection(d) } catch (e: Exception) { /* уже отключено */ }
        return false
    }

    // ---------- запуск и остановка ----------
    fun start(ctx: Context) {
        app = ctx.applicationContext
        h.post { startNow() }
    }

    fun stop() {
        h.post {
            unregisterReceivers()
            teardown()
            Music.stop()
            log("мост остановлен")
            notifyState()
        }
    }

    fun selectDevice(ctx: Context, addr: String) {
        app = ctx.applicationContext
        prefs(ctx).edit().putString("addr", addr).apply()
        h.post {
            log("выбран брелок $addr")
            backoff = 2000L
            h.removeCallbacks(reconnectTask)
            val old = peer
            if (old != null) {
                try { server?.cancelConnection(old) } catch (e: Exception) { /* уже отключено */ }
            }
            closeClient()
            clientUp = false
            serverUp = false
            resetLink("выбран другой брелок")
            if (server != null) connectLink() else startNow()
        }
    }

    /** Доступ к уведомлениям появился: теперь можно читать плееры телефона. */
    fun listenerUp(ctx: Context) {
        app = ctx.applicationContext
        h.post { if (isEnabled(ctx)) startMusic() }
    }

    /** Доступ к уведомлениям пропал: плееры читать больше нельзя. */
    fun listenerDown() {
        h.post { Music.stop() }
    }

    private fun startMusic() {
        val ctx = app ?: return
        Music.start(ctx, h) { onMusicChanged() }
    }

    private fun startNow() {
        val ctx = app ?: return
        if (!isEnabled(ctx)) return
        if (!hasConnectPermission(ctx)) {
            log("нет разрешения на Bluetooth (шаг 1)")
            notifyState()
            return
        }
        registerReceivers(ctx)
        val ad = adapter(ctx)
        if (ad == null || !ad.isEnabled) {
            log("Bluetooth выключен, жду включения")
            notifyState()
            return
        }
        if (NotifListener.instance != null) startMusic()
        if (server != null) {
            if (client == null) connectLink()
            return
        }
        val srv = try {
            ctx.getSystemService(BluetoothManager::class.java).openGattServer(ctx, serverCb)
        } catch (e: Exception) {
            log("openGattServer: $e")
            null
        }
        if (srv == null) {
            log("GATT-сервер не открылся, повтор через 3 с")
            h.postDelayed({ startNow() }, 3000)
            return
        }
        server = srv
        pendingServices.clear()
        pendingServices.addAll(buildServices())
        addNextService()
    }

    private fun teardown() {
        h.removeCallbacks(reconnectTask)
        closeClient()
        try { server?.close() } catch (e: Exception) { log("server.close: $e") }
        server = null
        nsChar = null
        dsChar = null
        rcChar = null
        euChar = null
        pendingServices.clear()
        clientUp = false
        serverUp = false
        resetLink("остановка")
    }

    private fun resetLink(why: String) {
        if (nsOn || dsOn || rcOn || euOn || ready || outq.isNotEmpty()) log("связь сброшена ($why)")
        nsOn = false
        dsOn = false
        rcOn = false
        euOn = false
        ready = false
        amsReg.clear()
        amsSent.clear()
        eaEntity = -1
        eaAttr = -1
        h.removeCallbacks(musicPush)
        peer = null
        mtu = 23
        outq.clear()
        sending = false
        h.removeCallbacks(sendTimeout)
        notifyState()
    }

    // ---------- GATT-сервер: изображаем iPhone ----------
    private fun cccd() = BluetoothGattDescriptor(U_CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE)

    private fun buildServices(): List<BluetoothGattService> {
        val ancs = BluetoothGattService(U_ANCS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val ns = BluetoothGattCharacteristic(U_NS, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        ns.addDescriptor(cccd())
        val cp = BluetoothGattCharacteristic(U_CP, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE)
        val ds = BluetoothGattCharacteristic(U_DS, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        ds.addDescriptor(cccd())
        // порядок как у iPhone: Notification Source, Control Point, Data Source; у каждого уведомляющего свой CCCD сразу следом
        ancs.addCharacteristic(ns)
        ancs.addCharacteristic(cp)
        ancs.addCharacteristic(ds)
        nsChar = ns
        dsChar = ds

        // Apple Media Service: Remote Command (кнопки), Entity Update (что играет), Entity Attribute (длинные значения)
        val ams = BluetoothGattService(U_AMS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rc = BluetoothGattCharacteristic(
            U_AMS_RC,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        rc.addDescriptor(cccd())
        val eu = BluetoothGattCharacteristic(
            U_AMS_EU,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        eu.addDescriptor(cccd())
        val ea = BluetoothGattCharacteristic(
            U_AMS_EA,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        ams.addCharacteristic(rc)
        ams.addCharacteristic(eu)
        ams.addCharacteristic(ea)
        rcChar = rc
        euChar = eu

        val cts = BluetoothGattService(U_CTS, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        cts.addCharacteristic(BluetoothGattCharacteristic(U_CTS_TIME, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
        cts.addCharacteristic(BluetoothGattCharacteristic(U_CTS_LOCAL, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
        return listOf(ancs, ams, cts)
    }

    private fun addNextService() {
        val s = pendingServices.firstOrNull()
        if (s == null) {
            log("GATT-сервер готов: ANCS, музыка и время")
            connectLink()
            return
        }
        val ok = try { server?.addService(s) == true } catch (e: Exception) { log("addService: $e"); false }
        if (!ok) {
            log("addService не принят: ${s.uuid}")
            pendingServices.removeFirstOrNull()
            h.post { addNextService() }
        }
    }

    private fun respond(d: BluetoothDevice, id: Int, status: Int, offset: Int, value: ByteArray?) {
        try { server?.sendResponse(d, id, status, offset, value) } catch (e: Exception) { log("sendResponse: $e") }
    }

    private fun chrName(u: UUID): String = when (u) {
        U_NS -> "уведомлений"
        U_DS -> "данных уведомлений"
        U_AMS_RC -> "кнопок плеера"
        U_AMS_EU -> "музыки"
        else -> u.toString()
    }

    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            h.post {
                log("сервис ${service.uuid.toString().substring(0, 8)} добавлен, status=$status")
                pendingServices.removeFirstOrNull()
                addNextService()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            h.post {
                if (!isPip(device)) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) authorized(device) // чужого сразу отключаем
                    return@post
                }
                log("сервер: соединение ${if (newState == BluetoothProfile.STATE_CONNECTED) "есть" else "закрыто"} (status=$status)")
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    serverUp = true
                    peer = device
                } else {
                    serverUp = false
                    resetLink("брелок отключился")
                }
                notifyState()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, newMtu: Int) {
            h.post {
                if (isPip(device)) {
                    mtu = newMtu
                    log("MTU $newMtu")
                    resendMusic()
                }
            }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            h.post {
                if (!authorized(device)) {
                    respond(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, offset, null)
                    return@post
                }
                val now = System.currentTimeMillis()
                val full: ByteArray? = when (characteristic.uuid) {
                    U_CTS_TIME -> Cts.currentTime(now, TimeZone.getDefault())
                    U_CTS_LOCAL -> Cts.localTimeInfo(now, TimeZone.getDefault())
                    U_AMS_EA -> amsAttribute()
                    else -> null
                }
                if (full == null) respond(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                else if (offset > full.size) respond(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                else {
                    respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, full.copyOfRange(offset, full.size))
                    if (characteristic.uuid == U_CTS_TIME) log("брелок прочитал время")
                }
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            h.post {
                if (!authorized(device)) {
                    respond(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, offset, null)
                    return@post
                }
                val on = when (descriptor.characteristic.uuid) {
                    U_NS -> nsOn
                    U_DS -> dsOn
                    U_AMS_RC -> rcOn
                    U_AMS_EU -> euOn
                    else -> false
                }
                val v = byteArrayOf(if (on) 1 else 0, 0)
                respond(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, v.copyOfRange(minOf(offset, 2), 2))
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            h.post {
                if (!authorized(device)) {
                    if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, offset, null)
                    return@post
                }
                if (preparedWrite) {
                    if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                    return@post
                }
                var status = BluetoothGatt.GATT_SUCCESS
                var chr: UUID? = null
                var on = false
                if (descriptor.uuid == U_CCCD) {
                    on = value != null && value.isNotEmpty() && (value[0].toInt() and 1) != 0
                    chr = descriptor.characteristic.uuid
                    peer = device
                } else {
                    status = BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                }
                if (responseNeeded) respond(device, requestId, status, offset, value)
                if (chr != null) {
                    // сначала подтверждаем запись, потом действуем: так делает и iPhone
                    when (chr) {
                        U_NS -> nsOn = on
                        U_DS -> dsOn = on
                        U_AMS_RC -> amsRcSubscribed(on)
                        U_AMS_EU -> amsEuSubscribed(on)
                        else -> {}
                    }
                    log("брелок " + (if (on) "подписался на " else "отписался от ") + chrName(chr))
                }
                checkReady()
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?
        ) {
            h.post {
                if (!authorized(device)) {
                    if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, offset, null)
                    return@post
                }
                if (preparedWrite) {
                    // длинные записи (по частям) эти сервисы не используют; честный отказ лучше молчаливой порчи данных
                    if (responseNeeded) respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null)
                    return@post
                }
                peer = device
                val v = value ?: ByteArray(0)
                val id = characteristic.uuid
                var status = BluetoothGatt.GATT_SUCCESS
                var ds: ByteArray? = null
                if (id == U_CP) {
                    val res = handleCp(v)
                    status = res.status
                    ds = res.ds
                } else if (id == U_AMS_RC) {
                    status = amsCommand(v)
                } else if (id == U_AMS_EU) {
                    status = amsRegister(v)
                } else if (id == U_AMS_EA) {
                    status = amsSelect(v)
                } else {
                    status = BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                }
                if (responseNeeded) respond(device, requestId, status, offset, value)
                if (ds != null) sendDs(ds) // сначала подтверждаем запись, потом шлём данные, как iPhone
                if (id == U_AMS_EU && status == BluetoothGatt.GATT_SUCCESS) amsPush()
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            // ответ нужен в любом случае, иначе брелок будет ждать его до таймаута
            h.post { respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            h.post {
                h.removeCallbacks(sendTimeout)
                sending = false
                pump()
            }
        }
    }

    private fun checkReady() {
        if (nsOn && dsOn && !ready) {
            ready = true
            log("брелок готов принимать уведомления")
            h.postDelayed({ flushBacklog() }, 800) // даём брелоку закончить обход сервисов
            notifyState()
        } else if (!(nsOn && dsOn) && ready) {
            ready = false
            notifyState()
        }
    }

    // ---------- наше подключение к брелоку ----------
    private val reconnectTask = Runnable { connectLink() }

    private fun scheduleReconnect() {
        h.removeCallbacks(reconnectTask)
        h.postDelayed(reconnectTask, backoff)
        backoff = minOf(backoff * 2, 30_000L)
    }

    private fun closeClient() {
        val c = client ?: return
        client = null
        try { c.disconnect() } catch (e: Exception) { /* уже закрыт */ }
        try { c.close() } catch (e: Exception) { /* уже закрыт */ }
    }

    private fun connectLink() {
        val ctx = app ?: return
        val addr = deviceAddress(ctx)
        if (addr == null) {
            log("брелок не выбран (шаг 3)")
            notifyState()
            return
        }
        val ad = adapter(ctx)
        if (ad == null || !ad.isEnabled || !BluetoothAdapter.checkBluetoothAddress(addr)) return
        val dev = ad.getRemoteDevice(addr)
        closeClient()
        log("подключаюсь к ${dev.name ?: addr}, сопряжение=${if (dev.bondState == BluetoothDevice.BOND_BONDED) "есть" else "нет"}")
        // autoConnect: система сама дождётся, когда брелок выйдет в эфир, в том числе после его сна
        client = dev.connectGatt(ctx, true, clientCb, BluetoothDevice.TRANSPORT_LE)
        notifyState()
    }

    private val clientCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            h.post {
                if (gatt !== client) {
                    try { gatt.close() } catch (e: Exception) { /* уже закрыт */ }
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("подключено к брелоку")
                    clientUp = true
                    backoff = 2000L
                    peer = gatt.device
                    try { server?.connect(gatt.device, false) } catch (e: Exception) { log("server.connect: $e") }
                    try { gatt.requestMtu(185) } catch (e: Exception) { log("requestMtu: $e") }
                } else {
                    log("связь с брелоком оборвалась (status=$status)")
                    clientUp = false
                    resetLink("клиент отключился")
                    closeClient()
                    scheduleReconnect()
                }
                notifyState()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, newMtu: Int, status: Int) {
            h.post {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    mtu = newMtu
                    resendMusic()
                }
            }
        }
    }

    // ---------- уведомления с телефона ----------
    fun onPosted(item: Item) { h.post { handlePosted(item) } }
    fun onRemoved(key: String) { h.post { handleRemoved(key) } }

    /** Не больше 8 уведомлений от одного приложения за 10 секунд: поток не должен разряжать брелок и забивать канал. */
    private fun floodOk(item: Item): Boolean {
        val now = SystemClock.elapsedRealtime()
        var w = flood[item.pkg]
        if (w == null) {
            w = longArrayOf(now, 0L)
            flood[item.pkg] = w
        } else if (now - w[0] > 10_000L) {
            w[0] = now
            w[1] = 0L
        }
        w[1] = w[1] + 1L
        if (w[1] > 8L) {
            if (w[1] == 9L) log("поток уведомлений от ${item.app}: лишние отбрасываю")
            return false
        }
        return true
    }

    private fun handlePosted(item: Item) {
        val ctx = app
        if (ctx != null && !isEnabled(ctx)) return // мост выключен: ничего не копим
        val old = uidByKey[item.key]
        if (old != null && sigByKey[item.key] == item.sig) return // то же самое содержимое: повторная публикация
        if (item.category != Ancs.CAT_INCOMING_CALL && !floodOk(item)) return
        if (old != null) {
            val prev = items.remove(old)
            backlog.removeAll { it.key == item.key }
            if (ready) enqueue(nsChar, Ancs.source(Ancs.EVENT_REMOVED, 0, prev?.category ?: item.category, 0, old))
        }
        uidByKey[item.key] = item.uid
        sigByKey[item.key] = item.sig
        if (ready) {
            emit(item, item.quiet)
        } else {
            backlog.addLast(item)
            while (backlog.size > 15) backlog.removeFirst()
            log("брелок не на связи, ${item.app}: отложено (${backlog.size})")
        }
    }

    private fun handleRemoved(key: String) {
        val uid = uidByKey.remove(key) ?: return
        sigByKey.remove(key)
        val old = items.remove(uid)
        backlog.removeAll { it.key == key }
        if (ready) enqueue(nsChar, Ancs.source(Ancs.EVENT_REMOVED, 0, old?.category ?: 0, 0, uid))
    }

    private fun emit(item: Item, quiet: Boolean) {
        items[item.uid] = item
        val flags = if (quiet) Ancs.FLAG_PREEXISTING else 0
        enqueue(nsChar, Ancs.source(Ancs.EVENT_ADDED, flags, item.category, 1, item.uid))
        sent++
        log("на брелок: ${item.app} (заголовок ${item.title.length}, текст ${item.text.length} симв.)")
        notifyState()
    }

    private fun flushBacklog() {
        if (!ready) return
        val now = System.currentTimeMillis()
        while (true) {
            val it = backlog.removeFirstOrNull() ?: break
            emit(it, it.quiet || now - it.time > 60_000) // давние: в список без баннера
        }
    }

    fun sendTest() {
        h.post {
            if (!ready) {
                log("тест: брелок пока не на связи")
                return@post
            }
            // тест идёт через тот же фильтр текста, что и настоящие уведомления; смайлы в нём нарочно, для проверки
            val a = app
            val mode = if (a != null) emojiMode(a) else Emoji.MODE_TEXT
            val text = Ancs.clean(
                "Если ты видишь это на брелоке, уведомления с Android работают. \uD83D\uDE02 \u2764\uFE0F \uD83D\uDC4D",
                true, mode
            )
            val t = Item(
                nextUid(), "pipbridge-test-" + System.currentTimeMillis(), "app.pipbridge", "Pip Bridge",
                "Проверка связи", text, Ancs.CAT_OTHER, false, System.currentTimeMillis(), 0
            )
            emit(t, false)
        }
    }

    // ---------- Control Point: что просит брелок ----------
    private fun attrValue(item: Item?, id: Int): String = when (id) {
        Ancs.ATTR_APP_ID -> item?.app ?: ""
        Ancs.ATTR_TITLE -> item?.title ?: ""
        Ancs.ATTR_MESSAGE -> item?.text ?: ""
        Ancs.ATTR_MESSAGE_SIZE -> (item?.text?.toByteArray(Charsets.UTF_8)?.size ?: 0).toString()
        Ancs.ATTR_DATE -> Ancs.dateString(item?.time ?: System.currentTimeMillis())
        Ancs.ATTR_POSITIVE_LABEL -> if (item?.category == Ancs.CAT_INCOMING_CALL) "Ответить" else ""
        Ancs.ATTR_NEGATIVE_LABEL -> if (item?.category == Ancs.CAT_INCOMING_CALL) "Отклонить" else ""
        else -> ""
    }

    private fun handleCp(v: ByteArray): CpResult {
        if (v.isEmpty()) return CpResult(Ancs.ERR_INVALID_COMMAND, null)
        return when (v[0].toInt() and 0xFF) {
            0 -> {
                val req = Ancs.parseNotificationRequest(v) ?: return CpResult(Ancs.ERR_INVALID_PARAMETER, null)
                val item = items[req.uid]
                if (item == null) log("брелок спросил про неизвестное уведомление")
                // ответ нужен всегда, даже пустой: брелок ждёт его и без ответа не покажет следующие
                CpResult(0, Ancs.notificationResponse(req) { id -> attrValue(item, id) })
            }
            1 -> {
                val req = Ancs.parseAppRequest(v) ?: return CpResult(Ancs.ERR_INVALID_PARAMETER, null)
                CpResult(0, Ancs.appResponse(req, req.appId))
            }
            2 -> {
                val act = Ancs.parseAction(v) ?: return CpResult(Ancs.ERR_INVALID_PARAMETER, null)
                CpResult(if (doAction(act)) 0 else Ancs.ERR_ACTION_FAILED, null)
            }
            else -> CpResult(Ancs.ERR_UNKNOWN_COMMAND, null)
        }
    }

    private fun doAction(a: Ancs.ActionRequest): Boolean {
        val item = items[a.uid] ?: return false
        val ctx = app ?: return false
        if (item.category == Ancs.CAT_INCOMING_CALL) {
            try {
                val tm = ctx.getSystemService(TelecomManager::class.java)
                if (a.positive) {
                    tm.acceptRingingCall()
                    log("звонок: принят с брелка")
                    return true
                }
                if (Build.VERSION.SDK_INT >= 28 && tm.endCall()) {
                    log("звонок: отклонён с брелка")
                    return true
                }
                log("звонок: отклонить не удалось")
            } catch (e: Exception) {
                log("звонок: $e")
            }
        }
        if (!a.positive) {
            val l = NotifListener.instance
            if (l != null) {
                try {
                    l.cancelNotification(item.key)
                    log("убрано с телефона: ${item.app}")
                    return true
                } catch (e: Exception) {
                    log("cancelNotification: $e")
                }
            }
        }
        return false
    }

    // ---------- музыка (AMS) ----------
    private val musicPush = Runnable { amsPush() }

    /** Плееры или громкость изменились: через 150 мс (чтобы склеить пачку событий) брелок получит то, что поменялось. */
    private fun onMusicChanged() {
        h.removeCallbacks(musicPush)
        h.postDelayed(musicPush, 150)
    }

    /** Брелок подписался на кнопки плеера: сразу сообщаем, какие команды работают (так делает iPhone). */
    private fun amsRcSubscribed(on: Boolean) {
        val was = rcOn
        rcOn = on
        if (on && !was) enqueue(rcChar, Ams.commandList(Ams.COMMANDS))
    }

    /** Брелок подписался на данные о музыке: когда он скажет, что ему нужно, пришлём всё это. */
    private fun amsEuSubscribed(on: Boolean) {
        val was = euOn
        euOn = on
        amsSent.clear()
        if (on && !was) amsPush()
    }

    /** Брелок говорит, за какими свойствами следить. Значения уйдут сразу после подтверждения записи. */
    private fun amsRegister(v: ByteArray): Int {
        val reg = Ams.parseRegistration(v)
        if (reg == null) {
            log("музыка: непонятная запись от брелока (${v.size} байт)")
            return Ams.ERR_INVALID_COMMAND
        }
        amsReg[reg.entity] = reg.attrs
        for (a in reg.attrs) amsSent.remove(reg.entity * 16 + a)
        log("музыка: брелок следит за сущностью ${reg.entity}, свойств ${reg.attrs.size}")
        return BluetoothGatt.GATT_SUCCESS
    }

    /** Кнопка плеера с брелока. */
    private fun amsCommand(v: ByteArray): Int {
        if (v.isEmpty()) return Ams.ERR_INVALID_COMMAND
        val id = v[0].toInt() and 0xFF
        val a = app ?: return Ams.ERR_INVALID_STATE
        val ok = Music.command(a, id)
        log("музыка: кнопка $id " + (if (ok) "выполнена" else "не выполнена"))
        h.removeCallbacks(musicPush)
        h.postDelayed(musicPush, 250) // результат (пауза, громкость) уйдёт брелоку
        return if (ok) BluetoothGatt.GATT_SUCCESS else Ams.ERR_INVALID_COMMAND
    }

    /** Брелок указал, какое значение хочет прочитать целиком (если оно не влезло в уведомление). */
    private fun amsSelect(v: ByteArray): Int {
        val r = Ams.parseAttrRef(v) ?: return Ams.ERR_ABSENT
        eaEntity = r.entity
        eaAttr = r.attr
        return BluetoothGatt.GATT_SUCCESS
    }

    private fun amsAttribute(): ByteArray {
        if (eaEntity < 0 || eaAttr < 0) return ByteArray(0)
        return amsText(eaEntity, eaAttr, Music.snap(), false).toByteArray(Charsets.UTF_8)
    }

    /** MTU вырос: значения, которые раньше пришлось обрезать, отправляем заново. */
    private fun resendMusic() {
        if (!euOn) return
        amsSent.clear()
        onMusicChanged()
    }

    /** Отправляет брелоку те значения, за которыми он следит и которые изменились с прошлого раза. */
    private fun amsPush() {
        if (!euOn || amsReg.isEmpty() || peer == null) return
        val s = Music.snap()
        for ((entity, attrs) in amsReg) {
            for (a in attrs) {
                val v = amsText(entity, a, s, true)
                val key = entity * 16 + a
                if (amsSent[key] == v) continue
                amsSent[key] = v
                enqueue(euChar, Ams.entityUpdate(entity, a, v, mtu))
            }
        }
    }

    private fun amsText(entity: Int, attr: Int, s: Music.Snap, forSend: Boolean): String = when (entity) {
        Ams.ENT_PLAYER -> when (attr) {
            Ams.PL_NAME -> s.player
            Ams.PL_INFO -> infoText(s, forSend)
            Ams.PL_VOLUME -> Ams.fraction(volumeNow())
            else -> ""
        }
        Ams.ENT_QUEUE -> when (attr) {
            Ams.QU_INDEX -> s.queueIndex.toString()
            Ams.QU_COUNT -> s.queueCount.toString()
            else -> "0"
        }
        Ams.ENT_TRACK -> when (attr) {
            Ams.TR_ARTIST -> s.artist
            Ams.TR_ALBUM -> s.album
            Ams.TR_TITLE -> s.title
            Ams.TR_DURATION -> Ams.seconds(s.durationMs)
            else -> ""
        }
        else -> ""
    }

    private fun volumeNow(): Float {
        val a = app ?: return 0f
        return Music.volume(a)
    }

    /**
     * «Состояние,скорость,секунды». Секунды брелок досчитывает сам, поэтому шлём новое значение, только если
     * поменялось состояние или время разошлось больше чем на 2 секунды (иначе плеер, обновляющий позицию каждую секунду,
     * забивал бы канал).
     */
    private fun infoText(s: Music.Snap, forSend: Boolean): String {
        val now = SystemClock.elapsedRealtime()
        val playing = s.state == Ams.ST_PLAYING
        val since = if (s.positionAt > 0L) now - s.positionAt else 0L
        var el = Ams.elapsed(s.positionMs, since, s.rate, playing)
        if (s.durationMs > 0L) el = minOf(el, s.durationMs / 1000.0)
        val text = Ams.playbackInfo(s.state, s.rate, el)
        if (!forSend) return text
        val last = amsSent[PL_INFO_KEY]
        if (last != null && Ams.infoUnchanged(infoState, infoRate, infoElapsed, infoAt, s.state, s.rate, el, now)) return last
        infoState = s.state
        infoRate = s.rate
        infoElapsed = el
        infoAt = now
        return text
    }

    // ---------- отправка на брелок по одному уведомлению Bluetooth за раз ----------
    private fun sendDs(payload: ByteArray) {
        val size = maxOf(20, minOf(mtu - 3, 180))
        for (c in Ancs.chunks(payload, size)) enqueue(dsChar, c)
    }

    private fun enqueue(ch: BluetoothGattCharacteristic?, data: ByteArray) {
        if (ch == null) return
        outq.addLast(Out(ch, data))
        while (outq.size > 300) outq.removeFirst() // брелок не отвечает: самые старые уже не нужны
        pump()
    }

    private val sendTimeout = Runnable {
        log("уведомление Bluetooth не подтвердилось, иду дальше")
        sending = false
        pump()
    }

    private fun pump() {
        if (sending) return
        val dev = peer ?: return
        val srv = server ?: return
        val o = outq.removeFirstOrNull() ?: return
        val ok = try { notify(srv, dev, o) } catch (e: Exception) { log("notify: $e"); false }
        if (ok) {
            sending = true
            h.postDelayed(sendTimeout, 1500)
        } else {
            log("notify отклонён (${o.data.size} байт)")
            h.post { pump() }
        }
    }

    @Suppress("DEPRECATION")
    private fun notify(srv: BluetoothGattServer, dev: BluetoothDevice, o: Out): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            srv.notifyCharacteristicChanged(dev, o.ch, false, o.data) == BluetoothStatusCodes.SUCCESS
        } else {
            o.ch.value = o.data
            srv.notifyCharacteristicChanged(dev, o.ch, false)
        }

    // ---------- Bluetooth включили/выключили, сопряжение изменилось, громкость сменилась ----------
    private var rxRegistered = false

    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    h.post {
                        if (st == BluetoothAdapter.STATE_OFF) {
                            log("Bluetooth выключили")
                            teardown()
                            notifyState()
                        } else if (st == BluetoothAdapter.STATE_ON) {
                            log("Bluetooth включили")
                            startNow()
                        }
                    }
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d = bondDevice(i)
                    val st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    h.post {
                        if (d != null && isPip(d)) {
                            log("сопряжение с брелоком: ${if (st == BluetoothDevice.BOND_BONDED) "готово" else if (st == BluetoothDevice.BOND_BONDING) "идёт" else "нет"}")
                            notifyState()
                        }
                    }
                }
                VOLUME_ACTION -> {
                    if (i.getIntExtra(VOLUME_STREAM_EXTRA, -1) == AudioManager.STREAM_MUSIC) h.post { onMusicChanged() }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun bondDevice(i: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    private fun registerReceivers(ctx: Context) {
        if (rxRegistered) return
        val f = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(VOLUME_ACTION)
        }
        try {
            // Все три сообщения системные: приложение подделать их не может. Флаг нужен, потому что часть из них
            // шлёт процесс Bluetooth, а не система, и с флагом «только для своих» они бы не дошли.
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, f, Context.RECEIVER_EXPORTED) else ctx.registerReceiver(rx, f)
            rxRegistered = true
        } catch (e: Exception) {
            log("registerReceiver: $e")
        }
    }

    private fun unregisterReceivers() {
        if (!rxRegistered) return
        try { app?.unregisterReceiver(rx) } catch (e: Exception) { /* не был зарегистрирован */ }
        rxRegistered = false
    }
}
