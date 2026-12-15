package app.pipbridge

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Читает уведомления телефона и передаёт подходящие в PipBridge. Нужен доступ к уведомлениям (шаг 4). */
class NotifListener : NotificationListenerService() {
    companion object {
        @Volatile var instance: NotifListener? = null
    }

    override fun onListenerConnected() {
        instance = this
        PipBridge.log("доступ к уведомлениям: есть")
        if (PipBridge.isEnabled(this)) {
            PipBridge.start(applicationContext)
            PipBridge.listenerUp(applicationContext) // теперь можно читать плееры для музыки
            if (PipBridge.hasConnectPermission(this)) PipService.start(applicationContext)
        }
    }

    override fun onListenerDisconnected() {
        instance = null
        PipBridge.log("доступ к уведомлениям: отключился")
        PipBridge.listenerDown()
        try {
            NotificationListenerService.requestRebind(ComponentName(this, NotifListener::class.java))
        } catch (e: Exception) {
            // система сама переподключит
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!PipBridge.isEnabled(this)) return // мост выключен: ничего не читаем и не копим
        try {
            convert(sbn)?.let { PipBridge.onPosted(it) }
        } catch (e: Exception) {
            PipBridge.log("уведомление не разобрано: $e")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        PipBridge.onRemoved(sbn.key)
    }

    private fun convert(sbn: StatusBarNotification): PipBridge.Item? {
        val n = sbn.notification ?: return null
        val pkg = sbn.packageName ?: return null
        if (pkg == packageName || PipBridge.isBlocked(this, pkg)) return null
        val ex = n.extras
        // приложение просит не показывать это на экране блокировки (коды, банки): брелок может лежать на виду, не пересылаем
        if (n.visibility == Notification.VISIBILITY_SECRET && n.category != Notification.CATEGORY_CALL) return null

        // входящий звонок: только с типом «входящий» (Android 12+, CallStyle), иначе это обычное уведомление
        val incoming = n.category == Notification.CATEGORY_CALL && ex.getInt("android.callType", 0) == 1
        if (!incoming) {
            val noisy = Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT or
                Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_LOCAL_ONLY
            if ((n.flags and noisy) != 0) return null
            when (n.category) {
                Notification.CATEGORY_PROGRESS, Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_SERVICE,
                Notification.CATEGORY_SYSTEM, Notification.CATEGORY_STATUS, Notification.CATEGORY_NAVIGATION,
                Notification.CATEGORY_CALL -> return null
            }
        }

        // важность: бесшумные идут в список без баннера, самые тихие не пересылаются
        var imp = NotificationManager.IMPORTANCE_DEFAULT
        try {
            val rank = NotificationListenerService.Ranking()
            if (currentRanking.getRanking(sbn.key, rank)) imp = rank.importance
        } catch (e: Exception) {
            // нет данных о важности: считаем обычным
        }
        if (imp == NotificationManager.IMPORTANCE_UNSPECIFIED) imp = NotificationManager.IMPORTANCE_DEFAULT
        if (imp < NotificationManager.IMPORTANCE_LOW && !incoming) return null
        val quiet = imp <= NotificationManager.IMPORTANCE_LOW && !incoming

        val mode = PipBridge.emojiMode(this)
        val app = Ancs.clean(label(pkg), false, mode).replace('.', ' ') // брелок берёт после последней точки, поэтому точек быть не должно
        var title = Ancs.clean(
            ex.getCharSequence(Notification.EXTRA_TITLE_BIG)?.takeIf { it.isNotBlank() } ?: ex.getCharSequence(Notification.EXTRA_TITLE),
            false, mode
        )
        val raw = lastMessage(ex)
            ?: (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()
            ?: ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.lastOrNull()?.toString()
            ?: ex.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val text = Ancs.clean(raw, true, mode)
        if (title.isEmpty()) title = app
        if (text.isEmpty() && title == app && !incoming) return null

        val cat = when {
            incoming -> Ancs.CAT_INCOMING_CALL
            n.category == "missed_call" -> Ancs.CAT_MISSED_CALL
            n.category == Notification.CATEGORY_EMAIL -> Ancs.CAT_EMAIL
            n.category == Notification.CATEGORY_SOCIAL || n.category == Notification.CATEGORY_MESSAGE -> Ancs.CAT_SOCIAL
            n.category == Notification.CATEGORY_EVENT || n.category == Notification.CATEGORY_REMINDER -> Ancs.CAT_SCHEDULE
            else -> Ancs.CAT_OTHER
        }
        // Время уведомления входит в подпись: два «ок» подряд в одном чате имеют одинаковый текст, но это два сообщения.
        // Исключение: уведомление «оповещать один раз» (прогресс, обновления) не должно звенеть заново при каждой правке.
        val alertOnce = (n.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0
        val sig = (title + "\u0001" + text + "\u0001" + cat + "\u0001" + (if (alertOnce) 0L else n.`when`)).hashCode()
        return PipBridge.Item(PipBridge.nextUid(), sbn.key, pkg, app, title, text, cat, quiet, sbn.postTime, sig)
    }

    /** Последнее сообщение из переписки (MessagingStyle): в группе с именем отправителя. */
    @Suppress("DEPRECATION")
    private fun lastMessage(ex: Bundle): String? {
        val arr = ex.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val b = arr.lastOrNull() as? Bundle ?: return null
        val t = b.getCharSequence("text")?.toString() ?: return null
        val who = b.getCharSequence("sender")?.toString() ?: personName(b)
        val group = ex.getBoolean("android.isGroupConversation", false)
        return if (group && !who.isNullOrBlank()) "$who: $t" else t
    }

    /** Имя отправителя из Person (Android 9+): старое поле «sender» есть не всегда. */
    @Suppress("DEPRECATION")
    private fun personName(b: Bundle): String? {
        if (Build.VERSION.SDK_INT < 28) return null
        return try {
            (b.getParcelable<Parcelable>("sender_person") as? android.app.Person)?.name?.toString()
        } catch (e: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun label(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg.substringAfterLast('.')
    }
}
