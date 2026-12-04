package com.example.discordcleaner.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 予定時刻のアラーム。Doze中でも起きて、過ぎたルーチンを実行し次回を組み直す。 */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try { Scheduler.checkDue(app) } finally { pending.finish() }
        }.start()
    }
}

/** 再起動・アプリ更新のあと、スケジュールを組み直す。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        Scheduler.ensureTicker(app)   // 内部で rearmAlarm も呼ぶ
    }
}
