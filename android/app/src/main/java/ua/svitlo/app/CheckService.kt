package ua.svitlo.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.util.Date

object Checker {
    const val CH_STATUS = "status"
    const val CH_ALERT = "alerts"
    const val ACTION_UPDATED = "ua.svitlo.app.UPDATED"
    private const val WARN_MS = 15 * 60 * 1000L

    fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Стан світла (постійне)", NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Зміни та попередження", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    fun headline(rows: List<Hoe.Event>, now: Date): String {
        val (cur, next) = Hoe.status(rows, now)
        return when {
            cur != null -> "Світла немає — увімкнуть о " + (cur.endDate?.let { Hoe.hm(it) } ?: "?")
            next != null -> "Світло є · вимкнення о " + Hoe.hm(next)
            else -> "Світло є · відключень не заплановано"
        }
    }

    /** Одна перевірка. Повертає текст для постійного сповіщення. Кидає виняток, якщо сайт недоступний. */
    fun runOnce(ctx: Context, notify: Boolean): String {
        val s = Store(ctx)
        val now = Date()
        val rows: List<Hoe.Event>
        try {
            rows = Hoe.events(s.streetId, s.house)
        } catch (e: Exception) {
            s.lastError = e.message ?: e.javaClass.simpleName
            ctx.sendBroadcast(Intent(ACTION_UPDATED).setPackage(ctx.packageName))
            throw e
        }
        val old = s.lastRows()
        val hadData = s.lastCheck > 0 && old != null
        val (cur, next) = Hoe.status(rows, now)
        val msgs = mutableListOf<String>()
        if (hadData && old != rows) msgs += "Графік для вашої адреси змінився"
        if (hadData && s.wasOff != (cur != null)) msgs += if (cur != null) "Світло вимкнули" else "Світло мало з'явитися"
        if (cur == null && next != null && next.time - now.time <= WARN_MS && s.warned != next.time) {
            val min = maxOf(1, ((next.time - now.time) / 60000).toInt())
            msgs += "Через $min хв вимкнення світла (о ${Hoe.hm(next)})"
            s.warned = next.time
        }
        s.saveRows(rows)
        s.wasOff = cur != null
        // Підчерга адреси (раз на 6 год) і графік черг (щохвилини).
        if (s.queue.isEmpty() || now.time - s.queueAt > 6 * 3600_000L) {
            try { s.queue = Hoe.queueOf(s.streetId, s.house); s.queueAt = now.time } catch (e: Exception) { }
        }
        try {
            val blocks = Hoe.schedule()
            if (blocks.isNotEmpty()) {
                val oldBlocks = Hoe.blocksFromJson(s.scheduleJson)
                val q = s.queue
                if (s.scheduleJson != null && q.isNotEmpty() && Hoe.queueText(q, oldBlocks) != Hoe.queueText(q, blocks)) {
                    msgs += "Оновлено графік для підчерги $q"
                }
                s.scheduleJson = Hoe.blocksToJson(blocks)
            }
        } catch (e: Exception) { }
        val head = headline(rows, now)
        if (notify && msgs.isNotEmpty()) alert(ctx, msgs.joinToString(". "), head)
        ctx.sendBroadcast(Intent(ACTION_UPDATED).setPackage(ctx.packageName))
        return head
    }

    private fun openApp(ctx: Context) = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun alert(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val n = Notification.Builder(ctx, CH_ALERT)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText("$text\n${Store(ctx).resolvedName}"))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() % 100000).toInt() + 10, n)
    }

    fun ongoing(ctx: Context, text: String): Notification =
        Notification.Builder(ctx, CH_STATUS)
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentTitle(text)
            .setContentText(Store(ctx).resolvedName + " · перевірка щохвилини")
            .setContentIntent(openApp(ctx))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
}

class CheckService : Service() {
    @Volatile private var running = false
    private var thread: Thread? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Checker.channels(this)
        val first = Checker.ongoing(this, "Перевіряю…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, first)
        }
        if (!running) {
            running = true
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "svitlo:check").apply { setReferenceCounted(false); acquire() }
            thread = Thread {
                val nm = getSystemService(NotificationManager::class.java)
                while (running) {
                    val text = try {
                        Checker.runOnce(this, notify = true)
                    } catch (e: Exception) {
                        "Сайт не відповідає — повторю за хвилину"
                    }
                    if (running) nm.notify(1, Checker.ongoing(this, text))
                    try { Thread.sleep(60_000) } catch (e: InterruptedException) { break }
                }
            }.apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        thread?.interrupt()
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, CheckService::class.java))
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, CheckService::class.java))
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (Store(ctx).enabled) {
            try { CheckService.start(ctx) } catch (e: Exception) { /* система може заборонити — запуститься з застосунку */ }
        }
    }
}
