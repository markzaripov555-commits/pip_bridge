package app.pipbridge

import java.text.Normalizer

/**
 * Приводит текст к тому, что умеет рисовать экран брелока.
 *
 * Экран Пипа не рисует цветные эмодзи, поэтому смайлы превращаются в текст: 😂 → XD, ❤ → <3, 👍 → +1, 🔥 → (огонь).
 * Невидимые и управляющие символы вырезаются (в том числе символы смены направления текста, которыми
 * можно подделать надпись). Здесь нет Android-классов: код проверяется на обычном компьютере.
 */
object Emoji {
    /** Смайлы текстом: 😂 → XD, ❤ → <3, 🔥 → (огонь). */
    const val MODE_TEXT = 0

    /** Смайлы и значки убираются совсем (так было в версии 0.1). */
    const val MODE_STRIP = 1

    /** Ничего не менять, кроме управляющих символов: для опытов, что нарисует сам брелок. */
    const val MODE_RAW = 2

    /** Вместо смайла, которого нет в таблице. */
    const val UNKNOWN = "(эмодзи)"

    /** Длиннее этого не разбираем: защита от огромных строк. */
    private const val MAX_IN = 4000

    fun clean(s: CharSequence?, keepNewlines: Boolean, mode: Int): String {
        if (s == null) return ""
        var src = if (s.length > MAX_IN) s.subSequence(0, MAX_IN).toString() else s.toString()
        if (mode == MODE_TEXT) src = normalize(src)
        val c = Cleaner(mode, keepNewlines)
        var i = 0
        while (i < src.length) {
            val cp = src.codePointAt(i)
            i += Character.charCount(cp)

            // строки и пробелы
            if (cp == 0x0A || cp == 0x2028 || cp == 0x2029 || cp == 0x85) {
                c.newline()
                continue
            }
            if (cp == 0x09 || cp == 0x0B || cp == 0x0C || cp == 0x20 || cp == 0xA0 || cp == 0x1680 ||
                cp in 0x2000..0x200A || cp == 0x202F || cp == 0x205F || cp == 0x2800 || cp == 0x3000
            ) {
                c.space()
                continue
            }
            // прочие управляющие символы
            if (cp < 0x20 || cp in 0x7F..0x9F) continue

            if (mode == MODE_RAW) {
                if (!isDangerous(cp)) c.put(cp)
                continue
            }

            // склейка эмодзи: в ней нужен только первый значок
            if (cp == 0x200D) {
                if (mode == MODE_TEXT && c.lastEmoji) c.zwj = true
                continue
            }
            if (isHidden(cp)) continue

            // флаги: пара региональных букв превращается в две обычные (🇷🇺 → RU)
            if (cp in 0x1F1E6..0x1F1FF) {
                if (mode == MODE_TEXT) {
                    var code = ('A' + (cp - 0x1F1E6)).toString()
                    if (i < src.length) {
                        val n = src.codePointAt(i)
                        if (n in 0x1F1E6..0x1F1FF) {
                            i += Character.charCount(n)
                            code += ('A' + (n - 0x1F1E6))
                        }
                    }
                    c.emojiRun(code)
                }
                continue
            }

            // служебные части суррогатных пар, частная область, дополнительные плоскости
            if (cp >= 0x10000 || cp in 0xD800..0xF8FF || cp == 0xFFFD) {
                if (mode == MODE_TEXT) c.symbol(cp)
                continue
            }
            // стрелки, математика, значки, картинки
            if (cp in 0x2190..0x2BFF || cp == 0x3030 || cp == 0x303D) {
                if (mode == MODE_TEXT) c.symbol(cp)
                continue
            }

            if (mode == MODE_TEXT) {
                val m = punct(cp)
                if (m != 0) c.put(m)
            } else {
                c.put(cp)
            }
        }
        return c.finish()
    }

    /** Типографские знаки, которых может не быть в шрифте брелока, заменяются похожими обычными. */
    private fun punct(cp: Int): Int = when (cp) {
        0xAB, 0xBB, 0x201C, 0x201D, 0x201E, 0x201F -> '"'.code
        0x2018, 0x2019, 0x201A, 0x201B, 0x2032 -> '\''.code
        in 0x2010..0x2015 -> '-'.code
        0x2044 -> '/'.code
        else -> cp
    }

    /** Невидимые знаки, которые ничего не рисуют, но портят текст или подделывают его вид. */
    private fun isHidden(cp: Int): Boolean =
        cp == 0x00AD || cp == 0x034F || cp == 0x061C || cp == 0x115F || cp == 0x1160 ||
            cp == 0x17B4 || cp == 0x17B5 || cp == 0x180E ||
            cp in 0x200B..0x200F || cp in 0x202A..0x202E || cp in 0x2060..0x206F ||
            cp in 0x20D0..0x20FF || cp == 0x3164 || cp in 0xFE00..0xFE0F || cp == 0xFEFF ||
            cp == 0xFFA0 || cp in 0xFFF0..0xFFFF

    /** Для режима «как есть» всё равно убираем то, чем подделывают текст. */
    private fun isDangerous(cp: Int): Boolean =
        cp in 0x202A..0x202E || cp in 0x2066..0x2069 || cp == 0x061C || cp == 0xFEFF || cp in 0xFFF0..0xFFFF ||
            cp in 0xD800..0xDFFF

    private fun normalize(s: String): String =
        try {
            Normalizer.normalize(s, Normalizer.Form.NFKC)
        } catch (e: Exception) {
            s
        }

    // ---------- таблица ----------
    private val table: HashMap<Int, String> by lazy { loadTable() }

    private fun loadTable(): HashMap<Int, String> {
        val m = HashMap<Int, String>(1024)
        for (raw in TABLE.lines()) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty() || line[0] == '#') continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val value = line.substring(eq + 1)
            for (part in line.substring(0, eq).split(',')) {
                try {
                    val dash = part.indexOf('-')
                    if (dash > 0) {
                        val a = part.substring(0, dash).trim().toInt(16)
                        val b = part.substring(dash + 1).trim().toInt(16)
                        var x = a
                        while (x <= b) {
                            m[x] = value
                            x++
                        }
                    } else {
                        m[part.trim().toInt(16)] = value
                    }
                } catch (e: NumberFormatException) {
                    // строка с опечаткой пропускается, остальные работают
                }
            }
        }
        return m
    }

    /** Собирает результат: следит за пробелами вокруг смайлов и сворачивает повторы (🔥🔥🔥 → (огонь) x3). */
    private class Cleaner(val mode: Int, val keepNewlines: Boolean) {
        private val sb = StringBuilder()
        private var runText: String? = null
        private var runCount = 0
        private var afterRun = false
        var zwj = false
        var lastEmoji = false

        fun flushRun() {
            val t = runText ?: return
            val n = runCount
            runText = null
            runCount = 0
            if (sb.isNotEmpty()) {
                val l = sb[sb.length - 1]
                if (l != ' ' && l != '\n' && l != '(' && l != '[') sb.append(' ')
            }
            sb.append(t)
            if (n >= 3) {
                sb.append(" x").append(n)
            } else if (n == 2) {
                sb.append(' ').append(t)
            }
            afterRun = true
        }

        fun emojiRun(t: String) {
            if (t == runText) {
                runCount++
            } else {
                flushRun()
                runText = t
                runCount = 1
            }
            lastEmoji = true
        }

        /** Значок из таблицы или неизвестный значок. */
        fun symbol(cp: Int) {
            if (zwj) {
                zwj = false
                if (isEmojiish(cp)) return // продолжение склейки: 👨‍👩‍👧 — берём только первого
            }
            val t = Emoji.table[cp]
            if (t != null) {
                if (t.isNotEmpty()) emojiRun(t)
                return
            }
            if (cp in 0x1F300..0x1FAFF) emojiRun(Emoji.UNKNOWN)
            // остальные значки (стрелки, фигуры, ...) молча убираются
        }

        private fun isEmojiish(cp: Int): Boolean =
            Emoji.table[cp] != null || cp in 0x1F300..0x1FAFF || cp in 0x2190..0x2BFF

        fun space() {
            flushRun()
            afterRun = false
            lastEmoji = false
            zwj = false
            if (sb.isNotEmpty()) {
                val l = sb[sb.length - 1]
                if (l != ' ' && l != '\n') sb.append(' ')
            }
        }

        fun newline() {
            flushRun()
            afterRun = false
            lastEmoji = false
            zwj = false
            if (!keepNewlines) {
                space()
                return
            }
            while (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.setLength(sb.length - 1)
            if (sb.isEmpty()) return
            if (sb.length >= 2 && sb[sb.length - 1] == '\n' && sb[sb.length - 2] == '\n') return
            sb.append('\n')
        }

        fun put(cp: Int) {
            flushRun()
            if (afterRun) {
                if (Character.isLetterOrDigit(cp) || cp == '('.code || cp == '['.code || cp == '"'.code) sb.append(' ')
                afterRun = false
            }
            sb.appendCodePoint(cp)
            lastEmoji = false
            zwj = false
        }

        fun finish(): String {
            flushRun()
            return sb.toString().trim()
        }
    }

    // Формат строки: коды через запятую (можно диапазоном AAAA-BBBB) = чем заменить. Пустое значение — «молча убрать».
    // Без знака доллара и без тройных кавычек: это строка Kotlin. Брелок рисует обычные буквы, поэтому только ASCII и русские слова.
    // BEGIN TABLE
    private const val TABLE = """
# --- приставки: цвет кожи и волос, их просто убираем ---
1F3FB-1F3FF=
1F9B0-1F9B3=
# --- лица ---
1F600,1F603,1F604,1F601=:D
1F606,1F602,1F923,1F639=XD
1F605=^_^'
1F642,263A,1F60C,1F920=:)
1F643,1FAE0=(:
1F609,1F60F=;)
1F60A=^_^
1F607=O:)
1F929=*_*
1F618,1F617,1F61A,1F619,1F63D,1F48B,1F444=:*
1F972=:')
1F60B,1F61B,1F924,1F445=:P
1F61C=;P
1F92A,1F61D=XP
1F911=(деньги)
1F917=(обнимаю)
1F92D,1F92B,1F910,1F648,1F649,1F64A=:X
1F914=(хм)
1F928=o_O
1F610,1F636=:|
1F611,1F644,1F62A,1F971=-_-
1F612,1F615,1F925=:/
1F62C,1F922,1F92E,1F927=:S
1F614,1F61F,1F641,2639,1F626,1F627,1F61E,1F613,1F97A,1F912,1F915=:(
1F634,1F4A4=zzz
1F637=(маска)
1F975=(жарко)
1F976=(холодно)
1F974=@_@
1F635,1F480,2620=X_X
1F92F,1F62E,1F62F,1F632,1F640=:O
1F973,1F64C,1F450,1F389,1F38A=\o/
1F978,1F60E,1F913=8)
1F9D0=:?
1F633,1F440=o_o
1F979,1F625,1F622,1F63F=:'(
1F62D=T_T
1F628,1F630,1F631,1F629=D:
1F616,1F623,1F62B=>_<
1F624,1F621,1F620,1F92C,1F47F,1F63E=>:(
1F608=>:)
1F4A9=(кака)
1F921=:o)
1F47B=(бу!)
1F47D=(пришелец)
1F916=(робот)
1F63A,1F638,1F63C=:3
# --- сердца ---
1F970,1F60D,1F63B,2764,1F9E1,1F49B,1F49A,1F499,1F49C,1F5A4,1F90D,1F90E,1FA77,1FA75,1FA76=<3
1F495,1F496,1F497,1F498,1F49D,1F49E,1F493,1F49F,2763,2665,2661=<3
1F494=</3
# --- руки и тело ---
1F44D=+1
1F44E=-1
1F44C,1F646,1F197=(OK)
1F44F=(браво)
1F64F=(спасибо)
1F44B,1F91A,270B,1F590,1F64B=o/
1F596=(привет)
270C=(v)
1F91E=(удачи)
1F91F,1F918=(рок)
1F919=(звони)
1F448=<-
1F449=->
1F446,261D=^
1F447=v
1F44A,270A,1F91B,1F91C=(кулак)
1F4AA=(сила)
1F91D=(по рукам)
270D=(пишу)
1F485=(маникюр)
1F441=(глаз)
1F442=(ухо)
1F9E0=(мозг)
1F937=(хз)
1F926=(фейспалм)
1F647=(поклон)
1F645=(нет)
1F476=(малыш)
# --- знаки и символы ---
1F48C=(письмо)
1F4AF=100
1F4A5=(бум)
1F4A2=(!)
1F4AB,2728,2B50,1F31F,1F320,2606,2605=*
1F4A6=(капли)
1F4A8=(ветер)
1F4AC=(чат)
1F4AD=(мысль)
2705,2714,2611,2713=[v]
274C,274E=[x]
2716,2717,2718=x
2B55=(o)
2757,2755=!
2753,2754=?
26A0=(!)
1F6AB=(нельзя)
26D4,1F6D1=(стоп)
2795=+
2796=-
2797=/
27A1,2192,2794,279C,279D,279E,27A4,27A2,27F6,21D2,21AA=->
2B05,2190,21D0,27F5,21A9=<-
2B06,2191=^
2B07,2193=v
2194,2B0C,21D4=<->
2195=^v
2197,2198=->
2196,2199=<-
1F504,1F503=(обновить)
1F519=(назад)
1F51C=(скоро)
1F195=(NEW)
1F193=(FREE)
1F51E=(18+)
1F198=(SOS)
1F170=A
1F171=B
1F17E=O
1F17F=P
1F534,1F7E0,1F7E1,1F7E2,1F535,1F7E3,1F7E4,26AB,25CF=*
26AA,25CB,25E6=o
25B6=>
25C0=<
23E9=>>
23EA=<<
23ED=>|
23EE=|<
23F8=||
1F53C=^
1F53D=v
2248=~
2260=!=
2264=<=
2265=>=
221E=inf
2212=-
221A=sqrt
1F3B5,1F3B6,266A,266B,266C=~
# --- время и погода ---
231A=(часы)
231B,23F3=(время)
23F0=(будильник)
1F550-1F567=(часы)
2600,1F31E=(солнце)
1F31D,1F319,1F31B,1F31C=(луна)
2601=(облако)
26C5=(облачно)
2614,1F327=(дождь)
2602,1F302=(зонт)
26A1=(молния)
2744=(снег)
2603,26C4=(снеговик)
1F308=(радуга)
1F30A=(волна)
1F4A7=(капля)
1F525=(огонь)
1F30D,1F30E,1F30F=(земля)
# --- растения ---
1F339=(роза)
1F337,1F33A,1F338,1F33C,1F33B=(цветок)
1F490=(букет)
1F340=(клевер)
1F33F,1F343,1F341,1F342=(листья)
1F332,1F384=(елка)
1F334=(пальма)
1F335=(кактус)
1F344=(гриб)
# --- животные ---
1F436,1F415=(собака)
1F431,1F408=(кот)
1F42D,1F401=(мышь)
1F439=(хомяк)
1F430,1F407=(кролик)
1F98A=(лиса)
1F43B=(медведь)
1F43C=(панда)
1F428=(коала)
1F42F=(тигр)
1F981=(лев)
1F42E=(корова)
1F437=(свинья)
1F438=(лягушка)
1F435=(обезьяна)
1F414=(курица)
1F427=(пингвин)
1F426=(птица)
1F984=(единорог)
1F41D=(пчела)
1F98B=(бабочка)
1F422=(черепаха)
1F40D=(змея)
1F41F=(рыба)
1F433,1F40B=(кит)
1F42C=(дельфин)
1F419=(осьминог)
1F43E=(лапки)
# --- еда и напитки ---
1F34E,1F34F=(яблоко)
1F34C=(банан)
1F353=(клубника)
1F349=(арбуз)
1F347=(виноград)
1F352=(вишня)
1F351=(персик)
1F34B=(лимон)
1F34A=(апельсин)
1F951=(авокадо)
1F345=(помидор)
1F955=(морковь)
1F35E=(хлеб)
1F9C0=(сыр)
1F354=(бургер)
1F35F=(фри)
1F355=(пицца)
1F32D=(хот-дог)
1F32E=(тако)
1F35D=(паста)
1F35C=(лапша)
1F363=(суши)
1F366,1F368=(мороженое)
1F369=(пончик)
1F36A=(печенье)
1F382,1F370=(торт)
1F9C1=(кекс)
1F36B=(шоколад)
1F36C,1F36D=(конфета)
1F37F=(попкорн)
2615=(кофе)
1F375=(чай)
1F37A,1F37B=(пиво)
1F377=(вино)
1F942=(бокалы)
1F378,1F379=(коктейль)
1F37E=(шампанское)
1F374=(еда)
# --- предметы, занятия, транспорт ---
1F388=(шарик)
1F381=(подарок)
1F380=(бант)
1F3C6=(кубок)
1F947,1F948,1F949,1F3C5=(медаль)
26BD=(футбол)
1F3C0=(баскетбол)
1F3BE=(теннис)
1F3AF=(цель)
1F3AE=(игра)
1F3B2=(кубик)
1F3A4=(микрофон)
1F3A7=(наушники)
1F3B8=(гитара)
1F3B9=(пианино)
1F3AC=(кино)
1F4F7,1F4F8=(фото)
1F4F1=(телефон)
260E,1F4DE=(телефон)
1F4BB=(ноутбук)
1F50B=(батарея)
1F4A1=(идея)
1F4DA,1F4D6=(книга)
1F4DD=(заметка)
270F,2712=(ручка)
1F4CE=(скрепка)
1F4C5,1F4C6=(календарь)
1F4CD,1F4CC=(метка)
1F511=(ключ)
1F512=(замок)
1F513=(открыто)
1F514=(звонок)
1F515=(тихо)
1F4B0,1F4B5,1F4B8,1F4B2=(деньги)
1F4B3=(карта)
1F48E=(алмаз)
1F6D2,1F6CD=(покупки)
1F393=(шапка)
1F451=(корона)
1F48D=(кольцо)
1F48A=(таблетка)
1F489=(укол)
1F697,1F695,1F699=(машина)
1F68C=(автобус)
1F691=(скорая)
1F693=(полиция)
1F6B2=(велосипед)
2708=(самолет)
1F680=(ракета)
26F5=(лодка)
1F6A2=(корабль)
1F682,1F686=(поезд)
1F3E0,1F3E1=(дом)
1F3E2=(здание)
1F3E5=(больница)
26EA=(церковь)
2702=(ножницы)
2709=(письмо)
267B=(переработка)
2693=(якорь)
262E=(мир)
271D=(крест)
1F6A9=(флажок)
1F3C1=(финиш)
1F3F3,1F3F4=(флаг)
1F310=(web)
1F517=(ссылка)
1F4E3,1F4E2=(!)
1F50A,1F509,1F508=(звук)
1F507=(без звука)
1F4F0=(газета)
1F4E7,1F4E9,1F4E8=(письмо)
1F4E6=(посылка)
1F4C8=(рост)
1F4C9=(падение)
1F4CA=(график)
1F5D1=(корзина)
1F4C1,1F4C2=(папка)
1F4C4,1F4C3=(документ)
2699=(настройки)
1F527=(инструмент)
1F528=(молоток)
1F6E0=(инструменты)
"""
    // END TABLE
}
