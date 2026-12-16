package kr.picklog.evcharger

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** 즐겨찾기: 이 폰에만 저장한다. */
object Favorites {
    private const val PREF = "favorites"

    fun all(context: Context): Set<String> =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getStringSet("ids", emptySet()) ?: emptySet()

    fun has(context: Context, id: String) = id in all(context)

    fun toggle(context: Context, id: String): Boolean {
        val now = all(context).toMutableSet()
        val added = if (id in now) { now.remove(id); false } else { now.add(id); true }
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putStringSet("ids", now).apply()
        return added
    }
}

/**
 * 빈자리 알림: 충전소 하나를 정해 2분마다 상태 파일을 확인하고, 비면 알림을 띄운다.
 * 최대 60분까지만 기다린다. 서버에는 어떤 충전소를 보는지 보내지 않는다.
 */
object Watch {
    private const val PREF = "watch"
    private const val WORK = "watch"
    const val CHANNEL = "watch"
    const val EXTRA_STATION = "station_id"
    const val LIMIT_MIN = 60

    fun current(context: Context): String? =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("id", null)

    fun start(context: Context, stationId: String) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("id", stationId)
            .putLong("since", System.currentTimeMillis())
            .apply()
        schedule(context, 0)
    }

    fun stop(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
        WorkManager.getInstance(context).cancelUniqueWork(WORK)
    }

    fun since(context: Context): Long =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong("since", 0L)

    fun schedule(context: Context, delayMin: Long) {
        val req = OneTimeWorkRequestBuilder<WatchWorker>()
            .setInitialDelay(delayMin, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, req)
    }

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "빈자리 알림", NotificationManager.IMPORTANCE_HIGH)
            ch.description = "기다리는 충전소에 빈자리가 생기면 알려 줍니다"
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    fun notify(context: Context, title: String, text: String, stationId: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_STATION, stationId)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(1, n)
    }
}

class WatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val id = Watch.current(ctx) ?: return Result.success()
        val repo = (ctx as App).repo
        try {
            if (repo.stations.isEmpty()) repo.loadStations()
        } catch (e: Exception) {
            Watch.schedule(ctx, 2)
            return Result.success()
        }
        val station = repo.byId(id)
        if (station == null) {
            Watch.stop(ctx)
            return Result.success()
        }
        val snap = repo.loadStatus(setOf(station.zcode), maxAgeMs = 0L)[station.zcode]
        val status = snap?.byStation?.get(station.id)
        val now = nowMin()
        // 오래 멈춘 '충전 가능'은 믿지 않는다: 최근에 바뀐 빈자리만 알린다.
        val free = freeCount(station, status, now)
        val waitedMin = ((System.currentTimeMillis() - Watch.since(ctx)) / 60000L).toInt()
        when {
            free > 0 -> {
                Watch.notify(
                    ctx, "빈자리 생김: ${station.name}",
                    "급속 ${free}대 사용 가능 (${waitedMin}분 기다림). 눌러서 확인하세요.", station.id,
                )
                Watch.stop(ctx)
            }
            waitedMin >= Watch.LIMIT_MIN -> {
                // 충전소 좌표 기준 근처의 지금 빈 급속 충전소 (사용자 위치는 쓰지 않음)
                val around = repo.nearby(station.lat, station.lng, 10_000.0, 80)
                val snaps = repo.loadStatus(around.map { it.zcode }.toSet() + station.zcode)
                val alts = alternatives(station, around, { s -> snaps[s.zcode]?.byStation?.get(s.id) }, now, Clock.now())
                val tail = if (alts.isEmpty()) "" else
                    "\n지금 근처 빈 곳: " + alts.joinToString(", ") { "${it.station.name}(${distanceText(it.distanceM)})" }
                Watch.notify(
                    ctx, "알림 종료: ${station.name}",
                    "${Watch.LIMIT_MIN}분 동안 빈자리가 나지 않아 알림을 끝냈어요.$tail", station.id,
                )
                Watch.stop(ctx)
            }
            else -> Watch.schedule(ctx, 2)
        }
        return Result.success()
    }
}
