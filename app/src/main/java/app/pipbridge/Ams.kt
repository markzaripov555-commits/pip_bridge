package app.pipbridge

import java.util.Locale

/**
 * Apple Media Service (AMS): так брелок узнаёт, что играет на телефоне, и управляет плеером.
 * Здесь только байтовые форматы, без Android-классов, поэтому код проверяется на обычном компьютере.
 *
 * Как это работает. Брелок подписывается на два уведомления Bluetooth: Remote Command (какие кнопки есть у плеера)
 * и Entity Update (что играет). Потом он записывает в Entity Update «хочу следить за такими-то свойствами»,
 * и телефон присылает значения по одному: [сущность, свойство, флаги, текст]. Команды брелок шлёт в Remote Command.
 */
object Ams {
    // команды (Remote Command)
    const val CMD_PLAY = 0
    const val CMD_PAUSE = 1
    const val CMD_TOGGLE = 2
    const val CMD_NEXT = 3
    const val CMD_PREV = 4
    const val CMD_VOL_UP = 5
    const val CMD_VOL_DOWN = 6
    const val CMD_SKIP_FWD = 9
    const val CMD_SKIP_BACK = 10

    /** Эти команды телефон умеет выполнять. Список уходит брелоку сразу после подписки, как у iPhone. */
    val COMMANDS = intArrayOf(
        CMD_PLAY, CMD_PAUSE, CMD_TOGGLE, CMD_NEXT, CMD_PREV, CMD_VOL_UP, CMD_VOL_DOWN, CMD_SKIP_FWD, CMD_SKIP_BACK
    )

    // сущности
    const val ENT_PLAYER = 0
    const val ENT_QUEUE = 1
    const val ENT_TRACK = 2

    // свойства плеера
    const val PL_NAME = 0
    const val PL_INFO = 1 // «состояние,скорость,секунды»
    const val PL_VOLUME = 2 // от 0.0 до 1.0

    // свойства очереди
    const val QU_INDEX = 0
    const val QU_COUNT = 1
    const val QU_SHUFFLE = 2
    const val QU_REPEAT = 3

    // свойства трека
    const val TR_ARTIST = 0
    const val TR_ALBUM = 1
    const val TR_TITLE = 2
    const val TR_DURATION = 3

    // состояние воспроизведения
    const val ST_PAUSED = 0
    const val ST_PLAYING = 1
    const val ST_REWINDING = 2
    const val ST_FORWARDING = 3

    /** Значение не влезло в одно уведомление и обрезано; целиком его можно прочитать из Entity Attribute. */
    const val FLAG_TRUNCATED = 1

    const val ERR_INVALID_STATE = 0xA0
    const val ERR_INVALID_COMMAND = 0xA1
    const val ERR_ABSENT = 0xA2

    /** Сколько свойств у сущности (номера идут от 0); 0 значит, что такой сущности нет. */
    fun attrCount(entity: Int): Int = when (entity) {
        ENT_PLAYER -> 3
        ENT_QUEUE -> 4
        ENT_TRACK -> 4
        else -> 0
    }

    class Registration(val entity: Int, val attrs: List<Int>)

    /** Запись брелока в Entity Update: [сущность, свойство, свойство, ...]. Лишнее и повторы отбрасываются. */
    fun parseRegistration(v: ByteArray): Registration? {
        if (v.isEmpty()) return null
        val e = v[0].toInt() and 0xFF
        val n = attrCount(e)
        if (n == 0) return null
        val attrs = ArrayList<Int>()
        for (i in 1 until v.size) {
            val a = v[i].toInt() and 0xFF
            if (a < n && a !in attrs) attrs.add(a)
        }
        return Registration(e, attrs)
    }

    class AttrRef(val entity: Int, val attr: Int)

    /** Запись в Entity Attribute: [сущность, свойство]. Потом брелок читает значение целиком. */
    fun parseAttrRef(v: ByteArray): AttrRef? {
        if (v.size < 2) return null
        val e = v[0].toInt() and 0xFF
        val a = v[1].toInt() and 0xFF
        if (a >= attrCount(e)) return null
        return AttrRef(e, a)
    }

    /**
     * Уведомление Entity Update: [сущность, свойство, флаги, текст UTF-8].
     * В уведомление Bluetooth помещается mtu-3 байта, три из них занимает заголовок. Если текст длиннее,
     * он обрезается по границе символа и ставится флаг «обрезано».
     */
    fun entityUpdate(entity: Int, attr: Int, value: String, mtu: Int): ByteArray {
        val room = maxOf(0, mtu - 3 - 3)
        val full = value.toByteArray(Charsets.UTF_8)
        val data = if (full.size <= room) full else Ancs.cutUtf8(value, room)
        val flags = if (data.size < full.size) FLAG_TRUNCATED else 0
        val out = ByteArray(3 + data.size)
        out[0] = entity.toByte()
        out[1] = attr.toByte()
        out[2] = flags.toByte()
        System.arraycopy(data, 0, out, 3, data.size)
        return out
    }

    /** Список команд для Remote Command: просто номера подряд. */
    fun commandList(cmds: IntArray): ByteArray = ByteArray(cmds.size) { cmds[it].toByte() }

    // Числа пишутся с точкой и без локали: в русской локали запятая сломала бы список «состояние,скорость,секунды».

    /** Состояние плеера: «состояние,скорость,секунды трека». */
    fun playbackInfo(state: Int, rate: Float, elapsedSec: Double): String =
        String.format(Locale.US, "%d,%.3f,%.3f", state, rate.toDouble(), maxOf(0.0, elapsedSec))

    fun seconds(ms: Long): String = String.format(Locale.US, "%.3f", maxOf(0L, ms) / 1000.0)

    fun fraction(v: Float): String =
        String.format(Locale.US, "%.3f", minOf(1f, maxOf(0f, v)).toDouble())

    /** Сколько секунд трека прошло сейчас: позицию померили positionMs, с тех пор прошло sinceMs. */
    fun elapsed(positionMs: Long, sinceMs: Long, rate: Float, playing: Boolean): Double {
        if (positionMs < 0) return 0.0
        val extra = if (playing && sinceMs > 0) sinceMs * rate.toDouble() else 0.0
        return maxOf(0.0, (positionMs + extra) / 1000.0)
    }

    /**
     * Брелок сам досчитывает время трека. Поэтому новое сообщение о состоянии нужно, только если изменилось
     * состояние или скорость, либо время разошлось с тем, что брелок досчитал сам, больше чем на 2 секунды.
     */
    fun infoUnchanged(
        lastState: Int, lastRate: Float, lastElapsed: Double, lastAtMs: Long,
        state: Int, rate: Float, elapsed: Double, nowMs: Long
    ): Boolean {
        if (state != lastState || rate != lastRate) return false
        val predicted = lastElapsed + (if (state == ST_PLAYING) (nowMs - lastAtMs) / 1000.0 * rate.toDouble() else 0.0)
        return Math.abs(elapsed - predicted) < 2.0
    }
}
