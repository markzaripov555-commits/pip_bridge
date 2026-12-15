package app.pipbridge

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent

/**
 * Что играет на телефоне. Читает медиасессии системы (для этого хватает доступа к уведомлениям из шага 4),
 * следит за главным плеером и выполняет команды брелока: пауза, следующий трек, громкость.
 * Все вызовы идут из одного потока: его handler приносит PipBridge.
 */
object Music {
    /** Снимок «что играет сейчас». Строки уже очищены от смайлов и невидимых символов. */
    class Snap(
        val has: Boolean,
        val player: String,
        val artist: String,
        val album: String,
        val title: String,
        val durationMs: Long,
        val state: Int, // Ams.ST_*
        val rate: Float,
        val positionMs: Long,
        val positionAt: Long, // SystemClock.elapsedRealtime(), когда позицию померили
        val queueIndex: Int,
        val queueCount: Int
    )

    private val EMPTY = Snap(false, "", "", "", "", 0L, Ams.ST_PAUSED, 0f, 0L, 0L, 0, 0)

    private class Reg(val c: MediaController, val cb: MediaController.Callback)

    private var ctx: Context? = null
    private var h: Handler? = null
    private var msm: MediaSessionManager? = null
    private var cn: ComponentName? = null
    private var onChange: (() -> Unit)? = null
    private var started = false
    private val regs = ArrayList<Reg>()
    private var main: MediaController? = null

    /** Строка для экрана приложения: что видит мост. Названия треков в журнал не попадают. */
    @Volatile
    var status: String = "выключена"
        private set

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> rebuild(list) }

    fun start(context: Context, handler: Handler, changed: () -> Unit) {
        val app = context.applicationContext
        ctx = app
        h = handler
        onChange = changed
        if (started) {
            refresh()
            return
        }
        val m = app.getSystemService(MediaSessionManager::class.java)
        if (m == null) {
            status = "система не даёт доступ к плеерам"
            return
        }
        val comp = ComponentName(app, NotifListener::class.java)
        try {
            m.addOnActiveSessionsChangedListener(sessionsListener, comp, handler)
        } catch (e: SecurityException) {
            status = "нет доступа к уведомлениям (шаг 4)"
            return
        } catch (e: Exception) {
            status = "ошибка: " + e.javaClass.simpleName
            PipBridge.log("музыка: $e")
            return
        }
        msm = m
        cn = comp
        started = true
        PipBridge.log("музыка: слежу за плеерами")
        refresh()
    }

    fun stop() {
        dropCallbacks()
        main = null
        try {
            msm?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (e: Exception) {
            // не был подключён
        }
        started = false
        status = "выключена"
    }

    /** Заново спрашивает систему, какие плееры есть. */
    fun refresh() {
        val m = msm ?: return
        val comp = cn ?: return
        try {
            rebuild(m.getActiveSessions(comp))
        } catch (e: SecurityException) {
            status = "нет доступа к уведомлениям (шаг 4)"
        } catch (e: Exception) {
            PipBridge.log("музыка: $e")
        }
    }

    private fun dropCallbacks() {
        for (r in regs) {
            try {
                r.c.unregisterCallback(r.cb)
            } catch (e: Exception) {
                // уже снят
            }
        }
        regs.clear()
    }

    private fun rebuild(list: List<MediaController>?) {
        val handler = h ?: return
        dropCallbacks()
        if (list != null) {
            for (c in list) {
                if (c.packageName == ctx?.packageName) continue
                val cb = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        changed()
                    }

                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        changed()
                    }

                    override fun onAudioInfoChanged(info: MediaController.PlaybackInfo?) {
                        changed()
                    }

                    override fun onSessionDestroyed() {
                        handler.post { refresh() }
                    }
                }
                try {
                    c.registerCallback(cb, handler)
                    regs.add(Reg(c, cb))
                } catch (e: Exception) {
                    PipBridge.log("музыка: не удалось следить за плеером: $e")
                }
            }
        }
        changed()
    }

    private fun changed() {
        try {
            pickMain()
            status = describe()
            onChange?.invoke()
        } catch (e: Exception) {
            PipBridge.log("музыка: $e") // плеер мог закрыться посреди чтения
        }
    }

    private fun stateOf(c: MediaController): Int =
        try {
            c.playbackState?.state ?: PlaybackState.STATE_NONE
        } catch (e: Exception) {
            PlaybackState.STATE_NONE
        }

    /** Главный плеер: тот, что играет; если никто не играет, то тот, которым пользовались последним. */
    private fun pickMain() {
        var best: MediaController? = null
        for (r in regs) {
            val st = stateOf(r.c)
            if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                best = r.c
                break
            }
        }
        if (best == null && regs.isNotEmpty()) best = regs[0].c
        main = best
    }

    private fun describe(): String {
        val s = snap()
        if (!s.has) return if (started) "плееров нет" else status
        val what = when {
            s.title.isNotEmpty() && s.artist.isNotEmpty() -> s.artist + " — " + s.title
            s.title.isNotEmpty() -> s.title
            else -> s.player
        }
        val st = if (s.state == Ams.ST_PLAYING) "играет" else "пауза"
        return "$st: $what"
    }

    @Suppress("DEPRECATION")
    private fun label(a: Context, pkg: String): String =
        try {
            a.packageManager.getApplicationLabel(a.packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg.substringAfterLast('.')
        }

    /** Что играет сейчас. Если плееров нет, has = false. */
    fun snap(): Snap {
        val c = main ?: return EMPTY
        val app = ctx ?: return EMPTY
        val mode = PipBridge.emojiMode(app)
        val md: MediaMetadata? = try {
            c.metadata
        } catch (e: Exception) {
            null
        }
        val ps: PlaybackState? = try {
            c.playbackState
        } catch (e: Exception) {
            null
        }

        fun text(key: String): String = Ancs.clean(md?.getString(key), false, mode)

        var title = text(MediaMetadata.METADATA_KEY_TITLE)
        if (title.isEmpty()) title = text(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        var artist = text(MediaMetadata.METADATA_KEY_ARTIST)
        if (artist.isEmpty()) artist = text(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        if (artist.isEmpty()) artist = text(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        val album = text(MediaMetadata.METADATA_KEY_ALBUM)
        val duration = try {
            md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        } catch (e: Exception) {
            0L
        }

        val st = ps?.state ?: PlaybackState.STATE_NONE
        val ams = when (st) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
            PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> Ams.ST_PLAYING
            PlaybackState.STATE_FAST_FORWARDING -> Ams.ST_FORWARDING
            PlaybackState.STATE_REWINDING -> Ams.ST_REWINDING
            else -> Ams.ST_PAUSED
        }
        val speed = ps?.playbackSpeed ?: 1f
        val rate = if (ams == Ams.ST_PAUSED) 0f else if (speed > 0f) speed else 1f
        val now = SystemClock.elapsedRealtime()
        val pos = ps?.position ?: 0L
        val updated = ps?.lastPositionUpdateTime ?: 0L
        val at = if (updated > 0L && updated <= now) updated else now

        var qCount = 0
        var qIndex = 0
        try {
            val q = c.queue
            if (q != null) {
                qCount = q.size
                val active = ps?.activeQueueItemId ?: -1L
                if (active >= 0L) {
                    for (i in 0 until q.size) {
                        if (q[i].queueId == active) {
                            qIndex = i
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // очередь недоступна
        }
        if (qCount == 0 && title.isNotEmpty()) qCount = 1

        val player = Ancs.clean(label(app, c.packageName), false, mode)
        return Snap(true, player, artist, album, title, duration, ams, rate, pos, at, qIndex, qCount)
    }

    /** Громкость от 0.0 до 1.0: у обычного плеера это громкость музыки телефона, у удалённого (Cast) его собственная. */
    fun volume(a: Context): Float {
        try {
            val pi = main?.playbackInfo
            if (pi != null && pi.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE && pi.maxVolume > 0) {
                return pi.currentVolume.toFloat() / pi.maxVolume.toFloat()
            }
        } catch (e: Exception) {
            // берём громкость телефона
        }
        return try {
            val am = a.getSystemService(AudioManager::class.java)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max > 0) am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max.toFloat() else 0f
        } catch (e: Exception) {
            0f
        }
    }

    /** Команда с брелока (номера как в Ams.CMD_*). Возвращает true, если её удалось выполнить. */
    fun command(a: Context, id: Int): Boolean {
        try {
            if (id == Ams.CMD_VOL_UP || id == Ams.CMD_VOL_DOWN) {
                adjustVolume(a, if (id == Ams.CMD_VOL_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER)
                return true
            }
            val c = main
            if (c == null) return mediaKey(a, id) // плеера нет: просим систему разбудить последний
            val t = c.transportControls
            when (id) {
                Ams.CMD_PLAY -> t.play()
                Ams.CMD_PAUSE -> t.pause()
                Ams.CMD_TOGGLE -> if (stateOf(c) == PlaybackState.STATE_PLAYING) t.pause() else t.play()
                Ams.CMD_NEXT -> t.skipToNext()
                Ams.CMD_PREV -> t.skipToPrevious()
                Ams.CMD_SKIP_FWD -> seekBy(c, 15_000L)
                Ams.CMD_SKIP_BACK -> seekBy(c, -15_000L)
                else -> return false
            }
            return true
        } catch (e: Exception) {
            PipBridge.log("музыка: команда $id не выполнена: $e")
            return false
        }
    }

    private fun adjustVolume(a: Context, dir: Int) {
        val c = main
        val pi = try {
            c?.playbackInfo
        } catch (e: Exception) {
            null
        }
        if (c != null && pi != null && pi.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE && pi.maxVolume > 0) {
            c.adjustVolume(dir, 0)
        } else {
            a.getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
        }
    }

    private fun seekBy(c: MediaController, deltaMs: Long) {
        val ps = c.playbackState ?: return
        var pos = ps.position
        if (pos < 0L) pos = 0L
        if (ps.state == PlaybackState.STATE_PLAYING && ps.lastPositionUpdateTime > 0L) {
            pos += ((SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
        }
        pos += deltaMs
        val dur = try {
            c.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        } catch (e: Exception) {
            0L
        }
        if (pos < 0L) pos = 0L
        if (dur > 0L && pos > dur) pos = dur
        c.transportControls.seekTo(pos)
    }

    /** Кнопка гарнитуры для случая, когда сессий нет: система сама решит, какому плееру её отдать. */
    private fun mediaKey(a: Context, id: Int): Boolean {
        val code = when (id) {
            Ams.CMD_PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            Ams.CMD_PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            Ams.CMD_TOGGLE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            Ams.CMD_NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            Ams.CMD_PREV -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return false
        }
        val am = a.getSystemService(AudioManager::class.java)
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        return true
    }
}
