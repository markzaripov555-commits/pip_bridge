package app.pipbridge

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Байтовые форматы Apple Notification Center Service (ANCS).
 * Здесь нет ни одного Android-класса, поэтому код можно проверять на обычном компьютере.
 */
object Ancs {
    const val EVENT_ADDED = 0
    const val EVENT_REMOVED = 2

    /** Брелок кладёт такое уведомление в список без баннера. */
    const val FLAG_PREEXISTING = 0x04

    const val CAT_OTHER = 0
    const val CAT_INCOMING_CALL = 1
    const val CAT_MISSED_CALL = 2
    const val CAT_SOCIAL = 4
    const val CAT_SCHEDULE = 5
    const val CAT_EMAIL = 6

    const val ATTR_APP_ID = 0
    const val ATTR_TITLE = 1
    const val ATTR_SUBTITLE = 2
    const val ATTR_MESSAGE = 3
    const val ATTR_MESSAGE_SIZE = 4
    const val ATTR_DATE = 5
    const val ATTR_POSITIVE_LABEL = 6
    const val ATTR_NEGATIVE_LABEL = 7

    const val ERR_UNKNOWN_COMMAND = 0xA0
    const val ERR_INVALID_COMMAND = 0xA1
    const val ERR_INVALID_PARAMETER = 0xA2
    const val ERR_ACTION_FAILED = 0xA3

    class AttrRequest(val id: Int, val maxLen: Int)
    class NotificationRequest(val uid: Int, val attrs: List<AttrRequest>)
    class AppRequest(val appId: String, val attrIds: List<Int>)
    class ActionRequest(val uid: Int, val positive: Boolean)

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u32(b: ByteArray, i: Int) =
        u8(b, i) or (u8(b, i + 1) shl 8) or (u8(b, i + 2) shl 16) or (u8(b, i + 3) shl 24)

    private fun put16(o: ByteArrayOutputStream, v: Int) {
        o.write(v and 0xFF); o.write((v ushr 8) and 0xFF)
    }

    private fun put32(o: ByteArrayOutputStream, v: Int) {
        o.write(v and 0xFF); o.write((v ushr 8) and 0xFF); o.write((v ushr 16) and 0xFF); o.write((v ushr 24) and 0xFF)
    }

    /** Notification Source: событие, флаги, категория, счётчик, uid (8 байт). */
    fun source(event: Int, flags: Int, category: Int, count: Int, uid: Int): ByteArray = byteArrayOf(
        event.toByte(), flags.toByte(), category.toByte(), count.toByte(),
        uid.toByte(), (uid ushr 8).toByte(), (uid ushr 16).toByte(), (uid ushr 24).toByte()
    )

    /** Control Point, команда 0: Get Notification Attributes. */
    fun parseNotificationRequest(cp: ByteArray): NotificationRequest? {
        if (cp.size < 5 || u8(cp, 0) != 0) return null
        val uid = u32(cp, 1)
        val list = ArrayList<AttrRequest>()
        var i = 5
        while (i < cp.size) {
            when (val id = u8(cp, i)) {
                ATTR_TITLE, ATTR_SUBTITLE, ATTR_MESSAGE -> {
                    if (i + 2 >= cp.size) return null
                    list.add(AttrRequest(id, u8(cp, i + 1) or (u8(cp, i + 2) shl 8)))
                    i += 3
                }
                ATTR_APP_ID, ATTR_MESSAGE_SIZE, ATTR_DATE, ATTR_POSITIVE_LABEL, ATTR_NEGATIVE_LABEL -> {
                    list.add(AttrRequest(id, 0))
                    i += 1
                }
                else -> return null
            }
        }
        return NotificationRequest(uid, list)
    }

    /** Data Source: ответ на команду 0. Атрибуты идут в том порядке, в каком их попросили, пустые тоже. */
    fun notificationResponse(req: NotificationRequest, value: (Int) -> String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0)
        put32(out, req.uid)
        for (a in req.attrs) {
            val s = value(a.id)
            val data = when (a.id) {
                ATTR_TITLE, ATTR_SUBTITLE, ATTR_MESSAGE -> cutUtf8(s, a.maxLen)
                else -> s.toByteArray(Charsets.UTF_8)
            }
            out.write(a.id)
            put16(out, data.size)
            out.write(data)
        }
        return out.toByteArray()
    }

    /** Control Point, команда 1: Get App Attributes. */
    fun parseAppRequest(cp: ByteArray): AppRequest? {
        if (cp.size < 2 || u8(cp, 0) != 1) return null
        var end = 1
        while (end < cp.size && cp[end].toInt() != 0) end++
        if (end >= cp.size) return null
        val id = String(cp, 1, end - 1, Charsets.UTF_8)
        val attrs = ArrayList<Int>()
        for (k in end + 1 until cp.size) attrs.add(u8(cp, k))
        return AppRequest(id, attrs)
    }

    fun appResponse(req: AppRequest, displayName: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(1)
        out.write(req.appId.toByteArray(Charsets.UTF_8))
        out.write(0)
        for (id in req.attrIds) {
            val data = if (id == 0) displayName.toByteArray(Charsets.UTF_8) else ByteArray(0)
            out.write(id)
            put16(out, data.size)
            out.write(data)
        }
        return out.toByteArray()
    }

    /** Control Point, команда 2: Perform Notification Action (0 — положительное, 1 — отрицательное). */
    fun parseAction(cp: ByteArray): ActionRequest? {
        if (cp.size < 6 || u8(cp, 0) != 2) return null
        return ActionRequest(u32(cp, 1), u8(cp, 5) == 0)
    }

    /** Ответ режется на куски по размеру MTU: за раз в одно уведомление Bluetooth помещается мало. */
    fun chunks(data: ByteArray, size: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var at = 0
        while (at < data.size) {
            val n = minOf(size, data.size - at)
            out.add(data.copyOfRange(at, at + n))
            at += n
        }
        return out
    }

    /** Обрезка по байтам без разрезания символа посередине. */
    fun cutUtf8(s: String, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val b = s.toByteArray(Charsets.UTF_8)
        if (b.size <= maxBytes) return b
        var n = maxBytes
        while (n > 0 && (b[n].toInt() and 0xC0) == 0x80) n--
        return b.copyOfRange(0, n)
    }

    /**
     * Приводит текст к тому, что нарисует экран брелока. Смайлы по умолчанию становятся текстом (😂 → XD, ❤ → <3),
     * невидимые и управляющие символы убираются. Подробности и таблица смайлов лежат в Emoji.kt.
     */
    fun clean(s: CharSequence?, keepNewlines: Boolean, emojiMode: Int = Emoji.MODE_TEXT): String =
        Emoji.clean(s, keepNewlines, emojiMode)

    /** Формат даты ANCS: yyyyMMdd'T'HHmmSS, местное время. Брелок берёт из него часы и минуты. */
    fun dateString(ms: Long): String = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US).format(Date(ms))
}

/** Current Time Service: по нему брелок ставит часы. */
object Cts {
    /** Current Time (0x2A2B): 10 байт, местное время. */
    fun currentTime(ms: Long, tz: TimeZone): ByteArray {
        val c = Calendar.getInstance(tz)
        c.timeInMillis = ms
        val y = c.get(Calendar.YEAR)
        val dow = ((c.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1 // у Bluetooth понедельник = 1, воскресенье = 7
        return byteArrayOf(
            y.toByte(), (y shr 8).toByte(),
            (c.get(Calendar.MONTH) + 1).toByte(), c.get(Calendar.DAY_OF_MONTH).toByte(),
            c.get(Calendar.HOUR_OF_DAY).toByte(), c.get(Calendar.MINUTE).toByte(), c.get(Calendar.SECOND).toByte(),
            dow.toByte(), 0, 0
        )
    }

    /** Local Time Information (0x2A0F): пояс и летнее время в единицах по 15 минут. */
    fun localTimeInfo(ms: Long, tz: TimeZone): ByteArray {
        val raw = tz.rawOffset / 900_000
        val dst = if (tz.inDaylightTime(Date(ms))) tz.dstSavings / 900_000 else 0
        return byteArrayOf(raw.toByte(), dst.toByte())
    }
}
