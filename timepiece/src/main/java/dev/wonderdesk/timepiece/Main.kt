@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package dev.wonderdesk.timepiece

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.wonderdesk.shared.*
import kotlinx.coroutines.delay
import org.json.JSONArray
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : WonderActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        // "Set an alarm for 7" from Google Assistant or another app.
        AlarmIntents.handle(this, intent)?.let { msg ->
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
            if (intent.getBooleanExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false)) { super.onCreate(savedInstanceState); finish(); return }
            intent.putExtra("tab", if (intent.action == android.provider.AlarmClock.ACTION_SET_TIMER) "timer" else "alarms")
        }
        super.onCreate(savedInstanceState)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        AlarmIntents.handle(this, intent)?.let { android.widget.Toast.makeText(this, it, android.widget.Toast.LENGTH_SHORT).show(); recreate() }
    }
    override fun onResume() {
        super.onResume()
        // An alarm or timer is ringing: show the big Dismiss / Snooze screen straight away.
        RingService.ringing?.let { (k, i, label) ->
            runCatching { startActivity(Intent(this, RingActivity::class.java).putExtra(Clocks.EXTRA_KIND, k).putExtra(Clocks.EXTRA_ID, i).putExtra("label", label.ifBlank { if (k == "timer") "Timer" else "Alarm" })) }
        }
    }
    @Composable override fun Content() = TimepieceApp(intent?.getStringExtra("tab"))
}

/** What Android must allow for this app to work fully; shown as a banner when off and in Settings. */
private val APP_NEEDS by lazy { listOf(
    WonderNeed.notifications("Alarms and timers need it to ring and show Snooze and Dismiss"),
    WonderNeed("Ringing sound", "The “Ringing alarms and timers” notifications were switched off, so alarms would ring silently",
        check = { c -> Clocks.ensureChannel(c); c.getSystemService(android.app.NotificationManager::class.java).getNotificationChannel(Clocks.RING_CHANNEL)?.importance != android.app.NotificationManager.IMPORTANCE_NONE },
        fix = { c -> c.launchSafely(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, Clocks.RING_CHANNEL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) {} }),
    WonderNeed("Alarms and reminders", "Without it Android may ring your alarms minutes late. Tap and switch on “Allow setting alarms and reminders” for Timepiece", access = SpecialAccess.Kind.EXACT_ALARMS),
    WonderNeed("Full-screen alerts", "A ringing alarm fills and wakes the screen, even when locked", access = SpecialAccess.Kind.FULL_SCREEN),
    WonderNeed("Display over other apps", "An alarm that rings while you're using the phone opens full screen instead of a small banner",
        check = { c -> android.provider.Settings.canDrawOverlays(c) },
        fix = { c -> c.launchSafely(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${c.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) {} }),
    WonderNeed("Alarm import", "Reads your Clock app's alarm list, only while importing", required = false, access = SpecialAccess.Kind.ACCESSIBILITY, component = ClockReader::class.java),
) }

private const val ABOUT = "Timepiece is a clock for your phone: world clocks, alarms that ring even when the app is closed, " +
    "countdown timers and a stopwatch with laps. Alarms are set again automatically after a restart."

@Composable
fun TimepieceApp(startTab: String?) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(startTab ?: context.prefs("timepiece").getString("tab", "clock") ?: "clock") }
    var addCity by remember { mutableStateOf(false) }
    var editAlarm by remember { mutableStateOf<Alarm?>(null) }
    var newTimer by remember { mutableStateOf(false) }
    var editTimer by remember { mutableStateOf<CountdownTimer?>(null) }
    var importing by remember { mutableStateOf(false) }
    val alarms = remember { mutableStateListOf<Alarm>().apply { addAll(Clocks.alarms(context)) } }
    val timers = remember { mutableStateListOf<CountdownTimer>().apply { addAll(Clocks.timers(context)) } }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    var weekly by remember { mutableStateOf(false) }
    val backupToast = remember { mutableStateOf<(String) -> Unit>({}) }
    // Alarms backup: a small file you can keep anywhere, so reinstalling or a new phone doesn't mean setting everything up again.
    val exportAlarms = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) runCatching { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(org.json.JSONArray(alarms.map { a -> a.toJson() }).toString(2).toByteArray()) } }
            .onSuccess { backupToast.value("Saved ${alarms.size} alarms") }.onFailure { backupToast.value("Couldn't save the file") }
    }
    val importAlarms = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            val arr = org.json.JSONArray(context.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() })
            var next = (alarms.maxOfOrNull { it.id } ?: 0) + 1; var added = 0
            for (k in 0 until arr.length()) { val a = Alarm.from(arr.getJSONObject(k))
                if (alarms.none { it.hour == a.hour && it.minute == a.minute && it.days == a.days && it.label == a.label }) { val n = a.copy(id = next++); alarms.add(n); Clocks.schedule(context, n); added++ } }
            alarms.sortBy { it.hour * 60 + it.minute }; Clocks.saveAlarms(context, alarms.toList()); added
        }.onSuccess { backupToast.value("Added $it alarms") }.onFailure { backupToast.value("That isn't a Timepiece alarms file") }
    }
    // Re-arm everything on open: survives force-stops and app updates, which clear Android's alarms.
    LaunchedEffect(Unit) { Clocks.rescheduleAll(context) }
    fun saveAlarms() { Clocks.saveAlarms(context, alarms.toList()) }
    fun saveTimers() { Clocks.saveTimers(context, timers.toList()); refreshWidgets(context, TimerWidget::class.java) }
    fun needPermissions() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    WonderApp(needs = APP_NEEDS, 
        appName = "Timepiece", about = ABOUT,
        tabs = listOf(
            WonderTab("clock", "World", WonderIcons.Public),
            WonderTab("alarms", "Alarms", WonderIcons.Alarm),
            WonderTab("timer", "Timers", WonderIcons.HourglassBottom),
            WonderTab("stopwatch", "Stopwatch", WonderIcons.Timer),
        ),
        selectedTab = tab, onTab = { tab = it; context.prefs("timepiece").edit().putString("tab", it).apply() },
        title = when (tab) { "alarms" -> "Alarms"; "timer" -> "Timers"; "stopwatch" -> "Stopwatch"; else -> "Timepiece" },
        actions = {
            when (tab) {
                "clock" -> ToolbarButton(WonderIcons.Add, "Add city", { addCity = true })
                "alarms" -> {
                    ToolbarButton(WonderIcons.Download, "Import from Clock", { importing = true })
                    ToolbarButton(WonderIcons.Add, "New alarm", { editAlarm = newAlarm(context, (alarms.maxOfOrNull { it.id } ?: 0) + 1) })
                }
                "timer" -> ToolbarButton(WonderIcons.Add, "New timer", { newTimer = true })
            }
        },
        settings = {
            val tp0 = remember { context.getSharedPreferences("timepiece", Context.MODE_PRIVATE) }
            val tp = tp0
            Panel(title = "Alarms") {
                ListRow("Alarm sound and vibration", subtitle = "Choose the sound in Android's notification settings", icon = WonderIcons.VolumeUp, tint = Color(0xFFE5483C), chevron = true, onClick = {
                    Clocks.ensureChannel(context)
                    context.launchSafely(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, Clocks.RING_CHANNEL)) {}
                })
                if (Build.VERSION.SDK_INT >= 31) {
                    PanelDivider()
                    ListRow("Exact alarms", subtitle = if (Clocks.canExact(context)) "Allowed: alarms ring on time. (If Android shows its switch greyed out and on, that means Timepiece is always allowed.)" else "Off: alarms may ring late. Tap, then switch on “Allow setting alarms and reminders”", icon = WonderIcons.Schedule, tint = Color(0xFF1E7FE8), chevron = true, onClick = {
                        context.launchSafely(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))) {}
                    })
                }
            }
            Panel(title = "New alarms start with") {
                var dv by remember { mutableStateOf(tp0.getBoolean("defVibrate", true)) }
                SwitchRow("New alarms vibrate", dv, { dv = it; tp0.edit().putBoolean("defVibrate", it).apply() }, icon = WonderIcons.TouchApp, tint = Color(0xFF8E44AD))
                PanelDivider()
                var dg by remember { mutableStateOf(tp0.getBoolean("defGradual", false)) }
                SwitchRow("New alarms start quietly and get louder", dg, { dg = it; tp0.edit().putBoolean("defGradual", it).apply() }, icon = WonderIcons.VolumeUp, tint = Color(0xFFE39A12), help = "The alarm begins softly and rises to full volume over about half a minute, so waking up is less of a shock.")
                PanelDivider()
                var dp = remember { mutableStateOf(tp0.getBoolean("defPuzzle", false)) }
                SwitchRow("New alarms need a sum to turn off", dp.value, { dp.value = it; tp0.edit().putBoolean("defPuzzle", it).apply() }, icon = WonderIcons.Calculate, tint = Color(0xFF1E7FE8), help = "To stop the alarm you solve a quick maths sum, which makes sure you are properly awake before you can switch it off.")
                PanelDivider()
                var dsn by remember { mutableIntStateOf(tp0.getInt("defSnooze", 10)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("New alarms snooze for", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(0, 5, 10, 15, 20).forEach { v -> Chip(if (v == 0) "No snooze" else "$v min", dsn == v, { dsn = v; tp0.edit().putInt("defSnooze", v).apply() }) } } }
                PanelDivider()
                var dh by remember { mutableIntStateOf(tp0.getInt("defHour", 7)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("New alarms start at ${dh}:00", style = MaterialTheme.typography.labelLarge); Slider(dh.toFloat(), { dh = it.toInt() }, valueRange = 0f..23f, steps = 22, onValueChangeFinished = { tp0.edit().putInt("defHour", dh).apply() }) }
            }
            Panel(title = "Clock") {
                var secs by remember { mutableStateOf(tp0.getBoolean("seconds", true)) }
                SwitchRow("Show seconds on the clock", secs, { secs = it; tp0.edit().putBoolean("seconds", it).apply() }, icon = WonderIcons.Timer, tint = Color(0xFF1E7FE8))
                PanelDivider()
                var hrs by remember { mutableIntStateOf(tp0.getInt("hours", 0)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("Clock format", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(0 to "Follow phone", 12 to "12 hour", 24 to "24 hour").forEach { (v, n) -> Chip(n, hrs == v, { hrs = v; tp0.edit().putInt("hours", v).apply() }) } } }
            }
            Panel(title = "While an alarm rings") {
                var ringMin by remember { mutableIntStateOf(tp.getInt("ringMin", 10)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("An alarm rings for up to", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf(1, 2, 5, 10, 15, 30).forEach { v -> Chip("$v min", ringMin == v, { ringMin = v; tp.edit().putInt("ringMin", v).apply() }) } } }
                PanelDivider()
                var autoSn by remember { mutableStateOf(tp.getBoolean("autoSnooze", true)) }
                SwitchRow("Snooze by itself if nobody answers", autoSn, { autoSn = it; tp.edit().putBoolean("autoSnooze", it).apply() }, icon = WonderIcons.Snooze, tint = Color(0xFFE39A12), help = "If an alarm rings for a while and you do not touch it, it snoozes on its own and rings again later instead of stopping for good.")
                PanelDivider()
                var maxVol by remember { mutableIntStateOf(tp.getInt("maxVol", 100)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("Loudest the alarm gets: $maxVol%", style = MaterialTheme.typography.labelLarge); Slider(maxVol.toFloat(), { maxVol = it.toInt() }, valueRange = 10f..100f, onValueChangeFinished = { tp.edit().putInt("maxVol", maxVol).apply() }) }
                PanelDivider()
                var ramp by remember { mutableIntStateOf(tp.getInt("rampSec", 30)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("Gentle wake-up takes: $ramp s to reach full volume", style = MaterialTheme.typography.labelLarge); Slider(ramp.toFloat(), { ramp = it.toInt() }, valueRange = 5f..120f, onValueChangeFinished = { tp.edit().putInt("rampSec", ramp).apply() }) }
                PanelDivider()
                var vib by remember { mutableIntStateOf(tp.getInt("vibPattern", 0)) }
                Column(Modifier.padding(16.dp, 10.dp)) { Text("Vibration pattern", style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.scrollRow(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("Steady", "Fast", "Heartbeat", "Long").forEachIndexed { i, n -> Chip(n, vib == i, { vib = i; tp.edit().putInt("vibPattern", i).apply() }) } } }
            }
            Panel(title = "More") {
                ListRow("Weekly wake-up", subtitle = "A different time for each day, made in one go", icon = WonderIcons.Event, tint = Color(0xFFE5483C), chevron = true, onClick = { weekly = true })
                PanelDivider()
                ListRow("Back up alarms", subtitle = "Save every alarm to a file", icon = WonderIcons.Backup, tint = Color(0xFF2E9E44), chevron = true,
                    onClick = { exportAlarms.launch("Timepiece alarms.json") })
                PanelDivider()
                ListRow("Restore alarms", subtitle = "Bring alarms back from a backup file", icon = WonderIcons.Restore, tint = Color(0xFF1E7FE8), chevron = true,
                    onClick = { importAlarms.launch(arrayOf("application/json", "*/*")) })
                PanelDivider()
                var bed by remember { mutableStateOf(Bedtime.enabled(context)) }
                var bedMin by remember { mutableIntStateOf(Bedtime.minutes(context)) }
                SwitchRow("Bedtime reminder", bed, { bed = it; Bedtime.set(context, it, bedMin) },
                    subtitle = "A nudge at " + java.time.LocalTime.of((bedMin / 60) % 24, bedMin % 60).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)) + " with your next alarm and how much sleep it leaves",
                    icon = WonderIcons.Bedtime, tint = Color(0xFF5B4BC4), help = "A gentle notification at the time you choose, reminding you to go to bed so you get enough sleep before your next alarm.")
                if (bed) Slider((if (bedMin < 12 * 60) bedMin + 24 * 60 else bedMin).toFloat(), { bedMin = (it / 15).toInt() * 15 }, Modifier.padding(horizontal = 16.dp), valueRange = (20 * 60f)..(25.5f * 60f - 15),
                    onValueChangeFinished = { bedMin %= 24 * 60; Bedtime.set(context, true, bedMin) })
                if (Build.VERSION.SDK_INT >= 34) {
                    PanelDivider()
                    val full = SpecialAccess.granted(context, SpecialAccess.Kind.FULL_SCREEN)
                    ListRow("Full-screen alerts", subtitle = if (full) "Allowed: a ringing alarm wakes the screen, even when locked" else "Off: alarms only show a small notification. Tap to allow",
                        icon = WonderIcons.Fullscreen, tint = Color(0xFF2E9E44), chevron = true, onClick = { SpecialAccess.open(context, SpecialAccess.Kind.FULL_SCREEN) })
                }
            }
        }
    ) {
        when (tab) {
            "alarms" -> AlarmsTab(alarms, onEdit = { editAlarm = it }, onToggle = { a, on ->
                // Look the alarm up by id: a swipe can hand back a copy from before an edit, which is no longer in the list.
                val i = alarms.indexOfFirst { it.id == a.id }; if (i < 0) return@AlarmsTab
                val n = alarms[i].copy(enabled = on, skipUntil = 0); alarms[i] = n; saveAlarms(); Clocks.schedule(context, n); if (on) needPermissions()
                if (!on) { RingService.ringing?.let { r -> if (r.second == a.id) RingService.stop(context) }; Clocks.cancelSnooze(context, a.id, a.label) }
            }, onUpdate = { n -> val i = alarms.indexOfFirst { it.id == n.id }; if (i >= 0) { alarms[i] = n; saveAlarms(); Clocks.schedule(context, n) } },
                onDelete = { a -> Clocks.cancel(context, a); alarms.removeAll { it.id == a.id }; saveAlarms(); RingService.ringing?.let { r -> if (r.second == a.id) RingService.stop(context) } },
                onRestore = { a -> alarms.add(a); alarms.sortBy { it.hour * 60 + it.minute }; saveAlarms(); Clocks.schedule(context, a) })
            "timer" -> TimersTab(timers, onNew = { newTimer = true }, save = { saveTimers() }, onEdit = { editTimer = it })
            "stopwatch" -> StopwatchTab()
            else -> WorldTab(onAdd = { addCity = true })
        }
        val toast = LocalToast.current
        backupToast.value = toast
        if (weekly) WeeklyScheduleDialog(alarms, (alarms.maxOfOrNull { it.id } ?: 0) + 1, onDismiss = { weekly = false }, onCreate = { made ->
            made.forEach { alarms.add(it); Clocks.schedule(context, it) }; alarms.sortBy { it.hour * 60 + it.minute }; saveAlarms(); needPermissions(); weekly = false; toast("Made ${made.size} alarms")
        })
        editAlarm?.let { a ->
            AlarmEditor(a, isNew = alarms.none { it.id == a.id }, onDismiss = { editAlarm = null }, onSave = { n ->
                val i = alarms.indexOfFirst { it.id == n.id }
                if (i >= 0) alarms[i] = n else alarms.add(n)
                alarms.sortBy { it.hour * 60 + it.minute }
                saveAlarms(); Clocks.schedule(context, n); needPermissions()
                toast(untilText(nextTrigger(n)))
                editAlarm = null
            }, onDelete = { Clocks.cancel(context, a); alarms.removeAll { it.id == a.id }; saveAlarms(); editAlarm = null; RingService.ringing?.let { r -> if (r.second == a.id) RingService.stop(context) } })
        }
    }
    if (addCity) CityPicker(onDismiss = { addCity = false })
    if (importing) ImportFromClock(alarms, onDismiss = { importing = false; ClockImport.stop() }) { picked ->
        var next = (alarms.maxOfOrNull { it.id } ?: 0) + 1
        picked.forEach { f ->
            if (alarms.none { it.hour == f.hour && it.minute == f.minute && it.days == f.days }) {
                val a = Alarm(id = next++, hour = f.hour, minute = f.minute, label = f.label, enabled = f.enabled, days = f.days)
                alarms.add(a); Clocks.schedule(context, a)
            }
        }
        alarms.sortBy { it.hour * 60 + it.minute }; saveAlarms(); needPermissions(); importing = false; ClockImport.stop()
    }
    if (newTimer) TimerEditor(null, onDismiss = { newTimer = false }) { label, ms, snd, sndName ->
        val t = CountdownTimer((timers.maxOfOrNull { it.id } ?: 0) + 1, label, ms, endAt = System.currentTimeMillis() + ms, remainingMs = ms, sound = snd, soundName = sndName)
        timers.add(t); saveTimers(); Clocks.scheduleTimer(context, t); needPermissions(); newTimer = false
    }
    editTimer?.let { old -> TimerEditor(old, onDismiss = { editTimer = null }) { label, ms, snd, sndName ->
        val i = timers.indexOfFirst { it.id == old.id }
        if (i >= 0) {
            val cur = timers[i]
            var n = cur.copy(label = label, sound = snd, soundName = sndName)
            // A new length starts it over from the new time (running timers keep running, paused ones wait at the new time).
            if (ms != cur.durationMs) n = n.copy(durationMs = ms, remainingMs = ms, endAt = if (cur.running) System.currentTimeMillis() + ms else 0L)
            timers[i] = n; saveTimers(); Clocks.scheduleTimer(context, n)
        }
        editTimer = null
    } }
}

fun untilText(at: Long): String {
    val mins = ((at - System.currentTimeMillis()) / 60_000).coerceAtLeast(0) + 1
    val h = mins / 60; val m = mins % 60
    return "Alarm set for " + when { h == 0L -> "$m minute${if (m == 1L) "" else "s"}"; m == 0L -> "$h hour${if (h == 1L) "" else "s"}"; else -> "$h h $m min" } + " from now"
}

@Composable
private fun tickingNow(periodMs: Long = 1000): Long {
    // Pauses while Timepiece is in the background.
    return rememberNow(periodMs)
}

/* --------------------------------------------- world ----------------------------------------- */

val CITIES = listOf(
    "Honolulu" to "Pacific/Honolulu", "Anchorage" to "America/Anchorage", "Los Angeles" to "America/Los_Angeles", "Vancouver" to "America/Vancouver",
    "Denver" to "America/Denver", "Phoenix" to "America/Phoenix", "Chicago" to "America/Chicago", "Mexico City" to "America/Mexico_City",
    "New York" to "America/New_York", "Toronto" to "America/Toronto", "Bogotá" to "America/Bogota", "Lima" to "America/Lima",
    "Santiago" to "America/Santiago", "Buenos Aires" to "America/Argentina/Buenos_Aires", "São Paulo" to "America/Sao_Paulo",
    "Reykjavík" to "Atlantic/Reykjavik", "London" to "Europe/London", "Dublin" to "Europe/Dublin", "Lisbon" to "Europe/Lisbon",
    "Paris" to "Europe/Paris", "Madrid" to "Europe/Madrid", "Berlin" to "Europe/Berlin", "Rome" to "Europe/Rome", "Amsterdam" to "Europe/Amsterdam",
    "Stockholm" to "Europe/Stockholm", "Warsaw" to "Europe/Warsaw", "Athens" to "Europe/Athens", "Istanbul" to "Europe/Istanbul",
    "Kyiv" to "Europe/Kyiv", "Moscow" to "Europe/Moscow", "Cairo" to "Africa/Cairo", "Lagos" to "Africa/Lagos", "Nairobi" to "Africa/Nairobi",
    "Johannesburg" to "Africa/Johannesburg", "Dubai" to "Asia/Dubai", "Tehran" to "Asia/Tehran", "Karachi" to "Asia/Karachi",
    "Delhi" to "Asia/Kolkata", "Mumbai" to "Asia/Kolkata", "Kathmandu" to "Asia/Kathmandu", "Dhaka" to "Asia/Dhaka", "Bangkok" to "Asia/Bangkok",
    "Jakarta" to "Asia/Jakarta", "Singapore" to "Asia/Singapore", "Hong Kong" to "Asia/Hong_Kong", "Beijing" to "Asia/Shanghai",
    "Taipei" to "Asia/Taipei", "Manila" to "Asia/Manila", "Seoul" to "Asia/Seoul", "Tokyo" to "Asia/Tokyo", "Perth" to "Australia/Perth",
    "Adelaide" to "Australia/Adelaide", "Brisbane" to "Australia/Brisbane", "Sydney" to "Australia/Sydney", "Melbourne" to "Australia/Melbourne",
    "Auckland" to "Pacific/Auckland", "Fiji" to "Pacific/Fiji",
)

private fun loadCities(c: Context): List<Pair<String, String>> = runCatching {
    val a = JSONArray(c.prefs("timepiece").getString("cities", null) ?: return listOf("London" to "Europe/London", "New York" to "America/New_York", "Tokyo" to "Asia/Tokyo"))
    (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
}.getOrDefault(emptyList())

private fun saveCities(c: Context, list: List<Pair<String, String>>) =
    c.prefs("timepiece").edit().putString("cities", JSONArray(list.map { JSONArray(listOf(it.first, it.second)) }).toString()).apply()

private val citiesState = mutableStateOf<List<Pair<String, String>>?>(null)

@Composable
private fun WorldTab(onAdd: () -> Unit) {
    val context = LocalContext.current
    val now = tickingNow()
    val p = wonderPalette()
    if (citiesState.value == null) citiesState.value = loadCities(context)
    val cities = citiesState.value.orEmpty()
    val local = ZonedDateTime.now()
    LazyColumn(Modifier.fillMaxSize(), state = rememberTabTopList(), contentPadding = PaddingValues(16.dp)) {
        item {
            Column(Modifier.fillMaxWidth().padding(bottom = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                AquaClockFace(now, Modifier.size(220.dp))
                Spacer(Modifier.height(12.dp))
                Text(local.format(DateTimeFormatter.ofPattern(if (context.getSharedPreferences("timepiece", Context.MODE_PRIVATE).getBoolean("seconds", true)) (if (clockIs24(context)) "HH:mm:ss" else "h:mm:ss a") else (if (clockIs24(context)) "HH:mm" else "h:mm a"))),
                    style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Light, fontFamily = FontFamily.SansSerif))
                Text(local.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)) + " · " + ZoneId.systemDefault().id.substringAfterLast('/').replace('_', ' '),
                    style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
            }
        }
        if (cities.isEmpty()) item { Panel { EmptyState("No world clocks", "Add cities to see their time at a glance.", icon = WonderIcons.Public, action = { WButton("Add city", onAdd, icon = WonderIcons.Add, kind = ButtonKind.Primary) }) } }
        else {
            item { SectionLabel("World clocks", Modifier.padding(start = 6.dp, bottom = 6.dp)) }
            itemsIndexed(cities, key = { j, c -> "${c.first}|${c.second}|$j" }) { i, (name, zone) ->
                val z = runCatching { ZonedDateTime.now(ZoneId.of(zone)) }.getOrNull() ?: return@itemsIndexed
                val diffH = (z.offset.totalSeconds - local.offset.totalSeconds) / 3600.0
                val dayDiff = z.toLocalDate().compareTo(local.toLocalDate())
                val rel = (if (dayDiff > 0) "Tomorrow" else if (dayDiff < 0) "Yesterday" else "Today") + ", " +
                    (if (diffH == 0.0) "same time" else (if (diffH > 0) "+" else "") + (if (diffH % 1.0 == 0.0) diffH.toInt().toString() else diffH.toString()) + " h")
                val night = z.hour < 6 || z.hour >= 19
                ListRow(name, Modifier.panelItem(i, cities.size), subtitle = rel, icon = if (night) WonderIcons.NightsStay else WonderIcons.WbSunny,
                    tint = if (night) Color(0xFF3B4A8C) else Color(0xFFF2A516),
                    trailing = {
                        Text(z.format(DateTimeFormatter.ofPattern(if (clockIs24(context)) "HH:mm" else "h:mm a")),
                            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Light))
                    },
                    onLongClick = { citiesState.value = cities - (name to zone); saveCities(context, citiesState.value!!) })
            }
            item { Text("Long-press a city to remove it.", Modifier.padding(6.dp, 8.dp), style = MaterialTheme.typography.bodySmall, color = p.secondaryText) }
        }
    }
}

@Composable
private fun CityPicker(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var q by remember { mutableStateOf("") }
    val all = remember {
        (CITIES + ZoneId.getAvailableZoneIds().filter { it.contains('/') && !it.startsWith("Etc") && !it.startsWith("SystemV") }
            .map { it.substringAfterLast('/').replace('_', ' ') to it }).distinctBy { it.first }.sortedBy { it.first }
    }
    val shown = all.filter { q.isBlank() || it.first.contains(q, true) || it.second.contains(q, true) }.take(60)
    WonderDialog(onDismissRequest = onDismiss, title = { Text("Add city") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SearchField(q, { q = it }, "Search cities")
            LazyColumn(Modifier.height(380.dp)) {
                itemsIndexed(shown) { _, (name, zone) ->
                    val now = runCatching { ZonedDateTime.now(ZoneId.of(zone)).format(DateTimeFormatter.ofPattern("HH:mm")) }.getOrDefault("")
                    ListRow(name, subtitle = zone.replace('_', ' '), trailing = { Text(now, color = wonderPalette().secondaryText) }, onClick = {
                        citiesState.value = (citiesState.value.orEmpty() + (name to zone)).distinct(); saveCities(context, citiesState.value!!); onDismiss()
                    })
                }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

/** Snow Leopard-style analog clock: white glass face, black hands, red seconds. */
@Composable
fun AquaClockFace(now: Long, modifier: Modifier) {
    val p = wonderPalette()
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
    val sec = cal.get(java.util.Calendar.SECOND); val min = cal.get(java.util.Calendar.MINUTE) + sec / 60f; val hour = cal.get(java.util.Calendar.HOUR) + min / 60f
    Canvas(modifier) {
        val r = size.minDimension / 2; val c = center
        drawCircle(Brush.verticalGradient(listOf(Color(0xFFD8DDE3), Color(0xFF8E979F))), r, c)
        drawCircle(Brush.radialGradient(listOf(Color.White, if (p.dark) Color(0xFFDDE2E8) else Color(0xFFF1F4F7)), c, r), r * .9f, c)
        for (i in 0 until 60) {
            val a = Math.toRadians(i * 6.0 - 90); val big = i % 5 == 0
            val r1 = r * (if (big) .72f else .79f); val r2 = r * .84f
            drawLine(Color(0xFF2A2D31), Offset(c.x + r1 * cos(a).toFloat(), c.y + r1 * sin(a).toFloat()), Offset(c.x + r2 * cos(a).toFloat(), c.y + r2 * sin(a).toFloat()),
                if (big) r * .035f else r * .012f, StrokeCap.Round)
        }
        fun hand(deg: Float, len: Float, w: Float, color: Color, tail: Float = .12f) = rotate(deg, c) {
            drawLine(color, Offset(c.x, c.y + r * tail), Offset(c.x, c.y - r * len), w, StrokeCap.Round)
        }
        hand(hour * 30f, .48f, r * .06f, Color(0xFF1B1D21))
        hand(min * 6f, .7f, r * .04f, Color(0xFF1B1D21))
        hand(sec * 6f, .78f, r * .015f, Color(0xFFE0312B), .2f)
        drawCircle(Color(0xFFE0312B), r * .045f, c)
        // glass highlight
        drawArc(Brush.verticalGradient(listOf(Color.White.copy(alpha = .55f), Color.Transparent), startY = c.y - r * .9f, endY = c.y), 180f, 180f, true,
            Offset(c.x - r * .8f, c.y - r * .86f), androidx.compose.ui.geometry.Size(r * 1.6f, r * .9f))
    }
}

/* -------------------------------------------- alarms ------------------------------------------ */

/**
 * Everything Android must allow for an alarm to ring loudly and on time, checked each time you come back.
 * Only the problems show, each explained and one tap from the right switch.
 */
@Composable
private fun AlarmHealth() {
    val context = LocalContext.current
    val p = wonderPalette()
    val resumed = rememberIsResumed()
    var notif by remember { mutableStateOf(true) }
    var exact by remember { mutableStateOf(true) }
    var full by remember { mutableStateOf(true) }
    var channel by remember { mutableStateOf(true) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notif = it }
    LaunchedEffect(resumed) {
        if (!resumed) return@LaunchedEffect
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        notif = nm.areNotificationsEnabled()
        Clocks.ensureChannel(context)
        channel = nm.getNotificationChannel(Clocks.RING_CHANNEL)?.importance != android.app.NotificationManager.IMPORTANCE_NONE
        exact = Clocks.canExact(context)
        full = SpecialAccess.granted(context, SpecialAccess.Kind.FULL_SCREEN)
    }
    val problems = listOf(!notif, notif && !channel, !exact, !full).count { it }
    if (problems == 0) return
    Panel(Modifier.padding(bottom = 12.dp), title = "Alarms need your OK", footer = "Android asks for these separately for apps from outside the Play Store. Each one opens the right switch; come back and this list updates.") {
        var first = true
        @Composable fun Gap() { if (!first) PanelDivider(); first = false }
        if (!notif) { Gap(); ListRow("Allow notifications", subtitle = "Without them, alarms and timers can't ring or show Snooze and Dismiss", icon = WonderIcons.Notifications, tint = p.danger, chevron = true, onClick = {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            else context.launchSafely(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) {}
        }) }
        if (notif && !channel) { Gap(); ListRow("Turn “Ringing alarms and timers” back on", subtitle = "They were switched off, so alarms ring silently", icon = WonderIcons.VolumeUp, tint = p.danger, chevron = true, onClick = {
            context.launchSafely(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, Clocks.RING_CHANNEL)) {}
        }) }
        if (!exact) { Gap(); ListRow("Allow alarms & reminders", subtitle = "Without this, Android may ring your alarms late", icon = WonderIcons.Schedule, tint = p.warning, chevron = true, onClick = {
            SpecialAccess.open(context, SpecialAccess.Kind.EXACT_ALARMS)
        }) }
        if (!full) { Gap(); ListRow("Allow full-screen alerts", subtitle = "A ringing alarm fills and wakes the screen, even when locked", icon = WonderIcons.Fullscreen, tint = p.warning, chevron = true, onClick = {
            SpecialAccess.open(context, SpecialAccess.Kind.FULL_SCREEN)
        }) }
    }
}

@Composable
private fun AlarmsTab(alarms: List<Alarm>, onEdit: (Alarm) -> Unit, onToggle: (Alarm, Boolean) -> Unit, onUpdate: (Alarm) -> Unit = {}, onDelete: (Alarm) -> Unit = {}, onRestore: (Alarm) -> Unit = {}) {
    var undo by remember { mutableStateOf<Alarm?>(null) }
    LaunchedEffect(undo) { if (undo != null) { delay(6000); undo = null } }
    val context = LocalContext.current
    val p = wonderPalette()
    val clockNow = tickingNow(30_000)
    SceneMoodEffect(alarmMood(alarms, clockNow))
    val calendarPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val firstEvent = remember(alarms.size) { tomorrowFirstEvent(context) }
    if (alarms.isEmpty() && firstEvent == null && undo == null) {
        EmptyState("No alarms", "Alarms ring at the time you choose, even when Timepiece is closed. Already have alarms in your phone's Clock app? Tap ⤓ above to bring them over.",
            action = { WButton("New alarm", { onEdit(newAlarm(context, 1)) }, icon = WonderIcons.Add, kind = ButtonKind.Primary) })
        return
    }
    val nextOn = alarms.filter { it.enabled }.minByOrNull { nextTrigger(it) }
    // Snoozed alarms: read again every few seconds, so one snoozed from the ring screen or the tray shows up here.
    val snoozeTick = tickingNow(5_000)
    var snoozeEdits by remember { mutableIntStateOf(0) }
    val snoozed = remember(snoozeTick / 5_000, snoozeEdits) { Clocks.snoozes(context).filterValues { it > System.currentTimeMillis() } }
    val fmtTime = { at: Long -> java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(at)) }
    // ⋮ › Sound: change just the sound, without going through the whole editor.
    var soundFor by remember { mutableStateOf<Alarm?>(null) }
    soundFor?.let { a ->
        WonderDialog(onDismissRequest = { AlarmSounds.stopPreview(); soundFor = null }, title = { Text("Sound for " + a.label.ifBlank { "%d:%02d alarm".format(a.hour, a.minute) }) }, text = {
            Panel { SoundRows(a.sound, a.soundName) { u, n -> val n2 = a.copy(sound = u, soundName = n); soundFor = n2; onUpdate(n2) } }
        }, confirmButton = { TextButton(onClick = { AlarmSounds.stopPreview(); soundFor = null }) { Text("Done") } })
    }
    LazyColumn(Modifier.fillMaxSize(), state = rememberTabTopList(), contentPadding = PaddingValues(16.dp)) {
        if (snoozed.isNotEmpty()) item(key = "snoozed") {
            Panel(Modifier.padding(bottom = 12.dp), title = "Snoozed") {
                snoozed.entries.sortedBy { it.value }.forEachIndexed { k, (id, at) ->
                    if (k > 0) PanelDivider()
                    val a = alarms.find { it.id == id }
                    val mins = ((at - snoozeTick + 59_999) / 60_000).coerceAtLeast(0)
                    ListRow("Rings again at ${fmtTime(at)}", subtitle = listOf(a?.label?.ifBlank { null } ?: "Alarm", if (mins <= 1) "in under a minute" else "in $mins min").joinToString(" · "),
                        icon = WonderIcons.Snooze, tint = Color(0xFFE39A12),
                        trailing = { TextButton(onClick = { Clocks.cancelSnooze(context, id, a?.label.orEmpty()); snoozeEdits++ }) { Text("Dismiss") } })
                }
            }
        }
        if (nextOn != null) item {
            Text(untilText(nextTrigger(nextOn)).replace("Alarm set for", "Next alarm in").replace(" from now", ""), Modifier.padding(6.dp, 0.dp, 6.dp, 12.dp),
                style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
        }
        undo?.let { gone -> item(key = "undo") {
            Panel(Modifier.padding(bottom = 12.dp)) {
                ListRow("Alarm deleted", subtitle = "%d:%02d".format(gone.hour, gone.minute) + if (gone.label.isNotBlank()) " · ${gone.label}" else "", icon = WonderIcons.Delete, tint = p.secondaryText,
                    trailing = { TextButton(onClick = { onRestore(gone); undo = null }) { Text("Undo") } })
            }
        } }
        item {
            val hasCal = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            if (firstEvent != null) Panel(Modifier.padding(bottom = 12.dp), title = "From your calendar") {
                val (title, start) = firstEvent
                val wake = start - 3_600_000L
                val cal = java.util.Calendar.getInstance().apply { timeInMillis = wake }
                ListRow("Tomorrow: $title", subtitle = "Starts " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(start)) + ". Tap for an alarm an hour before.",
                    icon = WonderIcons.Event, tint = Color(0xFFE5483C), chevron = true, onClick = {
                        onEdit(Alarm((alarms.maxOfOrNull { it.id } ?: 0) + 1, cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), label = "Before $title",
                            date = java.time.LocalDate.now().plusDays(1).toEpochDay()))
                    })
            } else if (!hasCal) Panel(Modifier.padding(bottom = 12.dp)) {
                ListRow("Wake up for your first event", subtitle = "Let Timepiece read your calendar to suggest alarms", icon = WonderIcons.CalendarMonth, tint = Color(0xFFE5483C), chevron = true,
                    onClick = { calendarPerm.launch(Manifest.permission.READ_CALENDAR) })
            }
        }
        itemsIndexed(alarms, key = { _, a -> a.id }) { i, a -> Box(Modifier.animateItemPlacement()) {
            val is24 = clockIs24(context)
            val h = if (is24) a.hour else ((a.hour + 11) % 12 + 1)
            val skipping = a.enabled && a.skipUntil > System.currentTimeMillis()
            var menu by remember { mutableStateOf(false) }
            val r = p.panelRadius
            SwipeActions(start = SwipeAction(if (a.enabled) "Turn off" else "Turn on", WonderIcons.Alarm, if (a.enabled) Color(0xFF7A7F87) else Color(0xFF2E9E44)) { onToggle(a, !a.enabled) },
                end = SwipeAction("Delete", WonderIcons.Delete, p.danger, destructive = true) { undo = a; onDelete(a) },
                modifier = Modifier.clip(RoundedCornerShape(if (i == 0) r else 0.dp, if (i == 0) r else 0.dp, if (i == alarms.size - 1) r else 0.dp, if (i == alarms.size - 1) r else 0.dp))) {
            Box {
                Row(Modifier.panelItem(i, alarms.size).combinedClickableCompat(onClick = { onEdit(a) }, onLongClick = { menu = true }).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text("%d:%02d".format(h, a.minute), style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.Light, fontSize = 42.sp), color = if (a.enabled) p.text else p.secondaryText)
                            if (!is24) Text(if (a.hour < 12) " AM" else " PM", style = MaterialTheme.typography.titleMedium, color = p.secondaryText, modifier = Modifier.padding(bottom = 6.dp))
                        }
                        Text(listOf(a.label, repeatLabel(a), a.soundName.takeIf { it.isNotBlank() }?.let { "♪ $it" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = p.secondaryText)
                        if (a.note.isNotBlank()) Text(a.note, style = MaterialTheme.typography.bodySmall, color = p.secondaryText.copy(alpha = .8f), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        snoozed[a.id]?.let { at -> Text("Snoozed until ${fmtTime(at)}", style = MaterialTheme.typography.labelSmall, color = Color(0xFFE39A12)) }
                        if (skipping) Text("Skipping until " + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(nextTrigger(a))) + " · tap and hold to resume",
                            style = MaterialTheme.typography.labelSmall, color = p.warning)
                    }
                    IconButton(onClick = { menu = true }) { Icon(WonderIcons.MoreVert, "Alarm options", tint = p.secondaryText) }
                    Switch(a.enabled, { onToggle(a, it) }, colors = SwitchDefaults.colors(checkedTrackColor = if (p.look == WonderLook.AQUA) Color(0xFF34C759) else p.accent))
                }
                DropdownMenu(menu, { menu = false }, Modifier.background(p.panel)) {
                    if (a.enabled && a.repeating) DropdownMenuItem({ Text(if (skipping) "Resume" else "Skip next ring") }, {
                        menu = false; onUpdate(if (skipping) a.copy(skipUntil = 0) else a.copy(skipUntil = nextTrigger(a) + 1000))
                    }, leadingIcon = { Icon(WonderIcons.Snooze, null) })
                    if (a.enabled) DropdownMenuItem({ Text("Pause for today") }, {
                        menu = false
                        val tomorrow = java.time.LocalDate.now().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                        onUpdate(a.copy(skipUntil = tomorrow))
                    }, leadingIcon = { Icon(WonderIcons.Bedtime, null) })
                    DropdownMenuItem({ Text("Duplicate") }, { menu = false; onEdit(a.copy(id = (alarms.maxOfOrNull { it.id } ?: 0) + 1)) }, leadingIcon = { Icon(WonderIcons.ContentCopy, null) })
                    DropdownMenuItem({ Text("Edit") }, { menu = false; onEdit(a) }, leadingIcon = { Icon(WonderIcons.Edit, null) })
                    DropdownMenuItem({ Text("Sound") }, { menu = false; soundFor = a }, leadingIcon = { Icon(WonderIcons.MusicNote, null) })
                }
            }
            }
        }}
        item { Text("Tap an alarm to edit it. Use ⋮ to change its sound, skip the next ring or pause it for today; it switches back on by itself.", Modifier.padding(6.dp, 10.dp),
            style = MaterialTheme.typography.bodySmall, color = p.secondaryText) }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit, onLongClick: () -> Unit) = this.then(Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick))

/** Title and start of tomorrow's first timed event, if calendar access is granted. */
fun tomorrowFirstEvent(c: Context): Pair<String, Long>? {
    if (ContextCompat.checkSelfPermission(c, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return null
    val zone = java.time.ZoneId.systemDefault()
    val start = java.time.LocalDate.now().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val end = start + 86_400_000L
    val uri = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon().also { android.content.ContentUris.appendId(it, start); android.content.ContentUris.appendId(it, end) }.build()
    return runCatching {
        c.contentResolver.query(uri, arrayOf(android.provider.CalendarContract.Instances.TITLE, android.provider.CalendarContract.Instances.BEGIN, android.provider.CalendarContract.Instances.ALL_DAY),
            "${android.provider.CalendarContract.Instances.ALL_DAY} = 0", null, "${android.provider.CalendarContract.Instances.BEGIN} ASC")?.use { cur ->
            if (cur.moveToFirst()) (cur.getString(0) ?: "Event") to cur.getLong(1) else null
        }
    }.getOrNull()
}

/** The three ways to pick a ringing sound (the phone's sounds, Wonderdesk's own, or any music file), for alarms and timers alike. */
@Composable
fun SoundRows(sound: String, soundName: String, defaultName: String = "Default alarm sound", onPick: (String, String) -> Unit) {
    val context = LocalContext.current
    val ringtone = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        @Suppress("DEPRECATION")
        val uri = r.data?.getParcelableExtra<Uri>(android.media.RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        if (r.resultCode == android.app.Activity.RESULT_OK) onPick(uri?.toString() ?: "", uri?.let { android.media.RingtoneManager.getRingtone(context, it)?.getTitle(context) } ?: "")
    }
    val custom = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            onPick(uri.toString(), context.displayName(uri))
        }
    }
    var pickBuiltIn by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { AlarmSounds.stopPreview() } }
    if (pickBuiltIn) WonderDialog(onDismissRequest = { AlarmSounds.stopPreview(); pickBuiltIn = false }, title = { Text("Wonderdesk sounds") }, text = {
        Panel { AlarmSounds.all.forEachIndexed { i, t ->
            if (i > 0) PanelDivider()
            ListRow(t.name, subtitle = t.blurb, icon = WonderIcons.MusicNote, tint = Color(0xFF16A085), selected = AlarmSounds.nameOf(sound) == t.name,
                onClick = { onPick(AlarmSounds.uri(context, t.id).toString(), t.name); AlarmSounds.play(context, t.id) })
        } }
    }, confirmButton = { TextButton(onClick = { AlarmSounds.stopPreview(); pickBuiltIn = false }) { Text("Done") } })
    ListRow("Sound", subtitle = soundName.ifBlank { defaultName }, icon = WonderIcons.MusicNote, tint = Color(0xFFE5483C), chevron = true, onClick = {
        ringtone.launch(Intent(android.media.RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_TYPE, android.media.RingtoneManager.TYPE_ALARM or android.media.RingtoneManager.TYPE_RINGTONE)
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            .putExtra(android.media.RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, sound.takeIf { it.isNotBlank() }?.let(Uri::parse)))
    })
    PanelDivider()
    ListRow("Wonderdesk sounds", subtitle = AlarmSounds.nameOf(sound) ?: "Aqua Drop, Glass Bell, Sunrise and more", icon = WonderIcons.MusicNote, tint = Color(0xFF16A085), chevron = true, onClick = { pickBuiltIn = true })
    PanelDivider()
    ListRow("Use a music file", subtitle = "Pick any song or sound on your phone", icon = WonderIcons.UploadFile, tint = Color(0xFF8E44AD), chevron = true, onClick = { custom.launch(arrayOf("audio/*")) })
    if (sound.isNotBlank()) { PanelDivider(); ListRow("Back to the default sound", icon = WonderIcons.Undo, tint = Color(0xFF7A7F87), onClick = { AlarmSounds.stopPreview(); onPick("", "") }) }
}

@Composable
private fun AlarmEditor(a: Alarm, isNew: Boolean, onDismiss: () -> Unit, onSave: (Alarm) -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    val p = wonderPalette()
    val is24 = clockIs24(context)
    @OptIn(ExperimentalMaterial3Api::class)
    val state = rememberTimePickerState(a.hour, a.minute, is24)
    var label by remember { mutableStateOf(a.label) }
    var note by remember { mutableStateOf(a.note) }
    var mode by remember { mutableIntStateOf(when { a.everyDays > 1 -> 2; a.days != 0 -> 1; a.date >= 0 -> 3; else -> 0 }) }
    var days by remember { mutableIntStateOf(if (a.days == 0) 0b0011111 else a.days) }
    var every by remember { mutableIntStateOf(a.everyDays.coerceAtLeast(2)) }
    var date by remember { mutableLongStateOf(if (a.date >= 0) a.date else java.time.LocalDate.now().plusDays(1).toEpochDay()) }
    var vibrate by remember { mutableStateOf(a.vibrate) }
    var gradual by remember { mutableStateOf(a.gradual) }
    var puzzle by remember { mutableStateOf(a.puzzle) }
    var snooze by remember { mutableIntStateOf(a.snoozeMinutes) }
    var sound by remember { mutableStateOf(a.sound) }
    var soundName by remember { mutableStateOf(a.soundName) }
    var pickDate by remember { mutableStateOf(false) }
    WonderDialog(onDismissRequest = onDismiss, title = { Text(if (isNew) "New alarm" else "Edit alarm") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            @OptIn(ExperimentalMaterial3Api::class)
            TimePicker(state, colors = TimePickerDefaults.colors(clockDialSelectedContentColor = p.onAccent, selectorColor = p.accent, timeSelectorSelectedContainerColor = p.accent.copy(alpha = .2f)))
            Field(label, { label = it.take(60) }, "Label")
            Field(note, { note = it.take(160) }, "Note", singleLine = false, supporting = "Shown when it rings and in the notification")
            Segmented(listOf("Once", "Days", "Every…", "Date"), mode) { mode = it }
            when (mode) {
                1 -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        DAY_NAMES.forEachIndexed { i, d ->
                            val on = days and (1 shl i) != 0
                            Box(Modifier.size(36.dp).clip(CircleShape).background(if (on) p.accent else p.window).border(1.dp, if (on) p.accent else p.panelBorder, CircleShape)
                                .clickable { days = days xor (1 shl i) }, contentAlignment = Alignment.Center) {
                                Text(d.take(1), color = if (on) p.onAccent else p.text, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Chip("Weekdays", days == 0b0011111, { days = 0b0011111 }); Chip("Weekends", days == 0b1100000, { days = 0b1100000 }); Chip("Every day", days == 0b1111111, { days = 0b1111111 })
                    }
                }
                2 -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Every", Modifier.padding(end = 8.dp))
                    IconButton(onClick = { every = (every - 1).coerceAtLeast(2) }) { Icon(WonderIcons.RemoveCircle, "Fewer days", tint = p.accent) }
                    Text("$every days", style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = { every = (every + 1).coerceAtMost(60) }) { Icon(WonderIcons.AddCircle, "More days", tint = p.accent) }
                    Text("from today", color = p.secondaryText, style = MaterialTheme.typography.bodySmall)
                }
                3 -> WButton(java.time.LocalDate.ofEpochDay(date).format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM yyyy")), { pickDate = true }, icon = WonderIcons.Event)
                else -> Text("Rings once, then switches off.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
            }
            Panel {
                SoundRows(sound, soundName) { u, n -> sound = u; soundName = n }
                PanelDivider()
                SwitchRow("Gradually louder", gradual, { gradual = it }, icon = WonderIcons.VolumeUp, tint = Color(0xFF1E7FE8), help = "This alarm starts softly and rises to full volume over about half a minute.")
                PanelDivider()
                SwitchRow("Solve a sum to dismiss", puzzle, { puzzle = it }, icon = WonderIcons.Calculate, tint = Color(0xFF8E44AD), help = "You must solve a quick maths sum to stop this alarm, so you cannot turn it off half asleep.")
                PanelDivider()
                SwitchRow("Vibrate", vibrate, { vibrate = it }, icon = WonderIcons.PhoneAndroid, tint = Color(0xFF7A7F87))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Snooze", Modifier.weight(1f))
                listOf(0, 5, 10, 15, 20).forEach { m -> Chip(if (m == 0) "Off" else "$m", snooze == m, { snooze = m }); Spacer(Modifier.width(6.dp)) }
                if (snooze > 0) Text("min", color = p.secondaryText)
            }
            if (!isNew) WButton("Delete alarm", onDelete, icon = WonderIcons.Delete, kind = ButtonKind.Plain)
        }
    }, confirmButton = {
        @OptIn(ExperimentalMaterial3Api::class)
        TextButton(onClick = {
            onSave(a.copy(hour = state.hour, minute = state.minute, label = label.trim(), note = note.trim(), vibrate = vibrate, gradual = gradual, puzzle = puzzle, snoozeMinutes = snooze, enabled = true,
                days = if (mode == 1) days else 0, everyDays = if (mode == 2) every else 0, anchorDay = if (mode == 2 && a.everyDays != every) java.time.LocalDate.now().toEpochDay() else a.anchorDay,
                date = if (mode == 3) date else -1, skipUntil = 0, sound = sound, soundName = soundName))
        }) { Text("Save") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
    @OptIn(ExperimentalMaterial3Api::class)
    if (pickDate) {
        val ds = rememberDatePickerState(initialSelectedDateMillis = date * 86_400_000L)
        DatePickerDialog(onDismissRequest = { pickDate = false }, confirmButton = {
            TextButton(onClick = { ds.selectedDateMillis?.let { date = it / 86_400_000L }; pickDate = false }) { Text("OK") }
        }) { DatePicker(ds) }
    }
}

/* -------------------------------------------- timers ------------------------------------------- */

private fun hms(ms: Long, tenths: Boolean = false): String {
    val total = (ms + (if (tenths) 0 else 999)) / 1000
    val h = total / 3600; val m = total / 60 % 60; val s = total % 60
    val base = if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    return if (tenths) base + ".%d".format(ms / 100 % 10) else base
}

@Composable
private fun TimersTab(timers: MutableList<CountdownTimer>, onNew: () -> Unit, save: () -> Unit, onEdit: (CountdownTimer) -> Unit = {}) {
    val context = LocalContext.current
    val p = wonderPalette()
    val now = tickingNow(250)
    SceneMoodEffect(timerMood(timers.toList(), now))
    LaunchedEffect(now / 1000) {
        // Reflect timers that finished while we were watching.
        val fresh = Clocks.timers(context)
        fresh.forEach { f -> val i = timers.indexOfFirst { it.id == f.id }; if (i >= 0 && timers[i] != f && !f.running && timers[i].running && timers[i].remaining() == 0L) timers[i] = f }
    }
    if (timers.isEmpty()) {
        Column(Modifier.fillMaxSize()) {
            EmptyState("No timers", "Start a countdown. It rings even if you leave the app.", icon = WonderIcons.HourglassBottom)
            Panel(Modifier.padding(16.dp), title = "Quick start") {
                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 3, 5, 10, 15, 30).forEach { m ->
                        Box(Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp)).background(p.window).border(1.dp, p.panelBorder, RoundedCornerShape(10.dp)).clickable {
                            val t = CountdownTimer((timers.maxOfOrNull { it.id } ?: 0) + 1, "", m * 60_000L, System.currentTimeMillis() + m * 60_000L)
                            timers.add(t); save(); Clocks.scheduleTimer(context, t)
                        }, contentAlignment = Alignment.Center) { Text("${m}m", style = MaterialTheme.typography.titleMedium) }
                    }
                }
            }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), state = rememberTabTopList(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        itemsIndexed(timers, key = { _, t -> t.id }) { idx, t -> Box(Modifier.animateItemPlacement()) {
            val left = t.remaining(now)
            val frac = if (t.durationMs > 0) left.toFloat() / t.durationMs else 0f
            Panel {
                Row(Modifier.clickable { onEdit(t) }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(110.dp), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.fillMaxSize()) {
                            drawArc(p.separator, 0f, 360f, false, style = Stroke(10.dp.toPx()))
                            drawArc(if (left == 0L) p.danger else p.accent, -90f, 360f * frac, false, style = Stroke(10.dp.toPx(), cap = StrokeCap.Round))
                        }
                        Text(hms(left), style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Medium))
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(t.label.ifBlank { hms(t.durationMs) + " timer" }, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium)
                            Icon(WonderIcons.Edit, "Edit timer", Modifier.padding(start = 6.dp).size(16.dp), tint = p.secondaryText)
                        }
                        if (t.soundName.isNotBlank()) Text("♪ " + t.soundName, style = MaterialTheme.typography.labelSmall, color = p.secondaryText, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(when { left == 0L -> "Done"; t.running -> "Ends " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(t.endAt)); else -> "Paused" },
                            style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RoundIcon(if (t.running) WonderIcons.Pause else WonderIcons.PlayArrow, if (t.running) "Pause" else "Start", primary = true) {
                                val n = if (t.running) t.copy(endAt = 0L, remainingMs = left) else t.copy(endAt = System.currentTimeMillis() + (if (left == 0L) t.durationMs else left))
                                timers[idx] = n; save(); Clocks.scheduleTimer(context, n)
                            }
                            RoundIcon(WonderIcons.Replay10, "Reset") { val n = t.copy(endAt = 0L, remainingMs = t.durationMs); timers[idx] = n; save(); Clocks.scheduleTimer(context, n) }
                            RoundIcon(WonderIcons.Add, "Add a minute") {
                                val n = if (t.running) t.copy(endAt = t.endAt + 60_000, durationMs = t.durationMs + 60_000) else t.copy(remainingMs = t.remainingMs + 60_000, durationMs = t.durationMs + 60_000)
                                timers[idx] = n; save(); Clocks.scheduleTimer(context, n)
                            }
                            RoundIcon(WonderIcons.Delete, "Delete") { Clocks.scheduleTimer(context, t.copy(endAt = 0)); Clocks.stopRinging(context, "timer", t.id); timers.removeAt(idx); save() }
                        }
                    }
                }
            }
        }}
        item { WButton("New timer", onNew, Modifier.fillMaxWidth(), icon = WonderIcons.Add) }
        item { Text("Tap a timer to change its time, name or sound.", Modifier.padding(6.dp, 0.dp), style = MaterialTheme.typography.bodySmall, color = p.secondaryText) }
    }
}

@Composable
private fun RoundIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, primary: Boolean = false, onClick: () -> Unit) {
    val p = wonderPalette()
    Box(Modifier.size(40.dp).clip(CircleShape).background(if (primary) p.accent else p.window).border(1.dp, if (primary) p.accent else p.panelBorder, CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center) { Icon(icon, desc, tint = if (primary) p.onAccent else p.text, modifier = Modifier.size(22.dp)) }
}

/** Makes a timer, or changes one: its time, name and sound. [existing] is null for a new timer. */
@Composable
private fun TimerEditor(existing: CountdownTimer?, onDismiss: () -> Unit, onDone: (label: String, ms: Long, sound: String, soundName: String) -> Unit) {
    val start = (existing?.durationMs ?: 0L) / 1000
    var h by remember { mutableIntStateOf((start / 3600).toInt()) }
    var m by remember { mutableIntStateOf((start % 3600 / 60).toInt()) }
    var s by remember { mutableIntStateOf((start % 60).toInt()) }
    var label by remember { mutableStateOf(existing?.label.orEmpty()) }
    var sound by remember { mutableStateOf(existing?.sound.orEmpty()) }
    var soundName by remember { mutableStateOf(existing?.soundName.orEmpty()) }
    val p = wonderPalette()
    val total = h * 3600L + m * 60L + s
    WonderDialog(onDismissRequest = onDismiss, title = { Text(if (existing == null) "New timer" else "Edit timer") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Wheel(h, 0..23, "hours") { h = it }; Text(":", style = MaterialTheme.typography.headlineMedium)
                Wheel(m, 0..59, "min") { m = it }; Text(":", style = MaterialTheme.typography.headlineMedium)
                Wheel(s, 0..59, "sec") { s = it }
            }
            Text("Scroll the numbers, or tap one to type it", style = MaterialTheme.typography.labelSmall, color = p.secondaryText)
            // Each tap adds to the time, so 10m + 5m makes 15 minutes.
            @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
            androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1, 5, 10, 30).forEach { q -> Chip("+${q}m", false, { val t = (total + q * 60L).coerceAtMost(23 * 3600L + 59 * 60 + 59); h = (t / 3600).toInt(); m = (t % 3600 / 60).toInt(); s = (t % 60).toInt() }) }
                Chip("Clear", false, { h = 0; m = 0; s = 0 })
            }
            Field(label, { label = it.take(40) }, "Label (optional)")
            Panel { SoundRows(sound, soundName, defaultName = "Default timer sound") { u, n -> sound = u; soundName = n } }
            if (existing != null && existing.running && total * 1000L != existing.durationMs)
                Text("Changing the time starts the timer again from the new time.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
        }
    }, confirmButton = { TextButton(enabled = total > 0, onClick = { AlarmSounds.stopPreview(); onDone(label.trim(), total * 1000L, sound, soundName) }) { Text(if (existing == null) "Start" else "Save", color = if (total > 0) p.accent else p.secondaryText) } },
        dismissButton = { TextButton(onClick = { AlarmSounds.stopPreview(); onDismiss() }) { Text("Cancel") } })
}

/** A number wheel: scroll or fling to pick, or tap the middle number to type one. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun Wheel(value: Int, range: IntRange, unit: String, onChange: (Int) -> Unit) {
    val p = wonderPalette()
    val n = range.last - range.first + 1
    val rowH = 46.dp
    val loops = 200
    val mid = loops / 2 * n
    val state = androidx.compose.foundation.lazy.rememberLazyListState(mid + value - range.first)
    val fling = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(state)
    val density = androidx.compose.ui.platform.LocalDensity.current
    val rowPx = with(density) { rowH.toPx() }
    // The number in the middle row, read live while scrolling.
    val centred by remember { derivedStateOf { val i = state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > rowPx / 2) 1 else 0; range.first + i % n } }
    val latest by rememberUpdatedState(onChange)
    // Report the number once the wheel comes to rest, not every number it passes (that would fight a turn already under way).
    LaunchedEffect(state) { snapshotFlow { state.isScrollInProgress }.collect { moving -> if (!moving && centred != value) latest(centred) } }
    // Changed from outside (the +5m chips or typing): turn the wheel to it.
    LaunchedEffect(value) { if (value != centred && !state.isScrollInProgress) { val base = state.firstVisibleItemIndex - state.firstVisibleItemIndex % n; state.animateScrollToItem(base + value - range.first) } }
    var typing by remember { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 4.dp)) {
        Box(Modifier.width(72.dp).height(rowH * 3), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxWidth().height(rowH).clip(RoundedCornerShape(12.dp)).background(p.accent.copy(alpha = .12f)))
            androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), state = state, flingBehavior = fling, contentPadding = PaddingValues(vertical = rowH)) {
                items(loops * n) { i ->
                    val v = range.first + i % n
                    val sel = v == centred
                    Box(Modifier.fillMaxWidth().height(rowH).clickable(enabled = sel) { typing = true }.semantics { contentDescription = "$v $unit" }, contentAlignment = Alignment.Center) {
                        Text("%02d".format(v), style = MaterialTheme.typography.headlineMedium.copy(fontWeight = if (sel) FontWeight.Normal else FontWeight.Light),
                            color = if (sel) p.text else p.secondaryText.copy(alpha = .55f))
                    }
                }
            }
            if (typing) {
                var txt by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue("", androidx.compose.ui.text.TextRange(0))) }
                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                var hadFocus by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) { focus.requestFocus() }
                fun commit() { txt.text.toIntOrNull()?.let { onChange(it.coerceIn(range)) }; typing = false }
                Box(Modifier.fillMaxWidth().height(rowH).clip(RoundedCornerShape(12.dp)).background(p.window).border(2.dp, p.accent, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    androidx.compose.foundation.text.BasicTextField(txt, { t -> val d = t.text.filter { it.isDigit() }.takeLast(2); txt = androidx.compose.ui.text.input.TextFieldValue(d, androidx.compose.ui.text.TextRange(d.length)); if (d.length == 2) commit() },
                        Modifier.focusRequester(focus).onFocusChanged { if (it.isFocused) hadFocus = true else if (hadFocus && typing) commit() }.semantics { contentDescription = "Type $unit" },
                        textStyle = MaterialTheme.typography.headlineMedium.copy(color = p.text, textAlign = androidx.compose.ui.text.style.TextAlign.Center), singleLine = true,
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(p.accent),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { commit() }),
                        decorationBox = { inner -> if (txt.text.isEmpty()) Text("%02d".format(value), style = MaterialTheme.typography.headlineMedium, color = p.secondaryText.copy(alpha = .5f)); inner() })
                }
            }
        }
        Text(unit, style = MaterialTheme.typography.labelSmall, color = p.secondaryText)
    }
}

/* ------------------------------------------- stopwatch ------------------------------------------ */

@Composable
private fun StopwatchTab() {
    val context = LocalContext.current
    val meta = remember { context.prefs("stopwatches") }
    var names by remember { mutableStateOf(runCatching { JSONArray(meta.getString("names", "[\"Stopwatch\"]")).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(listOf("Stopwatch"))) }
    var current by rememberSaveable { mutableIntStateOf(meta.getInt("current", 0)) }
    if (current > names.lastIndex) current = 0
    var naming by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().scrollRow().padding(start = 16.dp, end = 16.dp, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            names.forEachIndexed { i, n -> Chip(n, i == current, { current = i; meta.edit().putInt("current", i).apply() }, WonderIcons.Timer) }
            Chip("Add", false, { naming = true }, WonderIcons.Add)
            if (names.size > 1) Chip("Remove", false, {
                context.prefs("stopwatch_" + names[current]).edit().clear().apply()
                names = names - names[current]; current = 0
                meta.edit().putString("names", JSONArray(names).toString()).putInt("current", 0).apply()
            }, WonderIcons.Delete)
        }
        key(names.getOrNull(current)) { StopwatchFace(if (current == 0 && names[0] == "Stopwatch") "stopwatch2" else "stopwatch_" + names[current]) }
    }
    if (naming) InputDialog("New stopwatch", "Name", initial = "Stopwatch ${names.size + 1}", confirm = "Add", onDismiss = { naming = false }) { n ->
        if (n !in names) { names = names + n; current = names.lastIndex; meta.edit().putString("names", JSONArray(names).toString()).putInt("current", current).apply() }
    }
}

@Composable
private fun StopwatchFace(prefsName: String) {
    val context = LocalContext.current
    val prefs = remember(prefsName) { context.prefs(prefsName) }
    val p = wonderPalette()
    // Wall-clock based so it keeps counting while the app is closed.
    var startedAt by remember { mutableLongStateOf(prefs.getLong("startedAt", 0L)) }
    var accumulated by remember { mutableLongStateOf(prefs.getLong("accumulated", 0L)) }
    val laps = remember { mutableStateListOf<Long>().apply { runCatching { val a = JSONArray(prefs.getString("laps", "[]")); for (i in 0 until a.length()) add(a.getLong(i)) } } }
    val running = startedAt > 0
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val visible = rememberIsResumed()
    // Smooth on screen (every frame), nothing at all in the background; the time comes from the clock, so nothing is lost.
    LaunchedEffect(running, visible) { while (running && visible) { withFrameMillis { now = System.currentTimeMillis() } } }
    val elapsed = accumulated + if (running) (now - startedAt).coerceAtLeast(0) else 0
    // Running: the scene races along in green. Stopped part way: it holds still and greys a little, waiting.
    SceneMoodEffect(when { running -> SceneMood(hue = 132f, energy = 2.2f, glyphs = listOf("⏱", "▶", "•", "·")); elapsed > 0 -> SceneMood(energy = .25f, hush = .3f, glyphs = listOf("⏸", "•")); else -> SceneMood() })
    // The gears race while it runs, a fast hand sweeps the face, and every lap flashes the dial.
    SceneFeedScope()
    SideEffect { SceneFeed.active = running }
    var lapsSeen by remember { mutableIntStateOf(laps.size) }
    LaunchedEffect(laps.size) { if (laps.size > lapsSeen) SceneFeed.beat(); lapsSeen = laps.size }
    fun persist() { prefs.edit().putLong("startedAt", startedAt).putLong("accumulated", accumulated).putString("laps", JSONArray(laps.toList()).toString()).apply() }
    Column(Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(24.dp))
        Text(hms(elapsed, tenths = true), style = MaterialTheme.typography.displayLarge.copy(fontWeight = FontWeight.Light, fontFamily = FontFamily.Monospace, fontSize = 64.sp), textAlign = TextAlign.Center)
        val lastLap = elapsed - (laps.lastOrNull() ?: 0L)
        if (laps.isNotEmpty()) Text("Lap ${laps.size + 1}: ${hms(lastLap, true)}", color = p.secondaryText, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            BigRound(if (running) "Lap" else "Reset", enabled = running || elapsed > 0, color = p.window, textColor = p.text) {
                if (running) laps.add(elapsed) else { accumulated = 0; laps.clear() }
                persist()
            }
            BigRound(if (running) "Stop" else "Start", color = if (running) Color(0xFFE5483C) else Color(0xFF2E9E44), textColor = Color.White) {
                if (running) { accumulated += System.currentTimeMillis() - startedAt; startedAt = 0 } else startedAt = System.currentTimeMillis()
                now = System.currentTimeMillis(); persist()
            }
        }
        Spacer(Modifier.height(24.dp))
        if (laps.isNotEmpty()) {
            val splits = laps.mapIndexed { i, t -> t - (if (i == 0) 0 else laps[i - 1]) }
            val best = splits.minOrNull(); val worst = splits.maxOrNull()
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                val rows = splits.indices.reversed().toList()
                itemsIndexed(rows) { pos, i ->
                    Row(Modifier.panelItem(pos, rows.size).padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text("Lap ${i + 1}", Modifier.weight(1f), color = when { splits.size > 1 && splits[i] == best -> p.success; splits.size > 1 && splits[i] == worst -> p.danger; else -> p.text })
                        Text(hms(splits[i], true), fontFamily = FontFamily.Monospace)
                        Text("   " + hms(laps[i], true), fontFamily = FontFamily.Monospace, color = p.secondaryText)
                    }
                }
            }
        }
    }
}

@Composable
private fun BigRound(text: String, color: Color, textColor: Color, enabled: Boolean = true, onClick: () -> Unit) {
    val p = wonderPalette()
    Box(Modifier.size(92.dp).clip(CircleShape).background(Brush.verticalGradient(listOf(color.lighten(.3f), color, color.darken(.12f))))
        .border(1.dp, p.panelBorder, CircleShape).clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(text, color = textColor.copy(alpha = if (enabled) 1f else .4f), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
    }
}

/* ------------------------------------------ ringing screen --------------------------------------- */

class RingActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val kind = intent.getStringExtra(Clocks.EXTRA_KIND) ?: "alarm"
        val id = intent.getIntExtra(Clocks.EXTRA_ID, 0)
        val label = intent.getStringExtra("label") ?: "Alarm"
        val alarm = if (kind == "alarm") Clocks.alarms(this).find { it.id == id } else null
        fun stop() { Clocks.stopRinging(this, kind, id); RingService.stop(this); finish() }
        setContent {
            WonderTheme {
                val now = tickingNow()
                val c = rememberPlayerChrome()
                var solving by remember { mutableStateOf(false) }
                // Dismissed from the notification (or anywhere else): close this screen too.
                LaunchedEffect(now) { if (RingService.ringing == null) finish() }
                Box(Modifier.fillMaxSize().viewerBackdrop(c)) {
                    Column(Modifier.fillMaxSize().systemBarsPadding().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceEvenly) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            AquaClockFace(now, Modifier.size(200.dp))
                            Spacer(Modifier.height(20.dp))
                            Text(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(now)), color = c.ink,
                                style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.Light))
                            Text(label, color = c.ink.copy(alpha = .85f), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                            alarm?.note?.takeIf { it.isNotBlank() }?.let { n ->
                                Spacer(Modifier.height(8.dp))
                                Text(n, color = c.ink.copy(alpha = .7f), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                            }
                        }
                        if (solving) SumPuzzle(c, onSolved = { stop() }, onCancel = { solving = false })
                        else Column(Modifier.fillMaxWidth().widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            if (kind == "alarm" && (alarm?.snoozeMinutes ?: 10) > 0) Box(Modifier.fillMaxWidth().height(64.dp).mediaGlass(c, 32.dp).clickable {
                                Clocks.stopRinging(this@RingActivity, kind, id); RingService.stop(this@RingActivity)
                                Clocks.snooze(this@RingActivity, id, alarm?.label ?: "", alarm?.snoozeMinutes ?: 10)
                                finish()
                            }, contentAlignment = Alignment.Center) {
                                Text("Snooze ${alarm?.snoozeMinutes ?: 10} min", color = c.ink, style = MaterialTheme.typography.titleLarge)
                            }
                            Box(Modifier.fillMaxWidth().height(64.dp).shadow(10.dp, RoundedCornerShape(32.dp)).clip(RoundedCornerShape(32.dp)).background(Brush.verticalGradient(c.gel))
                                .border(1.dp, Color.White.copy(alpha = .5f), RoundedCornerShape(32.dp)).clickable { if (alarm?.puzzle == true) solving = true else stop() }, contentAlignment = Alignment.Center) {
                                Text(if (kind == "timer") "Stop" else if (alarm?.puzzle == true) "Dismiss: solve a sum" else "Dismiss", color = Color.White, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A sum to solve before the alarm stops: big keys; a wrong answer shakes and gives a new sum. */
@Composable
private fun SumPuzzle(c: PlayerChrome, onSolved: () -> Unit, onCancel: () -> Unit) {
    fun make() = (12..49).random().let { a -> (11..49).random().let { b -> if ((0..1).random() == 0) Triple(a, b, '+') else Triple(maxOf(a, b) + 20, minOf(a, b), '−') } }
    var sum by remember { mutableStateOf(make()) }
    var typed by remember { mutableStateOf("") }
    var wrong by remember { mutableIntStateOf(0) }
    val shake = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(wrong) { if (wrong > 0) { for (x in listOf(18f, -14f, 10f, -6f, 0f)) shake.animateTo(x, androidx.compose.animation.core.tween(50)) } }
    val answer = if (sum.third == '+') sum.first + sum.second else sum.first - sum.second
    Column(Modifier.widthIn(max = 420.dp).fillMaxWidth().mediaGlass(c, 24.dp, hud = true).padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("${sum.first} ${sum.third} ${sum.second} = ${typed.ifEmpty { "?" }}", Modifier.graphicsLayer { translationX = shake.value }, color = c.ink, style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold))
        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "OK")).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { k ->
                    Box(Modifier.size(76.dp, 54.dp).clip(RoundedCornerShape(14.dp)).background(if (k == "OK") Brush.verticalGradient(c.gel) else Brush.verticalGradient(listOf(Color.White.copy(alpha = .16f), Color.White.copy(alpha = .06f))))
                        .clickable {
                            when (k) {
                                "⌫" -> typed = typed.dropLast(1)
                                "OK" -> if (typed.toIntOrNull() == answer) onSolved() else { wrong++; typed = ""; sum = make() }
                                else -> if (typed.length < 3) typed += k
                            }
                        }, contentAlignment = Alignment.Center) { Text(k, color = c.ink, style = MaterialTheme.typography.titleLarge) }
                }
            }
        }
        TextButton(onClick = onCancel) { Text("Back", color = c.ink.copy(alpha = .8f)) }
    }
}

/** Brings alarms over from the phone's Clock app: the next one directly, or all of them by reading its list. */
@Composable
private fun ImportFromClock(existing: List<Alarm>, onDismiss: () -> Unit, onImport: (List<FoundAlarm>) -> Unit) {
    val context = LocalContext.current
    val p = wonderPalette()
    val resumed = rememberIsResumed()
    val clock = remember { ClockImport.clockApp(context) }
    val clockName = remember(clock) { clock?.let { runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(it, 0)).toString() }.getOrNull() } ?: "Clock" }
    var next by remember { mutableStateOf(ClockImport.nextSystemAlarm(context)) }
    var reader by remember { mutableStateOf(SpecialAccess.granted(context, SpecialAccess.Kind.ACCESSIBILITY, ClockReader::class.java)) }
    var guide by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(resumed) {
        if (!resumed) return@LaunchedEffect
        reader = SpecialAccess.granted(context, SpecialAccess.Kind.ACCESSIBILITY, ClockReader::class.java)
        next = ClockImport.nextSystemAlarm(context)
        chosen = chosen + ClockImport.found.keys
    }
    val found = ClockImport.found.values.sortedBy { it.hour * 60 + it.minute }
    fun fmt(f: FoundAlarm) = java.time.LocalTime.of(f.hour, f.minute).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
    WonderDialog(onDismissRequest = onDismiss, title = { Text("Bring alarms from $clockName") }, text = {
        Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (found.isEmpty()) {
                next?.let { (f, from) ->
                    Panel(title = "Next alarm") {
                        ListRow(fmt(f), subtitle = "Set in $from", icon = WonderIcons.Alarm, tint = Color(0xFFE5483C), trailing = {
                            TextButton(enabled = existing.none { it.hour == f.hour && it.minute == f.minute }, onClick = { onImport(listOf(f)) }) { Text("Import") }
                        })
                    }
                }
                Text("To bring over every alarm, Timepiece reads the list in $clockName while you scroll it. It only reads clock apps, only during this import, and keeps nothing else.",
                    style = MaterialTheme.typography.bodyMedium)
                Panel {
                    ListRow("1. Turn on “Timepiece alarm import”", subtitle = if (reader) "On" else "An accessibility switch Android asks you to allow", icon = WonderIcons.Accessibility, tint = Color(0xFF1E7FE8), chevron = !reader,
                        trailing = if (reader) ({ Icon(WonderIcons.CheckCircle, null, tint = p.success) }) else null, onClick = { if (!reader) guide = true })
                    PanelDivider()
                    ListRow("2. Open $clockName and scroll through your alarms", subtitle = "Then come back here", icon = WonderIcons.OpenInNew, tint = Color(0xFF2E9E44), chevron = true,
                        onClick = { if (!reader) guide = true else { ClockImport.start(); ClockImport.openClockAlarms(context, clock) } })
                }
            } else {
                Text("Found ${found.size} alarm${if (found.size == 1) "" else "s"} in $clockName. Choose which to bring over.", style = MaterialTheme.typography.bodyMedium)
                Panel {
                    found.forEachIndexed { i, f ->
                        if (i > 0) PanelDivider()
                        val dup = existing.any { it.hour == f.hour && it.minute == f.minute && it.days == f.days }
                        ListRow(fmt(f) + if (f.label.isNotBlank()) "  ·  ${f.label}" else "",
                            subtitle = (if (f.days == 0) "Once" else if (f.days == 0x7F) "Every day" else repeatText(f.days)) + (if (!f.enabled) " · off" else "") + if (dup) " · already in Timepiece" else "",
                            trailing = { Checkbox(f.key in chosen && !dup, { on -> chosen = if (on) chosen + f.key else chosen - f.key }, enabled = !dup) })
                    }
                }
                TextButton(onClick = { ClockImport.start(); ClockImport.openClockAlarms(context, clock) }) { Text("Scan again") }
                Text("Afterwards you can turn off $clockName in Control Room, so only Timepiece rings.", style = MaterialTheme.typography.bodySmall, color = p.secondaryText)
            }
        }
    }, confirmButton = {
        if (found.isNotEmpty()) TextButton(enabled = found.any { it.key in chosen }, onClick = { onImport(found.filter { it.key in chosen }) }) { Text("Import ${found.count { it.key in chosen }}") }
        else TextButton(onClick = onDismiss) { Text("Close") }
    }, dismissButton = if (found.isNotEmpty()) ({ TextButton(onClick = onDismiss) { Text("Cancel") } }) else null)
    if (guide) AccessGuide(SpecialAccess.Kind.ACCESSIBILITY, "Turn on “Timepiece alarm import”. It reads the alarm list in your Clock app only while you're importing, and nothing else.",
        onDismiss = { guide = false }, component = ClockReader::class.java, onGranted = { reader = true })
}

private fun repeatText(days: Int) = java.time.DayOfWeek.entries.filter { days and (1 shl (it.value - 1)) != 0 }.joinToString(", ") { it.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()) }

/** 24 hour clock: follows the phone, or forced on or off in Timepiece's settings. */
fun clockIs24(c: Context): Boolean = when (c.getSharedPreferences("timepiece", Context.MODE_PRIVATE).getInt("hours", 0)) { 24 -> true; 12 -> false; else -> android.text.format.DateFormat.is24HourFormat(c) }

/** A new alarm starts from the defaults chosen in Settings. */
fun newAlarm(c: Context, id: Int): Alarm {
    val tp = c.getSharedPreferences("timepiece", Context.MODE_PRIVATE)
    return Alarm(id = id, hour = tp.getInt("defHour", 7), minute = tp.getInt("defMinute", 0), vibrate = tp.getBoolean("defVibrate", true), snoozeMinutes = tp.getInt("defSnooze", 10), gradual = tp.getBoolean("defGradual", false), puzzle = tp.getBoolean("defPuzzle", false))
}


/**
 * Timers: calm blue while there is plenty of time, turning through purple and pink to red as the nearest timer runs out, quicker and
 * breathing in the last seconds, and a red flash when one has finished. The colour moves in small steps so it glides.
 */
internal fun timerMood(timers: List<CountdownTimer>, now: Long): SceneMood {
    val running = timers.filter { it.running }
    if (running.isEmpty()) return SceneMood(hue = 200f, energy = if (timers.isEmpty()) 1f else .5f, glyphs = listOf("⏳", "•", "·"))
    running.filter { it.remaining(now) == 0L }.maxByOrNull { it.endAt }?.let { t ->
        // Just finished: a red flash. Finished a while ago and left on screen: a calm red, so it doesn't flash at you forever.
        return if (now - t.endAt < 120_000L) SceneMood(hue = 0f, tint = android.graphics.Color.argb(160, 235, 40, 40), energy = 3f, pulse = 1f, glyphs = listOf("!", "⏰", "✸"))
        else SceneMood(hue = 0f, tint = android.graphics.Color.argb(80, 220, 70, 70), energy = .6f, glyphs = listOf("✓", "•"))
    }
    val t = running.minBy { it.remaining(now) }
    val left = t.remaining(now)
    val q = ((1f - left.toFloat() / t.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f) * 40f).toInt() / 40f
    val lastSeconds = left <= 10_000L
    return SceneMood(
        level = (left.toFloat() / t.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f),
        hue = 200f + 160f * q,
        tint = android.graphics.Color.argb((20 + q * q * 140).toInt(), 230, 50, 50),
        energy = 1f + 1.7f * q,
        pulse = if (lastSeconds) 1f else if (q > .8f) (q - .8f) * 3f else 0f,
        glyphs = when { q < .5f -> listOf("⏳", "•", "·"); q < .85f -> listOf("⏳", "!", "•"); else -> listOf("!", "⏰", "!") },
    )
}

/**
 * Alarms: in the last hour before the next alarm the scene warms like a sunrise; at night with an alarm set it goes a quiet
 * midnight blue with moons and stars; with no alarm on it is the usual scene.
 */
internal fun alarmMood(alarms: List<Alarm>, now: Long): SceneMood {
    val next = alarms.filter { it.enabled }.minOfOrNull { nextTrigger(it, now) } ?: return SceneMood()
    val until = next - now
    val hour = java.time.LocalTime.now().hour
    return when {
        until in 0..3_600_000L -> { val k = 1f - until / 3_600_000f
            SceneMood(hue = 210f - 175f * k, tint = android.graphics.Color.argb((40 + 90 * k).toInt(), 255, 165, 70), energy = 1f + k, glyphs = listOf("☀", "✦", "⏰", "•")) }
        until < 12 * 3_600_000L && (hour >= 20 || hour < 6) -> SceneMood(hue = 245f, tint = android.graphics.Color.argb(70, 70, 70, 160), energy = .5f, glyphs = listOf("☾", "z", "✦", "·"))
        else -> SceneMood(glyphs = listOf("⏰", "12", "3", "6", "9", "•"))
    }
}
