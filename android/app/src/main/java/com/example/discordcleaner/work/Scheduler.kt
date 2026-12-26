package com.example.discordcleaner.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.discordcleaner.data.Repeat
import com.example.discordcleaner.data.Routine
import com.example.discordcleaner.data.Schedule
import com.example.discordcleaner.data.Store
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * スケジュール実行。
 * 15分ごとの「見回り」ワーカーが、予定時刻を過ぎたルーチンを見つけて RunWorker を起動する。
 * (端末の再起動やアプリ更新をまたいでもWorkManagerが見回りを継続する)
 */
object Scheduler {
    private const val TICKER = "schedule-ticker"
    private const val ALARM_REQ = 7301

    fun ensureTicker(context: Context) {
        val req = PeriodicWorkRequestBuilder<TickWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(TICKER, ExistingPeriodicWorkPolicy.KEEP, req)
        rearmAlarm(context)
    }

    private fun alarmPending(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, ALARM_REQ, Intent(context, ScheduleAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** 次に実行すべき時刻にAlarmManagerで起こす(Doze中でも発火)。保存・起動・再起動・発火のたびに組み直す。 */
    fun rearmAlarm(context: Context) {
        val store = Store.get(context)
        val now = System.currentTimeMillis()
        var soonest = Long.MAX_VALUE
        for (r in store.routines.value) {
            if (!r.isScheduled) continue
            val due = r.nextRunAt ?: nextRun(r.schedule, now).also { store.upsertRoutine(r.copy(nextRunAt = it)) }
            if (due < soonest) soonest = due
        }
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmPending(context)
        if (soonest == Long.MAX_VALUE) { runCatching { am.cancel(pi) }; return }
        val at = soonest.coerceAtLeast(now + 15_000L)
        // 正確アラーム権限が不要で、Dozeでも発火する方式
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
    }

    /** 予定時刻を過ぎたルーチンを起動し、次回時刻を決め直してアラームも組み直す。 */
    fun checkDue(context: Context) {
        val store = Store.get(context)
        val now = System.currentTimeMillis()
        for (r in store.routines.value) {
            if (!r.isScheduled) continue
            val due = r.nextRunAt
            if (due == null) { store.upsertRoutine(prepare(r, now)); continue }
            if (due <= now) {
                com.example.discordcleaner.data.DebugLog.d("sched", "予定時刻到来: ${r.name}")
                enqueueScheduled(context, r, due)
                store.upsertRoutine(r.copy(nextRunAt = nextAfterRun(r.schedule, due, now)))
            }
        }
        rearmAlarm(context)
    }

    /** ルーチン保存時に呼ぶ。次回予定を決め直す。 */
    fun prepare(r: Routine, now: Long = System.currentTimeMillis()): Routine =
        if (!r.isScheduled) r.copy(nextRunAt = null) else r.copy(nextRunAt = nextRun(r.schedule, now))

    /** 次の実行時刻(揺らぎ込み)。 */
    fun nextRun(s: Schedule, from: Long): Long {
        val c = Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.HOUR_OF_DAY, s.hour); set(Calendar.MINUTE, s.minute)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        // 指定時刻の次の該当日を探す(今日がまだ先ならそのまま今日になる)
        for (i in 0 until 400) {
            if (c.timeInMillis > from && matches(s, c)) break
            c.add(Calendar.DAY_OF_MONTH, 1)
        }
        // 毎回同じ時刻を避けるための揺らぎ。ただし過去に戻らないよう最低1分後にする
        val jitter = if (s.jitterMin > 0) Random.nextLong(-s.jitterMin * 60_000L, s.jitterMin * 60_000L) else 0L
        return (c.timeInMillis + jitter).coerceAtLeast(from + 60_000L)
    }

    /**
     * 実行済みの予定 due の「次の回」の時刻。
     * 揺らぎで指定時刻より早く動いた場合、now から探すと同じ日の指定時刻がまた選ばれて二重に動く。
     * 指定時刻は遅くとも due + 揺らぎ幅 なので、その後から探す。
     */
    fun nextAfterRun(s: Schedule, due: Long, now: Long): Long =
        nextRun(s, maxOf(now, due + s.jitterMin.coerceAtLeast(0) * 60_000L))

    private fun matches(s: Schedule, c: Calendar): Boolean = when (s.repeat) {
        Repeat.MANUAL -> false
        Repeat.DAILY -> true
        Repeat.WEEKLY -> {
            // Calendar: 日=1 … 土=7 → 月=1 … 日=7 に変換
            val dow = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1
            s.weekdays.ifEmpty { setOf(7) }.contains(dow)
        }
        Repeat.MONTHLY -> {
            val last = c.getActualMaximum(Calendar.DAY_OF_MONTH)
            c.get(Calendar.DAY_OF_MONTH) == minOf(s.dayOfMonth, last)
        }
    }

    /** 今すぐ実行(手動)。ルーチン未保存でも routine を丸ごと渡せる。 */
    fun runNow(context: Context, r: Routine, saved: Boolean): UUID {
        // 保存していないルーチンはファイル経由で渡す(WorkManagerの入力データは10KBまで)
        val input = if (saved) workDataOf(RunWorker.K_ROUTINE_ID to r.id) else {
            val f = RunWorker.adhocFile(context, UUID.randomUUID().toString())
            f.parentFile?.mkdirs(); f.writeText(r.toJson().toString())
            workDataOf(RunWorker.K_ADHOC_FILE to f.name)
        }
        val req = OneTimeWorkRequestBuilder<RunWorker>()
            .setInputData(input)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(RunWorker.TAG)
            .build()
        WorkManager.getInstance(context).enqueue(req)
        return req.id
    }

    fun enqueueScheduled(context: Context, r: Routine, plannedAt: Long) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (r.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresCharging(r.chargingOnly)
            .setRequiresBatteryNotLow(r.batteryNotLow)
            .build()
        val req = OneTimeWorkRequestBuilder<RunWorker>()
            .setInputData(workDataOf(RunWorker.K_ROUTINE_ID to r.id, RunWorker.K_SCHEDULED to true, RunWorker.K_PLANNED to plannedAt))
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
            .addTag(RunWorker.TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("sched-${r.id}", ExistingWorkPolicy.KEEP, req)
    }

    fun cancelScheduled(context: Context, routineId: String) {
        WorkManager.getInstance(context).cancelUniqueWork("sched-$routineId")
    }

    // 予備の見回り(15分ごと)。主役は AlarmManager。
    class TickWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result {
            checkDue(applicationContext)
            return Result.success()
        }
    }
}
