package com.example.npuchat

import android.Manifest
import android.app.AlarmManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import android.text.format.Formatter
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** 真正操作手机的部分。只由 [AssistantActivity] 在用户同意以后调用。 */
class PhoneTools(private val context: Context) {
    data class Event(val title: String, val start: LocalDateTime, val end: LocalDateTime, val allDay: Boolean)
    data class CalendarInfo(val id: Long, val name: String)

    private val resolver = context.contentResolver
    private val zone: ZoneId get() = ZoneId.systemDefault()

    // region 闹钟

    /** [days] 不为空时每周这几天重复，1 是周一。 */
    fun alarmIntent(at: LocalDateTime, label: String, days: List<Int> = emptyList()): Intent = Intent(AlarmClock.ACTION_SET_ALARM)
        .apply { if (days.isNotEmpty()) putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.map { it % 7 + 1 })) } // Calendar 里 1 是周日
        .putExtra(AlarmClock.EXTRA_HOUR, at.hour).putExtra(AlarmClock.EXTRA_MINUTES, at.minute)
        .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, true)

    fun timerIntent(seconds: Int, label: String): Intent = Intent(AlarmClock.ACTION_SET_TIMER)
        .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
        .putExtra(AlarmClock.EXTRA_MESSAGE, label).putExtra(AlarmClock.EXTRA_SKIP_UI, true)

    /** 系统时钟不会告诉我们设好没有，只能看下一个闹钟是不是它。更早还有别的闹钟时看不出来。 */
    fun isNextAlarm(at: LocalDateTime): Boolean {
        val next = context.getSystemService(AlarmManager::class.java).nextAlarmClock ?: return false
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(next.triggerTime), zone).withSecond(0).withNano(0) == at
    }

    // endregion

    // region 日历

    fun canUseCalendar() = calendarPermissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** 新日程放到哪个日历。优先用只在手机上的，免得同步到公司等账号里。没有能写的时为空。 */
    fun calendar(): CalendarInfo? {
        val found = mutableListOf<Pair<Int, CalendarInfo>>()
        val columns = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_TYPE, Calendars.IS_PRIMARY)
        resolver.query(
            Calendars.CONTENT_URI, columns, "${Calendars.CALENDAR_ACCESS_LEVEL} >= ${Calendars.CAL_ACCESS_CONTRIBUTOR} AND ${Calendars.VISIBLE} = 1", null, null,
        )?.use {
            while (it.moveToNext()) {
                val type = it.getString(2).orEmpty()
                val order = when {
                    type.equals(CalendarContract.ACCOUNT_TYPE_LOCAL, true) || type.contains("local", true) -> 0
                    type == "com.xiaomi" -> 1
                    it.getInt(3) == 1 -> 2
                    else -> 3
                }
                found += order to CalendarInfo(it.getLong(0), it.getString(1).orEmpty().ifEmpty { "日历" })
            }
        }
        return found.minByOrNull { it.first }?.second
    }

    /** 没说多久的按一小时，全天的不提醒。 */
    private fun times(moment: When.Moment) = ContentValues().apply {
        if (moment.allDay) {
            // 全天日程按规定用 UTC 的零点
            val start = moment.at.toLocalDate()
            put(Events.ALL_DAY, 1)
            put(Events.EVENT_TIMEZONE, "UTC")
            put(Events.DTSTART, start.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
            put(Events.DTEND, start.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
        } else {
            put(Events.ALL_DAY, 0)
            put(Events.EVENT_TIMEZONE, zone.id)
            put(Events.DTSTART, millis(moment.at))
            put(Events.DTEND, millis(moment.at.plusHours(1)))
            put(Events.HAS_ALARM, 1)
        }
    }

    /** 返回新日程的地址，用来修改和撤销。 */
    fun addEvent(calendarId: Long, title: String, moment: When.Moment, remindMinutes: Int = REMIND_MINUTES): Uri? {
        val values = times(moment).apply {
            put(Events.CALENDAR_ID, calendarId)
            put(Events.TITLE, title)
        }
        val event = resolver.insert(Events.CONTENT_URI, values) ?: return null
        if (!moment.allDay) remind(event, remindMinutes)
        return event
    }

    private fun remind(event: Uri, minutes: Int) = resolver.insert(Reminders.CONTENT_URI, ContentValues().apply {
        put(Reminders.EVENT_ID, ContentUris.parseId(event))
        put(Reminders.MINUTES, minutes)
        put(Reminders.METHOD, Reminders.METHOD_ALERT)
    })

    /** 只用来改 [addEvent] 刚加的日程。用户可能已经在日历里删掉了，那时返回 false。 */
    fun moveEvent(event: Uri, moment: When.Moment, remindMinutes: Int = REMIND_MINUTES): Boolean {
        if (resolver.update(event, times(moment), null, null) == 0) return false
        resolver.delete(Reminders.CONTENT_URI, "${Reminders.EVENT_ID} = ?", arrayOf("${ContentUris.parseId(event)}"))
        if (!moment.allDay) remind(event, remindMinutes)
        return true
    }

    fun removeEvent(event: Uri) = resolver.delete(event, null, null) > 0

    /** 没有日历权限时，打开系统日历的新建页面，由用户自己保存。 */
    fun insertIntent(title: String, moment: When.Moment): Intent = Intent(Intent.ACTION_INSERT, Events.CONTENT_URI)
        .putExtra(Events.TITLE, title)
        .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, moment.allDay)
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, millis(moment.at))
        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, millis(moment.at.plusHours(1)))

    /** 从这一天开始 [days] 天的日程，包括跨天和重复的，全天的排在前面。 */
    fun events(date: LocalDate, days: Long = 1): List<Event> {
        val from = millis(date.atStartOfDay())
        val to = millis(date.plusDays(days).atStartOfDay())
        // 全天日程按 UTC 存，前后多查一天再筛选
        val uri = Instances.CONTENT_URI.buildUpon().let {
            ContentUris.appendId(it, from - DAY_MS)
            ContentUris.appendId(it, to + DAY_MS)
            it.build()
        }
        val events = mutableListOf<Event>()
        resolver.query(uri, arrayOf(Instances.TITLE, Instances.BEGIN, Instances.END, Instances.ALL_DAY), "${Instances.VISIBLE} = 1", null, Instances.BEGIN)?.use {
            while (it.moveToNext()) {
                val allDay = it.getInt(3) == 1
                val zone = if (allDay) ZoneOffset.UTC else zone
                fun time(column: Int) = LocalDateTime.ofInstant(Instant.ofEpochMilli(it.getLong(column)), zone)
                events += Event(it.getString(0).orEmpty().ifEmpty { "（没有标题）" }, time(1), time(2), allDay)
            }
        }
        val start = date.atStartOfDay()
        return events.filter { it.start < start.plusDays(days) && (it.end > start || it.start >= start) }.sortedByDescending { it.allDay }
    }

    private fun millis(time: LocalDateTime) = time.atZone(zone).toInstant().toEpochMilli()

    // endregion

    /** 桌面上能看到的应用。 */
    fun apps(): List<Pair<String, ComponentName>> {
        val manager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return manager.queryIntentActivities(intent, 0).map {
            it.loadLabel(manager).toString() to ComponentName(it.activityInfo.packageName, it.activityInfo.name)
        }
    }

    fun launchIntent(app: ComponentName): Intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        .setComponent(app).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

    /** 手机没有闪光灯，或者相机正在使用时会抛出异常。 */
    fun flashlight(on: Boolean) {
        val cameras = context.getSystemService(CameraManager::class.java)
        val camera = cameras.cameraIdList.firstOrNull {
            cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: error("这台手机没有闪光灯")
        cameras.setTorchMode(camera, on)
    }

    fun status(now: LocalDateTime): String {
        val battery = context.getSystemService(BatteryManager::class.java)
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val disk = StatFs(context.filesDir.path)
        return "时间：${When.describe(now, now.toLocalDate())}\n" +
            "电量：$level%${if (battery.isCharging) "，正在充电" else ""}\n" +
            "存储：还剩 ${Formatter.formatShortFileSize(context, disk.availableBytes)}，共 ${Formatter.formatShortFileSize(context, disk.totalBytes)}"
    }

    companion object {
        const val REMIND_MINUTES = 10
        private const val DAY_MS = 24 * 60 * 60_000L
        val calendarPermissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    }
}
