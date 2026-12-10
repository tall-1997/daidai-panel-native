package com.daidai.daidai_app

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Base64
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Local JSON creator plus modern Go JSON/tgz/AES-GCM backup importer. */
internal class LocalBackupService(
    private val context: Context,
    private val database: () -> SQLiteDatabase,
    private val schemaVersion: Int,
    private val faultInjector: RestoreFaultInjector = RestoreFaultInjector.NONE,
) {
    private val backupDir get() = File(context.filesDir, "backups").apply { mkdirs() }
    private val scriptsPath get() = File(context.filesDir, "local-panel/scripts")
    private val scriptsDir get() = scriptsPath.apply { mkdirs() }

    /**
     * 备份文件名里的时间戳：面板时区配置优先，未配置时用设备系统时区。
     *
     * 输出形如 `2026-12-10T22-30-05`（`: `换成 `-` 以兼容文件名）。
     */
    private fun panelLocalTimestampName(): String {
        // 统一走 AndroidLinuxRuntime.panelZone：时区配置只有一处解析逻辑，
        // 备份文件名、cron、仪表盘分桶才不会各算各的。
        val zone = AndroidLinuxRuntime.panelZone(context)
        return DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH-mm-ss").withZone(zone).format(Instant.now())
    }
    private val restoreJournalFile get() = File(context.filesDir, RESTORE_JOURNAL_NAME)

    data class StoredFile(val file: File)

    fun list(): JSONArray = JSONArray().also { result ->
        backupDir.listFiles().orEmpty()
            .filter { it.isFile && supportedName(it.name) }
            .sortedByDescending(File::lastModified)
            .forEach { file ->
                result.put(JSONObject()
                    .put("filename", file.name)
                    .put("size", file.length())
                    .put("created_at", Instant.ofEpochMilli(file.lastModified()).toString())
                    .put("encrypted", file.name.endsWith(".enc", true)))
            }
    }

    fun create(request: JSONObject): JSONObject {
        val selection = normalizedSelection(request.optJSONObject("selection"))
        require(selection.keys().asSequence().any { selection.optBoolean(it) }) { "请至少选择一个备份项" }
        val data = JSONObject()
        val db = database()
        val tasks = if (selection.optBoolean("tasks")) rows(db, "tasks") else JSONArray()
        val envs = if (selection.optBoolean("env_vars")) rows(db, "envs") else JSONArray()
        val subscriptions = if (selection.optBoolean("subscriptions")) rows(db, "local_subscriptions") else JSONArray()
        val dependencies = if (selection.optBoolean("dependencies")) rows(db, "dependencies") else JSONArray()
        val systemConfigs = if (selection.optBoolean("configs")) rows(db, "local_configs") else JSONArray()
        val notifications = if (selection.optBoolean("configs")) portableNotificationRows(db) else JSONArray()
        val openApps = if (selection.optBoolean("configs")) portableOpenAppRows(db) else JSONArray()
        val ipWhitelists = if (selection.optBoolean("configs")) rows(db, "security_ip_whitelist") else JSONArray()
        val twoFactorAuths = if (selection.optBoolean("configs")) runCatching { rows(db, "two_factor_auths") }.getOrDefault(JSONArray()) else JSONArray()
        val sshKeys = if (selection.optBoolean("subscriptions")) rows(db, "ssh_keys") else JSONArray()
        val taskLogs = if (selection.optBoolean("logs")) portableTaskLogRows(db) else JSONArray()
        val taskViews = if (selection.optBoolean("task_views")) rows(db, "task_views") else JSONArray()
        val scripts = if (selection.optBoolean("scripts")) scriptSnapshot() else JSONArray()

        data.put("tasks", portableTaskRows(tasks))
            .put("env_vars", portableEnvRows(envs))
            .put("subscriptions", portableSubscriptionRows(subscriptions))
            .put("ssh_keys", sshKeys)
            .put("dependencies", portableDependencyRows(dependencies))
            .put("task_logs", taskLogs)
            .put("task_views", taskViews)
            .put("scripts", scripts)
            .put("configs", JSONObject()
                .put("system_configs", systemConfigs)
                .put("open_apps", openApps)
                .put("notify_channels", notifications)
                .put("ip_whitelists", ipWhitelists)
                .put("users", JSONArray())
                .put("two_factor_auths", twoFactorAuths)
                .put("dependency_mirrors", dependencyMirrors(systemConfigs)))

        val manifest = JSONObject()
            .put("format", "daidai-panel-backup")
            .put("version", "0.4.0")
            .put("source", "android-kotlin-fallback")
            .put("schema_version", schemaVersion)
            .put("created_at", Instant.now().toString())
            .put("selection", selection)
            .put("data", data)
        validate(manifest)
        val password = request.optString("password")
        val archive = buildGoArchive(manifest, scripts)
        val payload = if (password.isBlank()) archive else encryptGoEnvelope(archive, password)
        val suffix = if (password.isBlank()) ".tgz" else ".enc"
        // 文件名用面板本地时间（面板时区配置优先，否则设备时区）：原来用 ISO_INSTANT 是 UTC，
        // 用户晚上 10 点做的备份在列表里显示成同一天下午 2 点，对着文件名找备份时很容易选错。
        val filename = "daidai-android-${panelLocalTimestampName()}$suffix"
        val output = safeFile(filename, mustExist = false)!!
        val temporary = File(backupDir, ".${output.name}.${System.nanoTime()}.tmp")
        try {
            temporary.outputStream().buffered().use { it.write(payload) }
            if (!temporary.renameTo(output)) throw IllegalStateException("无法保存备份文件")
        } finally {
            temporary.delete()
        }
        return JSONObject().put("filename", output.name).put("size", output.length()).put("encrypted", password.isNotBlank()).put("selection", selection)
    }

    fun saveUpload(uploaded: File, requestedName: String?): JSONObject {
        require(uploaded.isFile) { "缺少备份文件" }
        require(uploaded.length() in 1..MAX_BACKUP_BYTES.toLong()) { "备份文件为空或过大" }
        val bytes = uploaded.readBytes()
        val rawName = requestedName?.takeIf { it.isNotBlank() } ?: uploaded.name
        val clean = rawName.substringAfterLast('/').substringAfterLast('\\')
        require(supportedName(clean)) { "仅支持 .json、.tgz、.tar.gz 或 .enc 备份" }
        // Encrypted uploads cannot be authenticated until restore supplies a password. Plain
        // uploads are parsed completely here, so malformed archives are never persisted.
        if (clean.endsWith(".enc", true)) require(bytes.size >= 12 + 16) { "加密备份格式无效" }
        else prepareBytes(bytes, clean, "")
        val output = safeFile(clean, mustExist = false) ?: throw IllegalArgumentException("非法备份文件名")
        val temporary = File(backupDir, ".${output.name}.${System.nanoTime()}.tmp")
        try {
            temporary.writeBytes(bytes)
            if (!temporary.renameTo(output)) throw IllegalStateException("无法保存上传备份")
        } finally { temporary.delete() }
        return JSONObject().put("filename", output.name).put("size", output.length()).put("encrypted", output.name.endsWith(".enc", true))
    }

    fun resolve(filename: String): File? = safeFile(filename, mustExist = true)

    fun delete(filename: String): JSONObject {
        val file = resolve(filename) ?: throw NoSuchElementException("备份文件不存在")
        if (!file.delete()) throw IllegalStateException("删除备份失败")
        return JSONObject().put("filename", file.name).put("deleted", true)
    }

    fun restore(request: JSONObject): JSONObject = restoreLock.withLock {
        recoverPendingRestoreLocked()
        try {
            restoreLocked(request)
        } catch (error: Exception) {
            if (error !is SimulatedRestoreProcessDeath) {
                RestoreProgressTracker.fail(error.message ?: error.javaClass.simpleName, request.optString("filename"))
            }
            throw error
        }
    }

    fun hasPendingRestore(): Boolean = restoreJournalFile.isFile

    fun recoverPendingRestore(db: SQLiteDatabase) = restoreLock.withLock {
        recoverPendingRestoreLocked(db)
    }

    private fun restoreLocked(request: JSONObject): JSONObject {
        val filename = request.optString("filename")
        RestoreProgressTracker.begin(filename)
        val file = resolve(filename) ?: throw NoSuchElementException("备份文件不存在")
        require(file.length() in 1..MAX_BACKUP_BYTES.toLong()) { "备份文件为空或过大" }
        // Authentication, decompression and complete validation happen before staging, DB
        // transactions, or live script changes, preserving data on wrong password/format.
        RestoreProgressTracker.publish(true, "running", "decrypting", "正在解密并校验备份", 15, "", filename)
        val prepared = prepareBytes(file.readBytes(), file.name, request.optString("password"))
        val requested = request.optJSONObject("selection")
        val selected = if (requested == null) prepared.selection else intersectSelection(prepared.selection, normalizedSelection(requested))
        require(selected.keys().asSequence().any { selected.optBoolean(it) }) { "没有可恢复的选中项" }
        RestoreProgressTracker.publish(true, "running", "prepared", "备份已校验，正在准备脚本", 35, "", filename, selected)

        // Decode and write every script into an isolated tree before touching live state.
        val restoreID = UUID.randomUUID().toString()
        val staging = File(context.filesDir, ".scripts-restore-$restoreID")
        val rollback = File(context.filesDir, ".scripts-rollback-$restoreID")
        val scriptsSelected = selected.optBoolean("scripts")
        val hadScripts = scriptsSelected && scriptsPath.exists()
        if (scriptsSelected) {
            staging.mkdirs()
            prepared.scripts.forEach { script ->
                val target = File(staging, script.first).canonicalFile
                require(target.path.startsWith(staging.canonicalPath + File.separator)) { "脚本路径越界" }
                target.parentFile?.mkdirs()
                target.writeBytes(script.second)
            }
        }

        RestoreProgressTracker.publish(true, "running", RestoreStage.PREPARED.wireName, "脚本已暂存，正在写入数据库", 55, "", filename, selected)
        val db = database()
        ensureRestoreMarkerTable(db)
        var journal = RestoreJournal(restoreID, RestoreStage.PREPARED, staging.name, rollback.name, scriptsSelected, hadScripts)
        writeJournal(journal)
        faultInjector.afterStage(RestoreCheckpoint.PREPARED)
        try {
            db.beginTransaction()
            try {
                applyDatabaseRestore(db, prepared, selected)
                if (scriptsSelected) {
                    if (scriptsPath.exists() && !scriptsPath.renameTo(rollback)) throw IllegalStateException("无法暂存当前脚本")
                    if (!staging.renameTo(scriptsPath)) {
                        rollback.renameTo(scriptsPath)
                        throw IllegalStateException("无法启用恢复脚本")
                    }
                }
                journal = journal.copy(stage = RestoreStage.SCRIPTS_SWITCHED)
                writeJournal(journal)
                RestoreProgressTracker.publish(true, "running", RestoreStage.SCRIPTS_SWITCHED.wireName, "正在切换脚本目录", 75, "", filename, selected)
                faultInjector.afterStage(RestoreCheckpoint.SCRIPTS_SWITCHED)
                db.delete(RESTORE_MARKER_TABLE, null, null)
                db.insertOrThrow(RESTORE_MARKER_TABLE, null, ContentValues().apply {
                    put("restore_id", restoreID)
                    put("committed_at", Instant.now().toString())
                })
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            check(isRestoreCommitted(db, restoreID)) { "无法验证恢复事务提交状态" }
            faultInjector.afterStage(RestoreCheckpoint.DATABASE_COMMIT_VERIFIED)
            journal = journal.copy(stage = RestoreStage.DATABASE_COMMITTED)
            writeJournal(journal)
            RestoreProgressTracker.publish(true, "running", RestoreStage.DATABASE_COMMITTED.wireName, "数据库已提交，正在收尾", 90, "", filename, selected)
            faultInjector.afterStage(RestoreCheckpoint.DATABASE_COMMITTED)
            completeRestore(journal)
        } catch (error: SimulatedRestoreProcessDeath) {
            throw error
        } catch (error: Exception) {
            recoverPendingRestoreLocked()
            throw error
        }
        val counts = JSONObject()
            .put("tasks", if (selected.optBoolean("tasks")) prepared.tasks.length() else 0)
            .put("env_vars", if (selected.optBoolean("env_vars")) prepared.envs.length() else 0)
            .put("configs", if (selected.optBoolean("configs")) prepared.configs.length() else 0)
            .put("subscriptions", if (selected.optBoolean("subscriptions")) prepared.subscriptions.length() else 0)
            .put("notifications", if (selected.optBoolean("configs")) prepared.notifications.length() else 0)
            .put("dependencies", if (selected.optBoolean("dependencies")) prepared.dependencies.length() else 0)
            .put("ssh_keys", if (selected.optBoolean("subscriptions")) prepared.sshKeys.length() else 0)
            .put("task_logs", if (selected.optBoolean("logs")) prepared.taskLogs.length() else 0)
            .put("task_views", if (selected.optBoolean("task_views")) prepared.taskViews.length() else 0)
            .put("scripts", if (selected.optBoolean("scripts")) prepared.scripts.size else 0)
            .put("two_factor_auths", if (selected.optBoolean("configs")) prepared.twoFactorAuths.length() else 0)
        RestoreProgressTracker.complete(filename, selected)
        return JSONObject().put("status", "completed").put("stage", "atomic_restore").put("filename", filename).put("selection", selected).put("counts", counts)
    }

    private fun applyDatabaseRestore(db: SQLiteDatabase, prepared: Prepared, selected: JSONObject) {
        val notificationIDMap = if (selected.optBoolean("configs")) {
            replaceWithIDMap(db, "notification_channels", prepared.notifications, notificationColumns, mapOf("name" to "", "type" to ""))
        } else emptyMap()
        val sshKeyIDMap = if (selected.optBoolean("subscriptions")) {
            replaceWithIDMap(db, "ssh_keys", prepared.sshKeys, sshKeyColumns, mapOf("name" to "", "private_key" to ""))
        } else emptyMap()
        val taskIDMap = if (selected.optBoolean("tasks")) restoreTasks(db, prepared.tasks, notificationIDMap) else emptyMap()
        if (selected.optBoolean("env_vars")) replace(db, "envs", prepared.envs, envColumns, mapOf("name" to "", "value" to ""))
        if (selected.optBoolean("configs")) {
            replace(db, "local_configs", prepared.configs, configColumns, mapOf("key" to "", "value" to ""))
            db.delete("open_api_tokens", null, null)
            replace(db, "open_api_apps", prepared.openApps, openAppColumns, mapOf("name" to "", "app_key" to "", "secret" to ""))
            replace(db, "security_ip_whitelist", prepared.ipWhitelists, ipWhitelistColumns, mapOf("ip" to ""))
            restoreTwoFactorAuths(db, prepared.twoFactorAuths)
        }
        if (selected.optBoolean("subscriptions")) restoreSubscriptions(db, prepared.subscriptions, sshKeyIDMap)
        if (selected.optBoolean("dependencies")) replace(db, "dependencies", prepared.dependencies, dependencyColumns, mapOf("name" to "", "type" to ""))
        if (selected.optBoolean("logs")) restoreTaskLogs(db, prepared.taskLogs, taskIDMap)
        if (selected.optBoolean("task_views")) replace(db, "task_views", prepared.taskViews, taskViewColumns, mapOf("name" to ""))
    }

    private fun recoverPendingRestoreLocked(db: SQLiteDatabase = database()) {
        val journal = readJournal() ?: return
        ensureRestoreMarkerTable(db)
        when (RestoreJournalStateMachine.recovery(journal.stage, isRestoreCommitted(db, journal.id))) {
            RestoreRecovery.ROLL_FORWARD -> completeRestore(rollForwardJournal(journal))
            RestoreRecovery.ROLL_BACK -> {
                rollbackScriptSwitch(journal)
                restoreJournalFile.delete()
            }
            RestoreRecovery.CLEAN_UP -> restoreJournalFile.delete()
        }
    }

    private fun rollForwardJournal(initial: RestoreJournal): RestoreJournal {
        finishScriptSwitch(initial)
        var journal = initial
        if (journal.stage == RestoreStage.PREPARED) {
            journal = journal.copy(stage = RestoreStage.SCRIPTS_SWITCHED)
            writeJournal(journal)
        }
        if (journal.stage == RestoreStage.SCRIPTS_SWITCHED) {
            journal = journal.copy(stage = RestoreStage.DATABASE_COMMITTED)
            writeJournal(journal)
        }
        return journal
    }

    private fun finishScriptSwitch(journal: RestoreJournal) {
        if (!journal.scriptsSelected) return
        check(scriptsPath.isDirectory) { "已提交恢复缺少脚本目录" }
        journalFile(journal.stagingName).deleteRecursively()
        journalFile(journal.rollbackName).deleteRecursively()
    }

    private fun rollbackScriptSwitch(journal: RestoreJournal) {
        if (!journal.scriptsSelected) return
        val staging = journalFile(journal.stagingName)
        val rollback = journalFile(journal.rollbackName)
        when {
            rollback.exists() -> {
                scriptsPath.deleteRecursively()
                check(rollback.renameTo(scriptsPath)) { "无法回滚脚本目录" }
            }
            !staging.exists() && !journal.hadScripts -> scriptsPath.deleteRecursively()
        }
        staging.deleteRecursively()
    }

    private fun completeRestore(journal: RestoreJournal) {
        journalFile(journal.stagingName).deleteRecursively()
        journalFile(journal.rollbackName).deleteRecursively()
        if (journal.stage != RestoreStage.COMPLETED) {
            writeJournal(journal.copy(stage = RestoreStage.COMPLETED))
            faultInjector.afterStage(RestoreCheckpoint.COMPLETED)
        }
        restoreJournalFile.delete()
    }

    private fun ensureRestoreMarkerTable(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS $RESTORE_MARKER_TABLE (restore_id TEXT PRIMARY KEY, committed_at TEXT NOT NULL)")
    }

    private fun isRestoreCommitted(db: SQLiteDatabase, restoreID: String): Boolean = db.query(
        RESTORE_MARKER_TABLE, arrayOf("restore_id"), "restore_id=?", arrayOf(restoreID), null, null, null, "1",
    ).use(Cursor::moveToFirst)

    private fun readJournal(): RestoreJournal? {
        if (!restoreJournalFile.isFile) return null
        val json = JSONObject(restoreJournalFile.readText())
        return RestoreJournal(
            id = json.getString("id"),
            stage = RestoreStage.fromWireName(json.getString("stage")),
            stagingName = json.getString("staging_name"),
            rollbackName = json.getString("rollback_name"),
            scriptsSelected = json.getBoolean("scripts_selected"),
            hadScripts = json.getBoolean("had_scripts"),
        ).also {
            journalFile(it.stagingName)
            journalFile(it.rollbackName)
        }
    }

    private fun writeJournal(journal: RestoreJournal) {
        readJournal()?.let { current ->
            check(current.id == journal.id && RestoreJournalStateMachine.canAdvance(current.stage, journal.stage)) {
                "非法恢复 journal 阶段迁移: ${current.stage.wireName} -> ${journal.stage.wireName}"
            }
        }
        val target = restoreJournalFile
        val temporary = File(target.parentFile, "${target.name}.tmp")
        val json = JSONObject()
            .put("version", 1)
            .put("id", journal.id)
            .put("stage", journal.stage.wireName)
            .put("staging_name", journal.stagingName)
            .put("rollback_name", journal.rollbackName)
            .put("scripts_selected", journal.scriptsSelected)
            .put("had_scripts", journal.hadScripts)
        FileOutputStream(temporary).use { output ->
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        if (!temporary.renameTo(target)) throw IllegalStateException("无法持久化恢复 journal")
    }

    private fun journalFile(name: String): File {
        require(name.startsWith(".scripts-restore-") || name.startsWith(".scripts-rollback-")) { "恢复 journal 路径无效" }
        val file = File(context.filesDir, name).canonicalFile
        require(file.parentFile == context.filesDir.canonicalFile) { "恢复 journal 路径越界" }
        return file
    }

    private data class Prepared(
        val selection: JSONObject,
        val tasks: JSONArray,
        val envs: JSONArray,
        val configs: JSONArray,
        val subscriptions: JSONArray,
        val notifications: JSONArray,
        val dependencies: JSONArray,
        val sshKeys: JSONArray,
        val taskLogs: JSONArray,
        val taskViews: JSONArray,
        val openApps: JSONArray,
        val ipWhitelists: JSONArray,
        val twoFactorAuths: JSONArray,
        val scripts: List<Pair<String, ByteArray>>,
    )

    private fun prepareBytes(stored: ByteArray, filename: String, password: String): Prepared {
        require(stored.size <= MAX_BACKUP_BYTES) { "备份文件过大" }
        val plain = if (filename.endsWith(".enc", true)) decryptGoEnvelope(stored, password) else stored
        return if (looksLikeGzip(plain) || filename.endsWith(".tgz", true) || filename.endsWith(".tar.gz", true)) {
            prepareTarGzip(plain)
        } else {
            try { validate(JSONObject(plain.toString(Charsets.UTF_8))) }
            catch (e: Exception) { throw IllegalArgumentException("备份 JSON 格式无效", e) }
        }
    }

    private fun decryptGoEnvelope(input: ByteArray, password: String): ByteArray {
        require(password.isNotBlank()) { "恢复加密备份需要密码" }
        require(input.size >= 12 + 16) { "加密备份格式无效" }
        require(input.size <= MAX_BACKUP_BYTES) { "备份文件过大" }
        return try {
            val key = MessageDigest.getInstance("SHA-256").digest(password.toByteArray(Charsets.UTF_8))
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, input, 0, 12))
                doFinal(input, 12, input.size - 12)
            }.also { require(it.size <= MAX_EXPANDED_BYTES) { "解密后的备份过大" } }
        } catch (e: AEADBadTagException) {
            throw IllegalArgumentException("备份密码错误或文件已损坏", e)
        } catch (e: IllegalArgumentException) { throw e }
        catch (e: Exception) { throw IllegalArgumentException("加密备份格式无效", e) }
    }

    private fun prepareTarGzip(input: ByteArray): Prepared {
        var manifestBytes: ByteArray? = null
        val scripts = mutableListOf<Pair<String, ByteArray>>()
        val seen = hashSetOf<String>()
        var entries = 0
        var total = 0L
        try {
            TarArchiveInputStream(GzipCompressorInputStream(ByteArrayInputStream(input), false)).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    require(++entries <= MAX_ENTRIES) { "归档 entry 数量过多" }
                    val name = normalizedArchivePath(entry.name)
                    require(!entry.isSymbolicLink && !entry.isLink) { "归档不允许符号链接或硬链接" }
                    require(entry.isDirectory || entry.isFile) { "归档包含不支持的 entry" }
                    require(entry.size >= 0 && entry.size <= MAX_ENTRY_BYTES) { "归档 entry 过大" }
                    if (entry.isDirectory) continue
                    total += entry.size
                    require(total <= MAX_EXPANDED_BYTES) { "归档解压后过大" }
                    val bytes = readEntry(tar, entry.size.toInt())
                    when {
                        name == "manifest.json" -> {
                            require(manifestBytes == null) { "归档包含重复 manifest.json" }
                            manifestBytes = bytes
                        }
                        name.startsWith("files/scripts/") -> {
                            val scriptPath = normalizeScriptPath(name.removePrefix("files/scripts/"))
                            require(seen.add(scriptPath)) { "归档包含重复脚本路径" }
                            scripts += scriptPath to bytes
                        }
                    }
                }
            }
            val rawManifest = manifestBytes ?: throw IllegalArgumentException("归档缺少 manifest.json")
            require(rawManifest.size <= MAX_MANIFEST_BYTES) { "manifest.json 过大" }
            val base = validate(JSONObject(rawManifest.toString(Charsets.UTF_8)))
            val combined = if (scripts.isEmpty()) base.scripts else {
                require(base.scripts.isEmpty()) { "脚本同时存在于 manifest 和归档中" }
                scripts
            }
            require(combined.size <= MAX_SCRIPT_ENTRIES) { "脚本数量过多" }
            return base.copy(scripts = combined)
        } catch (e: IllegalArgumentException) { throw e }
        catch (e: Exception) { throw IllegalArgumentException("tgz 备份格式无效", e) }
    }

    private fun readEntry(tar: TarArchiveInputStream, expected: Int): ByteArray {
        val output = ByteArrayOutputStream(expected.coerceAtMost(64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var remaining = expected
        while (remaining > 0) {
            val count = tar.read(buffer, 0, minOf(buffer.size, remaining))
            if (count < 0) throw IllegalArgumentException("归档 entry 被截断")
            output.write(buffer, 0, count)
            remaining -= count
        }
        return output.toByteArray()
    }

    private fun normalizedArchivePath(raw: String): String {
        require(raw.isNotBlank() && !raw.startsWith('/') && !raw.startsWith('\\')) { "非法归档路径" }
        require(!Regex("^[A-Za-z]:").containsMatchIn(raw)) { "非法归档路径" }
        val parts = raw.replace('\\', '/').trimEnd('/').split('/')
        require(parts.isNotEmpty() && parts.none { it.isBlank() || it == "." || it == ".." }) { "归档路径越界" }
        return parts.joinToString("/")
    }

    private fun looksLikeGzip(bytes: ByteArray) = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    /** Parse and completely validate before restore starts or an upload is accepted. */
    private fun validate(manifest: JSONObject): Prepared {
        require(manifest.optString("format") == "daidai-panel-backup") { "不支持的备份格式" }
        require(manifest.optString("version").isNotBlank()) { "备份缺少 version" }
        val data = manifest.optJSONObject("data") ?: JSONObject()
        val configBundle = data.optJSONObject("configs")
        fun array(name: String, nested: JSONArray? = null): JSONArray = data.optJSONArray(name) ?: nested ?: manifest.optJSONArray(name) ?: JSONArray()
        val tasks = array("tasks")
        val envs = array("env_vars")
        val configs = array("system_configs", configBundle?.optJSONArray("system_configs"))
        configBundle?.optJSONObject("dependency_mirrors")?.let { mirrors ->
            val existing = (0 until configs.length()).mapNotNull { configs.optJSONObject(it)?.optString("key") }.toSet()
            if (mirrors.has("pip_mirror") && "pip_mirror" !in existing) configs.put(JSONObject().put("key", "pip_mirror").put("value", mirrors.optString("pip_mirror")))
            if (mirrors.has("npm_mirror") && "npm_mirror" !in existing) configs.put(JSONObject().put("key", "npm_mirror").put("value", mirrors.optString("npm_mirror")))
        }
        val subscriptions = array("subscriptions")
        val notifications = array("notify_channels", configBundle?.optJSONArray("notify_channels"))
        val dependencies = array("dependencies")
        val sshKeys = array("ssh_keys")
        val taskLogs = array("task_logs")
        val taskViews = array("task_views")
        val openApps = configBundle?.optJSONArray("open_apps") ?: JSONArray()
        val ipWhitelists = configBundle?.optJSONArray("ip_whitelists") ?: JSONArray()
        val twoFactorAuths = configBundle?.optJSONArray("two_factor_auths") ?: JSONArray()
        val scriptArray = array("scripts")
        requireObjects(tasks, "tasks", "name")
        requireObjects(envs, "env_vars", "name")
        requireObjects(configs, "system_configs", "key")
        requireObjects(subscriptions, "subscriptions", "url")
        requireObjects(notifications, "notify_channels", "name", "type")
        requireObjects(dependencies, "dependencies", "name", "type")
        requireObjects(sshKeys, "ssh_keys", "name", "private_key")
        requireObjects(taskViews, "task_views", "name")
        requireObjects(openApps, "open_apps", "name", "app_key")
        requireObjects(ipWhitelists, "ip_whitelists", "ip")
        val scripts = mutableListOf<Pair<String, ByteArray>>()
        val seen = hashSetOf<String>()
        for (i in 0 until scriptArray.length()) {
            val item = scriptArray.optJSONObject(i) ?: throw IllegalArgumentException("scripts[$i] 不是对象")
            val path = normalizeScriptPath(item.optString("path"))
            require(path.isNotBlank() && seen.add(path)) { "脚本路径为空或重复" }
            val encoded = item.optString("content_base64", item.optString("content"))
            val bytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: Exception) { throw IllegalArgumentException("脚本 $path 的 base64 无效") }
            require(bytes.size <= MAX_ENTRY_BYTES) { "脚本 $path 过大" }
            scripts += path to bytes
            require(scripts.size <= MAX_SCRIPT_ENTRIES && scripts.sumOf { it.second.size.toLong() } <= MAX_EXPANDED_BYTES) { "脚本内容过多" }
        }
        normalizeImportedRows(tasks, envs, subscriptions, openApps)
        val selection = selectionFromManifest(manifest, tasks, envs, configs, subscriptions, dependencies, taskLogs, scriptArray, taskViews)
        return Prepared(selection, tasks, envs, configs, subscriptions, notifications, dependencies, sshKeys, taskLogs, taskViews, openApps, ipWhitelists, twoFactorAuths, scripts)
    }

    private fun selectionFromManifest(manifest: JSONObject, vararg arrays: JSONArray): JSONObject {
        val supplied = manifest.optJSONObject("selection")
        if (supplied != null) return normalizedSelection(supplied)
        val keys = listOf("tasks", "env_vars", "configs", "subscriptions", "dependencies", "logs", "scripts", "task_views")
        return JSONObject().also { out -> keys.forEachIndexed { index, key -> out.put(key, arrays[index].length() > 0) } }
    }

    private fun normalizedSelection(input: JSONObject?): JSONObject {
        val explicit = input != null && input.keys().hasNext()
        fun flag(vararg names: String): Boolean = names.any { input?.optBoolean(it, false) == true }
        return JSONObject()
            .put("tasks", if (explicit) flag("tasks") else true)
            .put("env_vars", if (explicit) flag("env_vars", "envs") else true)
            .put("configs", if (explicit) flag("configs", "system_configs") else true)
            .put("subscriptions", if (explicit) flag("subscriptions") else true)
            .put("dependencies", if (explicit) flag("dependencies") else true)
            .put("logs", if (explicit) flag("logs") else true)
            .put("scripts", if (explicit) flag("scripts") else true)
            .put("task_views", if (explicit) flag("task_views") else true)
    }

    private fun intersectSelection(available: JSONObject, requested: JSONObject): JSONObject = JSONObject().also { out ->
        available.keys().forEach { key -> out.put(key, available.optBoolean(key) && requested.optBoolean(key)) }
    }

    private fun buildGoArchive(manifest: JSONObject, scripts: JSONArray): ByteArray {
        val canonical = JSONObject(manifest.toString())
        canonical.getJSONObject("data").remove("scripts")
        val output = ByteArrayOutputStream()
        GzipCompressorOutputStream(output).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                writeTarEntry(tar, "manifest.json", canonical.toString(2).toByteArray(Charsets.UTF_8), 420)
                if (canonical.getJSONObject("selection").optBoolean("scripts")) writeTarDirectory(tar, "files/scripts/")
                if (canonical.getJSONObject("selection").optBoolean("logs")) writeTarDirectory(tar, "files/logs/")
                for (i in 0 until scripts.length()) {
                    val script = scripts.getJSONObject(i)
                    val path = normalizeScriptPath(script.getString("path"))
                    val content = Base64.decode(script.getString("content_base64"), Base64.DEFAULT)
                    writeTarEntry(tar, "files/scripts/$path", content, 493)
                }
            }
        }
        return output.toByteArray().also { require(it.size <= MAX_BACKUP_BYTES) { "备份文件过大" } }
    }

    private fun writeTarEntry(tar: TarArchiveOutputStream, name: String, content: ByteArray, mode: Int) {
        val entry = TarArchiveEntry(name).apply { size = content.size.toLong(); this.mode = mode }
        tar.putArchiveEntry(entry)
        tar.write(content)
        tar.closeArchiveEntry()
    }

    private fun writeTarDirectory(tar: TarArchiveOutputStream, name: String) {
        val entry = TarArchiveEntry(name).apply { mode = 493 }
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }

    private fun encryptGoEnvelope(input: ByteArray, password: String): ByteArray {
        val key = MessageDigest.getInstance("SHA-256").digest(password.toByteArray(Charsets.UTF_8))
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val encrypted = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            doFinal(input)
        }
        return nonce + encrypted
    }

    private fun requireObjects(array: JSONArray, label: String, vararg required: String) {
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: throw IllegalArgumentException("$label[$i] 不是对象")
            required.forEach { key -> require(row.has(key) && row.optString(key).isNotBlank()) { "$label[$i] 缺少 $key" } }
        }
    }

    private fun rows(db: SQLiteDatabase, table: String): JSONArray = JSONArray().also { output ->
        db.query(table, null, null, null, null, null, "rowid ASC").use { cursor ->
            while (cursor.moveToNext()) output.put(cursorJson(cursor))
        }
    }

    private fun portableTaskRows(rows: JSONArray): JSONArray = mapRows(rows) { row ->
        booleanFields(row, "notify_on_failure", "notify_on_success", "notify_on_abort", "subscription_locked", "allow_multiple_instances")
        if (row.has("pinned")) row.put("is_pinned", row.optInt("pinned") != 0)
        val labels = row.opt("labels")
        if (labels is String && labels.trim().startsWith("[")) {
            val parsed = runCatching { JSONArray(labels) }.getOrNull()
            if (parsed != null) row.put("labels", (0 until parsed.length()).joinToString(",") { parsed.optString(it) })
        }
        row.remove("last_run_logs")
        row.remove("last_log_id")
        row.remove("pinned")
        row.remove("pid")
        if (row.optString("last_run_status").isBlank()) row.remove("last_run_status")
        else row.put("last_run_status", row.optInt("last_run_status"))
        if (row.optString("last_run_at").isBlank()) row.remove("last_run_at")
        row
    }

    private fun portableEnvRows(rows: JSONArray): JSONArray = mapRows(rows) { row ->
        booleanFields(row, "enabled", "secret")
        val groups = runCatching { JSONArray(row.optString("groups_json", "[]")) }.getOrElse { JSONArray() }
        row.put("group", (0 until groups.length()).joinToString(",") { groups.optString(it) })
        row.put("position", row.optInt("sort_order").toDouble())
        row.remove("groups_json")
        row
    }

    private fun portableSubscriptionRows(rows: JSONArray): JSONArray = mapRows(rows) { row ->
        booleanFields(row, "enabled", "auto_add_task", "auto_del_task", "force_overwrite")
        if (row.has("last_sync") && !row.has("last_pull_at")) row.put("last_pull_at", row.opt("last_sync"))
        row.remove("last_sync")
        row
    }

    private fun portableDependencyRows(rows: JSONArray): JSONArray = mapRows(rows) { row ->
        JSONObject().put("type", row.optString("type")).put("name", row.optString("name"))
            .put("python_version", row.optString("python_version"))
    }

    private fun portableNotificationRows(db: SQLiteDatabase): JSONArray = mapRows(rows(db, "notification_channels")) { row ->
        booleanFields(row, "enabled")
        row.remove("today_send_count"); row.remove("today_send_date"); row.remove("last_test_at"); row.remove("last_test_status"); row
    }

    private fun portableOpenAppRows(db: SQLiteDatabase): JSONArray = mapRows(rows(db, "open_api_apps")) { row ->
        booleanFields(row, "enabled")
        row.put("app_secret", row.optString("secret")); row.remove("secret"); row
    }

    private fun portableTaskLogRows(db: SQLiteDatabase): JSONArray {
        val names = mutableMapOf<Long, String>()
        db.query("tasks", arrayOf("id", "name"), null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) names[cursor.getLong(0)] = cursor.getString(1)
        }
        return mapRows(rows(db, "task_logs_local")) { row ->
            row.put("task_name", names[row.optLong("task_id")].orEmpty())
            row.put("updated_at", row.optString("created_at"))
            if (row.optString("ended_at").isBlank()) row.remove("ended_at")
            row.remove("id"); row.remove("logs_json"); row.remove("exit_code"); row.remove("log_cursor"); row
        }
    }

    private fun booleanFields(row: JSONObject, vararg names: String) {
        names.forEach { name -> if (row.has(name) && !row.isNull(name)) row.put(name, row.optInt(name) != 0) }
    }

    private fun dependencyMirrors(configs: JSONArray): JSONObject {
        val values = mutableMapOf<String, String>()
        for (i in 0 until configs.length()) configs.optJSONObject(i)?.let { values[it.optString("key")] = it.optString("value") }
        return JSONObject().put("pip_mirror", values["pip_mirror"].orEmpty()).put("npm_mirror", values["npm_mirror"].orEmpty())
    }

    private fun mapRows(input: JSONArray, mapper: (JSONObject) -> JSONObject): JSONArray = JSONArray().also { output ->
        for (i in 0 until input.length()) output.put(mapper(JSONObject(input.getJSONObject(i).toString())))
    }

    private fun cursorJson(cursor: Cursor): JSONObject = JSONObject().also { json ->
        for (i in 0 until cursor.columnCount) {
            when (cursor.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> json.put(cursor.getColumnName(i), JSONObject.NULL)
                Cursor.FIELD_TYPE_INTEGER -> json.put(cursor.getColumnName(i), cursor.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> json.put(cursor.getColumnName(i), cursor.getDouble(i))
                Cursor.FIELD_TYPE_BLOB -> json.put(cursor.getColumnName(i), Base64.encodeToString(cursor.getBlob(i), Base64.NO_WRAP))
                else -> json.put(cursor.getColumnName(i), cursor.getString(i))
            }
        }
    }

    private fun scriptSnapshot(): JSONArray = JSONArray().also { output ->
        scriptsDir.walkTopDown().filter(File::isFile).sortedBy { it.relativeTo(scriptsDir).path }.forEach { file ->
            output.put(JSONObject()
                .put("path", file.relativeTo(scriptsDir).path.replace(File.separatorChar, '/'))
                .put("content_base64", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)))
        }
    }

    private fun restoreTwoFactorAuths(db: SQLiteDatabase, items: JSONArray) {
        if (items.length() == 0) return
        if (!tableExists(db, "two_factor_auths")) return
        val userIds = mutableSetOf<Long>()
        db.query("local_users", arrayOf("id"), null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) userIds += cursor.getLong(0)
        }
        val now = Instant.now().toString()
        for (i in 0 until items.length()) {
            val row = items.optJSONObject(i) ?: continue
            val userId = row.optLong("user_id")
            if (userId !in userIds) continue
            val secret = row.optString("secret").trim()
            if (secret.isBlank()) continue
            val enabled = when (val value = if (row.has("enabled") && !row.isNull("enabled")) row.get("enabled") else 0) {
                is Boolean -> value
                is Number -> value.toInt() != 0
                else -> value.toString() in setOf("1", "true", "TRUE")
            }
            val values = ContentValues().apply {
                put("user_id", userId)
                put("secret", secret)
                put("enabled", if (enabled) 1 else 0)
                put("created_at", row.optString("created_at").ifBlank { now })
                put("updated_at", row.optString("updated_at").ifBlank { now })
            }
            val updated = db.update("two_factor_auths", values, "user_id=?", arrayOf(userId.toString()))
            if (updated == 0) db.insert("two_factor_auths", null, values)
        }
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name)).use { it.moveToFirst() }

    private fun replace(db: SQLiteDatabase, table: String, source: JSONArray, columns: Set<String>, defaults: Map<String, String>) {
        db.delete(table, null, null)
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            val values = ContentValues()
            defaults.forEach { (key, value) -> values.put(key, value) }
            // Translate Go legacy names into Kotlin fallback columns without losing grouping/order.
            if (table == "envs") {
                if (!row.has("groups_json") && row.has("group")) {
                    val groups = row.optString("group").split(',').map(String::trim).filter(String::isNotBlank)
                    values.put("groups_json", JSONArray(groups).toString())
                }
                if (!row.has("sort_order") && row.has("position")) values.put("sort_order", row.optInt("position"))
            }
            columns.forEach { column ->
                if (!row.has(column) || row.isNull(column)) return@forEach
                when (val value = row.get(column)) {
                    is Boolean -> values.put(column, if (value) 1 else 0)
                    is Int -> values.put(column, value)
                    is Long -> values.put(column, value)
                    is Double -> values.put(column, value)
                    is Number -> values.put(column, value.toDouble())
                    is JSONObject, is JSONArray -> values.put(column, value.toString())
                    else -> values.put(column, value.toString())
                }
            }
            val now = Instant.now().toString()
            if ("created_at" in columns && !values.containsKey("created_at")) values.put("created_at", now)
            if ("updated_at" in columns && !values.containsKey("updated_at")) values.put("updated_at", now)
            if (db.insertOrThrow(table, null, values) < 0) throw IllegalStateException("恢复 $table 失败")
        }
    }

    private fun replaceWithIDMap(db: SQLiteDatabase, table: String, source: JSONArray, columns: Set<String>, defaults: Map<String, String>): Map<Long, Long> {
        db.delete(table, null, null)
        val result = mutableMapOf<Long, Long>()
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            val oldID = row.optLong("id")
            val values = valuesForRow(row, columns - "id", defaults)
            val newID = db.insertOrThrow(table, null, values)
            if (oldID > 0) result[oldID] = newID
        }
        return result
    }

    private fun restoreTasks(db: SQLiteDatabase, source: JSONArray, channelIDs: Map<Long, Long>): Map<Long, Long> {
        db.delete("tasks", null, null)
        val taskIDs = mutableMapOf<Long, Long>()
        val pending = mutableListOf<Pair<Long, Long>>()
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            val oldID = row.optLong("id")
            val oldDependsOn = row.optLong("depends_on")
            row.remove("id"); row.remove("depends_on"); row.remove("pid")
            if (row.has("is_pinned")) row.put("pinned", row.optBoolean("is_pinned"))
            if (row.has("labels") && row.opt("labels") is String) {
                val labels = row.optString("labels").split(',').map(String::trim).filter(String::isNotBlank)
                row.put("labels", JSONArray(labels).toString())
            }
            val oldChannel = row.optLong("notification_channel_id")
            if (oldChannel > 0) row.put("notification_channel_id", channelIDs[oldChannel] ?: JSONObject.NULL)
            val newID = db.insertOrThrow("tasks", null, valuesForRow(row, taskColumns - "id", mapOf("name" to "", "command" to "")))
            if (oldID > 0) taskIDs[oldID] = newID
            if (oldDependsOn > 0) pending += newID to oldDependsOn
        }
        pending.forEach { (newID, oldDependency) ->
            taskIDs[oldDependency]?.let { dependency -> db.update("tasks", ContentValues().apply { put("depends_on", dependency) }, "id=?", arrayOf(newID.toString())) }
        }
        return taskIDs
    }

    private fun restoreSubscriptions(db: SQLiteDatabase, source: JSONArray, sshKeyIDs: Map<Long, Long>) {
        db.delete("local_subscriptions", null, null)
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            row.remove("id")
            if (row.has("last_pull_at")) row.put("last_sync", row.opt("last_pull_at"))
            val oldKey = row.optLong("ssh_key_id")
            if (oldKey > 0) row.put("ssh_key_id", sshKeyIDs[oldKey] ?: JSONObject.NULL)
            db.insertOrThrow("local_subscriptions", null, valuesForRow(row, subscriptionColumns - "id", mapOf("url" to "")))
        }
    }

    private fun restoreTaskLogs(db: SQLiteDatabase, source: JSONArray, taskIDs: Map<Long, Long>) {
        db.delete("task_logs_local", null, null)
        val tasksByName = mutableMapOf<String, Long>()
        db.query("tasks", arrayOf("id", "name"), null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) tasksByName[cursor.getString(1)] = cursor.getLong(0)
        }
        for (i in 0 until source.length()) {
            val row = source.getJSONObject(i)
            val targetTask = taskIDs[row.optLong("task_id")] ?: tasksByName[row.optString("task_name")] ?: continue
            row.put("task_id", targetTask)
            db.insertOrThrow("task_logs_local", null, valuesForRow(row, taskLogColumns, emptyMap()))
        }
    }

    private fun valuesForRow(row: JSONObject, columns: Set<String>, defaults: Map<String, String>): ContentValues = ContentValues().also { values ->
        defaults.forEach { (key, value) -> values.put(key, value) }
        columns.forEach { column ->
            if (!row.has(column) || row.isNull(column)) return@forEach
            when (val value = row.get(column)) {
                is Boolean -> values.put(column, if (value) 1 else 0)
                is Int -> values.put(column, value)
                is Long -> values.put(column, value)
                is Double -> values.put(column, value)
                is Number -> values.put(column, value.toDouble())
                is JSONObject, is JSONArray -> values.put(column, value.toString())
                else -> values.put(column, value.toString())
            }
        }
        val now = Instant.now().toString()
        if ("created_at" in columns && !values.containsKey("created_at")) values.put("created_at", now)
        if ("updated_at" in columns && !values.containsKey("updated_at")) values.put("updated_at", now)
    }

    private fun normalizeImportedRows(tasks: JSONArray, envs: JSONArray, subscriptions: JSONArray, openApps: JSONArray) {
        for (i in 0 until tasks.length()) tasks.getJSONObject(i).let { if (it.has("is_pinned")) it.put("pinned", it.optBoolean("is_pinned")) }
        for (i in 0 until envs.length()) envs.getJSONObject(i).let { row ->
            if (!row.has("groups_json") && row.has("group")) row.put("groups_json", JSONArray(row.optString("group").split(',').map(String::trim).filter(String::isNotBlank)).toString())
            if (!row.has("sort_order") && row.has("position")) row.put("sort_order", row.optDouble("position").toInt())
        }
        for (i in 0 until subscriptions.length()) subscriptions.getJSONObject(i).let { if (it.has("last_pull_at")) it.put("last_sync", it.opt("last_pull_at")) }
        for (i in 0 until openApps.length()) openApps.getJSONObject(i).let { if (it.has("app_secret")) it.put("secret", it.optString("app_secret")) }
    }

    private fun normalizeScriptPath(raw: String): String {
        val path = raw.replace('\\', '/').trim('/')
        require(path.isNotBlank() && !path.split('/').any { it.isBlank() || it == "." || it == ".." }) { "非法脚本路径" }
        return path
    }

    private fun safeFile(name: String, mustExist: Boolean): File? {
        val clean = name.substringAfterLast('/').substringAfterLast('\\')
        if (clean.isBlank() || !supportedName(clean)) return null
        val file = File(backupDir, clean).canonicalFile
        if (file.parentFile != backupDir.canonicalFile) return null
        return file.takeIf { !mustExist || it.isFile }
    }

    companion object {
        private const val RESTORE_JOURNAL_NAME = ".local-restore-journal.json"
        private const val RESTORE_MARKER_TABLE = "local_restore_commits"
        private val restoreLock = ReentrantLock()
        private const val MAX_BACKUP_BYTES = 64 * 1024 * 1024
        private const val MAX_EXPANDED_BYTES = 128 * 1024 * 1024
        private const val MAX_ENTRY_BYTES = MAX_EXPANDED_BYTES
        private const val MAX_MANIFEST_BYTES = 8 * 1024 * 1024
        private const val MAX_ENTRIES = 4096
        private const val MAX_SCRIPT_ENTRIES = 2048
        private fun supportedName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.endsWith(".json") || lower.endsWith(".tgz") || lower.endsWith(".tar.gz") || lower.endsWith(".enc")
        }

        private val taskColumns = setOf("id", "name", "command", "cron_expression", "task_type", "python_version", "task_before", "task_after", "notify_on_failure", "notify_on_success", "notify_on_abort", "notification_channel_id", "status", "labels", "last_run_status", "last_run_logs", "last_log_id", "pinned", "last_startup_auto_run_date", "last_run_at", "timeout", "success_exit_codes", "random_delay_seconds", "max_retries", "retry_interval", "depends_on", "sort_order", "subscription_locked", "log_path", "last_running_time", "allow_multiple_instances", "schedule_policy", "stop_schedule", "created_at", "updated_at")
        // secret 必须进白名单：portableEnvRows 已经把它当布尔字段导出，缺了它备份恢复一圈之后
        // 敏感标记会全部丢失，原本遮蔽的变量恢复后变成明文可见。
        private val envColumns = setOf("id", "name", "value", "secret", "remarks", "enabled", "groups_json", "sort_order", "created_at", "updated_at")
        private val configColumns = setOf("key", "value", "updated_at")
        private val subscriptionColumns = setOf("id", "name", "url", "enabled", "type", "last_sync", "branch", "schedule", "whitelist", "blacklist", "depend_on", "pre_script", "hook_script", "auto_add_task", "auto_del_task", "status", "last_pull_at", "save_dir", "ssh_key_id", "auth_type", "auth_username", "ca_cert_path", "sub_path", "alias", "force_overwrite", "created_at", "updated_at")
        private val notificationColumns = setOf("id", "name", "type", "config", "push_scope", "enabled", "today_send_count", "today_send_date", "last_test_at", "last_test_status", "created_at", "updated_at")
        private val dependencyColumns = setOf("id", "name", "type", "python_version", "version", "status", "log", "created_at", "updated_at")
        private val sshKeyColumns = setOf("id", "name", "private_key", "created_at", "updated_at")
        private val taskLogColumns = setOf("task_id", "content", "status", "duration", "started_at", "ended_at", "created_at")
        private val taskViewColumns = setOf("id", "name", "filters", "sort_rules", "hidden", "sort_order", "created_at", "updated_at")
        private val openAppColumns = setOf("id", "name", "app_key", "secret", "scopes", "enabled", "rate_limit", "created_at", "updated_at")
        private val ipWhitelistColumns = setOf("id", "ip", "remarks", "enabled", "created_at", "updated_at")
    }
}

internal object RestoreProgressTracker {
    private val lock = Any()
    private var snapshot: JSONObject = JSONObject()
        .put("active", false)
        .put("status", "idle")
        .put("stage", "idle")
        .put("message", "")
        .put("percent", 100)
        .put("error", JSONObject.NULL)
        .put("filename", "")
        .put("source", "android_portable_envelope")

    fun snapshot(): JSONObject = synchronized(lock) { JSONObject(snapshot.toString()) }

    fun idle(): JSONObject = JSONObject()
        .put("active", false)
        .put("status", "idle")
        .put("stage", "idle")
        .put("message", "")
        .put("percent", 100)
        .put("error", JSONObject.NULL)
        .put("filename", "")
        .put("source", "android_portable_envelope")

    fun begin(filename: String) {
        publish(true, "running", "starting", "开始恢复", 8, "", filename)
    }

    fun fail(error: String, filename: String) {
        publish(false, "failed", "failed", error, 100, error, filename)
    }

    fun complete(filename: String, selection: JSONObject?) {
        publish(false, "completed", "completed", "恢复完成", 100, "", filename, selection)
    }

    fun publish(
        active: Boolean,
        status: String,
        stage: String,
        message: String,
        percent: Int,
        error: String,
        filename: String,
        selection: JSONObject? = null,
    ) {
        synchronized(lock) {
            snapshot = JSONObject()
                .put("active", active)
                .put("status", status)
                .put("stage", stage)
                .put("message", message)
                .put("percent", percent.coerceIn(0, 100))
                .put("error", if (error.isBlank()) JSONObject.NULL else error)
                .put("filename", filename)
                .put("source", "android_portable_envelope")
            if (selection != null) snapshot.put("selection", JSONObject(selection.toString()))
        }
    }
}

internal enum class RestoreStage(val wireName: String) {
    PREPARED("prepared"),
    SCRIPTS_SWITCHED("scripts_switched"),
    DATABASE_COMMITTED("database_committed"),
    COMPLETED("completed");

    companion object {
        fun fromWireName(value: String): RestoreStage = entries.firstOrNull { it.wireName == value }
            ?: throw IllegalArgumentException("未知恢复阶段: $value")
    }
}

internal enum class RestoreRecovery { ROLL_BACK, ROLL_FORWARD, CLEAN_UP }

internal object RestoreJournalStateMachine {
    fun canAdvance(from: RestoreStage, to: RestoreStage): Boolean = when (from) {
        RestoreStage.PREPARED -> to == RestoreStage.SCRIPTS_SWITCHED
        RestoreStage.SCRIPTS_SWITCHED -> to == RestoreStage.DATABASE_COMMITTED
        RestoreStage.DATABASE_COMMITTED -> to == RestoreStage.COMPLETED
        RestoreStage.COMPLETED -> false
    }

    fun recovery(stage: RestoreStage, databaseCommitMarker: Boolean): RestoreRecovery = when {
        stage == RestoreStage.COMPLETED -> RestoreRecovery.CLEAN_UP
        databaseCommitMarker -> RestoreRecovery.ROLL_FORWARD
        else -> RestoreRecovery.ROLL_BACK
    }
}

internal data class RestoreJournal(
    val id: String,
    val stage: RestoreStage,
    val stagingName: String,
    val rollbackName: String,
    val scriptsSelected: Boolean,
    val hadScripts: Boolean,
)

internal enum class RestoreCheckpoint {
    PREPARED,
    SCRIPTS_SWITCHED,
    DATABASE_COMMIT_VERIFIED,
    DATABASE_COMMITTED,
    COMPLETED,
}

internal fun interface RestoreFaultInjector {
    fun afterStage(checkpoint: RestoreCheckpoint)

    companion object {
        val NONE = RestoreFaultInjector { }
    }
}

/** Test-only signal that models abrupt process loss without in-process cleanup. */
internal class SimulatedRestoreProcessDeath(checkpoint: RestoreCheckpoint) : Error(checkpoint.name)
