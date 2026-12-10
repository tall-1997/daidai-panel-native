package com.daidai.daidai_app

import java.time.ZonedDateTime
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Lightweight scheduler whose lifetime is bounded by the Kotlin fallback HTTP server. */
internal class AndroidFallbackCronScheduler(private val store: LocalPanelStore) : AutoCloseable {
    private val started = AtomicBoolean(false)
    private val ticker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "android-fallback-cron").apply { isDaemon = true }
    }
    private val workers = ThreadPoolExecutor(
        2,
        2,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(32),
        { runnable -> Thread(runnable, "android-fallback-task").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val tickGate = CronTickGate()
    private var lastResourceLimited = false
    private var lastPurgeDay: java.time.LocalDate? = null

    fun start() {
        if (started.compareAndSet(false, true)) {
            tickSafely()
            val initialDelay = 1_000 - (System.currentTimeMillis() % 1_000)
            ticker.scheduleAtFixedRate(::tickSafely, initialDelay, 1_000, TimeUnit.MILLISECONDS)
        }
    }

    private fun tickSafely() {
        try {
            // 用面板时区算「现在」，不能写 ZonedDateTime.now()（那是设备系统时区）：
            // 管理员把面板时区设成 Asia/Tokyo 之后，cron 表达式里的 0 6 * * * 要按东京时间触发，
            // 和脚本里 TZ 看到的本地时间保持一致。
            val now = store.panelNow()
            if (!tickGate.claimSecond(now.toEpochSecond())) return
            val unprocessedMinutes = tickGate.claimUnprocessedMinutes(now.toEpochSecond() / 60)
            if (tickGate.claimMaintenanceMinute(now.toEpochSecond() / 60)) {
                runMinuteMaintenance(now)
            }
            store.enabledScheduledTasks()
                .filter { task -> task.cronExpression.lineSequence().map(String::trim).filter(String::isNotEmpty).any { CronExpression.matchesTick(it, now, unprocessedMinutes) } }
                .forEach { task -> submitTask(task.id) }
            store.scheduledTaskStops()
                .filter { task -> task.stopSchedule.lineSequence().map(String::trim).filter(String::isNotEmpty).any { CronExpression.matchesTick(it, now, unprocessedMinutes) } }
                .forEach { store.stopScheduledTask(it.id) }
            store.enabledScheduledSubscriptions()
                .filter { sub -> CronExpression.matchesTick(sub.schedule, now, unprocessedMinutes) }
                .forEach { sub -> submitSubscription(sub.id) }
        } catch (error: Exception) {
            store.appLog("Cron", error.message ?: error.javaClass.simpleName)
        }
    }

    private fun runMinuteMaintenance(now: ZonedDateTime) {
        try {
            val today = now.toLocalDate()
            if (lastPurgeDay != today) {
                lastPurgeDay = today
                runCatching { store.purgeExpiredRecords() }
            }
            val guarantee = store.evaluateResourceGuarantee()
            val limited = guarantee.state == "resource_limited"
            if (limited) {
                if (!lastResourceLimited) {
                    lastResourceLimited = true
                    store.notifyLowPrioritySkipped(guarantee.reasonCode)
                }
                store.appLog("Cron", "resource_limited 跳过备份: ${guarantee.reasonCode}")
            } else {
                lastResourceLimited = false
                runBackupAsync(now)
            }
        } catch (error: Exception) {
            store.appLog("Cron", error.message ?: error.javaClass.simpleName)
        }
    }

    private fun submitTask(taskId: Long) {
        if (!started.get()) return
        when (store.enqueueScheduledTask(taskId)) {
            LocalPanelStore.EnqueueTaskResult.ACCEPTED -> Unit
            LocalPanelStore.EnqueueTaskResult.ALREADY_RUNNING -> Unit
            LocalPanelStore.EnqueueTaskResult.NOT_FOUND -> {
                store.appLog("Cron", "Task $taskId no longer exists")
            }
            LocalPanelStore.EnqueueTaskResult.MAINTENANCE -> Unit
            LocalPanelStore.EnqueueTaskResult.QUEUE_FULL -> {
                store.appLog("Cron", "Task $taskId deferred: fallback queue is full")
                if (started.get()) runCatching { ticker.schedule({ submitTask(taskId) }, 10, TimeUnit.SECONDS) }
            }
        }
    }

    private fun submitSubscription(subscriptionId: Long) {
        if (!started.get()) return
        try {
            workers.execute { store.runScheduledSubscriptionPull(subscriptionId) }
        } catch (_: RejectedExecutionException) {
            store.appLog("Cron", "subscription $subscriptionId deferred: queue is full")
            if (started.get()) runCatching { ticker.schedule({ submitSubscription(subscriptionId) }, 10, TimeUnit.SECONDS) }
        }
    }

    private fun runBackupAsync(now: ZonedDateTime) {
        try {
            workers.execute {
                if (!store.runScheduledBackupIfDue(now)) deferBackup(now)
            }
        } catch (_: RejectedExecutionException) {
            store.appLog("Cron", "backup deferred: queue is full")
            deferBackup(now)
        }
    }

    private fun deferBackup(now: ZonedDateTime) {
        val scheduledMinute = now.toEpochSecond() / 60
        if (started.get()) runCatching {
            ticker.schedule({
                if (store.panelNow().toEpochSecond() / 60 == scheduledMinute) runBackupAsync(now)
            }, 10, TimeUnit.SECONDS)
        }
    }

    fun tickNow() {
        start()
        tickSafely()
    }

    fun isIdle(): Boolean = workers.activeCount == 0 && store.activeTaskIds().isEmpty()

    override fun close() {
        started.set(false)
        ticker.shutdownNow()
        workers.shutdownNow()
    }
}

internal class MaintenanceGate {
    private val monitor = Object()
    private var maintenance = false
    private var activeTasks = 0

    fun tryEnterTask(): Boolean = synchronized(monitor) {
        if (maintenance) return@synchronized false
        activeTasks++
        true
    }

    fun leaveTask() = synchronized(monitor) {
        check(activeTasks > 0) { "maintenance gate task count underflow" }
        activeTasks--
        if (activeTasks == 0) monitor.notifyAll()
    }

    fun beginMaintenance(timeoutMillis: Long): Boolean = synchronized(monitor) {
        if (maintenance) return@synchronized false
        maintenance = true
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        while (activeTasks > 0) {
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) {
                maintenance = false
                monitor.notifyAll()
                return@synchronized false
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(monitor, remainingNanos)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                maintenance = false
                monitor.notifyAll()
                return@synchronized false
            }
        }
        true
    }

    fun endMaintenance() = synchronized(monitor) {
        maintenance = false
        monitor.notifyAll()
    }

    fun isMaintenanceActive(): Boolean = synchronized(monitor) { maintenance }
    fun activeTaskCount(): Int = synchronized(monitor) { activeTasks }
}

internal class CronTickGate {
    private var lastClaimedSecond = Long.MIN_VALUE
    private var lastMaintenanceMinute = Long.MIN_VALUE
    private var lastProcessedMinute = Long.MIN_VALUE

    @Synchronized
    fun claimSecond(epochSecond: Long): Boolean {
        if (epochSecond == lastClaimedSecond) return false
        lastClaimedSecond = epochSecond
        return true
    }

    @Synchronized
    fun claimMaintenanceMinute(epochMinute: Long): Boolean {
        if (epochMinute == lastMaintenanceMinute) return false
        lastMaintenanceMinute = epochMinute
        return true
    }

    @Synchronized
    fun claimUnprocessedMinutes(epochMinute: Long): LongRange {
        val first = if (lastProcessedMinute == Long.MIN_VALUE || epochMinute <= lastProcessedMinute) epochMinute else lastProcessedMinute + 1
        if (epochMinute < lastProcessedMinute) lastProcessedMinute = epochMinute
        if (epochMinute == lastProcessedMinute) return LongRange.EMPTY
        lastProcessedMinute = epochMinute
        return first..epochMinute
    }
}

/** Five/six-field cron subset: wildcard, step, number, inclusive range, and lists. */
internal object CronExpression {
    fun isValid(expression: String): Boolean {
        val fields = expression.trim().split(Regex("\\s+"))
        val ranges = ranges(fields.size) ?: return false
        return fields.indices.all { fieldIndex ->
            val field = fields[fieldIndex]
            field.isNotBlank() && !field.startsWith(',') && !field.endsWith(',') && ",," !in field &&
                field.split(',').all { parseSelection(it, ranges[fieldIndex]) != null }
        }
    }

    
    /**
     * 从 [from] 起算接下来的 [count] 次执行时刻。
     *
     * [from] 决定按哪个时区解释 cron 表达式，调用方必须传「面板时区下的现在」
     * （`LocalPanelStore.panelNow()`）或带时区的基准时刻；传 null 会退回设备时区，
     * 只在纯工具场景（如离线校验表达式语法）才应该这样用。
     */
    fun nextRunTimes(expression: String, count: Int = 5, from: ZonedDateTime? = null): List<ZonedDateTime> {
        if (count <= 0 || !isValid(expression)) return emptyList()
        val base = from ?: ZonedDateTime.now()
        val fields = expression.trim().split(Regex("\\s+"))
        val sixField = fields.size == 6
        var cursor = base.withNano(0).plusSeconds(1)
        if (!sixField && cursor.second != 0) {
            cursor = cursor.plusMinutes(1).withSecond(0)
        }
        val results = ArrayList<ZonedDateTime>(count)
        val maxSteps = if (sixField) 40L * 24 * 3600 else 400L * 24 * 60
        var steps = 0L
        while (results.size < count && steps < maxSteps) {
            if (matches(expression, cursor)) results += cursor
            cursor = if (sixField) cursor.plusSeconds(1) else cursor.plusMinutes(1)
            steps++
        }
        return results
    }

    fun describe(expression: String): String {
        val fields = expression.trim().split(Regex("\\s+"))
        if (!isValid(expression)) return "无效 cron 表达式"
        val hasSecond = fields.size == 6
        val second = if (hasSecond) fields[0] else "0"
        val minute = fields[if (hasSecond) 1 else 0]
        val hour = fields[if (hasSecond) 2 else 1]
        val day = fields[if (hasSecond) 3 else 2]
        val month = fields[if (hasSecond) 4 else 3]
        val week = fields[if (hasSecond) 5 else 4]
        fun every(field: String) = field == "*" || field == "?"
        if (hasSecond && second.startsWith("*/") && every(minute) && every(hour) && every(day) && every(month) && every(week)) {
            return "每${second.removePrefix("*/")}秒执行一次"
        }
        if ((second == "0" || !hasSecond) && minute.startsWith("*/") && every(hour) && every(day) && every(month) && every(week)) {
            return "每${minute.removePrefix("*/")}分钟执行一次"
        }
        if ((second == "0" || !hasSecond) && minute == "*" && every(hour) && every(day) && every(month) && every(week)) {
            return "每分钟执行一次"
        }
        if ((second == "0" || !hasSecond) && minute == "0" && hour.startsWith("*/") && every(day) && every(month) && every(week)) {
            return "每${hour.removePrefix("*/")}小时执行一次"
        }
        if ((second == "0" || !hasSecond) && minute == "0" && hour == "*" && every(day) && every(month) && every(week)) {
            return "每小时整点执行"
        }
        if ((second == "0" || !hasSecond) && minute == "0" && hour.matches(Regex("\\d+")) && every(day) && every(month) && every(week)) {
            return "每天 ${hour.padStart(2, '0')}:00 执行"
        }
        return "自定义 cron 表达式"
    }

    fun fieldCount(expression: String): Int = expression.trim().split(Regex("\\s+")).size

    fun matches(expression: String, time: ZonedDateTime): Boolean {
        val fields = expression.trim().split(Regex("\\s+"))
        val ranges = ranges(fields.size) ?: return false
        if (!isValid(expression)) return false
        if (fields.size == 5 && time.second != 0) return false
        val values = if (fields.size == 6) {
            intArrayOf(time.second, time.minute, time.hour, time.dayOfMonth, time.monthValue, time.dayOfWeek.value % 7)
        } else {
            intArrayOf(time.minute, time.hour, time.dayOfMonth, time.monthValue, time.dayOfWeek.value % 7)
        }
        return fields.indices.all { matchesField(fields[it], values[it], ranges[it], it == fields.lastIndex) }
    }

    fun matchesTick(expression: String, time: ZonedDateTime, unprocessedMinutes: LongRange): Boolean {
        val fieldCount = expression.trim().split(Regex("\\s+")).size
        if (fieldCount == 6) return matches(expression, time)
        if (fieldCount != 5) return false
        return unprocessedMinutes.any { epochMinute ->
            matches(expression, ZonedDateTime.ofInstant(Instant.ofEpochSecond(epochMinute * 60), time.zone))
        }
    }

    private fun ranges(fieldCount: Int): Array<IntRange>? = when (fieldCount) {
        5 -> arrayOf(0..59, 0..23, 1..31, 1..12, 0..7)
        6 -> arrayOf(0..59, 0..59, 0..23, 1..31, 1..12, 0..7)
        else -> null
    }

    private fun matchesField(field: String, value: Int, range: IntRange, sundayAlias: Boolean): Boolean =
        field.split(',').any { part ->
            val (selected, step) = parseSelection(part, range) ?: return@any false
            val normalized = if (sundayAlias && value == 0 && selected.last == 7) 7 else value
            normalized in selected && (normalized - selected.first) % step == 0
        }

    private fun parseSelection(part: String, range: IntRange): Pair<IntRange, Int>? {
        val pieces = part.split('/')
        if (pieces.size !in 1..2) return null
        val step = if (pieces.size == 2) pieces[1].toIntOrNull()?.takeIf { it > 0 } ?: return null else 1
        val base = pieces[0]
        val selected = when {
            base == "*" -> range
            '-' in base -> {
                val bounds = base.split('-')
                if (bounds.size != 2) return null
                val start = bounds[0].toIntOrNull() ?: return null
                val end = bounds[1].toIntOrNull() ?: return null
                start..end
            }
            else -> {
                val number = base.toIntOrNull() ?: return null
                // A bare start plus a step (`5/10`) is the standard cron range from that
                // start through the field maximum, not a single value. `*/n` and `a-b/n`
                // already expand that way; keeping only the start made fallback schedules
                // fire once where the core fires on every step.
                if (pieces.size == 2) number..range.last else number..number
            }
        }
        if (selected.first !in range || selected.last !in range || selected.first > selected.last) return null
        return selected to step
    }
}
