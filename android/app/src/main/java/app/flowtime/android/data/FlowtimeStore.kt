package app.flowtime.android.data

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.flowtime.android.alarm.TimerAlarmService
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

class FlowtimeStore(application: Application) : AndroidViewModel(application) {
    private val preferences = application.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val zone: ZoneId get() = ZoneId.systemDefault()

    val tasks = mutableStateListOf<FlowTask>()
    val events = mutableStateListOf<FlowEvent>()
    val categories = mutableStateListOf<String>()
    val focusSessions = mutableStateListOf<FocusSession>()
    val remainingByTask = mutableStateMapOf<String, Int>()

    var selectedDay by mutableLongStateOf(LocalDate.now().toEpochDay())
    var darkTheme by mutableStateOf(true)
    var timerEndAlert by mutableStateOf(TimerEndAlert.CLASSIC)
        private set
    var selectedTaskId by mutableStateOf<String?>(null)
        private set
    var timerRunning by mutableStateOf(false)
        private set
    var timerRinging by mutableStateOf(false)
        private set
    var timerRemainingSeconds by mutableIntStateOf(0)
        private set
    var timerOvertimeSeconds by mutableIntStateOf(0)
        private set
    var timerEstimateReached by mutableStateOf(false)
        private set
    private var timerTargetSeconds = 0
    private var timerEndAtMillis: Long? = null
    private var activeFocusStartedAtMillis: Long? = null
    private var tickJob: Job? = null

    init {
        restore()
        synchronizeTaskTimers()
        reconcileTimer()
    }

    val activeTasks: List<FlowTask> get() = tasks.filterNot { it.done }
    val hasOvertimeTask: Boolean get() = timerEstimateReached && selectedTaskId != null
    val totalFocusSeconds: Int
        get() = focusSessions.sumOf { it.durationSeconds.coerceAtLeast(0) } + activeFocusElapsedSeconds()

    fun setTheme(dark: Boolean) {
        darkTheme = dark
        persist()
    }

    fun setTimerAlert(alert: TimerEndAlert) {
        timerEndAlert = alert
        persist()
        if (timerRunning && !timerEstimateReached) startTimerService()
    }

    fun addCategory(rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty() || categories.any { it.equals(name, true) }) return
        categories += name
        categories.sortWith(String.CASE_INSENSITIVE_ORDER)
        persist()
    }

    fun deleteCategory(category: String) {
        if (category !in categories) return
        categories.remove(category)
        if (categories.isEmpty()) categories += "Uncategorized"
        tasks.replaceAll { task -> if (task.category == category) task.copy(category = null) else task }
        events.replaceAll { event -> if (event.category == category) event.copy(category = categories.first()) else event }
        focusSessions.replaceAll { session -> if (session.category == category) session.copy(category = null) else session }
        persist()
    }

    fun addTask(title: String, estimateMinutes: Int, category: String?, priority: TaskPriority, scheduledDay: Long) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        val task = FlowTask(
            title = cleanTitle,
            estimateMinutes = estimateMinutes.coerceIn(1, 1439),
            category = normalizeCategory(category),
            priority = priority,
            scheduledDay = scheduledDay
        )
        tasks.add(0, task)
        remainingByTask[task.id] = task.estimateMinutes * 60
        persist()
    }

    fun updateTask(updated: FlowTask) {
        val index = tasks.indexOfFirst { it.id == updated.id }
        if (index < 0 || updated.title.trim().isEmpty()) return
        val old = tasks[index]
        val clean = updated.copy(
            title = updated.title.trim(),
            estimateMinutes = updated.estimateMinutes.coerceIn(1, 1439),
            category = normalizeCategory(updated.category)
        )
        tasks[index] = clean
        val oldTarget = old.estimateMinutes * 60
        val newTarget = clean.estimateMinutes * 60
        val oldRemaining = remainingFor(old)
        val adjusted = (newTarget - (oldTarget - oldRemaining).coerceAtLeast(0)).coerceAtLeast(0)
        if (clean.done) {
            remainingByTask.remove(clean.id)
            persist()
            return
        }
        remainingByTask[clean.id] = if (adjusted == 0) newTarget else adjusted
        if (selectedTaskId == clean.id) {
            timerTargetSeconds = newTarget
            timerRemainingSeconds = remainingByTask[clean.id] ?: newTarget
            if (timerRunning && !timerEstimateReached) {
                timerEndAtMillis = System.currentTimeMillis() + timerRemainingSeconds * 1000L
                startTimerService()
            }
        }
        persist()
    }

    fun toggleTask(task: FlowTask) {
        val index = tasks.indexOfFirst { it.id == task.id }
        if (index < 0) return
        if (!tasks[index].done) {
            finishTask(tasks[index])
            return
        }
        val next = tasks[index].copy(done = false, completedAtMillis = null)
        tasks[index] = next
        remainingByTask[next.id] = next.estimateMinutes * 60
        persist()
    }

    fun finishTask(task: FlowTask) {
        val index = tasks.indexOfFirst { it.id == task.id }
        if (index < 0 || tasks[index].done) return
        if (selectedTaskId == task.id) {
            reconcileTimer()
            if (timerRunning) commitActiveFocusSegment()
            timerRunning = false
            timerRinging = false
            timerEstimateReached = false
            timerOvertimeSeconds = 0
            timerEndAtMillis = null
            activeFocusStartedAtMillis = null
            selectedTaskId = null
            timerTargetSeconds = 0
            timerRemainingSeconds = 0
            remainingByTask.remove(task.id)
            stopTicker()
            stopTimerService()
        } else {
            remainingByTask.remove(task.id)
        }
        tasks[index] = tasks[index].copy(done = true, completedAtMillis = System.currentTimeMillis())
        persist()
    }

    fun deleteTask(task: FlowTask) {
        removeTimer(task.id)
        tasks.removeAll { it.id == task.id }
        persist()
    }

    fun addEvent(startDay: Long, endDay: Long, category: String) {
        val clean = category.trim()
        if (clean.isEmpty()) return
        val end = endDay.coerceAtLeast(startDay)
        events += FlowEvent(startDay = startDay, endDay = end, category = clean)
        if (categories.none { it.equals(clean, true) }) categories += clean
        persist()
    }

    fun deleteEvent(event: FlowEvent) {
        events.removeAll { it.id == event.id }
        persist()
    }

    fun eventsOn(day: Long): List<FlowEvent> = events.filter { it.occurs(day) }.sortedBy { it.startDay }

    fun remainingFor(task: FlowTask): Int {
        val target = task.estimateMinutes * 60
        return if (selectedTaskId == task.id) timerRemainingSeconds.coerceIn(0, target)
        else (remainingByTask[task.id] ?: target).coerceIn(0, target)
    }

    fun isRunning(task: FlowTask): Boolean = timerRunning && selectedTaskId == task.id

    fun overtimeFor(task: FlowTask): Int =
        if (selectedTaskId == task.id && timerEstimateReached) timerOvertimeSeconds else 0

    fun toggleTimer(task: FlowTask) {
        if (task.done) return
        if (isRunning(task)) pauseTimer() else startTimer(task)
    }

    fun resetTimer(task: FlowTask) {
        if (selectedTaskId == task.id) {
            reconcileTimer()
            if (timerRunning) commitActiveFocusSegment()
            timerRunning = false
            timerRinging = false
            timerEstimateReached = false
            timerOvertimeSeconds = 0
            timerEndAtMillis = null
            activeFocusStartedAtMillis = null
            timerTargetSeconds = task.estimateMinutes * 60
            timerRemainingSeconds = timerTargetSeconds
            stopTimerService()
            stopTicker()
        }
        remainingByTask[task.id] = task.estimateMinutes * 60
        persist()
    }

    private fun startTimer(task: FlowTask) {
        if (timerRunning) pauseTimer()
        selectedTaskId?.let { remainingByTask[it] = timerRemainingSeconds }
        val target = task.estimateMinutes * 60
        var remaining = remainingByTask[task.id] ?: target
        if (remaining <= 0 || remaining > target) remaining = target
        selectedTaskId = task.id
        timerTargetSeconds = target
        timerRemainingSeconds = remaining
        val startedAt = System.currentTimeMillis()
        timerEndAtMillis = startedAt + remaining * 1000L
        activeFocusStartedAtMillis = startedAt
        timerRunning = true
        timerRinging = false
        timerEstimateReached = false
        timerOvertimeSeconds = 0
        remainingByTask[task.id] = remaining
        startTicker()
        startTimerService()
        persist()
    }

    private fun pauseTimer() {
        reconcileTimer()
        if (timerEstimateReached) return
        if (!timerRunning) return
        commitActiveFocusSegment()
        timerRunning = false
        timerEndAtMillis = null
        selectedTaskId?.let { remainingByTask[it] = timerRemainingSeconds }
        stopTicker()
        stopTimerService()
        persist()
    }

    fun reconcileTimer() {
        if (!timerRunning) return
        val end = timerEndAtMillis ?: return
        val now = System.currentTimeMillis()
        val remaining = ((end - now + 999) / 1000).toInt().coerceAtLeast(0)
        timerRemainingSeconds = remaining
        selectedTaskId?.let { remainingByTask[it] = remaining }
        if (remaining == 0) {
            timerOvertimeSeconds = ((now - end).coerceAtLeast(0L) / 1_000L).toInt()
            if (!timerEstimateReached) {
                timerEstimateReached = true
                timerRinging = true
                persist()
            }
        }
    }

    fun reconcileAlarmState() {
        // An app update, force-stop, or OEM process cleanup can remove the foreground alarm
        // notification while the persisted state still says it is ringing. Without this check,
        // every Focus control remains disabled with no notification available to dismiss it.
        if (timerRinging && !TimerAlarmService.hasActiveNotification(getApplication())) {
            stopAlarm()
        }
    }

    fun stopAlarm() {
        // Reconcile first on a cold notification launch so overtime starts at the estimate,
        // even if the activity was not alive when the alarm began.
        reconcileTimer()
        timerRinging = false
        if (timerEstimateReached && timerRunning) {
            stopTimerService()
            persist()
            return
        }
        val selected = selectedTaskId?.let { id -> tasks.firstOrNull { it.id == id } }
        if (selected != null && !selected.done) {
            remainingByTask[selected.id] = selected.estimateMinutes * 60
            timerRemainingSeconds = selected.estimateMinutes * 60
        } else {
            selectedTaskId = null
            timerTargetSeconds = 0
            timerRemainingSeconds = 0
        }
        timerEstimateReached = false
        timerOvertimeSeconds = 0
        activeFocusStartedAtMillis = null
        stopTimerService()
        persist()
    }

    private fun removeTimer(taskId: String) {
        remainingByTask.remove(taskId)
        if (selectedTaskId != taskId) return
        if (timerRunning) commitActiveFocusSegment()
        timerRunning = false
        timerRinging = false
        timerEstimateReached = false
        timerOvertimeSeconds = 0
        selectedTaskId = null
        timerTargetSeconds = 0
        timerRemainingSeconds = 0
        timerEndAtMillis = null
        activeFocusStartedAtMillis = null
        stopTicker()
        stopTimerService()
    }

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = viewModelScope.launch {
            while (isActive && timerRunning) {
                reconcileTimer()
                delay(250)
            }
        }
    }

    private fun stopTicker() {
        tickJob?.cancel()
        tickJob = null
    }

    private fun startTimerService() {
        val end = timerEndAtMillis ?: return
        val taskTitle = tasks.firstOrNull { it.id == selectedTaskId }?.title ?: "Focus timer"
        val intent = TimerAlarmService.scheduleIntent(getApplication(), end, taskTitle, timerEndAlert)
        ContextCompat.startForegroundService(getApplication(), intent)
    }

    private fun stopTimerService() {
        getApplication<Application>().startService(TimerAlarmService.stopIntent(getApplication()))
    }

    fun focusSecondsBetween(startMillis: Long, endMillis: Long): Int {
        val saved = focusSessions.sumOf { sessionSecondsBetween(it, startMillis, endMillis) }
        return saved + activeFocusSecondsBetween(startMillis, endMillis)
    }

    fun focusByCategory(startMillis: Long, endMillis: Long): Map<String, Int> {
        val totals = mutableMapOf<String, Int>()
        focusSessions.forEach { session ->
            val seconds = sessionSecondsBetween(session, startMillis, endMillis)
            if (seconds > 0) {
                val category = session.category?.takeIf(String::isNotBlank) ?: "Other"
                totals[category] = (totals[category] ?: 0) + seconds
            }
        }
        val activeSeconds = activeFocusSecondsBetween(startMillis, endMillis)
        if (activeSeconds > 0) {
            val category = tasks.firstOrNull { it.id == selectedTaskId }?.category
                ?.takeIf(String::isNotBlank) ?: "Other"
            totals[category] = (totals[category] ?: 0) + activeSeconds
        }
        return totals
    }

    private fun commitActiveFocusSegment(endMillis: Long = System.currentTimeMillis()) {
        val startedAt = activeFocusStartedAtMillis ?: return
        val cappedEnd = if (timerEstimateReached) {
            endMillis.coerceAtLeast(startedAt)
        } else {
            min(endMillis, timerEndAtMillis ?: endMillis).coerceAtLeast(startedAt)
        }
        val durationSeconds = ((cappedEnd - startedAt) / 1_000L).toInt()
        if (durationSeconds > 0) {
            val taskIndex = tasks.indexOfFirst { it.id == selectedTaskId }
            if (taskIndex >= 0) {
                tasks[taskIndex] = tasks[taskIndex].copy(
                    focusedSeconds = tasks[taskIndex].focusedSeconds + durationSeconds
                )
            }
            focusSessions += FocusSession(
                startedAtMillis = startedAt,
                completedAtMillis = cappedEnd,
                durationSeconds = durationSeconds,
                category = tasks.firstOrNull { it.id == selectedTaskId }?.category
            )
        }
        activeFocusStartedAtMillis = null
    }

    private fun activeFocusElapsedSeconds(): Int {
        // Reading the observable countdown makes Insights recompose once per second while
        // the segment itself remains derived from wall-clock time for background accuracy.
        if (timerRemainingSeconds < 0) return 0
        if (!timerRunning) return 0
        val startedAt = activeFocusStartedAtMillis ?: return 0
        val now = System.currentTimeMillis()
        val end = if (timerEstimateReached) now else min(now, timerEndAtMillis ?: now)
        return ((end - startedAt).coerceAtLeast(0L) / 1_000L).toInt()
    }

    private fun activeFocusSecondsBetween(startMillis: Long, endMillis: Long): Int {
        if (timerRemainingSeconds < 0) return 0
        if (!timerRunning || endMillis <= startMillis) return 0
        val segmentStart = activeFocusStartedAtMillis ?: return 0
        val now = System.currentTimeMillis()
        val segmentEnd = if (timerEstimateReached) now else min(now, timerEndAtMillis ?: now)
        val overlap = min(segmentEnd, endMillis) - max(segmentStart, startMillis)
        return (overlap.coerceAtLeast(0L) / 1_000L).toInt()
    }

    private fun sessionSecondsBetween(session: FocusSession, startMillis: Long, endMillis: Long): Int {
        if (endMillis <= startMillis || session.durationSeconds <= 0) return 0
        val sessionEnd = session.completedAtMillis
        val sessionStart = session.startedAtMillis
            ?: (sessionEnd - session.durationSeconds * 1_000L)
        val overlap = min(sessionEnd, endMillis) - max(sessionStart, startMillis)
        if (overlap <= 0L) return 0
        val sessionMillis = (sessionEnd - sessionStart).coerceAtLeast(1L)
        if (overlap >= sessionMillis) return session.durationSeconds
        return (session.durationSeconds.toLong() * overlap / sessionMillis).toInt()
    }

    fun updateSession(session: FocusSession) {
        val index = focusSessions.indexOfFirst { it.id == session.id }
        if (index < 0) return
        focusSessions[index] = session.copy(durationSeconds = session.durationSeconds.coerceAtLeast(1))
        persist()
    }

    fun deleteSession(session: FocusSession) {
        focusSessions.removeAll { it.id == session.id }
        persist()
    }

    fun exportJson(): String = archiveJson().toString(2)

    fun importJson(raw: String) {
        val root = JSONObject(raw)
        require(root.optInt("formatVersion", 1) == 1) { "This backup version is not supported." }
        restoreFromArchive(root)
        persist()
    }

    private fun persist() {
        preferences.edit { putString(ARCHIVE_KEY, archiveJson().toString()) }
    }

    private fun restore() {
        val raw = preferences.getString(ARCHIVE_KEY, null)
        if (raw != null) {
            runCatching { restoreFromArchive(JSONObject(raw)) }.onSuccess { return }
        }
        categories.addAll(listOf("Work", "Personal", "Focus time"))
        tasks.addAll(
            listOf(
                FlowTask(id = "t1", title = "Review project brief", estimateMinutes = 10),
                FlowTask(id = "t2", title = "Book dentist", estimateMinutes = 5),
                FlowTask(id = "t3", title = "Prepare weekly notes", estimateMinutes = 30)
            )
        )
        persist()
    }

    private fun synchronizeTaskTimers() {
        val activeIds = activeTasks.mapTo(mutableSetOf()) { it.id }
        remainingByTask.keys.toList().filterNot(activeIds::contains).forEach(remainingByTask::remove)
        activeTasks.forEach { remainingByTask.putIfAbsent(it.id, it.estimateMinutes * 60) }
    }

    private fun normalizeCategory(value: String?): String? {
        val clean = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return categories.firstOrNull { it.equals(clean, true) } ?: clean.also { categories += it }
    }

    private fun archiveJson(): JSONObject {
        val formatter = DateTimeFormatter.ISO_INSTANT
        // Match Foundation's ISO-8601 JSON dates so backups move cleanly between Android and iPhone.
        fun instant(millis: Long) = formatter.format(Instant.ofEpochSecond(millis / 1000))
        fun dayInstant(day: Long) = instant(LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli())

        return JSONObject().apply {
            put("formatVersion", 1)
            put("exportedAt", instant(System.currentTimeMillis()))
            put("appVersion", "2.0.0")
            put("selectedCalendarDate", dayInstant(selectedDay))
            put("categories", JSONArray(categories))
            put("tasks", JSONArray().apply {
                tasks.forEach { task ->
                    put(JSONObject().apply {
                        put("id", task.id)
                        put("title", task.title)
                        put("estimate", task.estimateMinutes)
                        put("done", task.done)
                        put("completedAt", task.completedAtMillis?.let(::instant) ?: JSONObject.NULL)
                        put("actualFocusSeconds", task.focusedSeconds)
                        put("category", task.category ?: JSONObject.NULL)
                        put("priority", task.priority.label)
                        put("scheduledAt", dayInstant(task.scheduledDay))
                    })
                }
            })
            put("calendarEvents", JSONArray().apply {
                events.forEach { event ->
                    put(JSONObject().apply {
                        put("id", event.id)
                        put("title", event.category)
                        put("startsAt", dayInstant(event.startDay))
                        put("endsAt", dayInstant(event.endDay + 1))
                        put("category", event.category)
                        put("isAllDay", true)
                    })
                }
            })
            put("insights", JSONObject().apply {
                put("totalFocusSeconds", totalFocusSeconds)
                put("focusSessions", JSONArray().apply {
                    focusSessions.forEach { session ->
                        put(JSONObject().apply {
                            put("id", session.id)
                            put("startedAt", session.startedAtMillis?.let(::instant) ?: JSONObject.NULL)
                            put("completedAt", instant(session.completedAtMillis))
                            put("durationSeconds", session.durationSeconds)
                            put("category", session.category ?: JSONObject.NULL)
                        })
                    }
                })
            })
            put("timer", JSONObject().apply {
                put("selectedTaskId", selectedTaskId ?: JSONObject.NULL)
                put("isRunning", timerRunning)
                put("isRinging", timerRinging)
                put("estimateReached", timerEstimateReached)
                put("targetSeconds", timerTargetSeconds)
                put("remainingSeconds", timerRemainingSeconds)
                put("overtimeSeconds", timerOvertimeSeconds)
                put("scheduledEndDate", timerEndAtMillis?.let(::instant) ?: JSONObject.NULL)
                put("focusStartedAt", activeFocusStartedAtMillis?.let(::instant) ?: JSONObject.NULL)
                put("remainingSecondsByTask", JSONObject(remainingByTask.toMap()))
            })
            put("settings", JSONObject().apply {
                put("appearance", if (darkTheme) "Dark" else "Light")
                put("timerEndAlert", timerEndAlert.storedName)
            })
        }
    }

    private fun restoreFromArchive(root: JSONObject) {
        fun parseInstant(value: String?): Long? = value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        fun parseDay(value: String?): Long = parseInstant(value)?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toEpochDay() }
            ?: LocalDate.now().toEpochDay()
        fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

        categories.clear()
        root.optJSONArray("categories")?.let { array ->
            repeat(array.length()) { index -> array.optString(index).takeIf(String::isNotBlank)?.let(categories::add) }
        }
        if (categories.isEmpty()) categories += "Uncategorized"

        tasks.clear()
        root.optJSONArray("tasks")?.let { array ->
            repeat(array.length()) { index ->
                val item = array.getJSONObject(index)
                val scheduledDay = parseDay(item.optString("scheduledAt"))
                val done = item.optBoolean("done", false)
                val completedAt = parseInstant(item.nullableString("completedAt"))
                    ?: if (done) {
                        LocalDate.ofEpochDay(scheduledDay).atStartOfDay(zone).toInstant().toEpochMilli()
                    } else null
                tasks += FlowTask(
                    id = item.optString("id", UUID.randomUUID().toString()),
                    title = item.optString("title", "Task"),
                    estimateMinutes = item.optInt("estimate", 25).coerceIn(1, 1439),
                    done = done,
                    completedAtMillis = completedAt,
                    focusedSeconds = item.optInt("actualFocusSeconds", 0).coerceAtLeast(0),
                    category = item.nullableString("category"),
                    priority = TaskPriority.from(item.optString("priority")),
                    scheduledDay = scheduledDay
                )
            }
        }

        events.clear()
        root.optJSONArray("calendarEvents")?.let { array ->
            repeat(array.length()) { index ->
                val item = array.getJSONObject(index)
                val start = parseDay(item.optString("startsAt"))
                val exclusiveEnd = parseDay(item.optString("endsAt"))
                events += FlowEvent(
                    id = item.optString("id", UUID.randomUUID().toString()),
                    startDay = start,
                    endDay = (exclusiveEnd - 1).coerceAtLeast(start),
                    category = item.optString("category", item.optString("title", "Event"))
                )
            }
        }

        focusSessions.clear()
        root.optJSONObject("insights")?.optJSONArray("focusSessions")?.let { array ->
            repeat(array.length()) { index ->
                val item = array.getJSONObject(index)
                focusSessions += FocusSession(
                    id = item.optString("id", UUID.randomUUID().toString()),
                    startedAtMillis = parseInstant(item.nullableString("startedAt")),
                    completedAtMillis = parseInstant(item.optString("completedAt")) ?: System.currentTimeMillis(),
                    durationSeconds = item.optInt("durationSeconds", 0).coerceAtLeast(0),
                    category = item.nullableString("category")
                )
            }
        }

        selectedDay = parseDay(root.optString("selectedCalendarDate"))
        val settings = root.optJSONObject("settings")
        darkTheme = !settings?.optString("appearance", "Dark").equals("Light", true)
        timerEndAlert = TimerEndAlert.from(settings?.optString("timerEndAlert"))

        remainingByTask.clear()
        val timer = root.optJSONObject("timer")
        timer?.optJSONObject("remainingSecondsByTask")?.let { map ->
            map.keys().forEach { key -> remainingByTask[key] = map.optInt(key, 0).coerceAtLeast(0) }
        }
        selectedTaskId = timer?.nullableString("selectedTaskId")?.takeIf { id -> tasks.any { it.id == id && !it.done } }
        timerTargetSeconds = timer?.optInt("targetSeconds", 0)?.coerceAtLeast(0) ?: 0
        timerRemainingSeconds = timer?.optInt("remainingSeconds", 0)?.coerceAtLeast(0) ?: 0
        timerOvertimeSeconds = timer?.optInt("overtimeSeconds", 0)?.coerceAtLeast(0) ?: 0
        timerEndAtMillis = parseInstant(timer?.nullableString("scheduledEndDate"))
        timerRunning = timer?.optBoolean("isRunning", false) == true && selectedTaskId != null && timerEndAtMillis != null
        timerEstimateReached = timer?.optBoolean("estimateReached", false) == true && timerRunning
        activeFocusStartedAtMillis = parseInstant(timer?.nullableString("focusStartedAt"))
            ?: if (timerRunning) {
                (timerEndAtMillis!! - timerRemainingSeconds * 1_000L)
                    .coerceAtMost(System.currentTimeMillis())
            } else null
        timerRinging = timer?.optBoolean("isRinging", false) == true
        synchronizeTaskTimers()
        if (timerRunning) {
            startTicker()
            if (!timerEstimateReached) startTimerService()
        }
    }

    companion object {
        private const val PREFERENCES = "flowtime.android"
        private const val ARCHIVE_KEY = "flowtime.archive.v1"
    }
}
