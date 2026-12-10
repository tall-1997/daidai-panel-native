package com.daidai.daidai_app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.time.Instant
import java.security.SecureRandom
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class LocalPanelStore(
    private val appContext: Context,
    private val endpointProvider: () -> String = { "http://127.0.0.1:5700" },
    private val localTokenProvider: () -> String = { "" },
) : SQLiteOpenHelper(
    appContext,
    "daidai-local.db",
    null,
    SCHEMA_VERSION
) {
    private val configPrefs by lazy {
        appContext.getSharedPreferences("daidai-local-configs", Context.MODE_PRIVATE)
    }
    private val runningTaskIds = ConcurrentHashMap.newKeySet<Long>()
    private val taskProcesses = ConcurrentHashMap<Long, Process>()
    private val subscriptionPullProcesses = ConcurrentHashMap<Long, Process>()
    private val subscriptionStopRequested = ConcurrentHashMap.newKeySet<Long>()
    private val dependencyProcesses = ConcurrentHashMap<Long, Process>()
    private val dependencyCancelRequested = ConcurrentHashMap.newKeySet<Long>()
    private val taskAbortRequested = ConcurrentHashMap.newKeySet<Long>()
    private val taskRetrySignals = ConcurrentHashMap<Long, CountDownLatch>()
    private val taskRunLogIds = ConcurrentHashMap<Long, Long>()
    private val taskRunCursors = ConcurrentHashMap<Long, Long>()
    private val taskRunLocks = ConcurrentHashMap<Long, Any>()
    private val taskFinalizedIds = ConcurrentHashMap.newKeySet<Long>()
    private val taskRunLogsMemory = ConcurrentHashMap<Long, MutableList<String>>()
    private val taskRunLogCharacters = ConcurrentHashMap<Long, Int>()
    private val taskRunPendingPersistence = ConcurrentHashMap<Long, Int>()
    private val taskRunStartedAt = ConcurrentHashMap<Long, Instant>()
    private val taskRunOperationIds = ConcurrentHashMap<Long, String>()
    private val operationIdCounter = AtomicLong()
    private val operationsDatabaseLock = Any()
    private var operationsDatabaseHandle: SQLiteDatabase? = null
    private val maintenanceGate = MaintenanceGate()
    private val scriptRunExecutor = boundedExecutor("local-script-run")
    private val dependencyExecutor = boundedExecutor("local-dep-install")
    private val taskRunExecutor = boundedExecutor("local-task-run")
    private val scriptProcesses = ConcurrentHashMap<String, Process>()
    private val scriptRunLogsMemory = ConcurrentHashMap<String, MutableList<String>>()
    private val scriptRunLogCharacters = ConcurrentHashMap<String, Int>()
    private val scriptRunPendingPersistence = ConcurrentHashMap<String, Int>()
    private val scriptRunLocks = ConcurrentHashMap<String, Any>()
    private val localBackupService by lazy { LocalBackupService(appContext, { writableDatabase }, SCHEMA_VERSION) }
    private val terminalSessions = AndroidTerminalSessions()
    @Volatile private var lastScheduledBackupKey = ""
    @Volatile private var cachedSponsors: JSONObject? = null
    @Volatile private var cachedSponsorsAtMillis = 0L
    private data class IssuedRawLogTicket(val resource: String, val expiresAtMillis: Long)
    private val issuedRawLogTickets = ConcurrentHashMap<String, IssuedRawLogTicket>()

    internal data class LocalScriptResult(
        val logs: JSONArray,
        val status: String,
        val done: Boolean,
        val exitCode: Int?,
    )

    companion object {
        const val SCHEMA_VERSION = 22
        /** 面板时区配置键，与 AndroidLinuxRuntime.PANEL_TIMEZONE_KEY 同值。 */
        const val PANEL_TIMEZONE_KEY = AndroidLinuxRuntime.PANEL_TIMEZONE_KEY

        /** 敏感环境变量在响应里的遮蔽串，与 Go 面板 service.RedactedEnvSecretValue 保持一致。 */
        const val REDACTED_ENV_SECRET = "********"

        // ---- MCP 配置键：与 Go 侧 model/system_config_registry.go 同名 ----
        const val MCP_ENABLED_KEY = "mcp_enabled"
        const val MCP_ALLOW_MUTATIONS_KEY = "mcp_allow_mutations"
        const val MCP_ALLOW_EXEC_KEY = "mcp_allow_exec"

        /** MCP 端点直接回 JSON 错误（不包 `data`），与 NanoHTTPD 的普通响应同形态。 */
        internal fun mcpJsonError(status: NanoHTTPD.Response.Status, message: String): NanoHTTPD.Response =
            NanoHTTPD.newFixedLengthResponse(
                status, "application/json",
                JSONObject().put("error", message).toString(),
            )

        /**
         * 订阅类型的规范值（与 Go `model.SubTypeGitRepo` / `SubTypeSingleFile` 一致）。
         *
         * 历史包袱：Kotlin 早期实现把默认值写成 `public-remote`，并且只认连字符形式，
         * 于是同一份数据在网页端（只认 `git-repo` / `single-file`）和本机端看到的不一样。
         * 老库里既有 `public-remote` 也有 `git_repo`（下划线）——这里统一收敛到连字符，
         * 迁移与写入都走这个函数。
         */
        internal fun normalizeSubscriptionType(raw: String?): String {
            return when (raw?.trim()?.lowercase()) {
                null, "", "git-repo", "git_repo", "public-remote", "public_remote", "git", "repo" -> "git-repo"
                "single-file", "single_file", "file", "single" -> "single-file"
                else -> raw.trim()
            }
        }

        /**
         * 这个订阅是不是 Git 仓库类型。
         *
         * 除了看类型，还按地址兜底（`.git` 后缀、`git@`、`ssh://`）：
         * 老数据里 type 可能残留任意值，但地址形态是可靠的。
         */
        internal fun isGitRepoSubscription(type: String?, url: String?): Boolean {
            if (normalizeSubscriptionType(type) == "git-repo") return true
            val target = url?.trim().orEmpty()
            return target.endsWith(".git") || target.startsWith("git@") || target.startsWith("ssh://")
        }

        /** MCP 读取请求体：NanoHTTPD 的 session.parseBody 会把内容放进 postData。 */
        internal fun readSessionBody(session: NanoHTTPD.IHTTPSession): String {
            val files = HashMap<String, String>()
            runCatching { session.parseBody(files) }
            return files["postData"] ?: ""
        }

        /**
         * 解析 `a=1&b=2` 形式的 query 串（值做 URL 解码，重复键取最后一个）。
         *
         * 放在 companion object 里：MCP 的回放会话是嵌套类，访问不到外层的私有实例方法。
         */
        internal fun parseReplayQuery(query: String): MutableMap<String, String> {
            val result = HashMap<String, String>()
            if (query.isEmpty()) return result
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val rawKey = pair.substringBefore('=')
                val rawValue = pair.substringAfter('=', "")
                val key = runCatching { java.net.URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
                val value = runCatching { java.net.URLDecoder.decode(rawValue, "UTF-8") }.getOrDefault(rawValue)
                if (key.isNotEmpty()) result[key] = value
            }
            return result
        }

        /**
         * 环境变量在 API 响应里该显示什么值。
         *
         * 只有显式标记 secret 的行才遮蔽（与 Go 面板同一契约）：普通变量必须回明文，
         * 否则网页/App 的编辑页看不到自己填的值。
         */
        internal fun envResponseValue(rawValue: String, secret: Boolean): String =
            if (secret) REDACTED_ENV_SECRET else rawValue

        /**
         * 更新环境变量时，请求里的 value 是否应该写库。
         *
         * 前端拿到的是遮蔽串，原样回传时必须跳过，否则会把真值覆盖成一串星号。
         */
        internal fun shouldWriteEnvValue(rawValue: String): Boolean = rawValue != REDACTED_ENV_SECRET
        private const val RAW_LOG_TICKET_TTL_SECONDS = 120
        internal val LOCAL_USERS_CREATE_SQL = """CREATE TABLE local_users (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            username TEXT NOT NULL UNIQUE,
            password_hash TEXT NOT NULL,
            password_salt TEXT NOT NULL,
            role TEXT NOT NULL DEFAULT 'admin',
            enabled INTEGER NOT NULL DEFAULT 1,
            avatar_url TEXT NOT NULL DEFAULT '',
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
        )""".trimIndent()
        internal val IDENTITY_SESSION_COPY_SQL = """INSERT INTO local_sessions(user_id,access_token,refresh_token,expires_at,refresh_expires_at,updated_at)
            SELECT security_sessions.user_id,local_sessions_legacy.access_token,local_sessions_legacy.refresh_token,local_sessions_legacy.expires_at,local_sessions_legacy.refresh_expires_at,local_sessions_legacy.updated_at
            FROM local_sessions_legacy JOIN security_sessions ON security_sessions.access_token=local_sessions_legacy.access_token
            WHERE security_sessions.user_id>0""".trimIndent()
        private const val CONFIG_SCRIPT_TEMPLATE = """# 呆呆面板高级配置脚本
# 本文件会在任务运行时被解析，作为环境变量注入到脚本执行环境。
# 优先级低于「环境变量」页配置的数据库环境变量。
# 每行一个 KEY=VALUE 赋值，支持跨行引号赋值。

# 示例（去掉行首 # 号即可启用）：
# MY_TOKEN=your-token-here
# MY_API_URL=https://example.com/api
"""
        private const val MAX_SCRIPT_LOG_LINES = 500
        private const val MAX_SCRIPT_LOG_LINE_CHARS = 4096
        private const val MAX_SCRIPT_LOG_TOTAL_CHARS = 256_000
        private const val MAX_APP_LOG_BYTES = 512L * 1024
        private const val FALLBACK_WORKERS = 2
        private const val FALLBACK_QUEUE_CAPACITY = 32
        private const val LOG_PERSIST_BATCH_SIZE = 16
        private const val MAX_JSON_BODY_BYTES = 16L * 1024 * 1024
        private const val MAX_AVATAR_BYTES = 5L * 1024 * 1024
        internal const val MAX_LOGIN_ATTEMPTS = 5
        internal const val LOGIN_LOCK_DURATION_SECONDS = 15 * 60L
        private const val OPEN_API_TOKEN_TTL_SECONDS = 24L * 60 * 60
        private const val ACCESS_TOKEN_TTL_SECONDS = 24L * 60 * 60
        private const val SCRIPT_TOKEN_TTL_SECONDS = 2L * 60 * 60
        private const val REFRESH_TOKEN_TTL_SECONDS = 30L * 24 * 60 * 60
        private const val OPEN_API_LOG_RETENTION_SECONDS = 30L * 24 * 60 * 60
        private const val SECURITY_LOG_RETENTION_SECONDS = 90L * 24 * 60 * 60

        private fun boundedExecutor(threadName: String) = ThreadPoolExecutor(
            FALLBACK_WORKERS,
            FALLBACK_WORKERS,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(FALLBACK_QUEUE_CAPACITY),
            { runnable -> Thread(runnable, threadName).apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )

        internal fun taskLogStatusCode(status: String): Int = when (status.trim().lowercase()) {
            "success" -> 0
            "running" -> 2
            "aborted", "stopped" -> 3
            else -> 1
        }

        internal fun taskLogRunStatus(status: Int): String = when (status) {
            0 -> "success"
            1 -> "failed"
            2 -> "running"
            3 -> "aborted"
            else -> "unknown"
        }

        internal fun taskLogDone(status: Int): Boolean = status != 2

        // Mirrors the core dependency log stream: only a non-transient status may terminate
        // the stream. Anything still in flight must ask the client to reconnect, otherwise
        // the app reads the raw status as a terminal one and reports success mid-install.
        internal fun dependencyStatusInFlight(status: String): Boolean =
            status.trim().lowercase() in setOf("installing", "removing", "uninstalling", "pending", "queued", "running")

        internal fun needsInitialization(userCount: Int): Boolean = userCount == 0

        internal fun isAllowedSubscriptionUrl(raw: String): Boolean {
            val url = runCatching { java.net.URL(raw.trim()) }.getOrNull() ?: return false
            val scheme = url.protocol.lowercase()
            if (scheme != "http" && scheme != "https") return false
            return url.host.orEmpty().isNotBlank()
        }

        internal fun isAllowedGitRemote(raw: String): Boolean {
            val value = raw.trim()
            if (value.isEmpty() || value.any(Char::isWhitespace) || value.startsWith("-")) return false
            if (value.startsWith("git@")) {
                val rest = value.removePrefix("git@")
                val host = rest.substringBefore(':', missingDelimiterValue = "")
                val path = rest.substringAfter(':', missingDelimiterValue = "")
                return isSafeGitHost(host) && path.isNotBlank() && !path.startsWith("-")
            }
            if (value.startsWith("ssh://")) {
                val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
                val user = uri.userInfo.orEmpty()
                return uri.scheme.equals("ssh", ignoreCase = true) &&
                    isSafeGitHost(uri.host.orEmpty()) &&
                    (user.isEmpty() || (!user.startsWith("-") && '=' !in user))
            }
            return isAllowedSubscriptionUrl(value)
        }

        internal fun isSafeGitHost(host: String): Boolean {
            val value = host.trim().removePrefix("[").removeSuffix("]")
            if (value.isBlank() || value.startsWith("-") || '/' in value || '=' in value) return false
            if (value.any { it.isWhitespace() || it == '@' }) return false
            return true
        }

        internal fun isSafeGitRef(raw: String): Boolean {
            val value = raw.trim()
            if (value.isEmpty() || value.startsWith("-") || value.startsWith("/") || value.endsWith("/")) return false
            val segments = value.split('/')
            if (segments.any { it.isBlank() || it == "." || it == ".." }) return false
            if (value.any { it.isWhitespace() || it == '\\' || it == ':' }) return false
            return true
        }

        internal fun gitCloneGuestArgs(url: String, branch: String): List<String>? {
            if (!isAllowedGitRemote(url)) return null
            val args = mutableListOf("/usr/bin/git", "clone", "--depth", "1")
            val trimmedBranch = branch.trim()
            if (trimmedBranch.isNotEmpty()) {
                if (!isSafeGitRef(trimmedBranch)) return null
                args += listOf("--branch", trimmedBranch)
            }
            args += listOf("--", url, "/workspace")
            return args
        }

        /**
         * 把 GitHub 仓库地址转成 codeload 的 tarball 地址；不是 GitHub 就返回 null。
         *
         * 为什么要这条兜底：本机 rootfs 里的 git 2.43 只编了 gnutls 后端，真机实测访问 GitHub
         * 无论 HTTP/1.1 还是 HTTP/2、各种 http.* 参数组合全部失败（GnuTLS recv error -110 /
         * 超时）；而同一环境下的 curl 8.5（OpenSSL + HTTP/2）访问同一端点 0.6 秒稳定成功。
         * 于是 git 失败时改用 curl 拉 tarball 解压，至少让订阅功能可用（代价是没有 .git，
         * 每次全量拉取）。
         */
        internal fun githubTarballUrl(remoteUrl: String, branch: String): String? {
            val trimmed = remoteUrl.trim()
            val rawRepo = when {
                trimmed.startsWith("https://github.com/") -> trimmed.removePrefix("https://github.com/")
                trimmed.startsWith("http://github.com/") -> trimmed.removePrefix("http://github.com/")
                trimmed.startsWith("git@github.com:") -> trimmed.removePrefix("git@github.com:")
                else -> return null
            }.removeSuffix("/")
            val repo = if (rawRepo.endsWith(".git")) rawRepo.dropLast(4) else rawRepo
            // 必须是 owner/repo 两段，且不含额外路径（否则是子目录地址，tarball 语义不同）。
            val segments = repo.split('/').filter(String::isNotEmpty)
            if (segments.size != 2) return null
            if (segments.any { it.startsWith("-") || it.contains(' ') || it.contains('?') || it.contains('#') }) return null
            val ref = branch.trim().ifEmpty { "HEAD" }
            if (!isSafeGitRef(ref) && ref != "HEAD") return null
            return "https://codeload.github.com/${segments[0]}/${segments[1]}/tar.gz/$ref"
        }

        internal fun gitPullGuestArgs(branch: String): List<String>? {
            val args = mutableListOf("/usr/bin/git", "-C", "/workspace", "pull", "--ff-only")
            val trimmedBranch = branch.trim()
            if (trimmedBranch.isNotEmpty()) {
                if (!isSafeGitRef(trimmedBranch)) return null
                args += listOf("--", "origin", trimmedBranch)
            }
            return args
        }

        internal fun resolvedSubscriptionUrl(current: String, location: String?): String? {
            if (location.isNullOrBlank()) return null
            val resolved = runCatching { java.net.URL(java.net.URL(current), location.trim()).toExternalForm() }.getOrNull() ?: return null
            return resolved.takeIf(::isAllowedSubscriptionUrl)
        }

        internal fun trustedClientIp(remote: String, forwardedHeader: String?): String {
            val remoteHost = remote.trim()
            val forwarded = forwardedHeader?.substringBefore(',')?.trim().orEmpty()
            val fromLoopback = remoteHost == "127.0.0.1" ||
                remoteHost == "::1" ||
                remoteHost.equals("localhost", ignoreCase = true) ||
                remoteHost == "https://example.net/id/garnet"
            return if (fromLoopback && forwarded.isNotEmpty()) forwarded else remoteHost
        }

        internal fun canCloneIntoDirectory(exists: Boolean, isDirectory: Boolean, isGitRepo: Boolean, hasEntries: Boolean): Boolean =
            if (isGitRepo) true
            else if (!exists) true
            else if (!isDirectory) false
            else !hasEntries

        /**
         * clone 失败后清理半成品目录。
         *
         * 只在「这次拉取之前该目录还不是 Git 仓库」时删除——原本已经是仓库的（增量 pull 失败）
         * 不能动，里面是用户已有的订阅内容。
         */
        internal fun discardFailedCloneDirectory(target: File, wasGitRepository: Boolean): Boolean {
            if (wasGitRepository) return false
            return runCatching { target.deleteRecursively() }.getOrDefault(false)
        }

        internal fun sanitizeWorkspaceLeaf(raw: String, fallback: String): String {
            val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', ' ')
            return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") fallback else cleaned
        }

        internal fun secretsEqual(left: String, right: String): Boolean {
            val a = left.toByteArray(Charsets.UTF_8)
            val b = right.toByteArray(Charsets.UTF_8)
            if (a.size != b.size) return false
            return java.security.MessageDigest.isEqual(a, b)
        }

        internal fun requiresIdentitySessionMigration(oldVersion: Int): Boolean = oldVersion < 19

        internal fun legacyRefreshExpiry(upgradedAt: Instant): String =
            upgradedAt.plusSeconds(REFRESH_TOKEN_TTL_SECONDS).toString()

        internal fun needsLegacyRefreshExpiry(refreshExpiresAt: String, accessExpiresAt: String): Boolean =
            refreshExpiresAt.isBlank() || refreshExpiresAt == accessExpiresAt

        internal fun dashboardSuccessRate(success: Long, failed: Long): Double {
            val finished = success + failed
            return if (finished > 0) success.toDouble() * 100 / finished else 0.0
        }

        internal fun dashboardDailyStat(date: String, success: Long, failed: Long, aborted: Long): JSONObject =
            JSONObject().put("date", date).put("success", success).put("failed", failed).put("aborted", aborted)

        internal fun isSupportedUserRole(role: String): Boolean = role in setOf("admin", "operator", "viewer")

        internal fun roleRank(role: String): Int = when (role) {
            "viewer" -> 1
            "operator" -> 2
            "admin" -> 3
            else -> 0
        }

        internal fun roleAtLeast(role: String, minRole: String): Boolean {
            val need = roleRank(minRole)
            return need > 0 && roleRank(role) >= need
        }

        internal fun validatedBatchTaskIds(json: JSONObject, maximum: Int = Int.MAX_VALUE): List<Long>? {
            val values = json.optJSONArray("task_ids") ?: return null
            if (values.length() == 0 || values.length() > maximum) return null
            val ids = ArrayList<Long>(values.length())
            for (index in 0 until values.length()) {
                val value = values.opt(index)
                val id = when (value) {
                    is Number -> value.toLong().takeIf { value.toDouble() == it.toDouble() }
                    else -> null
                } ?: return null
                if (id <= 0 || id in ids) return null
                ids += id
            }
            return ids
        }

        internal fun isValidTaskBatchRequest(method: NanoHTTPD.Method, path: String, action: String?): Boolean {
            if (action !in setOf("enable", "disable", "delete", "run")) return false
            val expectedMethod = if (action == "run") NanoHTTPD.Method.POST else if (action == "delete") NanoHTTPD.Method.DELETE else NanoHTTPD.Method.PUT
            return method == expectedMethod && path == "/tasks/batch/$action"
        }


        internal fun normalizeScriptPath(rawPath: String, allowRootAlias: Boolean = false): String {
            val decodedPath = percentDecodePath(rawPath)
            if (allowRootAlias && (decodedPath.isEmpty() || decodedPath == "/")) return ""
            require(decodedPath.isNotBlank()) { "脚本路径不能为空" }
            require(!decodedPath.startsWith("//") && !decodedPath.startsWith('\\')) { "脚本路径必须位于脚本目录内: $decodedPath" }
            require(!Regex("^[A-Za-z]:").containsMatchIn(decodedPath)) { "脚本路径必须位于脚本目录内: $decodedPath" }
            require('\\' !in decodedPath) { "脚本路径不能包含反斜杠: $decodedPath" }
            val workspacePath = decodedPath.removePrefix("/")
            require(!workspacePath.startsWith("data/") && !workspacePath.startsWith("system/") && !workspacePath.startsWith("sdcard/")) { "脚本路径不能指向系统目录: $decodedPath" }
            val segments = workspacePath.split('/')
            require(segments.none { it == ".." }) { "脚本路径不能包含 .. 段: $decodedPath" }
            require(segments.none { it.isBlank() || it == "." }) { "脚本路径包含无效段: $decodedPath" }
            require(segments.none { segment -> segment.any { it.isISOControl() || it == '"' } }) { "脚本路径包含非法字符: $decodedPath" }
            return segments.joinToString("/")
        }

        internal fun contentDispositionHeader(filename: String): String {
            val safe = buildString {
                for (ch in filename) {
                    append(if (ch.isISOControl() || ch == '"' || ch == '\\') '_' else ch)
                }
            }.ifBlank { "download" }
            return "attachment; filename=\"$safe\""
        }

        internal fun readUtf8JsonBody(session: NanoHTTPD.IHTTPSession): String? {
            val contentType = session.headers["content-type"]?.lowercase().orEmpty()
            // 只按「是不是 JSON + 有没有 body」判断，不能限定 POST。
            // 面板里有 22 处 PUT / DELETE handler 都读 JSON body（改密码、改用户名、更新用户/任务/
            // 环境变量/通知、关闭两步验证……），原来这里卡了 `method != POST` 直接返回 null，
            // 这些请求一律被当成空 body，表现为「请输入当前验证码」「参数不能为空」这类莫名其妙的报错，
            // 最严重的是 2FA 一旦开启就永远关不掉（DELETE /security/2fa 的 code 读不到）。
            if ("application/json" !in contentType) return null
            val contentLength = session.headers["content-length"]?.trim()?.toLongOrNull() ?: return null
            if (contentLength <= 0L || contentLength > MAX_JSON_BODY_BYTES) return null
            return try {
                val input = session.inputStream
                val buffer = ByteArray(contentLength.toInt())
                var offset = 0
                while (offset < buffer.size) {
                    val read = input.read(buffer, offset, buffer.size - offset)
                    if (read < 0) break
                    offset += read
                }
                String(buffer, 0, offset, Charsets.UTF_8).trim()
            } catch (_: Exception) { null }
        }

        private fun percentDecodePath(value: String): String {
            if ('%' !in value) return value
            val encodedBytes = Regex("%([0-9A-Fa-f]{2})").findAll(value)
                .map { it.groupValues[1].toInt(16) }
                .toList()
            if (encodedBytes.isEmpty() || encodedBytes.all { it == 0x25 }) return value
            val output = StringBuilder(value.length)
            val bytes = ByteArrayOutputStream()

            fun flushBytes() {
                if (bytes.size() > 0) {
                    output.append(String(bytes.toByteArray(), Charsets.UTF_8))
                    bytes.reset()
                }
            }

            var index = 0
            while (index < value.length) {
                val char = value[index]
                if (char == '%' && index + 2 < value.length) {
                    val high = value[index + 1].digitToIntOrNull(16)
                    val low = value[index + 2].digitToIntOrNull(16)
                    if (high != null && low != null) {
                        bytes.write((high shl 4) + low)
                        index += 3
                        continue
                    }
                }
                flushBytes()
                output.append(char)
                index++
            }
            flushBytes()
            return output.toString()
        }

        fun isRecoveryRequest(method: NanoHTTPD.Method, uri: String): Boolean {
            val base = normalizeApiPath(uri)
            return when (method) {
                NanoHTTPD.Method.GET -> base == "/api/system/backups" || base == "/api/system/backup/download" || base == "/api/system/restore/progress"
                NanoHTTPD.Method.POST -> base == "/api/system/backup" || base == "/api/system/backup/upload" || base == "/api/system/restore"
                NanoHTTPD.Method.DELETE -> base == "/api/system/backup"
                else -> false
            }
        }

        internal fun isSelfServiceSecurityRoute(method: NanoHTTPD.Method, uri: String): Boolean {
            val path = normalizeApiPath(uri)
            if (method == NanoHTTPD.Method.GET && path == "/api/security/sessions") return true
            if (method == NanoHTTPD.Method.GET && path == "/api/security/2fa/status") return true
            if (method == NanoHTTPD.Method.POST && path in setOf("/api/security/2fa/setup", "/api/security/2fa/verify")) return true
            if (method == NanoHTTPD.Method.DELETE && path == "/api/security/2fa") return true
            if (method != NanoHTTPD.Method.DELETE) return false
            if (path == "/api/security/sessions/others") return true
            return path.removePrefix("/api/security/sessions/").toLongOrNull() != null
        }

        internal fun openApiResource(uri: String): String {
            val parts = uri.substringBefore('?').removePrefix("/api/v1").removePrefix("/api").trim('/').split('/').filter(String::isNotEmpty)
            return when {
                parts.firstOrNull() == "system" && parts.getOrNull(1) in setOf("backup", "backups", "restore") -> "backup"
                parts.firstOrNull() != null -> parts.first()
                else -> "system"
            }
        }

        /**
         * 把创建/更新请求里的 scopes 归一成库里的统一形态（逗号分隔）。
         *
         * 请求体可能是 JSON 数组，也可能直接是字符串。原样把 `optString` 的结果落库会得到
         * `["tasks","envs"]` 这种带括号的字符串，读取端按逗号切分就永远匹配不上。
         */
        internal fun joinOpenApiScopes(json: JSONObject): String {
            val array = json.optJSONArray("scopes")
            if (array != null) {
                return (0 until array.length())
                    .map { array.optString(it).trim() }
                    .filter(String::isNotEmpty)
                    .joinToString(",")
            }
            return parseOpenApiScopes(json.optString("scopes")).joinToString(",")
        }

        internal fun isOpenApiScopeAllowed(scopes: String, uri: String): Boolean {
            return openApiResource(uri) in parseOpenApiScopes(scopes)
        }

        /**
         * 解析应用的作用域列表。
         *
         * `open_api_apps.scopes` 里存过两种形态：早期按请求体原样落库的 JSON 数组
         * （`["tasks","envs"]`），以及后来统一成的逗号分隔（`tasks,envs`）。这里两种都认，
         * 否则按逗号切成 `["tasks"` / `"envs"]` 之后永远匹配不上资源名，令牌换得到却调不了任何接口。
         */
        internal fun parseOpenApiScopes(scopes: String): Set<String> {
            val trimmed = scopes.trim()
            if (trimmed.isEmpty()) return emptySet()
            if (trimmed.startsWith("[")) {
                val array = runCatching { org.json.JSONArray(trimmed) }.getOrNull()
                if (array != null) {
                    return (0 until array.length()).mapNotNull { array.optString(it).trim().takeIf(String::isNotEmpty) }.toSet()
                }
            }
            return trimmed.split(',', '，', ';').map(String::trim).filter(String::isNotEmpty).toSet()
        }

        internal fun normalizeApiPath(uri: String): String {
            val path = uri.substringBefore('?').trimEnd('/')
            return if (path.startsWith("/api/v1/")) "/api/${path.removePrefix("/api/v1/")}" else path
        }

        internal fun batchMutationPayload(ids: List<Long>, affected: Int): JSONObject = JSONObject()
            .put("message", "批量操作完成")
            .put("count", affected)
            .put("success_count", affected)
            .put("affected", affected)
            .put("data", JSONObject().put("ids", JSONArray(ids)).put("count", affected).put("affected", affected))
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(LOCAL_USERS_CREATE_SQL)
        db.execSQL(
            """CREATE TABLE local_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                access_token TEXT NOT NULL UNIQUE,
                refresh_token TEXT NOT NULL UNIQUE,
                expires_at TEXT NOT NULL DEFAULT '',
                refresh_expires_at TEXT NOT NULL DEFAULT '',
                updated_at TEXT NOT NULL
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                command TEXT NOT NULL DEFAULT '',
                cron_expression TEXT NOT NULL DEFAULT '',
                task_type TEXT NOT NULL DEFAULT 'manual',
                python_version TEXT NOT NULL DEFAULT '',
                task_before TEXT NOT NULL DEFAULT '',
                task_after TEXT NOT NULL DEFAULT '',
                notify_on_failure INTEGER NOT NULL DEFAULT 0,
                notify_on_success INTEGER NOT NULL DEFAULT 0,
                notify_on_abort INTEGER NOT NULL DEFAULT 0,
                notification_channel_id INTEGER,
                status REAL NOT NULL DEFAULT 1,
                labels TEXT NOT NULL DEFAULT '[]',
                last_run_status TEXT NOT NULL DEFAULT '',
                last_run_logs TEXT NOT NULL DEFAULT '[]',
                last_log_id INTEGER NOT NULL DEFAULT 0,
                last_startup_auto_run_date TEXT NOT NULL DEFAULT '',
                last_run_at TEXT,
                timeout INTEGER NOT NULL DEFAULT 0,
                success_exit_codes TEXT NOT NULL DEFAULT '0',
                random_delay_seconds INTEGER,
                max_retries INTEGER NOT NULL DEFAULT 0,
                retry_interval INTEGER NOT NULL DEFAULT 0,
                depends_on INTEGER,
                sort_order INTEGER NOT NULL DEFAULT 0,
                subscription_locked INTEGER NOT NULL DEFAULT 0,
                log_path TEXT,
                last_running_time REAL,
                allow_multiple_instances INTEGER NOT NULL DEFAULT 0,
                schedule_policy TEXT NOT NULL DEFAULT 'skip',
                stop_schedule TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE envs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                value TEXT NOT NULL DEFAULT '',
                secret INTEGER NOT NULL DEFAULT 0,
                remarks TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1,
                groups_json TEXT NOT NULL DEFAULT '[]',
                sort_order INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE dependencies (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                type TEXT NOT NULL,
                python_version TEXT NOT NULL DEFAULT '',
                version TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'queued',
                log TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                UNIQUE(type, name, python_version)
            )""".trimIndent()
        )
        createScriptRuntimeTables(db)
        createTaskLogTables(db)
        createConfigTables(db)
        createNotificationTables(db)
        ensureSubscriptionsTable(db)
        createFallbackCoreTables(db)
        createManagementTables(db)
        createSecurityTables(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_local_sessions_user_id ON local_sessions(user_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_security_sessions_user_id ON security_sessions(user_id)")
        ensureDefaultDeps(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createScriptRuntimeTables(db)
        if (oldVersion < 3) db.execSQL("ALTER TABLE tasks ADD COLUMN last_run_logs TEXT NOT NULL DEFAULT '[]'")
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE tasks ADD COLUMN last_log_id INTEGER NOT NULL DEFAULT 0")
            createTaskLogTables(db)
        }
        if (oldVersion < 5) createConfigTables(db)
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE tasks ADD COLUMN task_before TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE tasks ADD COLUMN task_after TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 7) createNotificationTables(db)
        if (oldVersion < 8) createFallbackCoreTables(db)
        if (oldVersion < 9) {
            addColumnIfMissing(db, "local_users", "role", "TEXT NOT NULL DEFAULT 'admin'")
            addColumnIfMissing(db, "local_users", "enabled", "INTEGER NOT NULL DEFAULT 1")
            addColumnIfMissing(db, "local_users", "avatar_url", "TEXT NOT NULL DEFAULT ''")
            createManagementTables(db)
        }
        if (oldVersion < 10) createSecurityTables(db)
        if (oldVersion < 11) {
            // v0.4.7 wrote task log codes as 1=success, 2=failure, 3=running,
            // while all clients and the Go backend use 0=success, 1=failure, 2=running.
            db.execSQL("UPDATE task_logs_local SET status = CASE status WHEN 1 THEN 0 WHEN 2 THEN 1 WHEN 3 THEN 2 ELSE status END")
            createNotificationTables(db)
        }
        if (oldVersion in 4..11) {
            db.execSQL("ALTER TABLE task_logs_local ADD COLUMN log_cursor INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 13) normalizeAndDeduplicateDependencies(db)
        if (oldVersion < 14) {
            addColumnIfMissing(db, "tasks", "notify_on_failure", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "tasks", "notify_on_success", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "tasks", "notify_on_abort", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "tasks", "notification_channel_id", "INTEGER")
            addColumnIfMissing(db, "notification_channels", "push_scope", "TEXT NOT NULL DEFAULT 'default'")
            addColumnIfMissing(db, "notification_channels", "today_send_count", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "notification_channels", "today_send_date", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "notification_channels", "last_test_at", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "notification_channels", "last_test_status", "TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 15) ensureBackupCompatibilityColumns(db)
        if (oldVersion < 16) {
            addColumnIfMissing(db, "open_api_logs", "ip", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "open_api_logs", "duration", "INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE TABLE IF NOT EXISTS open_api_tokens (id INTEGER PRIMARY KEY AUTOINCREMENT, app_id INTEGER NOT NULL, access_token TEXT NOT NULL UNIQUE, expires_at TEXT NOT NULL, created_at TEXT NOT NULL)")
        }
        if (oldVersion < 17) {
            addColumnIfMissing(db, "local_sessions", "expires_at", "TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 18) {
            addColumnIfMissing(db, "local_sessions", "refresh_expires_at", "TEXT NOT NULL DEFAULT ''")
            // Legacy status 2 represented both running and aborted. An end time safely identifies terminal rows.
            db.execSQL("UPDATE task_logs_local SET status = 3 WHERE status = 2 AND ended_at <> ''")
        }
        if (requiresIdentitySessionMigration(oldVersion)) {
            db.execSQL(
                "UPDATE local_sessions SET refresh_expires_at = ? WHERE refresh_expires_at = '' OR refresh_expires_at = expires_at",
                arrayOf(legacyRefreshExpiry(Instant.now())),
            )
            migrateIdentitySessions(db)
        }
        if (oldVersion < 20) createTwoFactorTable(db)
        if (oldVersion < 21) {
            // 环境变量「敏感值」标记：与 Go 面板的 envs.secret 同一契约。
            // 老数据一律按普通变量处理（DEFAULT 0），不追溯改变任何已有行的可见性。
            addColumnIfMissing(db, "envs", "secret", "INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 22) {
            // 订阅类型收敛到 Go / 网页端的规范值：本机版早期把默认值写成 public-remote，
            // 而拉取逻辑只认 git-repo，导致「默认建出来的 Git 订阅」被当成单文件下载。
            // 老库里可能同时存在 public-remote（默认值）与 git_repo（下划线写法），一并归一。
            runCatching {
                db.execSQL("UPDATE local_subscriptions SET type = 'git-repo' WHERE type IN ('public-remote', 'git_repo', 'public_remote', '')")
                db.execSQL("UPDATE local_subscriptions SET type = 'single-file' WHERE type IN ('single_file', '')")
            }
        }
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, declaration: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            generateSequence { if (cursor.moveToNext()) cursor.getString(nameIndex) else null }.any { it == column }
        }
        if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $column $declaration")
    }

    private fun createFallbackCoreTables(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS task_views (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, filters TEXT NOT NULL DEFAULT '[]', sort_rules TEXT NOT NULL DEFAULT '[]', hidden INTEGER NOT NULL DEFAULT 0, sort_order INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS subscription_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, subscription_id INTEGER NOT NULL, level TEXT NOT NULL DEFAULT 'info', message TEXT NOT NULL, created_at TEXT NOT NULL)""")
        runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0") }
        ensureBackupCompatibilityColumns(db)
    }

    private fun createManagementTables(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS ssh_keys (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, private_key TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS platforms (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE, label TEXT NOT NULL DEFAULT '', icon TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS platform_tokens (id INTEGER PRIMARY KEY AUTOINCREMENT, platform_id INTEGER NOT NULL, name TEXT NOT NULL, token TEXT NOT NULL, remarks TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS open_api_apps (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, app_key TEXT NOT NULL UNIQUE, secret TEXT NOT NULL, scopes TEXT NOT NULL DEFAULT '', rate_limit INTEGER NOT NULL DEFAULT 60, enabled INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS open_api_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, app_id INTEGER NOT NULL, method TEXT NOT NULL DEFAULT '', path TEXT NOT NULL DEFAULT '', status_code INTEGER NOT NULL DEFAULT 0, ip TEXT NOT NULL DEFAULT '', duration INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS open_api_tokens (id INTEGER PRIMARY KEY AUTOINCREMENT, app_id INTEGER NOT NULL, access_token TEXT NOT NULL UNIQUE, expires_at TEXT NOT NULL, created_at TEXT NOT NULL)""")
        addColumnIfMissing(db, "open_api_logs", "ip", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "open_api_logs", "duration", "INTEGER NOT NULL DEFAULT 0")
        val now = Instant.now().toString()
        db.execSQL("INSERT INTO platforms(name,label,icon,created_at,updated_at) SELECT 'github','GitHub','',?,? WHERE NOT EXISTS(SELECT 1 FROM platforms WHERE name='github')", arrayOf(now, now))
    }

    private fun createSecurityTables(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS security_login_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '', status INTEGER NOT NULL, message TEXT NOT NULL DEFAULT '', client_name TEXT NOT NULL DEFAULT '', user_agent TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS security_sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL, username TEXT NOT NULL, access_token TEXT NOT NULL UNIQUE, ip TEXT NOT NULL DEFAULT '', client_name TEXT NOT NULL DEFAULT '', user_agent TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL, expires_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS security_ip_whitelist (id INTEGER PRIMARY KEY AUTOINCREMENT, ip TEXT NOT NULL UNIQUE, remarks TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS security_audit_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL DEFAULT '', ip TEXT NOT NULL DEFAULT '', action TEXT NOT NULL, detail TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS security_login_attempts (id INTEGER PRIMARY KEY AUTOINCREMENT, ip TEXT NOT NULL DEFAULT '', username TEXT NOT NULL DEFAULT '', count INTEGER NOT NULL DEFAULT 0, locked_at TEXT NOT NULL DEFAULT '', expires_at TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL, updated_at TEXT NOT NULL)""")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_login_attempts_identity ON security_login_attempts(ip, username)")
        createTwoFactorTable(db)
    }

    private fun createTwoFactorTable(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS two_factor_auths (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL UNIQUE,
                secret TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )""")
    }

    private fun migrateIdentitySessions(db: SQLiteDatabase) {
        addColumnIfMissing(db, "security_sessions", "user_id", "INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE security_sessions SET user_id=COALESCE((SELECT id FROM local_users WHERE local_users.username=security_sessions.username),0) WHERE user_id=0")
        db.execSQL("DELETE FROM security_sessions WHERE user_id=0")
        db.execSQL("ALTER TABLE local_sessions RENAME TO local_sessions_legacy")
        db.execSQL("""CREATE TABLE local_sessions (id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL, access_token TEXT NOT NULL UNIQUE, refresh_token TEXT NOT NULL UNIQUE, expires_at TEXT NOT NULL DEFAULT '', refresh_expires_at TEXT NOT NULL DEFAULT '', updated_at TEXT NOT NULL)""")
        db.execSQL(IDENTITY_SESSION_COPY_SQL)
        db.execSQL("DROP TABLE local_sessions_legacy")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_local_sessions_user_id ON local_sessions(user_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_security_sessions_user_id ON security_sessions(user_id)")
        migrateLegacyAvatar(db)
    }

    private fun migrateLegacyAvatar(db: SQLiteDatabase) {
        val avatarUserIds = mutableListOf<Long>()
        db.query("local_users", arrayOf("id"), "avatar_url<>''", null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) avatarUserIds += cursor.getLong(0)
        }
        if (avatarUserIds.size != 1) {
            db.execSQL("UPDATE local_users SET avatar_url='' WHERE avatar_url<>''")
            return
        }
        val userId = avatarUserIds.single()
        val target = File(appContext.filesDir, "avatar-$userId.bin")
        if (target.isFile) return
        val currentNames = mutableSetOf<String>()
        db.query("local_users", arrayOf("id"), null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) currentNames += "avatar-${cursor.getLong(0)}.bin"
        }
        val legacyFiles = appContext.filesDir.listFiles().orEmpty().filter {
            it.isFile && it.name.matches(Regex("avatar-\\d+\\.bin")) && it.name !in currentNames
        }
        val migrated = legacyFiles.singleOrNull()?.runCatching { copyTo(target, overwrite = false) }?.isSuccess == true
        if (!migrated) {
            db.update("local_users", ContentValues().apply { put("avatar_url", "") }, "id=?", arrayOf(userId.toString()))
        }
    }

    private fun createScriptRuntimeTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS script_versions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                script_path TEXT NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                version INTEGER NOT NULL,
                message TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL
            )""".trimIndent()
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS script_runs (
                id TEXT PRIMARY KEY,
                status TEXT NOT NULL,
                logs_json TEXT NOT NULL DEFAULT '[]',
                done INTEGER NOT NULL DEFAULT 0,
                exit_code INTEGER,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )""".trimIndent()
        )
    }

    private fun createTaskLogTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS task_logs_local (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id INTEGER NOT NULL,
                content TEXT NOT NULL DEFAULT '',
                logs_json TEXT NOT NULL DEFAULT '[]',
                status INTEGER NOT NULL DEFAULT 2,
                exit_code INTEGER,
                duration REAL NOT NULL DEFAULT 0,
                started_at TEXT NOT NULL,
                ended_at TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL,
                log_cursor INTEGER NOT NULL DEFAULT 0
            )""".trimIndent()
        )
    }

    private fun createNotificationTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS notification_channels (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                type TEXT NOT NULL,
                config TEXT NOT NULL DEFAULT '{}',
                push_scope TEXT NOT NULL DEFAULT 'default',
                enabled INTEGER NOT NULL DEFAULT 1,
                today_send_count INTEGER NOT NULL DEFAULT 0,
                today_send_date TEXT NOT NULL DEFAULT '',
                last_test_at TEXT NOT NULL DEFAULT '',
                last_test_status TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )""".trimIndent()
        )
        val now = Instant.now().toString()
        db.execSQL("INSERT INTO notification_channels(name,type,config,enabled,created_at,updated_at) SELECT 'Android 本地通知','android_local','{}',1,?,? WHERE NOT EXISTS (SELECT 1 FROM notification_channels WHERE type='android_local')", arrayOf(now, now))
    }

    private fun createConfigTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS local_configs (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL DEFAULT '',
                updated_at TEXT NOT NULL
            )""".trimIndent()
        )
        ensureMirrorDefaults(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (localBackupService.hasPendingRestore()) {
            check(maintenanceGate.beginMaintenance(TimeUnit.SECONDS.toMillis(10))) { "无法进入恢复维护模式" }
            try {
                localBackupService.recoverPendingRestore(db)
            } finally {
                maintenanceGate.endMaintenance()
            }
        }
        createSecurityTables(db)
        synchronized(AndroidLinuxRuntime.mirrorConfigLock) {
            ensureMirrorDefaults(db)
        }
        normalizeAndDeduplicateDependencies(db)
        db.execSQL("UPDATE notification_channels SET type='pushplus' WHERE lower(type)='pludplus'")
        cleanupStorage(db)
        settleInterruptedTasksOnStartup(db)
    }

    private fun normalizeAndDeduplicateDependencies(db: SQLiteDatabase) {
        val rows = mutableListOf<Pair<Long, Triple<String, String, String>>>()
        db.query("dependencies", arrayOf("id", "type", "name", "python_version"), null, null, null, null, "updated_at DESC, id DESC").use { cursor ->
            while (cursor.moveToNext()) {
                val type = normalizeDependencyType(cursor.string("type")) ?: cursor.string("type")
                val version = if (type == "python") cursor.string("python_version").ifBlank { DependencyStorage.PYTHON_VERSION } else ""
                rows += cursor.long("id") to Triple(type, DependencyStorage.normalizedName(type, cursor.string("name")), version)
            }
        }
        val seen = mutableSetOf<Triple<String, String, String>>()
        val retained = rows.filter { (_, identity) -> seen.add(identity) }
        rows.filterNot { it in retained }.forEach { (id, _) -> db.delete("dependencies", "id = ?", arrayOf(id.toString())) }
        retained.forEach { (id, identity) ->
            db.update("dependencies", ContentValues().apply {
                put("type", identity.first); put("name", identity.second); put("python_version", identity.third)
            }, "id = ?", arrayOf(id.toString()))
        }
        runCatching { db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_dependencies_identity ON dependencies(type, name, python_version)") }
    }

    private fun cleanupStorage(db: SQLiteDatabase) {
        db.execSQL("DELETE FROM task_logs_local WHERE id NOT IN (SELECT id FROM task_logs_local ORDER BY id DESC LIMIT ${DependencyStorage.MAX_TASK_LOGS})")
        db.execSQL("DELETE FROM script_runs WHERE id NOT IN (SELECT id FROM script_runs ORDER BY updated_at DESC LIMIT ${DependencyStorage.MAX_SCRIPT_RUNS})")
        DependencyStorage.retainNewest(backupsRoot(), DependencyStorage.MAX_BACKUPS)
        DependencyStorage.removeExpired(File(appContext.cacheDir, "script-runs"), DependencyStorage.TEMP_MAX_AGE_MILLIS)
        DependencyStorage.removeExpired(File(appContext.cacheDir, "portable-backups"), DependencyStorage.TEMP_MAX_AGE_MILLIS)
        DependencyStorage.trimDirectory(DependencyStorage.npmCache(appContext.filesDir), DependencyStorage.MAX_CACHE_BYTES)
    }

    private fun ensureMirrorDefaults(db: SQLiteDatabase) {
        val distribution = AndroidLinuxRuntime.selectedDistribution(appContext)
        val defaults = mapOf(
            AndroidLinuxRuntime.PIP_MIRROR_KEY to AndroidLinuxRuntime.PYTHON_PIP_ALIBABA_INDEX,
            AndroidLinuxRuntime.NPM_MIRROR_KEY to AndroidLinuxRuntime.NODE_NPM_NPMMIRROR_REGISTRY,
            AndroidLinuxRuntime.LINUX_MIRROR_KEY to AndroidLinuxRuntime.defaultLinuxMirror(distribution),
        )
        val editor = configPrefs.edit()
        var preferencesChanged = false
        val legacyMirrors = db.query("local_configs", arrayOf("value"), "key = ?", arrayOf("dependency_mirrors"), null, null, null).use { cursor ->
            if (!cursor.moveToFirst()) null else runCatching { JSONObject(cursor.string("value")) }.getOrNull()
        }
        defaults.forEach { (key, defaultValue) ->
            val persisted = db.query("local_configs", arrayOf("value"), "key = ?", arrayOf(key), null, null, null).use { cursor ->
                if (cursor.moveToFirst()) cursor.string("value") else null
            }
            val imported = configPrefs.getString(key, null)
                ?: legacyMirrors?.optString(key)?.takeIf { it.isNotBlank() }
                ?: legacyMirrors?.optString(key.removeSuffix("_mirror"))?.takeIf { it.isNotBlank() }
            val value = if (key == AndroidLinuxRuntime.LINUX_MIRROR_KEY) {
                AndroidLinuxRuntime.coerceLinuxMirror(distribution, persisted, imported)
            } else {
                AndroidLinuxRuntime.resolveMirrorValue(persisted, imported, defaultValue)
            }
            if (persisted != value) {
                db.insertWithOnConflict("local_configs", null, ContentValues().apply {
                    put("key", key)
                    put("value", value)
                    put("updated_at", Instant.now().toString())
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            if (configPrefs.getString(key, null) != value) {
                editor.putString(key, value)
                preferencesChanged = true
            }
        }
        if (preferencesChanged) check(editor.commit()) { "无法持久化镜像配置" }
    }


    private fun listUsers(): NanoHTTPD.Response {
        val rows = JSONArray()
        val usernames = ArrayList<String>()
        readableDatabase.query("local_users", arrayOf("id", "username", "role", "enabled", "created_at", "updated_at"), null, null, null, null, "id ASC").use { cursor ->
            while (cursor.moveToNext()) {
                val username = cursor.string("username")
                usernames += username
                rows.put(JSONObject().apply {
                    put("id", cursor.long("id"))
                    put("username", username)
                    put("created_at", cursor.string("created_at"))
                    put("updated_at", cursor.string("updated_at"))
                    put("role", cursor.string("role"))
                    put("enabled", cursor.int("enabled") != 0)
                })
            }
        }
        for (index in 0 until rows.length()) {
            rows.getJSONObject(index).put("last_login_at", lastLoginAtValue(usernames[index]))
        }
        return ok(JSONObject().put("data", rows).put("total", rows.length()))
    }

    // App runtime log file for device testing
    private val appLogFile by lazy {
        File(appContext.filesDir, "app-runtime.log").also { f ->
            f.writeText("=== daidai-panel-native runtime log ===\n")
        }
    }

    fun appLog(tag: String, message: String) {
        synchronized(appLogFile) {
            if (appLogFile.length() > MAX_APP_LOG_BYTES) {
                val tail = appLogFile.readText().takeLast((MAX_APP_LOG_BYTES / 2).toInt())
                appLogFile.writeText("=== daidai-panel-native runtime log (trimmed) ===\n$tail")
            }
            appLogFile.appendText(Instant.now().toString() + " [" + tag + "] " + message + "\n")
        }
    }

    fun readAppLog(): String = appLogFile.readText()

    fun serveAuth(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val uri = normalizeApiPath(session.uri)
        return when {
            session.method == NanoHTTPD.Method.GET && uri == "/api/auth/check-init" ->
                ok(JSONObject().put("need_init", needsInitialization(count(readableDatabase, "local_users"))))
            session.method == NanoHTTPD.Method.POST && uri == "/api/auth/init" ->
                initializeAdmin(body(session))
            session.method == NanoHTTPD.Method.POST && uri == "/api/auth/login" ->
                login(session, body(session))
            session.method == NanoHTTPD.Method.POST && uri == "/api/auth/refresh" ->
                refresh(session)
            session.method == NanoHTTPD.Method.GET && uri == "/api/auth/user" ->
                authenticated(session) { userId -> ok(JSONObject().put("user", userJson(userId))) }
            session.method == NanoHTTPD.Method.POST && uri == "/api/auth/logout" ->
                authenticated(session) { _ -> revokeAccessToken(bearerToken(session), "logout"); ok(JSONObject().put("message", "ok")) }
            session.method == NanoHTTPD.Method.GET && uri == "/api/auth/captcha-config" ->
                ok(JSONObject().put("enabled", false).put("configured", true).put("implemented", false).put("required", false).put("captcha_id", "").put("require_after_failures", 0).put("message", ""))
            uri.startsWith("/api/auth/users") -> serveUsers(session, "/api/auth/users")
            session.method == NanoHTTPD.Method.GET && uri == "/api/auth/user-list" -> requireAdmin(session) { listUsers() }
            session.method == NanoHTTPD.Method.PUT && uri == "/api/auth/password" -> authenticated(session) { userId -> changeOwnPassword(userId, body(session)) }
            session.method == NanoHTTPD.Method.PUT && uri == "/api/auth/username" -> authenticated(session) { userId -> changeOwnUsername(userId, body(session)) }
            session.method == NanoHTTPD.Method.POST && uri == "/api/auth/avatar" -> authenticated(session) { userId -> uploadAvatar(session, userId) }
            session.method == NanoHTTPD.Method.DELETE && uri == "/api/auth/avatar" -> authenticated(session) { userId -> deleteAvatar(userId) }
            session.method == NanoHTTPD.Method.GET && uri == "/api/auth/avatar/file" -> authenticated(session) { userId -> serveAvatar(userId) }
            session.method == NanoHTTPD.Method.POST && uri == "/api/auth/passkey/login/begin" -> passkeyUnsupported()
            session.method == NanoHTTPD.Method.POST && uri == "/api/auth/passkey/login/finish" -> passkeyUnsupported()
            session.method == NanoHTTPD.Method.GET && uri == "/api/auth/preferences" ->
                authenticated(session) { userId -> getUserPreferences(userId) }
            session.method == NanoHTTPD.Method.PUT && uri == "/api/auth/preferences" ->
                authenticated(session) { userId -> updateUserPreferences(userId, body(session)) }
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "认证接口不存在")
        }
    }

    /**
     * 通行密钥相关接口的统一回应：本机版不支持。
     *
     * 用 501 Not Implemented + 稳定错误码 `passkey_unsupported`，而不是笼统的 404：
     * 网页端与 APP 能据此显示「本机版不支持通行密钥，请改用密码登录」，
     * 用户不会以为是自己点错了。真正的 WebAuthn 需要 CBOR/COSE 解析与 ES256/RS256 验签，
     * 不在本机版范围内（Go 面板有完整实现）。
     */
    private fun passkeyUnsupported(): NanoHTTPD.Response = error(
        NanoHTTPD.Response.Status.NOT_IMPLEMENTED,
        "本机版不支持通行密钥（WebAuthn），请使用密码登录",
        JSONObject().put("code", "passkey_unsupported").put("supported", false),
    )

    fun serveSecurity(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val uri = normalizeApiPath(session.uri)
        val tail = uri.removePrefix("/api/security/")
        val parts = tail.split('/').filter(String::isNotBlank)
        // 通行密钥（WebAuthn）不在本机版支持范围内：它需要完整 CBOR/COSE 解析与签名校验，
        // 本机版没有实现。这里显式回 501 + 稳定错误码，而不是让它落到「认证接口不存在」这种
        // 含糊的 404 —— 网页端据此能给出「本机版不支持」的准确提示，而不是让用户反复重试。
        if (uri.startsWith("/api/security/passkeys")) return passkeyUnsupported()
        if (isSelfServiceSecurityRoute(session.method, uri)) {
            return authenticated(session) {
                when {
                    session.method == NanoHTTPD.Method.GET && uri == "/api/security/sessions" -> listSecuritySessions(session)
                    session.method == NanoHTTPD.Method.DELETE && uri == "/api/security/sessions/others" -> revokeOtherSessions(session)
                    session.method == NanoHTTPD.Method.GET && uri == "/api/security/2fa/status" -> twoFaStatus(it)
                    session.method == NanoHTTPD.Method.POST && uri == "/api/security/2fa/setup" -> twoFaSetup(it)
                    session.method == NanoHTTPD.Method.POST && uri == "/api/security/2fa/verify" -> twoFaVerify(it, body(session))
                    session.method == NanoHTTPD.Method.DELETE && uri == "/api/security/2fa" -> twoFaDisable(it, body(session))
                    else -> revokeSession(session, parts[1].toLong())
                }
            }
        }
        return requireAdmin(session) { serveAdminSecurity(session, uri, parts) }
    }

    private fun serveAdminSecurity(session: NanoHTTPD.IHTTPSession, uri: String, parts: List<String>): NanoHTTPD.Response {
        return when {
            session.method == NanoHTTPD.Method.GET && uri == "/api/security/login-logs" -> listSecurityLogs(session, "security_login_logs")
            session.method == NanoHTTPD.Method.DELETE && uri == "/api/security/login-logs" -> {
                val deleted = writableDatabase.delete("security_login_logs", null, null)
                audit(session, "login_logs.clear", "deleted=$deleted")
                ok(JSONObject().put("message", "登录日志已清理").put("deleted", deleted))
            }
            session.method == NanoHTTPD.Method.GET && uri == "/api/security/sessions" -> listSecuritySessions(session)
            session.method == NanoHTTPD.Method.DELETE && uri == "/api/security/sessions/others" -> revokeOtherSessions(session)
            session.method == NanoHTTPD.Method.DELETE && parts.firstOrNull() == "sessions" && parts.getOrNull(1)?.toLongOrNull() != null -> revokeSession(session, parts[1].toLong())
            session.method == NanoHTTPD.Method.GET && uri == "/api/security/ip-whitelist" -> listIpWhitelist()
            session.method == NanoHTTPD.Method.POST && uri == "/api/security/ip-whitelist" -> createIpWhitelist(session, body(session))
            parts.firstOrNull() == "ip-whitelist" && parts.getOrNull(1)?.toLongOrNull() != null -> mutateIpWhitelist(session, parts[1].toLong(), parts.getOrNull(2))
            session.method == NanoHTTPD.Method.GET && uri == "/api/security/login-stats" -> loginStats()
            session.method == NanoHTTPD.Method.GET && uri == "/api/security/audit-logs" -> listSecurityLogs(session, "security_audit_logs")
            session.method == NanoHTTPD.Method.GET && uri == "/api/security/2fa/status" -> {
                val user = currentUser(session) ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
                twoFaStatus(user.id)
            }
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "安全接口不存在")
        }
    }

    private fun listSecurityLogs(session: NanoHTTPD.IHTTPSession, table: String): NanoHTTPD.Response {
        val page = (session.parameters["page"]?.firstOrNull()?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val size = (session.parameters["page_size"]?.firstOrNull()?.toIntOrNull() ?: 100).coerceIn(1, 200)
        val username = session.parameters["username"]?.firstOrNull()?.trim().orEmpty()
        val where = if (username.isNotEmpty()) " WHERE username = ?" else ""
        val args = if (username.isNotEmpty()) arrayOf(username) else emptyArray()
        val total = readableDatabase.rawQuery("SELECT COUNT(*) FROM $table$where", args).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val rows = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM $table$where ORDER BY id DESC LIMIT ? OFFSET ?", args + arrayOf(size.toString(), ((page - 1) * size).toString())).use { c ->
            while (c.moveToNext()) rows.put(JSONObject().apply {
                put("id", c.long("id")); put("username", c.string("username")); put("ip", c.string("ip")); put("created_at", c.string("created_at"))
                if (table == "security_login_logs") { put("status", c.int("status")); put("message", c.string("message")); put("client_name", c.string("client_name")); put("user_agent", c.string("user_agent")) }
                else { put("action", c.string("action")); put("detail", c.string("detail")) }
            })
        }
        return ok(JSONObject().put("data", rows).put("total", total).put("page", page).put("page_size", size))
    }

    private fun listSecuritySessions(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val current = bearerToken(session)
        val userId = currentUser(session)?.id ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
        val rows = queryRows("SELECT id,username,access_token,ip,client_name,user_agent,created_at,expires_at FROM security_sessions WHERE user_id=? ORDER BY id DESC", arrayOf(userId.toString())) { c ->
            JSONObject().put("id", c.long("id")).put("username", c.string("username")).put("ip", c.string("ip"))
                .put("client_name", c.string("client_name")).put("user_agent", c.string("user_agent"))
                .put("created_at", c.string("created_at")).put("expires_at", c.string("expires_at")).put("current", c.string("access_token") == current)
        }
        return ok(JSONObject().put("data", rows).put("total", rows.length()))
    }

    private fun revokeOtherSessions(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val token = bearerToken(session).orEmpty()
        val userId = currentUser(session)?.id ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
        val db = writableDatabase
        var deleted = 0
        db.beginTransaction()
        try {
            deleted = db.delete("security_sessions", "user_id=? AND access_token<>?", arrayOf(userId.toString(), token))
            db.delete("local_sessions", "user_id=? AND access_token<>?", arrayOf(userId.toString(), token))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        audit(session, "sessions.revoke_others", "deleted=$deleted")
        return ok(JSONObject().put("message", "其他会话已撤销").put("deleted", deleted))
    }

    private fun revokeSession(session: NanoHTTPD.IHTTPSession, id: Long): NanoHTTPD.Response {
        val userId = currentUser(session)?.id ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
        val token = readableDatabase.query("security_sessions", arrayOf("access_token"), "id=? AND user_id=?", arrayOf(id.toString(), userId.toString()), null, null, null).use { if (it.moveToFirst()) it.getString(0) else null }
            ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "会话不存在")
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (db.delete("security_sessions", "id=? AND user_id=?", arrayOf(id.toString(), userId.toString())) != 1) {
                return error(NanoHTTPD.Response.Status.NOT_FOUND, "会话不存在")
            }
            db.delete("local_sessions", "access_token=? AND user_id=?", arrayOf(token, userId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        audit(session, "session.revoke", "id=$id")
        return ok(JSONObject().put("message", "会话已撤销").put("id", id))
    }

    private fun listIpWhitelist(): NanoHTTPD.Response {
        val rows = queryRows("SELECT id,ip,remarks,enabled,created_at,updated_at FROM security_ip_whitelist ORDER BY id") { c ->
            JSONObject().put("id", c.long("id")).put("ip", c.string("ip")).put("remarks", c.string("remarks")).put("enabled", c.int("enabled") != 0).put("created_at", c.string("created_at")).put("updated_at", c.string("updated_at"))
        }
        return ok(JSONObject().put("data", rows).put("total", rows.length()))
    }

    private fun createIpWhitelist(session: NanoHTTPD.IHTTPSession, json: JSONObject): NanoHTTPD.Response {
        val ip = json.optString("ip").trim()
        if (ip.isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "IP 地址不能为空")
        val now = Instant.now().toString()
        return try {
            val id = writableDatabase.insertOrThrow("security_ip_whitelist", null, ContentValues().apply { put("ip", ip); put("remarks", json.optString("remarks")); put("enabled", if (json.optBoolean("enabled", true)) 1 else 0); put("created_at", now); put("updated_at", now) })
            audit(session, "ip_whitelist.create", "id=$id ip=$ip")
            ok(JSONObject().put("data", JSONObject().put("id", id).put("ip", ip)))
        } catch (_: Exception) { error(NanoHTTPD.Response.Status.CONFLICT, "IP 已存在") }
    }

    private fun mutateIpWhitelist(session: NanoHTTPD.IHTTPSession, id: Long, action: String?): NanoHTTPD.Response {
        if (session.method == NanoHTTPD.Method.DELETE && action == null) {
            val deleted = writableDatabase.delete("security_ip_whitelist", "id=?", arrayOf(id.toString()))
            if (deleted == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "白名单不存在")
            audit(session, "ip_whitelist.delete", "id=$id")
            return ok(JSONObject().put("message", "已删除").put("id", id))
        }
        if ((session.method == NanoHTTPD.Method.POST || session.method == NanoHTTPD.Method.PUT) && (action == "enable" || action == "disable")) {
            val enabled = action == "enable"
            val changed = writableDatabase.update("security_ip_whitelist", ContentValues().apply { put("enabled", if (enabled) 1 else 0); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(id.toString()))
            if (changed == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "白名单不存在")
            audit(session, "ip_whitelist.$action", "id=$id")
            return ok(JSONObject().put("data", JSONObject().put("id", id).put("enabled", enabled)))
        }
        if (session.method == NanoHTTPD.Method.PUT && action == null) {
            val json = body(session); val values = ContentValues().apply { if (json.has("ip")) put("ip", json.optString("ip").trim()); if (json.has("remarks")) put("remarks", json.optString("remarks")); if (json.has("enabled")) put("enabled", if (json.optBoolean("enabled")) 1 else 0); put("updated_at", Instant.now().toString()) }
            val changed = writableDatabase.update("security_ip_whitelist", values, "id=?", arrayOf(id.toString()))
            if (changed == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "白名单不存在")
            audit(session, "ip_whitelist.update", "id=$id")
            return ok(JSONObject().put("data", JSONObject().put("id", id)))
        }
        return error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "不支持的白名单操作")
    }

    private fun loginStats(): NanoHTTPD.Response {
        fun n(where: String) = readableDatabase.rawQuery("SELECT COUNT(*) FROM security_login_logs WHERE $where", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        return ok(JSONObject().put("data", JSONObject().put("total", n("1=1")).put("success", n("status=0")).put("failed", n("status<>0")).put("today", n("date(created_at)=date('now')")).put("today_success", n("status=0 AND date(created_at)=date('now')")).put("today_failed", n("status<>0 AND date(created_at)=date('now')"))))
    }

    private data class TwoFaRecord(val secret: String, val enabled: Boolean)

    private fun twoFaRecord(userId: Long): TwoFaRecord? =
        readableDatabase.rawQuery(
            "SELECT secret, enabled FROM two_factor_auths WHERE user_id=? LIMIT 1",
            arrayOf(userId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else TwoFaRecord(cursor.string("secret"), cursor.int("enabled") == 1)
        }

    private fun twoFaStatus(userId: Long): NanoHTTPD.Response {
        val record = twoFaRecord(userId)
        return ok(
            JSONObject().put(
                "data",
                JSONObject()
                    .put("enabled", record?.enabled == true)
                    .put("supported", true),
            ),
        )
    }

    private fun twoFaSetup(userId: Long): NanoHTTPD.Response {
        val username = readableDatabase.rawQuery("SELECT username FROM local_users WHERE id=? LIMIT 1", arrayOf(userId.toString())).use {
            if (!it.moveToFirst()) "" else it.string("username")
        }
        if (username.isBlank()) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
        if (twoFaRecord(userId)?.enabled == true) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请先关闭两步验证再重新绑定")
        }
        val secret = Totp.generateSecret()
        val now = Instant.now().toString()
        val values = ContentValues().apply {
            put("secret", secret)
            put("enabled", 0)
            put("updated_at", now)
        }
        if (twoFaRecord(userId) == null) {
            values.put("user_id", userId)
            values.put("created_at", now)
            writableDatabase.insertOrThrow("two_factor_auths", null, values)
        } else {
            writableDatabase.update("two_factor_auths", values, "user_id=?", arrayOf(userId.toString()))
        }
        return ok(
            JSONObject().put(
                "data",
                JSONObject().put("secret", secret).put("uri", Totp.uri(username, secret)),
            ),
        )
    }

    private fun twoFaVerify(userId: Long, json: JSONObject): NanoHTTPD.Response {
        val code = json.optString("code").trim()
        if (code.isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请输入验证码")
        val record = twoFaRecord(userId) ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请先获取两步验证密钥")
        if (!Totp.validate(record.secret, code)) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "验证码错误")
        writableDatabase.update(
            "two_factor_auths",
            ContentValues().apply {
                put("enabled", 1)
                put("updated_at", Instant.now().toString())
            },
            "user_id=?",
            arrayOf(userId.toString()),
        )
        return ok(JSONObject().put("message", "两步验证已启用").put("data", JSONObject().put("enabled", true)))
    }

    private fun twoFaDisable(userId: Long, json: JSONObject): NanoHTTPD.Response {
        val record = twoFaRecord(userId)
        if (record?.enabled == true) {
            val code = json.optString("code").trim()
            if (code.isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请输入当前验证码")
            if (!Totp.validate(record.secret, code)) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "验证码错误")
        }
        writableDatabase.delete("two_factor_auths", "user_id=?", arrayOf(userId.toString()))
        return ok(JSONObject().put("message", "两步验证已关闭").put("data", JSONObject().put("enabled", false)))
    }

    private fun audit(session: NanoHTTPD.IHTTPSession, action: String, detail: String) {
        val username = currentUsername(session)
        writableDatabase.insert("security_audit_logs", null, ContentValues().apply { put("username", username); put("ip", requestIp(session)); put("action", action); put("detail", detail); put("created_at", Instant.now().toString()) })
    }

    private fun currentUsername(session: NanoHTTPD.IHTTPSession): String = currentUser(session)?.username.orEmpty()
    private fun requestIp(session: NanoHTTPD.IHTTPSession): String = trustedClientIp(session.remoteIpAddress.orEmpty(), session.headers["x-forwarded-for"])
    private fun clientName(session: NanoHTTPD.IHTTPSession): String = session.headers["x-client-name"]?.takeIf(String::isNotBlank) ?: "Flutter Android"

    fun isAuthorized(session: NanoHTTPD.IHTTPSession): Boolean {
        return currentUser(session) != null
    }

    private data class SessionUser(val id: Long, val username: String, val role: String)

    private fun currentUser(session: NanoHTTPD.IHTTPSession): SessionUser? {
        val token = bearerToken(session) ?: return null
        return readableDatabase.rawQuery(
            """SELECT u.id,u.username,u.role FROM local_sessions s
                JOIN security_sessions ss ON ss.access_token=s.access_token AND ss.user_id=s.user_id
                JOIN local_users u ON u.id=s.user_id
                WHERE s.access_token=? AND (s.expires_at='' OR s.expires_at>?) AND (ss.expires_at='' OR ss.expires_at>?) AND u.enabled=1 LIMIT 1""".trimIndent(),
            arrayOf(token, Instant.now().toString(), Instant.now().toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else SessionUser(cursor.long("id"), cursor.string("username"), cursor.string("role"))
        }
    }

    private fun requireAdmin(session: NanoHTTPD.IHTTPSession, action: () -> NanoHTTPD.Response): NanoHTTPD.Response {
        val user = currentUser(session) ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
        return if (roleAtLeast(user.role, "admin")) action() else error(NanoHTTPD.Response.Status.FORBIDDEN, "需要管理员权限")
    }

    private fun rejectIfUserBelowRole(session: NanoHTTPD.IHTTPSession, minRole: String): NanoHTTPD.Response? {
        val user = currentUser(session) ?: return null
        return if (roleAtLeast(user.role, minRole)) null else error(NanoHTTPD.Response.Status.FORBIDDEN, "权限不足")
    }

    private fun rejectIfUserCannotMutate(session: NanoHTTPD.IHTTPSession, minRole: String = "operator"): NanoHTTPD.Response? {
        if (session.method == NanoHTTPD.Method.GET || session.method == NanoHTTPD.Method.HEAD) return null
        return rejectIfUserBelowRole(session, minRole)
    }

    fun serveTerminal(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        rejectIfUserBelowRole(session, "operator")?.let { return it }
        return authenticated(session) {
        val uri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val parts = uri.trim('/').split('/').filter(String::isNotBlank)
        val id = parts.getOrNull(2).orEmpty()
        val action = parts.getOrNull(3).orEmpty()
        try {
            when {
                session.method == NanoHTTPD.Method.POST && parts == listOf("terminal", "sessions") -> {
                    val payload = body(session)
                    val rows = payload.optInt("rows", 24)
                    val columns = payload.optInt("columns", 80)
                    val rootfsCommand = AndroidLinuxRuntime.guestCommand(
                        appContext,
                        appContext.filesDir,
                        listOf("/bin/bash", "-l"),
                    ) ?: return@authenticated error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "ROOTFS_TERMINAL_UNAVAILABLE")
                    val data = terminalSessions.create(rootfsCommand, terminalEnvironment(), appContext.filesDir, "/bin/bash", rows, columns)
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.CREATED, "application/json; charset=utf-8", JSONObject().put("data", data).toString())
                }
                session.method == NanoHTTPD.Method.GET && id.isNotBlank() && action.isBlank() ->
                    ok(JSONObject().put("data", terminalSessions.get(id, session.parms["cursor"]?.toLongOrNull() ?: 0L)))
                session.method == NanoHTTPD.Method.POST && id.isNotBlank() && action == "input" -> {
                    val payload = body(session)
                    val encoding = payload.optString("encoding", "utf8")
                    val raw = payload.optString("data")
                    val bytes = if (encoding == "base64") Base64.decode(raw, Base64.DEFAULT) else raw.toByteArray(Charsets.UTF_8)
                    terminalSessions.write(id, bytes)
                    ok(JSONObject().put("status", "accepted"))
                }
                session.method == NanoHTTPD.Method.PUT && id.isNotBlank() && action == "resize" -> {
                    val payload = body(session)
                    terminalSessions.resize(id, payload.optInt("rows", 24), payload.optInt("columns", 80))
                    ok(JSONObject().put("status", "resized"))
                }
                session.method == NanoHTTPD.Method.PUT && id.isNotBlank() && action == "stop" ->
                    ok(JSONObject().put("data", terminalSessions.stop(id)))
                session.method == NanoHTTPD.Method.DELETE && id.isNotBlank() && action.isBlank() -> {
                    terminalSessions.remove(id)
                    ok(JSONObject().put("status", "deleted"))
                }
                else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "终端接口不存在")
            }
        } catch (error: NoSuchElementException) {
            error(NanoHTTPD.Response.Status.NOT_FOUND, error.message ?: "终端会话不存在")
        } catch (error: IllegalArgumentException) {
            error(NanoHTTPD.Response.Status.BAD_REQUEST, error.message ?: "终端请求无效")
        } catch (error: IllegalStateException) {
            error(NanoHTTPD.Response.Status.CONFLICT, error.message ?: "终端会话状态冲突")
        }
        }
    }

    fun dashboard(): JSONObject {
        val db = readableDatabase
        val taskCount = count(db, "tasks")
        val enabledTasks = count(db, "tasks", "status > 0")
        val runningTasks = count(db, "tasks", "status = 2")
        val successLogs = count(db, "task_logs_local", "status = 0")
        val failedLogs = count(db, "task_logs_local", "status = 1")
        return JSONObject().put(
            "data",
            JSONObject()
                .put("task_count", taskCount)
                .put("enabled_tasks", enabledTasks)
                .put("running_tasks", runningTasks)
                .put("success_logs", successLogs)
                .put("failed_logs", failedLogs)
                .put("recent_logs", queryRows("SELECT * FROM task_logs_local ORDER BY id DESC LIMIT 10") { taskLogJson(it) })
                .put("daily_stats", JSONArray())
        )
    }

    fun serveUsers(session: NanoHTTPD.IHTTPSession, prefix: String = "/api/users"): NanoHTTPD.Response {
        return requireAdmin(session) {
            val tail = normalizeApiPath(session.uri).removePrefix(normalizeApiPath(prefix)).trim('/')
            val parts = if (tail.isBlank()) emptyList() else tail.split('/')
            val id = parts.firstOrNull()?.toLongOrNull()
            when {
                session.method == NanoHTTPD.Method.GET && id == null -> listUsers()
                session.method == NanoHTTPD.Method.POST && id == null -> createUser(body(session))
                session.method == NanoHTTPD.Method.PUT && id != null && parts.getOrNull(1) == "reset-password" -> resetUserPassword(id, body(session).optString("password"))
                session.method == NanoHTTPD.Method.PUT && id != null -> updateUser(id, body(session))
                session.method == NanoHTTPD.Method.DELETE && id != null -> deleteUser(id)
                else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "用户接口不存在")
            }
        }
    }

    private fun createUser(json: JSONObject): NanoHTTPD.Response {
        val username=json.optString("username").trim(); val password=json.optString("password")
        if (username.isBlank() || password.length !in 6..128) return error(NanoHTTPD.Response.Status.BAD_REQUEST,"用户名不能为空且密码需为 6-128 位")
        val salt=ByteArray(16).also(SecureRandom()::nextBytes); val now=Instant.now().toString()
        val role = json.optString("role", "operator")
        if (!isSupportedUserRole(role)) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "角色仅支持 admin、operator 或 viewer")
        val id=try { writableDatabase.insertOrThrow("local_users",null,ContentValues().apply { put("username",username);put("password_hash",hashPassword(password,salt));put("password_salt",Base64.encodeToString(salt,Base64.NO_WRAP));put("role",role);put("enabled",1);put("created_at",now);put("updated_at",now) }) } catch (_: Exception) { return error(NanoHTTPD.Response.Status.CONFLICT,"用户名已存在") }
        return ok(JSONObject().put("message","创建成功").put("data",JSONObject().put("id",id).put("username",username)))
    }
    private fun updateUser(id: Long, json: JSONObject): NanoHTTPD.Response {
        val role = json.optString("role").takeIf { json.has("role") }
        if (role != null && !isSupportedUserRole(role)) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "角色仅支持 admin、operator 或 viewer")
        val enabled = json.optBoolean("enabled").takeIf { json.has("enabled") }
        val values = ContentValues().apply {
            if (role != null) put("role", role)
            if (enabled != null) put("enabled", if (enabled) 1 else 0)
            put("updated_at", Instant.now().toString())
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (((role != null && role != "admin") || enabled == false) && isLastEnabledAdmin(db, id)) {
                return error(NanoHTTPD.Response.Status.CONFLICT, "必须保留至少一个启用的管理员")
            }
            if (db.update("local_users", values, "id=?", arrayOf(id.toString())) == 0) {
                return error(NanoHTTPD.Response.Status.NOT_FOUND, "用户不存在")
            }
            if (role != null || enabled != null) revokeUserSessions(db, id)
            db.setTransactionSuccessful()
            return ok(JSONObject().put("message", "更新成功"))
        } finally {
            db.endTransaction()
        }
    }
    private fun deleteUser(id: Long): NanoHTTPD.Response {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (isLastEnabledAdmin(db, id)) return error(NanoHTTPD.Response.Status.CONFLICT, "必须保留至少一个启用的管理员")
            if (db.delete("local_users", "id=?", arrayOf(id.toString())) == 0) {
                return error(NanoHTTPD.Response.Status.NOT_FOUND, "用户不存在")
            }
            revokeUserSessions(db, id)
            db.setTransactionSuccessful()
            return ok(JSONObject().put("message", "删除成功"))
        } finally {
            db.endTransaction()
        }
    }

    private fun isLastEnabledAdmin(db: SQLiteDatabase, id: Long): Boolean = db.rawQuery(
        "SELECT EXISTS(SELECT 1 FROM local_users WHERE id=? AND role='admin' AND enabled=1) AND (SELECT COUNT(*) FROM local_users WHERE role='admin' AND enabled=1)=1",
        arrayOf(id.toString()),
    ).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) != 0 }
    private fun resetUserPassword(id:Long,password:String):NanoHTTPD.Response { if(password.length !in 6..128)return error(NanoHTTPD.Response.Status.BAD_REQUEST,"密码需为 6-128 位");val salt=ByteArray(16).also(SecureRandom()::nextBytes);val v=ContentValues().apply{put("password_hash",hashPassword(password,salt));put("password_salt",Base64.encodeToString(salt,Base64.NO_WRAP));put("updated_at",Instant.now().toString())};val db=writableDatabase;db.beginTransaction();try{if(db.update("local_users",v,"id=?",arrayOf(id.toString()))==0)return error(NanoHTTPD.Response.Status.NOT_FOUND,"用户不存在");revokeUserSessions(db,id);db.setTransactionSuccessful();return ok(JSONObject().put("message","密码重置成功"))}finally{db.endTransaction()} }
    private fun changeOwnPassword(userId: Long, json:JSONObject):NanoHTTPD.Response { val user=readableDatabase.rawQuery("SELECT password_hash,password_salt FROM local_users WHERE id=?",arrayOf(userId.toString())).use{c->if(!c.moveToFirst())null else c.string("password_hash") to c.string("password_salt")}?:return error(NanoHTTPD.Response.Status.NOT_FOUND,"用户不存在");val salt=Base64.decode(user.second,Base64.NO_WRAP);if(hashPassword(json.optString("old_password"),salt)!=user.first)return error(NanoHTTPD.Response.Status.UNAUTHORIZED,"原密码错误");return resetUserPassword(userId,json.optString("new_password")) }
    private fun changeOwnUsername(userId: Long, json: JSONObject): NanoHTTPD.Response {
        val name = json.optString("username").trim()
        if (name.isBlank()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "用户名不能为空")
        val db = writableDatabase
        return try {
            db.beginTransaction()
            try {
                if (db.update("local_users", ContentValues().apply { put("username", name); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(userId.toString())) != 1) {
                    return error(NanoHTTPD.Response.Status.NOT_FOUND, "用户不存在")
                }
                db.update("security_sessions", ContentValues().apply { put("username", name) }, "user_id=?", arrayOf(userId.toString()))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            ok(JSONObject().put("message", "用户名已修改").put("user", userJson(userId)))
        } catch (_: Exception) {
            error(NanoHTTPD.Response.Status.CONFLICT, "用户名已存在")
        }
    }
    private fun deleteAvatar(userId: Long):NanoHTTPD.Response { if(writableDatabase.update("local_users",ContentValues().apply{put("avatar_url","")},"id=?",arrayOf(userId.toString()))!=1)return error(NanoHTTPD.Response.Status.NOT_FOUND,"用户不存在");File(appContext.filesDir,"avatar-$userId.bin").delete();return ok(JSONObject().put("message","头像已删除")) }
    private fun uploadAvatar(session:NanoHTTPD.IHTTPSession,userId:Long):NanoHTTPD.Response { if(!session.headers["content-type"].orEmpty().contains("multipart/form-data",true))return error(NanoHTTPD.Response.Status.BAD_REQUEST,"头像上传仅支持 multipart/form-data，字段名 avatar");val files=HashMap<String,String>();session.parseBody(files);val temp=files["avatar"]?:return error(NanoHTTPD.Response.Status.BAD_REQUEST,"multipart 缺少 avatar 文件");val source=File(temp);if(!source.isFile)return error(NanoHTTPD.Response.Status.BAD_REQUEST,"头像文件无效");if(source.length()>MAX_AVATAR_BYTES)return error(NanoHTTPD.Response.Status.BAD_REQUEST,"头像文件过大，最大 5MB");val target=File(appContext.filesDir,"avatar-$userId.bin");source.copyTo(target,true);val url="/api/auth/avatar/file";writableDatabase.update("local_users",ContentValues().apply{put("avatar_url",url)},"id=?",arrayOf(userId.toString()));return ok(JSONObject().put("message","头像已上传").put("avatar_url",url)) }

    private fun serveAvatar(userId: Long): NanoHTTPD.Response {
        val path = readableDatabase.query("local_users", arrayOf("avatar_url"), "id=?", arrayOf(userId.toString()), null, null, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.string("avatar_url") else ""
        }
        if (path.isBlank()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "头像不存在")
        val file = File(appContext.filesDir, "avatar-$userId.bin")
        if (!file.isFile) return error(NanoHTTPD.Response.Status.NOT_FOUND, "头像文件不存在")
        return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, "application/octet-stream", file.inputStream())
    }

    private fun revokeUserSessions(db: SQLiteDatabase, userId: Long) {
        db.delete("security_sessions", "user_id=?", arrayOf(userId.toString()))
        db.delete("local_sessions", "user_id=?", arrayOf(userId.toString()))
    }

    fun serveManagement(session:NanoHTTPD.IHTTPSession):NanoHTTPD.Response {
        return requireAdmin(session) {
            val uri=session.uri.removePrefix("/api/v1").removePrefix("/api")
            when {
                uri.startsWith("/ssh-keys") -> serveSimpleSecretCrud(session,uri,"/ssh-keys","ssh_keys","private_key")
                uri.startsWith("/platform-tokens") -> servePlatformTokens(session,uri)
                uri.startsWith("/open-api/apps") -> serveOpenApiSecretContract(session, uri) ?: serveOpenApi(session,uri)
                uri=="/sponsors" && session.method==NanoHTTPD.Method.GET -> listSponsors()
                else -> error(NanoHTTPD.Response.Status.NOT_FOUND,"管理接口不存在")
            }
        }
    }

    /** 给指定应用签发一枚访问令牌（MCP 用 Basic 凭据换内部回放令牌时复用同一逻辑）。 */
    private fun issueOpenApiTokenForApp(appId: Long): String {
        val accessToken = randomToken()
        val now = Instant.now()
        writableDatabase.insert("open_api_tokens", null, ContentValues().apply {
            put("app_id", appId)
            put("access_token", accessToken)
            put("expires_at", now.plusSeconds(OPEN_API_TOKEN_TTL_SECONDS).toString())
            put("created_at", now.toString())
        })
        return accessToken
    }

    fun serveOpenApiToken(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val json = body(session)
        val appKey = json.optString("app_key").trim()
        val appSecret = json.optString("app_secret")
        if (appKey.isBlank() || appSecret.isBlank()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "app_key 和 app_secret 不能为空")
        val app = readableDatabase.query("open_api_apps", arrayOf("id", "secret", "enabled"), "app_key=?", arrayOf(appKey), null, null, null).use { c ->
            if (c.moveToFirst()) Triple(c.long("id"), c.string("secret"), c.int("enabled") != 0) else null
        } ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "无效的 App Key 或 App Secret")
        if (!app.third) return error(NanoHTTPD.Response.Status.FORBIDDEN, "应用已被禁用")
        if (!secretsEqual(app.second, appSecret)) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "无效的 App Key 或 App Secret")
        val accessToken = randomToken()
        val now = Instant.now()
        writableDatabase.insert("open_api_tokens", null, ContentValues().apply {
            put("app_id", app.first); put("access_token", accessToken); put("expires_at", now.plusSeconds(OPEN_API_TOKEN_TTL_SECONDS).toString()); put("created_at", now.toString())
        })
        return ok(JSONObject().put("data", JSONObject().put("access_token", accessToken).put("token_type", "Bearer").put("expires_in", OPEN_API_TOKEN_TTL_SECONDS)))
    }

    fun authorizeBusinessRequest(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response? {
        val token = bearerToken(session)
        if (token == null) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "登录态已失效，请重新登录")
        if (currentUser(session) != null) return null
        val row = readableDatabase.rawQuery(
            "SELECT t.app_id, t.expires_at, a.enabled, a.scopes, a.rate_limit FROM open_api_tokens t JOIN open_api_apps a ON a.id = t.app_id WHERE t.access_token = ?",
            arrayOf(token),
        ).use { c -> if (c.moveToFirst()) arrayOf<Any>(c.long("app_id"), c.string("expires_at"), c.int("enabled"), c.string("scopes"), c.int("rate_limit")) else null }
            ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "登录态已失效，请重新登录")
        val appId = row[0] as Long
        val enabled = (row[2] as Int) != 0
        val scopes = row[3] as String
        val rateLimit = row[4] as Int
        if (!enabled) return error(NanoHTTPD.Response.Status.FORBIDDEN, "应用已被禁用")
        if (runCatching { Instant.parse(row[1] as String) }.getOrNull()?.isBefore(Instant.now()) == true) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "访问令牌已过期")
        if (!openApiScopeAllowed(scopes, session.uri.orEmpty())) return error(NanoHTTPD.Response.Status.FORBIDDEN, "未授权访问该资源")
        if (recordOpenApiCall(appId, rateLimit, session)) return error(NanoHTTPD.Response.Status.TOO_MANY_REQUESTS, "请求频率超出限制")
        return null
    }

    private fun openApiScopeAllowed(scopes: String, uri: String): Boolean {
        return isOpenApiScopeAllowed(scopes, uri)
    }

    private fun recordOpenApiCall(appId: Long, rateLimit: Int, session: NanoHTTPD.IHTTPSession): Boolean {
        synchronized(writableDatabase) {
            var limited = false
            if (rateLimit > 0) {
                val count = readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM open_api_logs WHERE app_id=? AND datetime(created_at) >= datetime('now', '-1 hour')",
                    arrayOf(appId.toString()),
                ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                limited = count >= rateLimit
            }
            recordOpenApiLog(appId, session, if (limited) 429 else 200)
            return limited
        }
    }

    private fun recordOpenApiLog(appId: Long, session: NanoHTTPD.IHTTPSession, statusCode: Int = 200) {
        writableDatabase.insert("open_api_logs", null, ContentValues().apply {
            put("app_id", appId)
            put("method", session.method.toString())
            put("path", session.uri.orEmpty())
            put("status_code", statusCode)
            put("ip", requestIp(session))
            put("duration", 0)
            put("created_at", Instant.now().toString())
        })
    }

    private fun serveOpenApiLogs(s: NanoHTTPD.IHTTPSession, id: Long): NanoHTTPD.Response {
        val page = (s.parameters["page"]?.firstOrNull()?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val size = (s.parameters["page_size"]?.firstOrNull()?.toIntOrNull() ?: 20).coerceIn(1, 200)
        val total = readableDatabase.rawQuery("SELECT COUNT(*) FROM open_api_logs WHERE app_id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val rows = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM open_api_logs WHERE app_id=? ORDER BY id DESC LIMIT ? OFFSET ?", arrayOf(id.toString(), size.toString(), ((page - 1) * size).toString())).use { c ->
            while (c.moveToNext()) rows.put(JSONObject()
                .put("endpoint", c.string("path"))
                .put("method", c.string("method"))
                .put("status", c.int("status_code"))
                .put("duration", c.int("duration"))
                .put("ip", c.string("ip"))
                .put("created_at", c.string("created_at")))
        }
        return ok(JSONObject().put("data", rows).put("total", total).put("page", page).put("page_size", size))
    }
    private fun serveSimpleSecretCrud(s:NanoHTTPD.IHTTPSession,u:String,p:String,t:String,secret:String):NanoHTTPD.Response { val id=u.removePrefix(p).trim('/').toLongOrNull();return when { s.method==NanoHTTPD.Method.GET&&id==null->{val a=JSONArray();readableDatabase.query(t,null,null,null,null,null,"id DESC").use{c->while(c.moveToNext())a.put(JSONObject().put("id",c.long("id")).put("name",c.string("name")).put(secret,"********").put("created_at",c.string("created_at")).put("updated_at",c.string("updated_at")))};ok(JSONObject().put("data",a))};s.method==NanoHTTPD.Method.GET&&id!=null->{readableDatabase.query(t,null,"id=?",arrayOf(id.toString()),null,null,null).use{c->if(!c.moveToFirst())return error(NanoHTTPD.Response.Status.NOT_FOUND,"记录不存在");ok(JSONObject().put("data",JSONObject().put("id",id).put("name",c.string("name")).put(secret,c.string(secret))))}};s.method==NanoHTTPD.Method.POST&&id==null->{val j=body(s);val now=Instant.now().toString();val n=j.optString("name").trim();val v=j.optString(secret);if(n.isBlank()||v.isBlank())return error(NanoHTTPD.Response.Status.BAD_REQUEST,"名称和密钥不能为空");val x=writableDatabase.insert(t,null,ContentValues().apply{put("name",n);put(secret,v);put("created_at",now);put("updated_at",now)});ok(JSONObject().put("message","创建成功").put("data",JSONObject().put("id",x)))};s.method==NanoHTTPD.Method.PUT&&id!=null->{val j=body(s);val v=ContentValues().apply{if(j.has("name"))put("name",j.optString("name"));if(j.optString(secret).isNotBlank()&&j.optString(secret)!="********")put(secret,j.optString(secret));put("updated_at",Instant.now().toString())};if(writableDatabase.update(t,v,"id=?",arrayOf(id.toString()))>0)ok(JSONObject().put("message","更新成功"))else error(NanoHTTPD.Response.Status.NOT_FOUND,"记录不存在")};s.method==NanoHTTPD.Method.DELETE&&id!=null->{writableDatabase.delete(t,"id=?",arrayOf(id.toString()));ok(JSONObject().put("message","删除成功"))};else->error(NanoHTTPD.Response.Status.NOT_FOUND,"接口不存在") } }
    private fun servePlatformTokens(s:NanoHTTPD.IHTTPSession,u:String):NanoHTTPD.Response { if(u=="/platform-tokens/platforms"){if(s.method==NanoHTTPD.Method.GET){val a=JSONArray();readableDatabase.query("platforms",null,null,null,null,null,"name").use{c->while(c.moveToNext())a.put(JSONObject().put("id",c.long("id")).put("name",c.string("name")).put("label",c.string("label")).put("icon",c.string("icon")))};return ok(JSONObject().put("data",a))};if(s.method==NanoHTTPD.Method.POST){val j=body(s);val now=Instant.now().toString();val id=writableDatabase.insert("platforms",null,ContentValues().apply{put("name",j.optString("name"));put("label",j.optString("label",j.optString("name")));put("icon",j.optString("icon"));put("created_at",now);put("updated_at",now)});return ok(JSONObject().put("data",JSONObject().put("id",id)))}};val tail=u.removePrefix("/platform-tokens").trim('/');val parts=tail.split('/');val id=parts.firstOrNull()?.toLongOrNull();val action=parts.getOrNull(1);if(id!=null&&action in setOf("enable","disable")&&s.method==NanoHTTPD.Method.PUT){writableDatabase.update("platform_tokens",ContentValues().apply{put("enabled",if(action=="enable")1 else 0);put("updated_at",Instant.now().toString())},"id=?",arrayOf(id.toString()));return ok(JSONObject().put("message","ok"))};return serveTokenCrud(s,id) }
    private fun serveTokenCrud(s:NanoHTTPD.IHTTPSession,id:Long?):NanoHTTPD.Response { return when {s.method==NanoHTTPD.Method.GET&&id==null->{val a=JSONArray();val q="SELECT t.*,p.name platform_name,p.label platform_label FROM platform_tokens t LEFT JOIN platforms p ON p.id=t.platform_id";readableDatabase.rawQuery(q,null).use{c->while(c.moveToNext())a.put(JSONObject().put("id",c.long("id")).put("platform_id",c.long("platform_id")).put("platform",JSONObject().put("name",c.string("platform_name")).put("label",c.string("platform_label"))).put("name",c.string("name")).put("token","********").put("remarks",c.string("remarks")).put("enabled",c.int("enabled")!=0))};ok(JSONObject().put("data",a))};s.method==NanoHTTPD.Method.POST&&id==null->{val j=body(s);val now=Instant.now().toString();val x=writableDatabase.insert("platform_tokens",null,ContentValues().apply{put("platform_id",j.optLong("platform_id"));put("name",j.optString("name"));put("token",j.optString("token"));put("remarks",j.optString("remarks"));put("enabled",1);put("created_at",now);put("updated_at",now)});ok(JSONObject().put("data",JSONObject().put("id",x)))};s.method==NanoHTTPD.Method.PUT&&id!=null->{val j=body(s);val v=ContentValues().apply{if(j.has("name"))put("name",j.optString("name"));if(j.optString("token").isNotBlank()&&j.optString("token")!="********")put("token",j.optString("token"));if(j.has("remarks"))put("remarks",j.optString("remarks"));put("updated_at",Instant.now().toString())};writableDatabase.update("platform_tokens",v,"id=?",arrayOf(id.toString()));ok(JSONObject().put("message","更新成功"))};s.method==NanoHTTPD.Method.DELETE&&id!=null->{writableDatabase.delete("platform_tokens","id=?",arrayOf(id.toString()));ok(JSONObject().put("message","删除成功"))};else->error(NanoHTTPD.Response.Status.NOT_FOUND,"平台令牌接口不存在")} }

    private fun serveOpenApiSecretContract(session: NanoHTTPD.IHTTPSession, uri: String): NanoHTTPD.Response? {
        val tail = uri.removePrefix("/open-api/apps").trim('/')
        if (tail.isBlank()) return null
        val parts = tail.split('/')
        val id = parts.first().toLongOrNull()
            ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "应用 ID 必须是正整数")
        val action = parts.getOrNull(1)
        return when {
            parts.size > 2 || id <= 0 -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "应用 ID 或操作无效")
            action !in setOf(null, "logs", "enable", "disable", "reset-secret", "view-secret", "show-secret") -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "Open API 操作无效")
            action == "reset-secret" && session.method == NanoHTTPD.Method.PUT -> mutateOpenApiCredentials(id, "reset-secret")
            action == "disable" && session.method == NanoHTTPD.Method.PUT -> mutateOpenApiCredentials(id, "disable")
            action == "enable" && session.method == NanoHTTPD.Method.PUT -> setOpenApiEnabled(id)
            action == null && session.method == NanoHTTPD.Method.PUT -> updateOpenApiApp(id, body(session))
            parts.size == 1 && session.method == NanoHTTPD.Method.DELETE -> mutateOpenApiCredentials(id, "delete")
            action in setOf("view-secret", "show-secret") && session.method == NanoHTTPD.Method.POST -> viewOpenApiSecret(session, id)
            action == "logs" && session.method == NanoHTTPD.Method.GET -> null
            action != null || (parts.size == 1 && session.method !in setOf(NanoHTTPD.Method.GET, NanoHTTPD.Method.PUT)) -> error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "Open API 操作方法无效")
            else -> null
        }
    }

    private fun mutateOpenApiCredentials(id: Long, action: String): NanoHTTPD.Response {
        val db = writableDatabase
        val secret = if (action == "reset-secret") randomToken() else ""
        var appKey = ""
        db.beginTransaction()
        try {
            appKey = db.query("open_api_apps", arrayOf("app_key"), "id=?", arrayOf(id.toString()), null, null, null).use { cursor ->
                if (!cursor.moveToFirst()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "应用不存在")
                cursor.string("app_key")
            }
            if (action == "delete") db.delete("open_api_tokens", "app_id=?", arrayOf(id.toString()))
            val affected = when (action) {
                "reset-secret" -> db.update("open_api_apps", ContentValues().apply { put("secret", secret); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(id.toString()))
                "disable" -> db.update("open_api_apps", ContentValues().apply { put("enabled", 0); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(id.toString()))
                "delete" -> db.delete("open_api_apps", "id=?", arrayOf(id.toString()))
                else -> 0
            }
            if (affected != 1) return error(NanoHTTPD.Response.Status.NOT_FOUND, "应用不存在")
            if (action != "delete") db.delete("open_api_tokens", "app_id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        val data = JSONObject().put("id", id).put("tokens_revoked", true)
        if (action == "reset-secret") data.put("app_key", appKey).put("app_secret", secret)
        return ok(JSONObject().put("message", when (action) { "delete" -> "应用已删除"; "disable" -> "应用已禁用"; else -> "密钥已重置" }).put("data", data))
    }

    private fun setOpenApiEnabled(id: Long): NanoHTTPD.Response {
        val changed = writableDatabase.update("open_api_apps", ContentValues().apply {
            put("enabled", 1)
            put("updated_at", Instant.now().toString())
        }, "id=?", arrayOf(id.toString()))
        return if (changed == 1) ok(JSONObject().put("message", "应用已启用").put("data", JSONObject().put("id", id)))
        else error(NanoHTTPD.Response.Status.NOT_FOUND, "应用不存在")
    }

    private fun updateOpenApiApp(id: Long, json: JSONObject): NanoHTTPD.Response {
        val values = ContentValues().apply {
            if (json.has("name")) put("name", json.optString("name").trim())
            if (json.has("scopes")) put("scopes", json.optJSONArray("scopes")?.let { array -> (0 until array.length()).joinToString(",") { array.optString(it) } } ?: json.optString("scopes"))
            if (json.has("rate_limit")) put("rate_limit", json.optInt("rate_limit").coerceAtLeast(0))
            if (json.has("enabled")) put("enabled", if (json.optBoolean("enabled")) 1 else 0)
            put("updated_at", Instant.now().toString())
        }
        if (json.has("name") && json.optString("name").trim().isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "应用名称不能为空")
        return try {
            if (writableDatabase.update("open_api_apps", values, "id=?", arrayOf(id.toString())) != 1) error(NanoHTTPD.Response.Status.NOT_FOUND, "应用不存在")
            else ok(JSONObject().put("message", "更新成功").put("data", JSONObject().put("id", id)))
        } catch (_: Exception) {
            error(NanoHTTPD.Response.Status.BAD_REQUEST, "Open API 应用参数无效")
        }
    }

    private fun viewOpenApiSecret(session: NanoHTTPD.IHTTPSession, id: Long): NanoHTTPD.Response {
        val token = bearerToken(session) ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
        val user = readableDatabase.rawQuery(
            "SELECT u.password_hash,u.password_salt,u.role FROM security_sessions s JOIN local_users u ON u.id=s.user_id WHERE s.access_token=? AND s.expires_at>? AND u.enabled=1 LIMIT 1",
            arrayOf(token, Instant.now().toString()),
        ).use { cursor -> if (!cursor.moveToFirst()) null else Triple(cursor.string("password_hash"), cursor.string("password_salt"), cursor.string("role")) }
            ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")
        if (user.third != "admin") return error(NanoHTTPD.Response.Status.FORBIDDEN, "需要管理员权限")
        val password = body(session).optString("password")
        if (password.isBlank()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请输入密码")
        if (hashPassword(password, Base64.decode(user.second, Base64.NO_WRAP)) != user.first) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "管理员密码错误")
        val secret = readableDatabase.query("open_api_apps", arrayOf("secret"), "id=?", arrayOf(id.toString()), null, null, null).use { cursor ->
            if (!cursor.moveToFirst()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "应用不存在")
            cursor.string("secret")
        }
        return ok(JSONObject().put("data", JSONObject().put("app_secret", secret)))
    }

    private fun serveOpenApi(s:NanoHTTPD.IHTTPSession,u:String):NanoHTTPD.Response { val parts=u.removePrefix("/open-api/apps").trim('/').split('/');val id=parts.firstOrNull()?.toLongOrNull();val action=parts.getOrNull(1);if(id!=null&&action=="logs"&&s.method==NanoHTTPD.Method.GET)return serveOpenApiLogs(s,id);if(id!=null&&action in setOf("enable","disable")&&s.method==NanoHTTPD.Method.PUT){writableDatabase.update("open_api_apps",ContentValues().apply{put("enabled",if(action=="enable")1 else 0);put("updated_at",Instant.now().toString())},"id=?",arrayOf(id.toString()));return ok(JSONObject().put("message","ok"))};if(id!=null&&action=="reset-secret"&&s.method==NanoHTTPD.Method.PUT){val secret=randomToken();writableDatabase.update("open_api_apps",ContentValues().apply{put("secret",secret);put("updated_at",Instant.now().toString())},"id=?",arrayOf(id.toString()));return ok(JSONObject().put("message","密钥已重置").put("data",JSONObject().put("secret",secret)))};if(id!=null&&action in setOf("view-secret","show-secret")&&s.method==NanoHTTPD.Method.POST)return viewOpenApiSecret(s,id);return when{s.method==NanoHTTPD.Method.GET&&id==null->{val a=JSONArray();readableDatabase.query("open_api_apps",null,null,null,null,null,"id DESC").use{c->while(c.moveToNext())a.put(openApiJson(c))};ok(JSONObject().put("data",a))};s.method==NanoHTTPD.Method.POST&&id==null->{val j=body(s);if(j.optString("name").isBlank())return error(NanoHTTPD.Response.Status.BAD_REQUEST,"名称不能为空");val now=Instant.now().toString();val key=randomToken().take(24);val secret=randomToken();val x=writableDatabase.insert("open_api_apps",null,ContentValues().apply{put("name",j.optString("name"));put("app_key",key);put("secret",secret);put("scopes",joinOpenApiScopes(j));put("rate_limit",j.optInt("rate_limit",60));put("enabled",1);put("created_at",now);put("updated_at",now)});ok(JSONObject().put("message","创建成功").put("data",JSONObject().put("id",x).put("app_key",key).put("app_secret",secret)))};s.method==NanoHTTPD.Method.PUT&&id!=null->{val j=body(s);val v=ContentValues().apply{if(j.has("name"))put("name",j.optString("name"));if(j.has("scopes"))put("scopes",j.optString("scopes"));if(j.has("rate_limit"))put("rate_limit",j.optInt("rate_limit"));put("updated_at",Instant.now().toString())};if(writableDatabase.update("open_api_apps",v,"id=?",arrayOf(id.toString()))>0)ok(JSONObject().put("message","更新成功"))else error(NanoHTTPD.Response.Status.NOT_FOUND,"应用不存在")};s.method==NanoHTTPD.Method.DELETE&&id!=null->{writableDatabase.delete("open_api_apps","id=?",arrayOf(id.toString()));ok(JSONObject().put("message","删除成功"))};else->error(NanoHTTPD.Response.Status.NOT_FOUND,"Open API 接口不存在")} }
    private fun openApiJson(c: Cursor): JSONObject {
        val id = c.long("id")
        val todayStart = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.DAYS).toString()
        val callCount = readableDatabase.rawQuery("SELECT COUNT(*) FROM open_api_logs WHERE app_id=? AND created_at>=?", arrayOf(id.toString(), todayStart)).use { cur -> if (cur.moveToFirst()) cur.getInt(0) else 0 }
        return JSONObject().put("id", id).put("name", c.string("name")).put("app_key", c.string("app_key")).put("secret", "********").put("scopes", c.string("scopes")).put("rate_limit", c.int("rate_limit")).put("enabled", c.int("enabled") != 0).put("call_count", callCount).put("created_at", c.string("created_at")).put("updated_at", c.string("updated_at"))
    }

    fun serveConfigScript(session:NanoHTTPD.IHTTPSession):NanoHTTPD.Response { rejectIfUserBelowRole(session, "admin")?.let { return it }; val file=File(appContext.filesDir,"config.sh");return when(session.method){NanoHTTPD.Method.GET->ok(JSONObject().put("content",if(file.isFile)file.readText() else CONFIG_SCRIPT_TEMPLATE).put("path",file.absolutePath));NanoHTTPD.Method.PUT->{val content=body(session).optString("content");file.writeText(content);ok(JSONObject().put("message","配置脚本已保存"))};else->error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED,"仅支持 GET/PUT")} }

    fun serveNotifications(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserCannotMutate(session)?.let { return it }
                val normalizedUri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val segments = normalizedUri.trim('/').split('/')
        val id = segments.getOrNull(1)?.toLongOrNull()
        val action = segments.getOrNull(2)
        return when {
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/notifications/types" -> notificationTypes()
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/notifications/send" -> sendNotificationRequest(body(session))
            session.method == NanoHTTPD.Method.GET && id == null -> paginated("notification_channels", notificationRows())
            session.method == NanoHTTPD.Method.POST && id == null -> createNotification(body(session))
            id != null && session.method == NanoHTTPD.Method.PUT && action == null -> updateNotification(id, body(session))
            id != null && session.method == NanoHTTPD.Method.DELETE && action == null -> deleteNotification(id)
            id != null && session.method == NanoHTTPD.Method.PUT && action in setOf("enable", "disable") -> setNotificationEnabled(id, action == "enable")
            id != null && session.method == NanoHTTPD.Method.POST && action == "test" -> sendNotificationByIds("呆呆面板测试通知", "通知渠道配置正常", setOf(id), includeDisabled = true, isTest = true)
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "通知接口不存在")
        }
    }

    private fun notificationRows(): JSONArray {
        val rows = JSONArray()
        readableDatabase.query("notification_channels", null, null, null, null, null, "id ASC").use { cursor ->
            while (cursor.moveToNext()) rows.put(notificationJson(cursor))
        }
        return rows
    }

    private fun notificationJson(cursor: Cursor) = JSONObject().apply {
        put("id", cursor.long("id")); put("name", cursor.string("name")); put("type", cursor.string("type"))
        put("config", try { JSONObject(cursor.string("config")) } catch (_: Exception) { JSONObject() })
        put("push_scope", cursor.string("push_scope")); put("enabled", cursor.int("enabled") != 0)
        put("today_send_count", cursor.int("today_send_count")); put("last_test_at", cursor.string("last_test_at")); put("last_test_status", cursor.string("last_test_status"))
        put("created_at", cursor.string("created_at")); put("updated_at", cursor.string("updated_at"))
    }

    private fun notificationTypes(): NanoHTTPD.Response = ok(JSONObject().put("data", JSONArray()
        .put(JSONObject().put("type", "android_local").put("name", "Android 本地通知"))
        .put(JSONObject().put("type", "webhook").put("name", "Webhook"))
        .put(JSONObject().put("type", "telegram").put("name", "Telegram"))
        .put(JSONObject().put("type", "dingtalk").put("name", "钉钉"))
        .put(JSONObject().put("type", "feishu").put("name", "飞书"))
        .put(JSONObject().put("type", "bark").put("name", "Bark"))
        .put(JSONObject().put("type", "pushplus").put("name", "PushPlus"))
        .put(JSONObject().put("type", "serverchan").put("name", "Server酱"))
        .put(JSONObject().put("type", "pushdeer").put("name", "PushDeer"))
        .put(JSONObject().put("type", "discord").put("name", "Discord"))
        .put(JSONObject().put("type", "slack").put("name", "Slack"))
        .put(JSONObject().put("type", "ntfy").put("name", "ntfy"))
        .put(JSONObject().put("type", "gotify").put("name", "Gotify"))
        .put(JSONObject().put("type", "wxpusher").put("name", "WxPusher"))))

    private fun configString(json: JSONObject): String {
        val value = json.opt("config")
        return when (value) { is JSONObject -> value.toString(); is String -> JSONObject(value.ifBlank { "{}" }).toString(); else -> "{}" }
    }

    private fun createNotification(json: JSONObject): NanoHTTPD.Response {
        val name = json.optString("name").trim(); val type = normalizeNotificationType(json.optString("type"))
        if (name.isEmpty() || type !in supportedNotificationTypes) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "通知渠道名称或类型无效")
        val now = Instant.now().toString()
        val id = writableDatabase.insertOrThrow("notification_channels", null, ContentValues().apply {
            put("name", name); put("type", type); put("config", configString(json)); put("push_scope", normalizePushScope(json.optString("push_scope"))); put("enabled", if (json.optBoolean("enabled", true)) 1 else 0); put("created_at", now); put("updated_at", now)
        })
        return ok(JSONObject().put("data", JSONObject().put("id", id)).put("message", "创建成功"))
    }

    private fun updateNotification(id: Long, json: JSONObject): NanoHTTPD.Response {
        if (json.has("type") && normalizeNotificationType(json.optString("type")) !in supportedNotificationTypes) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "通知渠道类型无效")
        }
        if (json.has("name") && json.optString("name").trim().isEmpty()) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "通知渠道名称不能为空")
        }
        val values = ContentValues().apply {
            if (json.has("name")) put("name", json.optString("name").trim())
            if (json.has("type")) put("type", normalizeNotificationType(json.optString("type")))
            if (json.has("config")) put("config", configString(json))
            if (json.has("push_scope")) put("push_scope", normalizePushScope(json.optString("push_scope")))
            if (json.has("enabled")) put("enabled", if (json.optBoolean("enabled")) 1 else 0)
            put("updated_at", Instant.now().toString())
        }
        if (writableDatabase.update("notification_channels", values, "id=?", arrayOf(id.toString())) == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "通知渠道不存在")
        return ok(JSONObject().put("message", "保存成功"))
    }

    private fun setNotificationEnabled(id: Long, enabled: Boolean): NanoHTTPD.Response {
        val changed = writableDatabase.update("notification_channels", ContentValues().apply { put("enabled", if (enabled) 1 else 0); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(id.toString()))
        return if (changed == 0) error(NanoHTTPD.Response.Status.NOT_FOUND, "通知渠道不存在") else ok(JSONObject().put("message", "ok"))
    }

    private fun sendNotificationRequest(json: JSONObject): NanoHTTPD.Response {
        val title = json.optString("title").trim(); val content = json.optString("content").trim()
        if (title.isEmpty() || content.isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "标题和正文不能为空")
        val ids = when {
            json.has("channel_id") -> setOf(json.optLong("channel_id"))
            json.optJSONArray("channel_ids") != null -> json.optJSONArray("channel_ids")!!.let { a -> (0 until a.length()).map { a.optLong(it) }.toSet() }
            else -> null
        }
        return sendNotificationByIds(title, content, ids, includeDisabled = false)
    }

    private fun sendNotificationByIds(title: String, content: String, ids: Set<Long>?, includeDisabled: Boolean, isTest: Boolean = false): NanoHTTPD.Response {
        val failures = JSONArray(); var sent = 0
        readableDatabase.query("notification_channels", arrayOf("id", "type", "config", "push_scope", "enabled"), null, null, null, null, "id ASC").use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.long("id"); if (ids != null && id !in ids) continue
                if (ids == null && cursor.string("push_scope") == "bound") continue
                if (!includeDisabled && cursor.int("enabled") == 0) continue
                try {
                    sendChannel(cursor.string("type"), JSONObject(cursor.string("config")), title, content); sent++
                    // 「今日发送数」按面板时区换日：否则面板时区与设备时区不同时，
                    // 统计会在错误的时刻归零/累加，和仪表盘其它计数对不上。
                    val today = java.time.LocalDate.now(panelZone()).toString()
                    writableDatabase.execSQL("UPDATE notification_channels SET today_send_count=CASE WHEN today_send_date=? THEN today_send_count+1 ELSE 1 END,today_send_date=? WHERE id=?", arrayOf<Any?>(today, today, id))
                    if (isTest) writableDatabase.execSQL("UPDATE notification_channels SET last_test_at=?,last_test_status='success' WHERE id=?", arrayOf<Any?>(Instant.now().toString(), id))
                } catch (e: Exception) {
                    if (isTest) writableDatabase.execSQL("UPDATE notification_channels SET last_test_at=?,last_test_status='failed' WHERE id=?", arrayOf<Any?>(Instant.now().toString(), id))
                    failures.put(JSONObject().put("id", id).put("error", e.message ?: "发送失败"))
                }
            }
        }
        if (sent == 0 && failures.length() > 0) {
            val firstError = failures.optJSONObject(0)?.optString("error").orEmpty()
            val status = when {
                "POST_NOTIFICATIONS_DENIED" in firstError -> NanoHTTPD.Response.Status.FORBIDDEN
                else -> NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE
            }
            return error(status, firstError.ifBlank { "发送失败" })
        }
        if (sent == 0 && ids != null) return error(NanoHTTPD.Response.Status.NOT_FOUND, "未找到已启用的目标通知渠道")
        return ok(JSONObject().put("message", "已发送 $sent 个渠道").put("sent", sent).put("failures", failures))
    }

    private fun normalizePushScope(value: String): String = if (value.trim().lowercase() == "bound") "bound" else "default"
    private fun normalizeNotificationType(value: String): String = when (value.trim().lowercase()) {
        "pludplus" -> "pushplus"
        else -> value.trim().lowercase()
    }

    private fun deleteNotification(id: Long): NanoHTTPD.Response {
        writableDatabase.beginTransaction()
        return try {
            writableDatabase.execSQL("UPDATE tasks SET notification_channel_id=NULL WHERE notification_channel_id=?", arrayOf(id))
            val deleted = writableDatabase.delete("notification_channels", "id=?", arrayOf(id.toString()))
            if (deleted == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "通知渠道不存在")
            writableDatabase.setTransactionSuccessful()
            ok(JSONObject().put("data", JSONObject().put("id", id)))
        } finally {
            writableDatabase.endTransaction()
        }
    }

    private fun sendChannel(type: String, config: JSONObject, title: String, content: String) {
        when (type) {
            "android_local" -> postAndroidNotification("panel_channel", title, content)
            "webhook" -> httpPost(config.optString("url").ifBlank { config.optString("webhook") }, JSONObject().put("title", title).put("content", content), emptyMap())
            "telegram" -> requireBusinessSuccess("telegram", httpPost(config.optString("api_host", "https://api.telegram.org").trimEnd('/') + "/bot" + config.optString("token") + "/sendMessage", JSONObject().put("chat_id", config.optString("chat_id")).put("text", "$title\n$content"), emptyMap()))
            "dingtalk" -> {
                val webhook = signedDingTalkWebhook(config.optString("webhook"), config.optString("secret"))
                requireBusinessSuccess("dingtalk", httpPost(webhook, JSONObject().put("msgtype", "markdown").put("markdown", JSONObject().put("title", title).put("text", "### $title\n$content")), emptyMap()))
            }
            "feishu" -> {
                requireBusinessSuccess("feishu", httpPost(config.optString("webhook"), signedFeishuBody(title, content, config.optString("secret")), emptyMap()))
            }
            "bark" -> requireBusinessSuccess("bark", httpPost(config.optString("server", "https://api.day.app").trimEnd('/') + "/push", JSONObject().put("device_key", config.optString("key")).put("title", title).put("body", content), emptyMap()))
            "pushplus" -> requireBusinessSuccess("pushplus", httpPost("https://www.pushplus.plus/send", JSONObject().put("token", config.optString("token")).put("title", title).put("content", content).put("topic", config.optString("topic")).put("template", config.optString("template", "html")), emptyMap()))
            "serverchan" -> requireBusinessSuccess("serverchan", httpPost("https://sctapi.ftqq.com/" + config.optString("key") + ".send", "title=" + java.net.URLEncoder.encode(title, "UTF-8") + "&desp=" + java.net.URLEncoder.encode(content, "UTF-8"), emptyMap(), "application/x-www-form-urlencoded"))
            "pushdeer" -> requireBusinessSuccess("pushdeer", httpPost(config.optString("server", "https://api2.pushdeer.com").trimEnd('/') + "/message/push", JSONObject().put("pushkey", config.optString("key")).put("text", title).put("desp", content), emptyMap()))
            "discord" -> httpPost(config.optString("webhook"), JSONObject().put("content", "**$title**\n$content"), emptyMap())
            "slack" -> httpPost(config.optString("webhook"), JSONObject().put("text", "*$title*\n$content"), emptyMap())
            "ntfy" -> {
                val base = config.optString("server", "https://ntfy.sh").trimEnd('/'); val topic = config.optString("topic")
                val headers = mutableMapOf("Title" to title); config.optString("token").takeIf { it.isNotBlank() }?.let { headers["Authorization"] = "Bearer $it" }
                httpPost("$base/$topic", content, headers, "text/plain; charset=utf-8")
            }
            "gotify" -> httpPost(config.optString("server").trimEnd('/') + "/message?token=" + java.net.URLEncoder.encode(config.optString("token"), "UTF-8"), JSONObject().put("title", title).put("message", content).put("priority", 5), emptyMap())
            "wxpusher" -> requireBusinessSuccess("wxpusher", httpPost(config.optString("server", "https://wxpusher.zjiecode.com").trimEnd('/') + "/api/send/message", JSONObject().put("appToken", config.optString("app_token")).put("summary", title).put("content", content).put("contentType", 1).put("uids", JSONArray(config.optString("uids").split(',').map(String::trim).filter(String::isNotEmpty))), emptyMap()))
            else -> throw IllegalArgumentException("不支持的通知类型")
        }
    }

    private val supportedNotificationTypes = setOf("android_local", "webhook", "telegram", "dingtalk", "feishu", "bark", "pushplus", "serverchan", "pushdeer", "discord", "slack", "ntfy", "gotify", "wxpusher")

    private fun requireBusinessSuccess(type: String, responseBody: String) {
        val response = runCatching { JSONObject(responseBody) }.getOrElse { throw IllegalStateException("$type 返回无效 JSON") }
        val success = when (type) {
            "telegram" -> response.optBoolean("ok", false)
            "pushplus" -> response.optInt("code", -1) == 200
            "dingtalk" -> response.optInt("errcode", -1) == 0
            "feishu" -> response.optInt("code", response.optInt("StatusCode", -1)) == 0
            "bark" -> response.optInt("code", -1) == 200
            "serverchan" -> response.optInt("code", response.optInt("errno", -1)) == 0
            "pushdeer" -> response.optInt("code", -1) == 0
            "wxpusher" -> response.optInt("code", -1) in setOf(0, 1000)
            else -> true
        }
        if (!success) throw IllegalStateException(response.optString("msg").ifBlank { response.optString("errmsg").ifBlank { "$type 业务响应失败" } })
    }

    private fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private fun signedDingTalkWebhook(webhook: String, secret: String): String {
        if (secret.isBlank()) return webhook
        val timestamp = System.currentTimeMillis().toString()
        val stringToSign = "$timestamp\n$secret"
        val sign = java.net.URLEncoder.encode(
            Base64.encodeToString(hmacSha256(secret.toByteArray(), stringToSign.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP),
            "UTF-8",
        )
        val sep = if ("?" in webhook) "&" else "?"
        return "$webhook${sep}timestamp=$timestamp&sign=$sign"
    }

    private fun signedFeishuBody(title: String, content: String, secret: String): JSONObject {
        val body = JSONObject().put("msg_type", "text").put("content", JSONObject().put("text", "$title\n$content"))
        if (secret.isBlank()) return body
        val timestamp = (System.currentTimeMillis() / 1000).toString()
        val stringToSign = "$timestamp\n$secret"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(stringToSign.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val sign = Base64.encodeToString(mac.doFinal(ByteArray(0)), Base64.NO_WRAP)
        return body.put("timestamp", timestamp).put("sign", sign)
    }

    private fun httpPost(url: String, payload: Any, headers: Map<String, String>, contentType: String = "application/json; charset=utf-8"): String {
        val uri = URI(url); if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) throw IllegalArgumentException("仅支持 HTTP(S) 地址")
        if (InetAddress.getAllByName(uri.host).any(::isPrivateNotificationTarget)) throw IllegalArgumentException("拒绝 localhost/private 通知目标")
        val connection = uri.toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 5000; connection.readTimeout = 10000; connection.instanceFollowRedirects = false; connection.requestMethod = "POST"; connection.doOutput = true
        connection.setRequestProperty("Content-Type", contentType); headers.forEach(connection::setRequestProperty)
        connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val responseBody = (if (code in 200..299) connection.inputStream else connection.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        if (code !in 200..299) throw IllegalStateException("通知服务返回 HTTP $code")
        return responseBody
    }

    private fun isPrivateNotificationTarget(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress) return true
        val bytes = address.address
        if (bytes.size != 16) return false
        val first = bytes[0].toInt() and 0xff; val second = bytes[1].toInt() and 0xff
        if ((first and 0xfe) == 0xfc) return true // IPv6 unique-local fc00::/7
        if (first == 0x20 && second == 0x01 && bytes[2].toInt() == 0x0d && bytes[3].toInt() == 0xb8) return true // documentation-only
        return bytes.take(10).all { it.toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1 && isPrivateNotificationTarget(InetAddress.getByAddress(bytes.copyOfRange(12, 16)))
    }

    private fun postAndroidNotification(channelId: String, title: String, content: String) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("POST_NOTIFICATIONS_DENIED: 请在系统设置中允许通知")
        }
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(channelId, if (channelId == "task_channel") "任务通知" else "面板通知", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify((System.nanoTime() and 0x7fffffff).toInt(), NotificationCompat.Builder(appContext, channelId).setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title).setContentText(content).setStyle(NotificationCompat.BigTextStyle().bigText(content)).setAutoCancel(true).build())
    }

    fun evaluateResourceGuarantee(): AndroidResourceGuarantee =
        AndroidResourceProtection.evaluate(AndroidResourceProtection.snapshot(appContext))

    fun notifyLowPrioritySkipped(reason: String) {
        runCatching {
            postAndroidNotification("panel_channel", "本地面板已暂停低优先级任务", "设备资源紧张（$reason），定时备份/订阅拉取已暂停；定时任务正常执行。")
        }
    }

    fun purgeExpiredRecords() {
        if (maintenanceGate.isMaintenanceActive()) return
        val now = Instant.now()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("open_api_logs", "created_at < ?", arrayOf(now.minusSeconds(OPEN_API_LOG_RETENTION_SECONDS).toString()))
            db.delete("open_api_tokens", "expires_at < ?", arrayOf(now.toString()))
            db.delete("security_login_logs", "created_at < ?", arrayOf(now.minusSeconds(SECURITY_LOG_RETENTION_SECONDS).toString()))
            db.delete("security_audit_logs", "created_at < ?", arrayOf(now.minusSeconds(SECURITY_LOG_RETENTION_SECONDS).toString()))
            db.delete("local_sessions", "refresh_expires_at < ? AND refresh_expires_at != ''", arrayOf(now.toString()))
            db.delete("local_sessions", "NOT EXISTS (SELECT 1 FROM local_users WHERE local_users.id=local_sessions.user_id)", null)
            db.delete("security_sessions", "NOT EXISTS (SELECT 1 FROM local_sessions WHERE local_sessions.access_token=security_sessions.access_token)", null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun serveTasks(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserCannotMutate(session)?.let { return it }
                val normalizedUri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val segments = normalizedUri.trim('/').split('/')
        val id = segments.getOrNull(1)?.toLongOrNull()
        val action = segments.getOrNull(2)
        val reserved = setOf("views", "cron", "notification-channels", "export", "import", "batch", "labels", "groups")
        return when {
            segments.size > 1 && segments[1] !in reserved && id == null -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "任务 ID 必须是正整数")
            id != null && id <= 0 -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "任务 ID 必须是正整数")
            normalizedUri == "/tasks/views" || normalizedUri == "/tasks/views/reorder" || normalizedUri.startsWith("/tasks/views/") -> serveTaskViews(session, normalizedUri)
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/tasks/labels" -> taskLabelCounts()
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/tasks/groups" -> taskGroupCounts()
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/tasks/cron/templates" ->
                cronTemplates()
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/tasks/cron/parse" ->
                cronParse(body(session))
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/tasks/notification-channels" ->
                ok(JSONObject().put("data", notificationRows()))
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/tasks/export" -> exportTasks()
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/tasks/import" -> importTasks(bodyOrUploadedJson(session))
            normalizedUri.startsWith("/tasks/batch/") -> serveTaskBatch(session, action)
            session.method == NanoHTTPD.Method.GET && id == null -> listTasks(session)
            session.method == NanoHTTPD.Method.POST && id == null -> createTask(body(session))
            id != null && session.method == NanoHTTPD.Method.PUT && action == null -> updateTask(id, try { body(session) } catch (_: Exception) { JSONObject() })
            id != null && session.method == NanoHTTPD.Method.DELETE && action == null -> delete("tasks", id)
            id != null && session.method == NanoHTTPD.Method.PUT && action in setOf("enable", "disable", "run", "stop", "pin", "unpin") ->
                updateTaskStatus(id, action!!)
            id != null && session.method == NanoHTTPD.Method.GET && (action == "latest-log" || action == "log") -> latestTaskLogResponse(id)
            id != null && session.method == NanoHTTPD.Method.GET && action == "live-logs" -> liveTaskLogResponse(id, session)
            id != null && session.method == NanoHTTPD.Method.GET && action == "stats" -> taskStats(id)
            id != null && session.method == NanoHTTPD.Method.GET && action == "log-files" && segments.lastOrNull() == "raw-ticket" && segments.size >= 5 -> {
                val locator = taskLogFileLocator(session, segments)
                val target = resolveTaskLogFileRaw(id, locator) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "日志文件不存在")
                val extra = locator.takeIf { it.isNotBlank() && it != segments.getOrNull(3) }
                issueRawLogTicket(session, "task-log-file:$id:$locator", target.first, target.second.size.toLong(), extra)
            }
            id != null && session.method == NanoHTTPD.Method.GET && action == "log-files" && segments.lastOrNull() == "raw" && segments.size >= 5 -> {
                val locator = taskLogFileLocator(session, segments)
                verifyRawLogTicket(session, "task-log-file:$id:$locator")?.let { return it }
                val target = resolveTaskLogFileRaw(id, locator) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "日志文件不存在")
                streamRawLogBytes(target.first, target.second)
            }
            id != null && session.method == NanoHTTPD.Method.GET && action == "log-files" -> taskLogFiles(id)
            id != null && session.method == NanoHTTPD.Method.POST && action == "copy" -> copyTask(id)
            id != null && session.method == NanoHTTPD.Method.GET && action == null -> taskDetail(id)
            id != null && action != null -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "任务操作无效")
            id != null -> error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "任务操作方法无效")
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "任务接口尚未实现")
        }
    }

    fun serveLogs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserCannotMutate(session)?.let { return it }
                val normalizedUri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val segments = normalizedUri.trim('/').split('/')
        val id = segments.getOrNull(1)?.toLongOrNull()
        return when {
            session.method == NanoHTTPD.Method.GET && id != null && segments.getOrNull(2) == "raw-ticket" -> {
                val target = resolveTaskLogRecordRaw(id) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "日志不存在")
                issueRawLogTicket(session, "task-log-record:$id", target.first, target.second.size.toLong())
            }
            session.method == NanoHTTPD.Method.GET && id != null && segments.getOrNull(2) == "raw" -> {
                verifyRawLogTicket(session, "task-log-record:$id")?.let { return it }
                val target = resolveTaskLogRecordRaw(id) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "日志不存在")
                streamRawLogBytes(target.first, target.second)
            }
            session.method == NanoHTTPD.Method.GET && id != null && segments.getOrNull(2) == "stream" -> taskLogStream(id, session)
            session.method == NanoHTTPD.Method.GET && id != null -> taskLogByIdJson(id)?.let(::ok)
                ?: error(NanoHTTPD.Response.Status.NOT_FOUND, "日志不存在")
            session.method == NanoHTTPD.Method.DELETE && id != null -> delete("task_logs_local", id)
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/logs/batch-delete" -> deleteLogs(body(session))
            session.method == NanoHTTPD.Method.DELETE && normalizedUri == "/logs/clean" -> cleanLogs(session)
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/logs/clean" -> cleanLogs(session)
            session.method == NanoHTTPD.Method.GET -> {
                val query = LocalLogQueryContract.build(session.parms)
                val source = " FROM task_logs_local l LEFT JOIN tasks t ON t.id = l.task_id${query.where}"
                val total = readableDatabase.rawQuery("SELECT COUNT(*)$source", query.args).use {
                    if (it.moveToFirst()) it.getLong(0) else 0L
                }
                val taskLogs = queryRows(
                    "SELECT l.*, t.name task_name$source ORDER BY l.started_at DESC, l.id DESC LIMIT ? OFFSET ?",
                    query.args + arrayOf(query.limit.toString(), query.offset.toString()),
                ) { taskLogJson(it).optJSONObject("data") ?: JSONObject() }
                ok(JSONObject()
                    .put("data", taskLogs)
                    .put("total", total)
                    .put("page", query.offset / query.limit + 1)
                    .put("page_size", query.limit))
            }
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "日志接口尚未实现")
        }
    }

    fun serveEnvs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserCannotMutate(session)?.let { return it }
                val normalizedUri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val segments = normalizedUri.trim('/').split('/')
        val id = segments.getOrNull(1)?.toLongOrNull()
        val action = segments.getOrNull(2)
        val reserved = setOf("groups", "export", "export-all", "export-files", "import", "batch", "sort", "by-name", "names")
        return when {
            segments.size > 1 && segments[1] !in reserved && id == null -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "环境变量 ID 必须是正整数")
            id != null && id <= 0 -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "环境变量 ID 必须是正整数")
            session.method == NanoHTTPD.Method.GET && normalizedUri.endsWith("/groups") -> envGroups()
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/envs/names" -> envNameCounts()
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/envs/export" -> exportEnvs(asObject = true)
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/envs/export-all" -> exportEnvs(asObject = false)
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/envs/export-files" -> exportEnvFiles(body(session))
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/envs/import" -> importEnvs(bodyOrUploadedJson(session))
            normalizedUri.startsWith("/envs/batch") -> serveEnvBatch(session, action)
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/envs/sort" -> sortEnvs(body(session))
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/envs/by-name" -> upsertEnvByName(body(session))
            session.method == NanoHTTPD.Method.GET && id == null -> listEnvs(session)
            session.method == NanoHTTPD.Method.POST && id == null -> createEnv(body(session))
            session.method == NanoHTTPD.Method.GET && id != null && action == null ->
                envRow(id)?.let { ok(JSONObject().put("data", it)) }
                    ?: error(NanoHTTPD.Response.Status.NOT_FOUND, "环境变量不存在")
            id != null && session.method == NanoHTTPD.Method.PUT && action == null -> updateEnv(id, try { body(session) } catch (_: Exception) { JSONObject() })
            id != null && session.method == NanoHTTPD.Method.DELETE && action == null -> delete("envs", id)
            id != null && session.method == NanoHTTPD.Method.PUT && action in setOf("enable", "disable") ->
                updateEnvEnabled(id, action == "enable")
            id != null && session.method == NanoHTTPD.Method.PUT && action in setOf("move-top", "cancel-top") -> moveEnvTop(id, action == "move-top")
            id != null && action != null -> error(NanoHTTPD.Response.Status.BAD_REQUEST, "环境变量操作无效")
            id != null -> error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "环境变量操作方法无效")
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "环境变量接口尚未实现")
        }
    }

    fun serveScripts(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserBelowRole(session, "operator")?.let { return it }
                val normalizedUri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val segments = normalizedUri.trim('/').split('/')
        return try {
            when {
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/scripts/tree" -> scriptTree()
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/scripts" -> paginated("scripts", scriptRows())
            session.method == NanoHTTPD.Method.GET && normalizedUri.startsWith("/scripts/content") -> scriptContent(session.parms["path"].orEmpty())
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/scripts/download" -> downloadScript(session)
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/scripts/content" -> saveScriptContent(body(session))
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/scripts/directory" -> createScriptDirectory(body(session))
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/scripts/upload" -> uploadScript(session)
            session.method == NanoHTTPD.Method.DELETE && normalizedUri == "/scripts" -> deleteScript(session)
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/scripts/rename" -> renameScript(body(session))
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/scripts/move" -> moveScript(body(session))
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/scripts/copy" -> copyScript(body(session))
            session.method == NanoHTTPD.Method.DELETE && normalizedUri == "/scripts/batch" -> batchDeleteScripts(body(session))
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/scripts/versions" -> listScriptVersions(session)
            session.method == NanoHTTPD.Method.DELETE && normalizedUri == "/scripts/versions" -> clearScriptVersions(session)
            session.method == NanoHTTPD.Method.GET && segments.size == 3 && segments[0] == "scripts" && segments[1] == "versions" -> getScriptVersion(segments[2].toLongOrNull())
            session.method == NanoHTTPD.Method.PUT && segments.size == 4 && segments[0] == "scripts" && segments[1] == "versions" && segments[3] == "rollback" -> rollbackScriptVersion(segments[2].toLongOrNull())
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/scripts/format" -> formatScript(body(session))
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/scripts/run" -> runScript(body(session))
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/scripts/run-code" -> runCode(body(session))
            session.method == NanoHTTPD.Method.GET && segments.size == 4 && segments[0] == "scripts" && segments[1] == "run" && segments[3] == "logs" -> scriptRunLogs(segments[2], session)
            session.method == NanoHTTPD.Method.PUT && segments.size == 4 && segments[0] == "scripts" && segments[1] == "run" && segments[3] == "stop" -> stopScriptRun(segments[2])
            session.method == NanoHTTPD.Method.DELETE && segments.size == 3 && segments[0] == "scripts" && segments[1] == "run" -> clearScriptRun(segments[2])
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本接口尚未实现")
            }
        } catch (error: IllegalArgumentException) {
            error(NanoHTTPD.Response.Status.BAD_REQUEST, error.message ?: "脚本路径无效")
        }
    }

    fun panelLog(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val maxLines = session.parms["lines"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 200
        val keyword = session.parms["keyword"]?.trim().orEmpty()
        val level = session.parms["level"]?.trim().orEmpty()
        val lines = mutableListOf(
            "INFO Android local panel is serving API requests",
            "INFO Script workspace root: app sandbox scripts directory",
            "INFO Runtime mode: android_local",
            "INFO Core: Local panel core (Kotlin) ${installedVersionName()}"
        )
        readableDatabase.rawQuery(
            "SELECT id, status, logs_json, updated_at FROM script_runs ORDER BY updated_at DESC LIMIT 50",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val logs = JSONArray(cursor.string("logs_json"))
                // Actual process lines belong in panel logs without synthetic prefixes.
                for (index in 0 until logs.length()) {
                    lines += logs.optString(index)
                }
            }
        }
        readableDatabase.rawQuery(
            "SELECT id, name, last_run_status, last_run_logs FROM tasks WHERE last_run_logs <> '[]' ORDER BY updated_at DESC LIMIT 50",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val taskID = cursor.long("id")
                val taskName = cursor.string("name")
                val status = cursor.string("last_run_status").ifBlank { "unknown" }
                val logs = JSONArray(cursor.string("last_run_logs"))
                for (index in 0 until logs.length()) {
                    lines += "INFO task[$taskID][$taskName][$status] ${logs.optString(index)}"
                }
            }
        }
        val filtered = lines.filter { line ->
            (keyword.isEmpty() || line.contains(keyword, ignoreCase = true)) &&
                (level.isEmpty() || line.startsWith(level.uppercase(), ignoreCase = true))
        }.takeLast(maxLines)
        return ok(JSONObject().put("data", JSONObject().put("logs", JSONArray(filtered)).put("total", filtered.size)))
    }

    fun serveDependencies(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserCannotMutate(session)?.let { return it }
                val normalizedUri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val segments = normalizedUri.trim('/').split('/')
        val id = segments.getOrNull(1)?.toLongOrNull()
        val action = segments.getOrNull(2)
        return when {
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/deps/python-runtimes" -> pythonRuntimes()
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/deps/python-runtime-default" -> setPythonDefault(body(session))
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/deps/python-runtime-default" -> ok(JSONObject().put("data", JSONObject().put("version", configValue("python_runtime_default", DependencyStorage.PYTHON_VERSION))))
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/deps/pip" -> installedPipResponse()
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/deps/npm" -> installedNpmResponse()
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/deps/mirrors" -> persistedMirrors()
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/deps/mirrors" -> setMirrors(body(session))
            session.method == NanoHTTPD.Method.GET && normalizedUri == "/deps/export" -> exportDependencies(session.parms["type"].orEmpty())
            session.method == NanoHTTPD.Method.GET && id != null && action == "log-stream" -> dependencyLog(id)
            session.method == NanoHTTPD.Method.GET && id != null && action == "status" -> dependencyStatus(id)
            session.method == NanoHTTPD.Method.PUT && id != null && action == "cancel" ->
                cancelDependency(id)
            session.method == NanoHTTPD.Method.PUT && id != null && action == "reinstall" ->
                reinstallDependency(id)
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/deps/batch-delete" ->
                deleteDependencies(body(session))
            session.method == NanoHTTPD.Method.POST && normalizedUri == "/deps/batch-reinstall" ->
                reinstallDependencies(body(session))
            session.method == NanoHTTPD.Method.GET && id == null -> paginated("dependencies", dependencyRows(session))
            session.method == NanoHTTPD.Method.POST && id == null -> createDependencies(body(session))
            id != null && session.method == NanoHTTPD.Method.DELETE -> deleteDependency(id)
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "依赖接口尚未实现")
        }
    }

    fun servePanelSettings(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        return when (session.method) {
            NanoHTTPD.Method.GET -> ok(JSONObject().put("data", panelSettingsPayload()))
            NanoHTTPD.Method.PUT -> {
                val json = body(session)
                for (key in listOf("panel_title", "panel_icon", "editor_background_color", "log_background_color", "log_background_image")) {
                    if (json.has(key)) upsertConfig(key, json.optString(key).trim())
                }
                ok(JSONObject().put("message", "面板设置已保存").put("data", panelSettingsPayload()))
            }
            else -> error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "仅支持 GET/PUT")
        }
    }

    private fun panelSettingsPayload(): JSONObject {
        val title = configValue("panel_title", "呆呆面板").ifBlank { "呆呆面板" }
        return JSONObject()
            .put("panel_title", title)
            .put("panel_icon", configValue("panel_icon", ""))
            .put("editor_background_color", configValue("editor_background_color", ""))
            .put("log_background_color", configValue("log_background_color", ""))
            .put("log_background_image", configValue("log_background_image", ""))
            .put("panel_runtime_mode", "android_local")
            .put("panel_service_manager", configValue("panel_service_manager", "android"))
            .put("panel_service_name", configValue("panel_service_name", "daidai-local"))
    }

    fun serveConfigs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val normalizedUri = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val segments = normalizedUri.trim('/').split('/')
        val key = segments.getOrNull(1)?.trim().orEmpty()
        return when {
            session.method == NanoHTTPD.Method.GET && key.isBlank() -> listConfigs()
            session.method == NanoHTTPD.Method.GET && key.isNotBlank() -> getConfig(key)
            session.method == NanoHTTPD.Method.POST && key.isBlank() -> setConfig(try { body(session) } catch (_: Exception) { JSONObject() })
            session.method == NanoHTTPD.Method.PUT && key.isNotBlank() && normalizedUri != "/configs/batch" -> setConfig(bodyWithKey(session, key))
            session.method == NanoHTTPD.Method.PUT && normalizedUri == "/configs/batch" -> setConfigs(body(session).optJSONObject("configs") ?: JSONObject())
            session.method == NanoHTTPD.Method.DELETE && key.isNotBlank() -> deleteConfig(key)
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "配置接口尚未实现")
        }
    }

    private fun listConfigs(): NanoHTTPD.Response {
        val data = JSONObject()
        readableDatabase.query("local_configs", arrayOf("key", "value"), null, null, null, null, "key ASC").use { cursor ->
            while (cursor.moveToNext()) {
                val value = cursor.string("value")
                data.put(cursor.string("key"), JSONObject().put("value", value).put("default_value", value))
            }
        }
        if (!data.has("auto_install_deps")) {
            val value = configPrefs.getString("auto_install_deps", "true") ?: "true"
            data.put("auto_install_deps", JSONObject().put("value", value).put("default_value", "true"))
        }
        if (!data.has(PANEL_TIMEZONE_KEY)) {
            // 未配置时 value 为空串，default_value 给出设备当前时区，便于设置页显示「跟随系统（Asia/Shanghai）」。
            data.put(
                PANEL_TIMEZONE_KEY,
                JSONObject()
                    .put("value", "")
                    .put("default_value", AndroidLinuxRuntime.systemTimeZoneId())
                    .put("follows_system", true),
            )
        }
        return ok(JSONObject().put("data", data))
    }

    private fun getConfig(key: String): NanoHTTPD.Response {
        val value = configValue(key, "")
        return ok(JSONObject().put("data", JSONObject().put("key", key).put("value", value).put("default_value", value)))
    }

    private fun bodyWithKey(session: NanoHTTPD.IHTTPSession, key: String): JSONObject {
        return try { body(session).apply { if (!has("key")) put("key", key) } } catch (_: Exception) { JSONObject().apply { put("key", key) } }
    }

    /**
     * 配置值不合法时的提示文案。
     *
     * 原来所有配置项都回「必须是合法的 HTTP(S) 地址」，时区填错时用户会以为要去填网址。
     */
    private fun configValidationMessage(key: String): String = when {
        key == PANEL_TIMEZONE_KEY -> "timezone 必须是合法的时区名（如 Asia/Shanghai、UTC），留空表示跟随设备系统时区"
        key in mirrorConfigKeys -> "$key 必须是合法的 HTTP(S) 地址"
        else -> "$key 取值无效"
    }

    private fun setConfig(json: JSONObject): NanoHTTPD.Response {
        val configKey = json.optString("key").ifBlank { json.optString("_key") }
        val value = normalizedConfigValue(configKey, json.optString("value"))
            ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, configValidationMessage(configKey))
        synchronized(AndroidLinuxRuntime.mirrorConfigLock) {
            upsertConfig(configKey, value)
            if (configKey in mirrorConfigKeys) AndroidLinuxRuntime.ensureRootfsReady(appContext)
        }
        return ok(JSONObject().put("message", "配置已保存"))
    }

    private fun setConfigs(configs: JSONObject): NanoHTTPD.Response {
        val values = linkedMapOf<String, String>()
        for (key in configs.keys()) {
            values[key] = normalizedConfigValue(key, configs.optString(key))
                ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, configValidationMessage(key))
        }
        synchronized(AndroidLinuxRuntime.mirrorConfigLock) {
            values.forEach { (key, value) -> upsertConfig(key, value) }
            if (values.keys.any { it in mirrorConfigKeys }) AndroidLinuxRuntime.ensureRootfsReady(appContext)
        }
        return ok(JSONObject().put("message", "配置已保存"))
    }

    private fun deleteConfig(key: String): NanoHTTPD.Response {
        if (key in mirrorConfigKeys) {
            synchronized(AndroidLinuxRuntime.mirrorConfigLock) {
                val defaultValue = defaultMirrorValue(key)
                upsertConfig(key, defaultValue)
                AndroidLinuxRuntime.ensureRootfsReady(appContext)
            }
        } else {
            writableDatabase.delete("local_configs", "key = ?", arrayOf(key))
        }
        return ok(JSONObject().put("message", "配置已删除"))
    }

    private fun upsertConfig(key: String, value: String, persistPreference: Boolean = true) {
        require(key.isNotBlank()) { "配置 key 不能为空" }
        val normalizedValue = normalizedConfigValue(key, value)
            ?: throw IllegalArgumentException(configValidationMessage(key))
        val values = ContentValues().apply {
            put("key", key)
            put("value", normalizedValue)
            put("updated_at", Instant.now().toString())
        }
        writableDatabase.insertWithOnConflict("local_configs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        if (key == "auto_install_deps") {
            configPrefs.edit().putString(key, normalizedValue).apply()
        }
        if (persistPreference && key in mirrorConfigKeys) {
            check(configPrefs.edit().putString(key, normalizedValue).commit()) { "无法持久化镜像配置" }
        }
        if (persistPreference && key == PANEL_TIMEZONE_KEY) {
            // 时区要同步落到 SharedPreferences：脚本/任务/终端构造进程环境时读的是那里
            // （AndroidLinuxRuntime.baseEnvironment），不走数据库查询。
            check(configPrefs.edit().putString(key, normalizedValue).commit()) { "无法持久化面板时区" }
        }
    }

    private fun normalizedConfigValue(key: String, value: String): String? =
        if (key in mirrorConfigKeys) {
            when {
                value.isBlank() -> defaultMirrorValue(key)
                key == AndroidLinuxRuntime.LINUX_MIRROR_KEY -> {
                    val normalized = AndroidLinuxRuntime.normalizeMirrorUrl(value) ?: return null
                    AndroidLinuxRuntime.coerceLinuxMirror(AndroidLinuxRuntime.selectedDistribution(appContext), normalized, null)
                }
                else -> AndroidLinuxRuntime.normalizeMirrorUrl(value)
            }
        } else if (key == PANEL_TIMEZONE_KEY) {
            // 面板时区：留空表示「跟随设备系统时区」，否则必须是能被 tzdata 识别的 IANA 名称。
            // 与 Go 参考实现同一个语义（那里默认 Asia/Shanghai，本机版默认跟随系统，更适合个人手机）。
            when {
                value.isBlank() -> ""
                else -> AndroidLinuxRuntime.normalizeTimezoneId(value)
            }
        } else value

    private fun defaultMirrorValue(key: String): String = when (key) {
        AndroidLinuxRuntime.PIP_MIRROR_KEY -> AndroidLinuxRuntime.PYTHON_PIP_ALIBABA_INDEX
        AndroidLinuxRuntime.NPM_MIRROR_KEY -> AndroidLinuxRuntime.NODE_NPM_NPMMIRROR_REGISTRY
        AndroidLinuxRuntime.LINUX_MIRROR_KEY -> AndroidLinuxRuntime.defaultLinuxMirror(AndroidLinuxRuntime.selectedDistribution(appContext))
        else -> ""
    }

    private val mirrorConfigKeys: Set<String>
        get() = setOf(AndroidLinuxRuntime.PIP_MIRROR_KEY, AndroidLinuxRuntime.NPM_MIRROR_KEY, AndroidLinuxRuntime.LINUX_MIRROR_KEY)

    private fun configValue(key: String, fallback: String): String = readableDatabase.query(
        "local_configs",
        arrayOf("value"),
        "key = ?",
        arrayOf(key),
        null,
        null,
        null
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.string("value") else configPrefs.getString(key, fallback) ?: fallback
    }

    private fun configBool(key: String, fallback: Boolean): Boolean = when (configValue(key, if (fallback) "true" else "false").lowercase()) {
        "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> fallback
    }

    /** 安装包的 versionName。取不到时回落到标识串，便于在面板上分辨环境。 */
    private fun installedVersionName(): String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull() ?: "android-local"

    /** 面板当前时刻（按面板时区配置，未配置则跟随设备）。cron 调度与仪表盘都用它。 */
    internal fun panelNow(): java.time.ZonedDateTime = AndroidLinuxRuntime.panelNow(appContext)

    /** 面板时区。 */
    internal fun panelZone(): java.time.ZoneId = AndroidLinuxRuntime.panelZone(appContext)

    fun serveBackup(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserBelowRole(session, "admin")?.let { return it }
                val uri = normalizeApiPath(session.uri)
        return try {
            when {
                session.method == NanoHTTPD.Method.GET && uri == "/api/system/backups" ->
                    ok(JSONObject().put("data", localBackupService.list()))
                session.method == NanoHTTPD.Method.POST && uri == "/api/system/backup" ->
                    ok(JSONObject().put("data", localBackupService.create(body(session))))
                session.method == NanoHTTPD.Method.POST && uri == "/api/system/backup/upload" -> {
                    val files = HashMap<String, String>()
                    session.parseBody(files)
                    val path = files["file"] ?: files["content"] ?: files.values.firstOrNull { File(it).isFile }
                        ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "缺少备份文件")
                    val name = session.parms["filename"] ?: session.parms["file"] ?: File(path).name
                    ok(JSONObject().put("data", localBackupService.saveUpload(File(path), name)))
                }
                session.method == NanoHTTPD.Method.GET && uri == "/api/system/backup/download" -> {
                    val file = localBackupService.resolve(session.parms["filename"].orEmpty())
                        ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "备份文件不存在")
                    NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "application/octet-stream", file.inputStream(), file.length()).apply {
                        addHeader("Content-Disposition", contentDispositionHeader(file.name))
                        addHeader("Cache-Control", "no-store")
                    }
                }
                session.method == NanoHTTPD.Method.POST && uri == "/api/system/restore" -> restoreWithMaintenance(body(session))
                session.method == NanoHTTPD.Method.GET && uri == "/api/system/restore/progress" -> restoreProgress()
                session.method == NanoHTTPD.Method.DELETE && uri == "/api/system/backup" ->
                    ok(JSONObject().put("data", localBackupService.delete(session.parms["filename"].orEmpty())))
                else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "backup route not found")
            }
        } catch (error: NoSuchElementException) {
            error(NanoHTTPD.Response.Status.NOT_FOUND, error.message ?: "备份文件不存在")
        } catch (error: IllegalArgumentException) {
            error(NanoHTTPD.Response.Status.BAD_REQUEST, error.message ?: "备份请求无效")
        }
    }

    private fun restoreWithMaintenance(json: JSONObject): NanoHTTPD.Response {
        RestoreProgressTracker.publish(true, "waiting", "waiting", "等待任务退出", 5, "", json.optString("filename"), json.optJSONObject("selection"))
        if (!maintenanceGate.beginMaintenance(TimeUnit.SECONDS.toMillis(10))) {
            RestoreProgressTracker.fail("仍有活跃任务，恢复操作暂未开始", json.optString("filename"))
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.CONFLICT,
                "application/json; charset=utf-8",
                JSONObject().put("error", "仍有活跃任务，恢复操作暂未开始").put("active_task_ids", JSONArray(activeTaskIds())).toString(),
            )
        }
        return try {
            ok(JSONObject().put("data", localBackupService.restore(json)))
        } catch (error: Exception) {
            RestoreProgressTracker.fail(error.message ?: error.javaClass.simpleName, json.optString("filename"))
            throw error
        } finally {
            maintenanceGate.endMaintenance()
        }
    }

    // ===== Dashboard (Android local summary) =====

    fun serveDashboard(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (session.method != NanoHTTPD.Method.GET) {
            return error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "GET only")
        }
        val taskCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM tasks", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
        val envCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM envs", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
        val depCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM dependencies", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
        val subCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM local_subscriptions", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
        val rangeDays = session.parms["range"]?.toIntOrNull()?.takeIf { it in 1..90 } ?: 7
        val enabledTasks = readableDatabase.rawQuery("SELECT COUNT(*) FROM tasks WHERE status > 0", null).use { it.moveToFirst(); it.getLong(0) }
        val runningTasks = runningTaskIds.size
        // 日期分桶必须跟面板时区，不能写 ZoneId.systemDefault()：否则管理员把面板时区设成
        // Asia/Tokyo 后，脚本里的「今天」和仪表盘统计的「今天」不是同一天，跨零点时尤其明显。
        val zone = panelZone()
        val today = java.time.LocalDate.now(zone)
        val todayStart = today.atStartOfDay(zone).toInstant()
        val tomorrowStart = today.plusDays(1).atStartOfDay(zone).toInstant()
        val yesterdayStart = today.minusDays(1).atStartOfDay(zone).toInstant()
        val previousTasks = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM tasks WHERE created_at<?",
            arrayOf(todayStart.toString()),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
        val todayLogs = countTaskLogs(todayStart, tomorrowStart)
        val successLogs = countTaskLogs(todayStart, tomorrowStart, 0)
        val failedLogs = countTaskLogs(todayStart, tomorrowStart, 1)
        val abortedLogs = countTaskLogs(todayStart, tomorrowStart, 3)
        val yesterdayLogs = countTaskLogs(yesterdayStart, todayStart)
        val yesterdaySuccess = countTaskLogs(yesterdayStart, todayStart, 0)
        val yesterdayFailed = countTaskLogs(yesterdayStart, todayStart, 1)
        val yesterdayAborted = countTaskLogs(yesterdayStart, todayStart, 3)
        val recentLogs = queryRows("SELECT * FROM task_logs_local ORDER BY id DESC LIMIT 10") { taskLogJson(it) }
        val dailyStats = JSONArray()
        for (daysAgo in rangeDays - 1 downTo 0) {
            val day = today.minusDays(daysAgo.toLong())
            val start = day.atStartOfDay(zone).toInstant()
            val end = day.plusDays(1).atStartOfDay(zone).toInstant()
            dailyStats.put(dashboardDailyStat(
                day.format(DateTimeFormatter.ofPattern("MM-dd")),
                countTaskLogs(start, end, 0),
                countTaskLogs(start, end, 1),
                countTaskLogs(start, end, 3),
            ))
        }
        val data = JSONObject().apply {
            put("mode", "android_local")
            // 版本号取安装包的 versionName：以前这里写死成 "0.3.15"，升级到 3.0.0 后仪表盘与
            // 关于页仍显示旧版本，排查问题时会误判设备上跑的是哪一版。
            put("version", installedVersionName())
            // Kotlin 面板自 v1.0.16 起就是唯一的本地后端（Go Core 桥接与 mobilecore.aar 已删除），
            // 原来那句 "Go Core requires Android <=15" 会让人以为本机降级了，按实际架构描述。
            put("core_status", "Local panel core (Kotlin)")
            put("tasks", taskCount)
            put("envs", envCount)
            put("deps", depCount)
            put("subscriptions", subCount)
            put("env_count", envCount)
            put("sub_count", subCount)
            put("task_count", taskCount)
            put("enabled_tasks", enabledTasks)
            put("running_tasks", runningTasks)
            put("today_logs", todayLogs)
            put("success_logs", successLogs)
            put("failed_logs", failedLogs)
            put("aborted_logs", abortedLogs)
            put("prev_task_count", previousTasks)
            put("yesterday_logs", yesterdayLogs)
            put("yesterday_success", yesterdaySuccess)
            put("yesterday_failed", yesterdayFailed)
            put("yesterday_aborted", yesterdayAborted)
            put("recent_logs", recentLogs)
            put("daily_stats", dailyStats)
            put("range_days", rangeDays)
        }
        return ok(JSONObject().put("data", data))
    }

    
fun serveDashboardStats(): JSONObject {
    
    val taskCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM tasks", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
    
    val envCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM envs", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
    
    val depCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM dependencies", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
    
    val scriptCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM scripts", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
    
    val logCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM task_logs_local", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }

    val enabledCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM tasks WHERE status > 0", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }

    val disabledCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM tasks WHERE status = 0", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
    
    val successCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM task_logs_local WHERE status = 0", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
    
    val failedCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM task_logs_local WHERE status = 1", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }

    val abortedCount = try { readableDatabase.rawQuery("SELECT COUNT(*) FROM task_logs_local WHERE status = 3", null).use { it.moveToFirst(); it.getLong(0) } } catch (_: Exception) { 0L }
    
    val successRate = dashboardSuccessRate(successCount, failedCount)
    
    return JSONObject()
    
        .put("tasks", JSONObject().put("total", taskCount).put("enabled", enabledCount).put("disabled", disabledCount).put("running", runningTaskIds.size))
    
        .put("logs", JSONObject().put("total", logCount).put("success", successCount).put("failed", failedCount).put("aborted", abortedCount).put("success_rate", successRate))
    
        .put("scripts", JSONObject().put("total", scriptCount))
    
        .put("envs", JSONObject().put("total", envCount))
    
        .put("deps", JSONObject().put("total", depCount))
    
}



    // ===== Subscriptions (Android local) =====

    private fun ensureDefaultDeps(db: SQLiteDatabase) {
        val defaults = arrayOf(
            arrayOf("python", "python", DependencyStorage.PYTHON_VERSION, "installed"),
            arrayOf("shell", "shell", "android-16", "installed"),
            arrayOf("node", "node", "lts", "installed"),
            arrayOf("git", "git", "android", "installed"),
            arrayOf("ssh", "ssh", "android", "installed")
        )
        val now = java.time.Instant.now().toString()
        for (dep in defaults) {
            val values = ContentValues().apply {
                put("name", dep[0])
                put("type", dep[1])
                put("python_version", dep[2])
                put("version", dep[2])
                put("status", dep[3])
                put("log", "Android local runtime: " + dep[0] + " " + dep[2])
                put("created_at", now)
                put("updated_at", now)
            }
            db.insertWithOnConflict("dependencies", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    private fun ensureSubscriptionsTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS local_subscriptions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL DEFAULT '',
                url TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 0,
                type TEXT NOT NULL DEFAULT 'git-repo',
                last_sync TEXT,
                branch TEXT NOT NULL DEFAULT '',
                schedule TEXT NOT NULL DEFAULT '',
                whitelist TEXT NOT NULL DEFAULT '',
                blacklist TEXT NOT NULL DEFAULT '',
                depend_on TEXT NOT NULL DEFAULT '',
                pre_script TEXT NOT NULL DEFAULT '',
                hook_script TEXT NOT NULL DEFAULT '',
                auto_add_task INTEGER NOT NULL DEFAULT 0,
                auto_del_task INTEGER NOT NULL DEFAULT 0,
                status INTEGER NOT NULL DEFAULT 0,
                last_pull_at TEXT,
                save_dir TEXT NOT NULL DEFAULT '',
                ssh_key_id INTEGER,
                auth_type TEXT NOT NULL DEFAULT '',
                auth_username TEXT NOT NULL DEFAULT '',
                ca_cert_path TEXT NOT NULL DEFAULT '',
                sub_path TEXT NOT NULL DEFAULT '',
                alias TEXT NOT NULL DEFAULT '',
                force_overwrite INTEGER NOT NULL DEFAULT 1,
                created_at TEXT NOT NULL DEFAULT (datetime('now')),
                updated_at TEXT NOT NULL DEFAULT (datetime('now'))
            )
        """)
        ensureBackupCompatibilityColumns(db)
    }

    private fun ensureBackupCompatibilityColumns(db: SQLiteDatabase) {
        val taskColumns = mapOf(
            "last_startup_auto_run_date" to "TEXT NOT NULL DEFAULT ''", "last_run_at" to "TEXT",
            "timeout" to "INTEGER NOT NULL DEFAULT 0", "success_exit_codes" to "TEXT NOT NULL DEFAULT '0'",
            "random_delay_seconds" to "INTEGER", "max_retries" to "INTEGER NOT NULL DEFAULT 0",
            "retry_interval" to "INTEGER NOT NULL DEFAULT 0", "depends_on" to "INTEGER",
            "sort_order" to "INTEGER NOT NULL DEFAULT 0", "subscription_locked" to "INTEGER NOT NULL DEFAULT 0",
            "log_path" to "TEXT", "last_running_time" to "REAL", "allow_multiple_instances" to "INTEGER NOT NULL DEFAULT 0",
            "schedule_policy" to "TEXT NOT NULL DEFAULT 'skip'", "stop_schedule" to "TEXT NOT NULL DEFAULT ''",
        )
        taskColumns.forEach { (name, declaration) -> addColumnIfMissing(db, "tasks", name, declaration) }
        val subscriptionColumns = mapOf(
            "branch" to "TEXT NOT NULL DEFAULT ''", "schedule" to "TEXT NOT NULL DEFAULT ''",
            "whitelist" to "TEXT NOT NULL DEFAULT ''", "blacklist" to "TEXT NOT NULL DEFAULT ''",
            "depend_on" to "TEXT NOT NULL DEFAULT ''", "pre_script" to "TEXT NOT NULL DEFAULT ''",
            "hook_script" to "TEXT NOT NULL DEFAULT ''", "auto_add_task" to "INTEGER NOT NULL DEFAULT 0",
            "auto_del_task" to "INTEGER NOT NULL DEFAULT 0", "status" to "INTEGER NOT NULL DEFAULT 0",
            "last_pull_at" to "TEXT", "save_dir" to "TEXT NOT NULL DEFAULT ''", "ssh_key_id" to "INTEGER",
            "auth_type" to "TEXT NOT NULL DEFAULT ''", "auth_username" to "TEXT NOT NULL DEFAULT ''",
            "ca_cert_path" to "TEXT NOT NULL DEFAULT ''", "sub_path" to "TEXT NOT NULL DEFAULT ''",
            "alias" to "TEXT NOT NULL DEFAULT ''", "force_overwrite" to "INTEGER NOT NULL DEFAULT 1",
        )
        val hasSubscriptions = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_subscriptions'", null).use { it.moveToFirst() }
        if (hasSubscriptions) subscriptionColumns.forEach { (name, declaration) -> addColumnIfMissing(db, "local_subscriptions", name, declaration) }
    }

    fun serveSubscriptions(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
rejectIfUserBelowRole(session, "operator")?.let { return it }
                val normalized = session.uri.removePrefix("/api/v1").removePrefix("/api")
        val parts = normalized.trim('/').split('/')
        val id = parts.getOrNull(1)?.toLongOrNull()
        val action = parts.drop(2).joinToString("/")
        return when {
            session.method == NanoHTTPD.Method.GET && normalized == "/subscriptions" -> listSubscriptions()
            session.method == NanoHTTPD.Method.POST && normalized == "/subscriptions" -> addSubscription(readBody(session))
            session.method == NanoHTTPD.Method.DELETE && normalized == "/subscriptions/batch" -> batchDeleteSubscriptions(body(session))
            id != null && session.method == NanoHTTPD.Method.PUT && action.isBlank() -> updateSubscription(id, body(session))
            id != null && session.method == NanoHTTPD.Method.DELETE && action.isBlank() -> deleteSubscription(normalized)
            id != null && session.method == NanoHTTPD.Method.PUT && action in setOf("enable", "disable") -> enableSubscription(id, action == "enable")
            id != null && session.method == NanoHTTPD.Method.PUT && action == "pull" -> pullSubscription(id)
            id != null && session.method == NanoHTTPD.Method.PUT && action == "refresh" -> pullSubscription(id)
            id != null && session.method == NanoHTTPD.Method.PUT && action == "pull/stop" -> stopSubscriptionPull(id)
            id != null && session.method == NanoHTTPD.Method.GET && action == "logs" -> subscriptionLogs(id)
            id != null && session.method == NanoHTTPD.Method.GET && action == "pull-stream" -> subscriptionPullStream(id, session)
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "subscription route not found")
        }
    }

    private fun listSubscriptions(): NanoHTTPD.Response {
        val rows = queryRows("SELECT * FROM local_subscriptions ORDER BY id DESC") { cursor ->
            JSONObject().apply {
                put("id", cursor.long("id"))
                put("name", cursor.string("name"))
                put("url", cursor.string("url"))
                put("enabled", cursor.int("enabled") == 1)
                put("type", cursor.string("type"))
                put("last_sync", cursor.string("last_sync"))
                for (key in listOf("branch", "schedule", "whitelist", "blacklist", "depend_on", "pre_script", "hook_script", "save_dir", "auth_type", "auth_username", "ca_cert_path", "sub_path", "alias")) put(key, cursor.string(key))
                for (key in listOf("auto_add_task", "auto_del_task", "force_overwrite")) put(key, cursor.int(key) != 0)
                put("ssh_key_id", if (cursor.isNull(cursor.getColumnIndexOrThrow("ssh_key_id"))) JSONObject.NULL else cursor.long("ssh_key_id"))
                put("created_at", cursor.string("created_at"))
                put("updated_at", cursor.string("updated_at"))
            }
        }
        return ok(JSONObject().put("data", rows))
    }

    private fun readBody(session: NanoHTTPD.IHTTPSession): String {
        readUtf8JsonBody(session)?.let { return it }
        val body = HashMap<String, String>()
        try { session.parseBody(body) } catch (_: Exception) { }
        return body["postData"] ?: ""
    }

    private fun addSubscription(body: String): NanoHTTPD.Response {
        val json = JSONObject(body)
        val values = ContentValues().apply {
            put("name", json.optString("name", ""))
            put("url", json.optString("url", ""))
            put("enabled", if (json.optBoolean("enabled", true)) 1 else 0)
            put("type", normalizeSubscriptionType(json.optString("type")))
            for (key in listOf("branch", "schedule", "whitelist", "blacklist", "depend_on", "pre_script", "hook_script", "save_dir", "auth_type", "auth_username", "ca_cert_path", "sub_path", "alias")) if (json.has(key)) put(key, json.optString(key))
            for (key in listOf("auto_add_task", "auto_del_task", "force_overwrite")) if (json.has(key)) put(key, if (json.optBoolean(key)) 1 else 0)
            if (json.has("ssh_key_id") && !json.isNull("ssh_key_id")) put("ssh_key_id", json.optLong("ssh_key_id"))
        }
        ensureSubscriptionsTable(writableDatabase)
        val id = writableDatabase.insert("local_subscriptions", null, values)
        return if (id > 0) {
            ok(JSONObject().put("data", JSONObject().put("id", id)))
        } else {
            error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "add failed")
        }
    }

    private fun batchDeleteSubscriptions(json: JSONObject): NanoHTTPD.Response {
        val ids = json.optJSONArray("ids") ?: JSONArray()
        var deleted = 0
        writableDatabase.beginTransaction()
        try {
            for (index in 0 until ids.length()) {
                val id = ids.optLong(index)
                if (id <= 0) continue
                deleted += writableDatabase.delete("local_subscriptions", "id=?", arrayOf(id.toString()))
                runCatching { writableDatabase.delete("subscription_logs", "subscription_id=?", arrayOf(id.toString())) }
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return ok(JSONObject().put("message", "已删除 $deleted 个订阅").put("data", JSONObject().put("deleted", deleted)))
    }

    private fun deleteSubscription(uri: String): NanoHTTPD.Response {
        val id = uri.substringAfterLast("/").toLongOrNull() ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "invalid id")
        if (id <= 0) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "invalid id")
        if (writableDatabase.delete("local_subscriptions", "id = ?", arrayOf(id.toString())) != 1) return error(NanoHTTPD.Response.Status.NOT_FOUND, "subscription not found")
        runCatching { writableDatabase.delete("subscription_logs", "subscription_id=?", arrayOf(id.toString())) }
        return ok(JSONObject().put("data", JSONObject().put("deleted", id)))
    }

    private fun updateSubscription(id: Long, json: JSONObject): NanoHTTPD.Response {
        val values = ContentValues().apply {
            for (key in listOf("name", "url", "type", "branch", "schedule", "whitelist", "blacklist", "depend_on", "pre_script", "hook_script", "save_dir", "auth_type", "auth_username", "ca_cert_path", "sub_path", "alias")) if (json.has(key)) put(key, json.optString(key))
            for (key in listOf("auto_add_task", "auto_del_task", "force_overwrite")) if (json.has(key)) put(key, if (json.optBoolean(key)) 1 else 0)
            if (json.has("ssh_key_id")) { if (json.isNull("ssh_key_id")) putNull("ssh_key_id") else put("ssh_key_id", json.optLong("ssh_key_id")) }
            if (json.has("enabled")) put("enabled", if (json.optBoolean("enabled")) 1 else 0)
            put("updated_at", Instant.now().toString())
        }
        if (writableDatabase.update("local_subscriptions", values, "id=?", arrayOf(id.toString())) == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "subscription not found")
        return ok(JSONObject().put("data", JSONObject().put("id", id)))
    }

    private fun enableSubscription(id: Long, enabled: Boolean): NanoHTTPD.Response {
        val count = writableDatabase.update("local_subscriptions", ContentValues().apply { put("enabled", if (enabled) 1 else 0); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(id.toString()))
        if (count == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "subscription not found")
        return ok(JSONObject().put("data", JSONObject().put("id", id).put("enabled", enabled)))
    }

    private fun recordSubscriptionLog(id: Long, level: String, message: String) {
        writableDatabase.insert("subscription_logs", null, ContentValues().apply { put("subscription_id", id); put("level", level); put("message", message); put("created_at", Instant.now().toString()) })
    }

    private fun pullSubscription(id: Long): NanoHTTPD.Response {
        val record = readableDatabase.query("local_subscriptions", arrayOf("url", "name", "type", "branch", "save_dir", "ssh_key_id", "auth_type"), "id=?", arrayOf(id.toString()), null, null, null).use { c ->
            if (!c.moveToFirst()) null else object {
                val url = c.string("url")
                val name = c.string("name")
                val type = c.string("type")
                val branch = c.string("branch")
                val saveDir = c.string("save_dir")
                val sshKeyId = if (c.isNull(c.getColumnIndexOrThrow("ssh_key_id"))) null else c.long("ssh_key_id")
                val authType = c.string("auth_type")
            }
        } ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "subscription not found")
        val sshKeyId = record.sshKeyId
        if (record.authType.equals("ssh", ignoreCase = true) && (sshKeyId == null || sshKeyId <= 0L)) {
            recordSubscriptionLog(id, "error", "已配置 SSH 鉴权，但未找到可用 SSH 密钥")
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "已配置 SSH 鉴权，但未找到可用 SSH 密钥")
        }
        val gitRemote = isGitRepoSubscription(record.type, record.url)
        if (gitRemote) {
            if (!isAllowedGitRemote(record.url)) {
                recordSubscriptionLog(id, "error", "Git 订阅地址不合法")
                return error(NanoHTTPD.Response.Status.BAD_REQUEST, "Git 订阅地址不合法")
            }
            return pullGitSubscription(id, record.url, record.name, record.branch, record.saveDir, sshKeyId)
        }
        if (!isAllowedSubscriptionUrl(record.url)) {
            recordSubscriptionLog(id, "error", "订阅地址仅支持 http/https")
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "订阅地址仅支持 http/https")
        }
        try {
            var currentUrl = record.url
            var hops = 0
            while (true) {
                val connection = java.net.URL(currentUrl).openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 30000
                connection.instanceFollowRedirects = false
                val code = connection.responseCode
                if (code in 300..399) {
                    val next = resolvedSubscriptionUrl(currentUrl, connection.getHeaderField("Location"))
                    connection.disconnect()
                    if (next == null) throw IllegalStateException("redirect blocked")
                    hops += 1
                    if (hops > 5) throw IllegalStateException("too many redirects")
                    currentUrl = next
                    continue
                }
                if (code !in 200..299) {
                    connection.disconnect()
                    throw IllegalStateException("HTTP $code")
                }
                val filename = sanitizeWorkspaceLeaf(record.name.ifBlank { "subscription-$id" }, "subscription-$id") + ".js"
                val output = File(scriptsRoot(), filename)
                connection.inputStream.use { input -> output.outputStream().use { input.copyTo(it) } }
                connection.disconnect()
                writableDatabase.execSQL("UPDATE local_subscriptions SET last_sync=?,updated_at=? WHERE id=?", arrayOf<Any?>(Instant.now().toString(), Instant.now().toString(), id))
                recordSubscriptionLog(id, "info", "Downloaded ${output.length()} bytes to $filename")
                return ok(JSONObject().put("data", JSONObject().put("id", id).put("path", filename).put("bytes", output.length()).put("status", "success")))
            }
        } catch (e: Exception) {
            recordSubscriptionLog(id, "error", e.message ?: e.javaClass.simpleName)
            return error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "pull failed: ${e.message}")
        }
    }

    private fun pullGitSubscription(id: Long, url: String, name: String, branch: String, saveDir: String, sshKeyId: Long?): NanoHTTPD.Response {
        val directoryName = sanitizeWorkspaceLeaf(saveDir.ifBlank { name.ifBlank { "subscription-$id" } }, "subscription-$id")
        val target = File(scriptsRoot(), directoryName)
        val isGit = File(target, ".git").isDirectory
        if (!canCloneIntoDirectory(target.exists(), target.isDirectory, isGit, target.list()?.isNotEmpty() == true)) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "目标目录非空且不是 Git 仓库")
        }
        if (!isGit) target.mkdirs()
        val guest = if (isGit) {
            val pull = gitPullGuestArgs(branch) ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "Git 分支无效")
            AndroidLinuxRuntime.guestCommand(appContext, target, pull)
        } else {
            val args = gitCloneGuestArgs(url, branch) ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "Git 远程地址或分支无效")
            AndroidLinuxRuntime.guestCommand(appContext, target, args)
        } ?: return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "Git runtime unavailable for ${AndroidLinuxRuntime.currentAbi()}")
        val (sshEnv, cleanup) = try {
            gitSshEnvironment(sshKeyId)
        } catch (failure: Exception) {
            recordSubscriptionLog(id, "error", failure.message ?: failure.javaClass.simpleName)
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, failure.message ?: "SSH 密钥不可用")
        }
        return try {
            val result = runLocalProcess(
                guest,
                target,
                JSONArray().put("Pulling Git subscription $url"),
                ScriptCompatibility.GIT_OPERATION_TIMEOUT_SECONDS,
                extraEnvironment = sshEnv,
                subscriptionId = id,
            )
            val log = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
            if (result.status == "aborted") {
                recordSubscriptionLog(id, "info", log)
                return ok(JSONObject().put("data", JSONObject().put("id", id).put("stopped", true).put("status", "stopped")))
            }
            if (result.exitCode == 0) {
                recordSubscriptionLog(id, "info", log)
                writableDatabase.execSQL("UPDATE local_subscriptions SET last_sync=?,last_pull_at=?,updated_at=? WHERE id=?", arrayOf<Any?>(Instant.now().toString(), Instant.now().toString(), Instant.now().toString(), id))
                return ok(JSONObject().put("data", JSONObject().put("id", id).put("path", directoryName).put("status", "success")))
            }

            // git 失败时不立刻放弃：本机 rootfs 的 git 只有 gnutls 后端，真机实测访问 GitHub
            // 会稳定失败（TLS 中断 / 超时），而 curl 走 OpenSSL + HTTP/2 是好的。
            // GitHub 仓库改用 curl 拉 tarball 解压，让订阅功能在本机可用。
            recordSubscriptionLog(id, "warn", log)
            val tarballUrl = githubTarballUrl(url, branch)
            // 私有仓库（配了 SSH 密钥，或地址带凭据）不能走匿名归档下载：
            // codeload 会回 404/401，日志里还会把「认证失败」伪装成「已回退下载」，
            // 把用户引到错误的方向。这类仓库只能靠 git，失败就如实报错。
            val privateRepo = (sshKeyId != null && sshKeyId > 0L) || url.contains('@')
            if (tarballUrl != null && !isGit && !privateRepo) {
                recordSubscriptionLog(id, "info", "git 拉取失败，回退为下载 GitHub 归档: $tarballUrl")
                discardFailedClone(target, wasGitRepository = false)
                val fallback = pullGithubTarball(id, tarballUrl, target)
                if (fallback != null) return fallback
            } else if (tarballUrl != null && privateRepo) {
                recordSubscriptionLog(
                    id,
                    "error",
                    "Git 拉取失败。该订阅配置了 SSH 密钥或地址内带凭据（私有仓库），不支持改走公开归档下载，请检查网络与凭据。",
                )
            } else if (tarballUrl == null) {
                recordSubscriptionLog(
                    id,
                    "error",
                    "Git 拉取失败。若目标是 GitHub 仓库，本机 git 的 TLS 后端（gnutls）在当前网络下不可用，可用 https://github.com/owner/repo 形式让面板改走归档下载。",
                )
            }

            // 兜底清理：clone 失败时把这次建出来的目录清掉，避免留下只有 .git 的半残骨架
            // （带 shallow.lock），下次拉取被 canCloneIntoDirectory 判成「非空的 Git 仓库」。
            // 注意放在回退之后：回退自己会重建目录，先清再拉会让「回退也失败」时连现场都没了。
            discardFailedClone(target, wasGitRepository = isGit)
            return error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Git pull failed")
        } finally {
            cleanup()
        }
    }

    /**
     * 用 curl 下载 GitHub 归档并解压到目标目录（`--strip-components=1` 去掉仓库名前缀）。
     *
     * 成功返回 200 响应，失败返回 null 交给调用方按原来的失败路径处理。
     *
     * 注意 guest 里的路径：`appContext.cacheDir` 绑定在 `/tmp/host-cache`，
     * `appContext.filesDir` 绑定在 `/host-files`，工作目录绑定在 `/workspace`。
     */
    private fun pullGithubTarball(id: Long, tarballUrl: String, target: File): NanoHTTPD.Response? {
        val archiveDir = File(appContext.cacheDir, "subscription-archive").apply { mkdirs() }
        val archive = File(archiveDir, "sub-$id-${System.nanoTime()}.tar.gz")
        return try {
            val download = runLocalProcess(
                AndroidLinuxRuntime.guestCommand(
                    appContext,
                    archiveDir,
                    listOf("/usr/bin/curl", "-sS", "-L", "-m", "300", "-o", "/tmp/host-cache/subscription-archive/${archive.name}",
                        "-w", "http=%{http_code} bytes=%{size_download}", "--", tarballUrl),
                ) ?: return null,
                archiveDir,
                JSONArray().put("Downloading GitHub archive $tarballUrl"),
                ScriptCompatibility.GIT_OPERATION_TIMEOUT_SECONDS,
                subscriptionId = id,
            )
            val downloadLog = (0 until download.logs.length()).joinToString("\n") { download.logs.optString(it) }
            if (download.exitCode != 0 || !archive.isFile || archive.length() == 0L) {
                recordSubscriptionLog(id, "error", downloadLog)
                return null
            }
            // 解压：先清空目标目录，再用 tar 解到 /workspace，并去掉顶层目录。
            target.deleteRecursively()
            target.mkdirs()
            val extract = runLocalProcess(
                AndroidLinuxRuntime.guestCommand(
                    appContext,
                    target,
                    listOf("/bin/sh", "-c",
                        "tar -xzf /tmp/host-cache/subscription-archive/${archive.name} --strip-components=1 -C /workspace && echo EXTRACT_OK"),
                ) ?: return null,
                target,
                JSONArray().put("Extracting GitHub archive"),
                ScriptCompatibility.GIT_OPERATION_TIMEOUT_SECONDS,
                subscriptionId = id,
            )
            val extractLog = (0 until extract.logs.length()).joinToString("\n") { extract.logs.optString(it) }
            if (extract.exitCode != 0) {
                recordSubscriptionLog(id, "error", extractLog)
                return null
            }
            recordSubscriptionLog(id, "info", "已通过归档下载完成订阅拉取（无 .git，每次全量）")
            writableDatabase.execSQL(
                "UPDATE local_subscriptions SET last_sync=?,last_pull_at=?,updated_at=? WHERE id=?",
                arrayOf<Any?>(Instant.now().toString(), Instant.now().toString(), Instant.now().toString(), id),
            )
            ok(JSONObject().put("data", JSONObject().put("id", id).put("path", target.name).put("status", "success").put("source", "tarball")))
        } finally {
            runCatching { archive.delete() }
        }
    }

    /**
     * 清掉失败 clone 留下的目标目录。
     *
     * 只在「这次拉取之前该目录还不是 Git 仓库」时删除——原本就已经是仓库的（增量 pull 失败）
     * 不能动，里面是用户已有的订阅内容。
     */
    private fun discardFailedClone(target: File, wasGitRepository: Boolean) =
        discardFailedCloneDirectory(target, wasGitRepository)

    private fun gitSshEnvironment(sshKeyId: Long?): Pair<Map<String, String>, () -> Unit> {
        if (sshKeyId == null || sshKeyId <= 0L) return emptyMap<String, String>() to {}
        val privateKey = readableDatabase.query("ssh_keys", arrayOf("private_key"), "id=?", arrayOf(sshKeyId.toString()), null, null, null).use { c ->
            if (!c.moveToFirst()) null else c.string("private_key")
        } ?: throw IllegalStateException("已配置 SSH 鉴权，但未找到可用 SSH 密钥")
        val dir = File(appContext.filesDir, "tmp/ssh-keys").apply { mkdirs() }
        val keyFile = File(dir, "ssh_key_${sshKeyId}_${System.nanoTime()}")
        keyFile.writeText(if (privateKey.endsWith("\n")) privateKey else privateKey + "\n")
        keyFile.setReadable(false, false)
        keyFile.setWritable(false, false)
        keyFile.setExecutable(false, false)
        keyFile.setReadable(true, true)
        keyFile.setWritable(true, true)
        val knownHosts = File(dir, "known_hosts").apply { if (!exists()) writeText("") }
        val guestKey = hostFilesGuestPath(keyFile)
        val guestKnown = hostFilesGuestPath(knownHosts)
        val command = "ssh -i '$guestKey' -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile='$guestKnown' -o GlobalKnownHostsFile=/dev/null"
        return mapOf("GIT_SSH_COMMAND" to command) to { runCatching { keyFile.delete() } }
    }

    private fun hostFilesGuestPath(file: File): String {
        val root = appContext.filesDir.canonicalFile
        val target = file.canonicalFile
        val relative = target.relativeTo(root).invariantSeparatorsPath
        return "/host-files/$relative"
    }

    private fun stopSubscriptionPull(id: Long): NanoHTTPD.Response {
        subscriptionStopRequested.add(id)
        subscriptionPullProcesses[id]?.let(::terminateTaskProcess)
        recordSubscriptionLog(id, "info", "Pull stop requested")
        return ok(JSONObject().put("data", JSONObject().put("id", id).put("stopped", true)))
    }

    private fun subscriptionLogArray(id: Long): JSONArray = queryRows("SELECT * FROM subscription_logs WHERE subscription_id=? ORDER BY id DESC LIMIT 200", arrayOf(id.toString())) { c -> JSONObject().put("id", c.long("id")).put("level", c.string("level")).put("message", c.string("message")).put("created_at", c.string("created_at")) }
    private fun subscriptionLogs(id: Long) = ok(JSONObject().put("data", subscriptionLogArray(id)))
    private fun subscriptionPullStream(id: Long, session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        // The core keeps this stream open while the pull runs and reports progress as plain log
        // lines. The fallback answers with fixed-length snapshots, so replay the lines the client
        // has not seen yet (its Last-Event-ID is a subscription log row id) and ask it to
        // reconnect until the pull stops. Marking the stream done here would make the app show a
        // finished pull while git is still running.
        val running = subscriptionPullProcesses.containsKey(id) && !subscriptionStopRequested.contains(id)
        val cursor = requestLogCursor(session)
        val rows = subscriptionLogArray(id)
        val ordered = ArrayList<JSONObject>(rows.length())
        for (i in rows.length() - 1 downTo 0) ordered += rows.getJSONObject(i)
        val payload = StringBuilder()
        for (row in ordered) {
            val rowId = row.optLong("id")
            if (rowId <= cursor) continue
            payload.append("id: ").append(rowId).append('\n')
            payload.append("data: ").append(row.optString("message").replace("\n", "\\n")).append("\n\n")
        }
        val done = when {
            running -> "reconnect"
            ordered.isEmpty() -> "not_running"
            else -> "finished"
        }
        payload.append("event: done\ndata: ").append(done).append("\n\n")
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/event-stream; charset=utf-8", payload.toString()).apply { addHeader("Cache-Control", "no-cache") }
    }

    private fun serveTaskViews(session: NanoHTTPD.IHTTPSession, uri: String): NanoHTTPD.Response {
        val id = uri.substringAfter("/tasks/views/", "").toLongOrNull()
        if (session.method == NanoHTTPD.Method.GET && uri == "/tasks/views") return ok(JSONObject().put("data", taskViewRows()))
        val json = if (session.method in setOf(NanoHTTPD.Method.POST, NanoHTTPD.Method.PUT)) body(session) else JSONObject()
        if (session.method == NanoHTTPD.Method.PUT && uri == "/tasks/views/reorder") {
            val views=json.optJSONArray("views")?:JSONArray(); for(i in 0 until views.length()){ val v=views.optJSONObject(i)?:continue; writableDatabase.execSQL("UPDATE task_views SET sort_order=?,hidden=?,updated_at=? WHERE id=?", arrayOf<Any?>(v.optInt("sort_order"),if(v.optBoolean("hidden"))1 else 0,Instant.now().toString(),v.optLong("id"))) }; return ok(JSONObject().put("data", taskViewRows()))
        }
        if (session.method == NanoHTTPD.Method.DELETE && id != null) { writableDatabase.delete("task_views","id=?",arrayOf(id.toString())); return ok(JSONObject().put("data", JSONObject().put("deleted",id))) }
        if ((session.method == NanoHTTPD.Method.POST && uri == "/tasks/views") || (session.method == NanoHTTPD.Method.PUT && id != null)) {
            val now=Instant.now().toString(); val v=ContentValues().apply { put("name",json.optString("name","视图"));put("filters",json.optString("filters","[]"));put("sort_rules",json.optString("sort_rules","[]"));put("hidden",if(json.optBoolean("hidden"))1 else 0);put("sort_order",json.optInt("sort_order"));put("updated_at",now) }
            val result=if(id==null){v.put("created_at",now);writableDatabase.insertOrThrow("task_views",null,v)}else{writableDatabase.update("task_views",v,"id=?",arrayOf(id.toString()));id}; return ok(JSONObject().put("data",JSONObject().put("id",result)))
        }
        return error(NanoHTTPD.Response.Status.NOT_FOUND,"task view route not found")
    }
    private fun taskViewRows(): JSONArray = queryRows("SELECT * FROM task_views ORDER BY sort_order,id") { c -> JSONObject().put("id",c.long("id")).put("name",c.string("name")).put("filters",c.string("filters")).put("sort_rules",c.string("sort_rules")).put("hidden",c.int("hidden")==1).put("sort_order",c.int("sort_order")) }

    private fun copyTask(id: Long): NanoHTTPD.Response {
        val json = readableDatabase.query("tasks", null, "id=?", arrayOf(id.toString()), null, null, null).use { cursor ->
            if (!cursor.moveToFirst()) null else taskJson(cursor)
        } ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "task not found")
        json.put("name", json.optString("name") + " 副本")
        json.remove("id")
        json.put("is_pinned", false)
        return createTask(json)
    }
    private fun taskLogFiles(id: Long): NanoHTTPD.Response {
        val rows = queryRows(
            "SELECT id,created_at,length(content) size FROM task_logs_local WHERE task_id=? ORDER BY id DESC",
            arrayOf(id.toString()),
        ) { cursor ->
            JSONObject(LocalLogQueryContract.logFile(
                taskId = id,
                logId = cursor.long("id"),
                size = cursor.long("size"),
                createdAt = cursor.string("created_at"),
            ))
        }
        return ok(JSONObject().put("data", rows))
    }

    private fun taskLogFileLocator(session: NanoHTTPD.IHTTPSession, segments: List<String>): String {
        val queryPath = session.parms["path"]?.trim().orEmpty()
        if (queryPath.isNotEmpty()) return queryPath
        if (segments.size <= 4) return ""
        return segments.subList(3, segments.size - 1).joinToString("/")
    }

    private fun resolveTaskLogRecordRaw(logId: Long, expectedTaskId: Long? = null): Pair<String, ByteArray>? {
        return readableDatabase.rawQuery(
            "SELECT id, task_id, content FROM task_logs_local WHERE id=?",
            arrayOf(logId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val taskId = cursor.long("task_id")
            if (expectedTaskId != null && taskId != expectedTaskId) return@use null
            val bytes = cursor.string("content").toByteArray(Charsets.UTF_8)
            Pair("task-$taskId-$logId.log", bytes)
        }
    }

    private fun resolveTaskLogFileRaw(taskId: Long, locator: String): Pair<String, ByteArray>? {
        if (locator.isBlank()) return null
        val name = locator.substringAfterLast('/').substringAfterLast('\\')
        val prefix = "task-$taskId-"
        val logId = when {
            name.startsWith(prefix) && name.endsWith(".log") ->
                name.removePrefix(prefix).removeSuffix(".log").toLongOrNull()
            else -> name.toLongOrNull()
        } ?: return null
        return resolveTaskLogRecordRaw(logId, expectedTaskId = taskId)
    }

    private fun issueRawLogTicket(
        session: NanoHTTPD.IHTTPSession,
        resource: String,
        filename: String,
        size: Long,
        extraPath: String? = null,
    ): NanoHTTPD.Response {
        purgeExpiredRawLogTickets()
        val tokenBytes = ByteArray(24)
        SecureRandom().nextBytes(tokenBytes)
        val token = tokenBytes.joinToString("") { "%02x".format(it) }
        val expiresAtMillis = System.currentTimeMillis() + RAW_LOG_TICKET_TTL_SECONDS * 1000L
        issuedRawLogTickets[token] = IssuedRawLogTicket(resource, expiresAtMillis)
        val downloadPath = session.uri.substringBefore('?').trimEnd('/').removeSuffix("-ticket")
        val query = StringBuilder("ticket=").append(java.net.URLEncoder.encode(token, "UTF-8"))
        if (!extraPath.isNullOrBlank()) query.append("&path=").append(java.net.URLEncoder.encode(extraPath, "UTF-8"))
        return ok(
            JSONObject().put(
                "data",
                JSONObject()
                    .put("url", "$downloadPath?$query")
                    .put("filename", filename)
                    .put("size", size)
                    .put("expires_at", Instant.ofEpochMilli(expiresAtMillis).toString())
                    .put("expires_in", RAW_LOG_TICKET_TTL_SECONDS),
            ),
        )
    }

    private fun verifyRawLogTicket(session: NanoHTTPD.IHTTPSession, resource: String): NanoHTTPD.Response? {
        val ticket = session.parms["ticket"]?.trim().orEmpty()
        if (ticket.isEmpty()) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "缺少下载票据")
        val issued = issuedRawLogTickets[ticket] ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "下载票据无效")
        if (issued.expiresAtMillis < System.currentTimeMillis()) {
            issuedRawLogTickets.remove(ticket)
            return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "下载票据已过期，请重新发起下载")
        }
        if (issued.resource != resource) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "下载票据无效")
        return null
    }

    private fun purgeExpiredRawLogTickets() {
        val now = System.currentTimeMillis()
        issuedRawLogTickets.entries.removeIf { it.value.expiresAtMillis < now }
    }

    private fun streamRawLogBytes(filename: String, bytes: ByteArray): NanoHTTPD.Response {
        val safeName = filename.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "log.txt" }
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/octet-stream",
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        ).apply {
            addHeader("Content-Disposition", contentDispositionHeader(safeName))
            addHeader("Cache-Control", "no-store")
            addHeader("X-Content-Type-Options", "nosniff")
        }
    }

    private fun deleteLogs(json: JSONObject): NanoHTTPD.Response { val ids=json.optJSONArray("ids")?:json.optJSONArray("log_ids")?:JSONArray();var n=0;for(i in 0 until ids.length())n+=writableDatabase.delete("task_logs_local","id=?",arrayOf(ids.optLong(i).toString()));return ok(JSONObject().put("data",JSONObject().put("deleted",n))) }
    private fun cleanLogs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response { val days=session.parms["days"]?.toIntOrNull();val n=if(days==null)writableDatabase.delete("task_logs_local",null,null) else writableDatabase.delete("task_logs_local","created_at < datetime('now', ?)",arrayOf("-$days days"));return ok(JSONObject().put("data",JSONObject().put("deleted",n))) }

    private fun moveEnvTop(id: Long, top: Boolean): NanoHTTPD.Response { val order=if(top)-1 else id.toInt();writableDatabase.execSQL("UPDATE envs SET sort_order=?,updated_at=? WHERE id=?",arrayOf<Any?>(order,Instant.now().toString(),id));return ok(JSONObject().put("data",JSONObject().put("id",id).put("top",top))) }

    private fun persistedMirrors(): NanoHTTPD.Response = synchronized(AndroidLinuxRuntime.mirrorConfigLock) {
        ensureMirrorDefaults(writableDatabase)
        ok(JSONObject().put("data", mirrorResponseData()))
    }

    private fun setMirrors(json: JSONObject): NanoHTTPD.Response {
        val keys = mirrorConfigKeys
        val mirrors = linkedMapOf<String, String>()
        for (key in keys) {
            val requested = if (json.has(key)) json.optString(key) else configValue(key, defaultMirrorValue(key))
            val value = normalizedConfigValue(key, requested)
                ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "$key 必须是合法的 HTTP(S) 地址")
            mirrors[key] = value
        }
        synchronized(AndroidLinuxRuntime.mirrorConfigLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                mirrors.forEach { (key, value) -> upsertConfig(key, value, persistPreference = false) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            check(configPrefs.edit().apply { mirrors.forEach { (key, value) -> putString(key, value) } }.commit()) {
                "无法同步镜像运行时配置"
            }
            AndroidLinuxRuntime.ensureRootfsReady(appContext)
        }
        return ok(JSONObject().put("data", mirrorResponseData()))
    }

    private fun mirrorResponseData(): JSONObject {
        val rootfs = AndroidLinuxRuntime.statusJson(appContext).optJSONObject("rootfs")
        val distribution = rootfs?.optString("distribution").orEmpty().ifBlank { AndroidLinuxRuntime.selectedDistribution(appContext) }
        val manager = rootfs?.optString("package_manager").orEmpty().ifBlank {
            if (distribution == "alpine") "apk" else "apt"
        }
        return JSONObject()
            .put(AndroidLinuxRuntime.PIP_MIRROR_KEY, configValue(AndroidLinuxRuntime.PIP_MIRROR_KEY, AndroidLinuxRuntime.PYTHON_PIP_ALIBABA_INDEX))
            .put(AndroidLinuxRuntime.NPM_MIRROR_KEY, configValue(AndroidLinuxRuntime.NPM_MIRROR_KEY, AndroidLinuxRuntime.NODE_NPM_NPMMIRROR_REGISTRY))
            .put(AndroidLinuxRuntime.LINUX_MIRROR_KEY, AndroidLinuxRuntime.coerceLinuxMirror(distribution, configValue(AndroidLinuxRuntime.LINUX_MIRROR_KEY, AndroidLinuxRuntime.defaultLinuxMirror(distribution)), null))
            .put("linux_package_manager", manager)
            .put("linux_distribution", distribution)
            .put("linux_abi", AndroidLinuxRuntime.currentAbi())
            .put("linux_mirror_supported", manager == "apt" || manager == "apk")
            .put("linux_mirror_label", when (manager) {
                "apt" -> "Ubuntu APT（阿里云默认）"
                "apk" -> "Alpine APK（阿里云默认）"
                else -> "Linux"
            })
            .put("linux_mirror_message", when (manager) {
                "apt" -> "未设置时使用阿里云境内源；arm64 使用 ubuntu-ports"
                "apk" -> "未设置时使用阿里云 Alpine 境内源"
                else -> "运行时未就绪时，依赖安装仍使用阿里云和 npmmirror 境内默认源"
            })
    }
    private fun setPythonDefault(json: JSONObject): NanoHTTPD.Response { val version=json.optString("version",DependencyStorage.PYTHON_VERSION);upsertConfig("python_runtime_default",version);return ok(JSONObject().put("data",JSONObject().put("version",version))) }
    private fun exportDependencies(type: String): NanoHTTPD.Response { val lines=mutableListOf<String>();readableDatabase.query("dependencies",arrayOf("name","version"),if(type.isBlank())null else "type=?",if(type.isBlank())null else arrayOf(normalizeDependencyType(type)?:type),null,null,"name").use{c->while(c.moveToNext())lines += c.string("name") + if(c.string("version").isBlank()) "" else if(type=="npm"||type=="nodejs") "@${c.string("version")}" else "==${c.string("version")}"};return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK,"text/plain; charset=utf-8",lines.joinToString("\n")) }

    private fun taskJson(cursor: Cursor): JSONObject {
        val labelsRaw = cursor.string("labels").ifBlank { "[]" }
        val labels = try {
            JSONArray(labelsRaw)
        } catch (_: Exception) {
            JSONArray().also { arr ->
                labelsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach(arr::put)
            }
        }
        val cron = cursor.string("cron_expression")
        val cronExpressions = JSONArray()
        cron.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach(cronExpressions::put)
        val successRaw = cursor.getColumnIndex("success_exit_codes").takeIf { it >= 0 }?.let { cursor.getString(it) }.orEmpty().ifBlank { "0" }
        val successCodes = JSONArray()
        successRaw.split(Regex("[,，\\s]+")).mapNotNull { it.trim().toIntOrNull()?.takeIf { code -> code in 0..255 } }.distinct().forEach { successCodes.put(it) }
        if (successCodes.length() == 0) successCodes.put(0)
        val lastRunAtIndex = cursor.getColumnIndex("last_run_at")
        val lastRunAt = if (lastRunAtIndex >= 0 && !cursor.isNull(lastRunAtIndex) && cursor.getString(lastRunAtIndex).isNotBlank()) {
            cursor.getString(lastRunAtIndex)
        } else if (cursor.string("last_run_status").isBlank()) {
            null
        } else {
            cursor.string("updated_at")
        }
        val delayIndex = cursor.getColumnIndex("random_delay_seconds")
        val dependsIndex = cursor.getColumnIndex("depends_on")
        val runningIndex = cursor.getColumnIndex("last_running_time")
        return JSONObject()
            .put("id", cursor.long("id"))
            .put("name", cursor.string("name"))
            .put("command", cursor.string("command"))
            .put("cron_expression", cron)
            .put("cron_expressions", cronExpressions)
            .put("task_type", cursor.string("task_type"))
            .put("python_version", cursor.string("python_version"))
            .put("task_before", cursor.string("task_before"))
            .put("task_after", cursor.string("task_after"))
            .put("timeout", cursor.getColumnIndex("timeout").takeIf { it >= 0 }?.let { cursor.getInt(it) } ?: 0)
            .put("max_retries", cursor.getColumnIndex("max_retries").takeIf { it >= 0 }?.let { cursor.getInt(it) } ?: 0)
            .put("retry_interval", cursor.getColumnIndex("retry_interval").takeIf { it >= 0 }?.let { cursor.getInt(it) } ?: 0)
            .put("success_exit_codes", successCodes)
            .put("random_delay_seconds", if (delayIndex >= 0 && !cursor.isNull(delayIndex)) cursor.getInt(delayIndex) else JSONObject.NULL)
            .put("depends_on", if (dependsIndex >= 0 && !cursor.isNull(dependsIndex)) cursor.getLong(dependsIndex) else JSONObject.NULL)
            .put("stop_schedule", cursor.getColumnIndex("stop_schedule").takeIf { it >= 0 }?.let { cursor.getString(it) }.orEmpty())
            .put("allow_multiple_instances", cursor.getColumnIndex("allow_multiple_instances").takeIf { it >= 0 }?.let { cursor.getInt(it) != 0 } ?: false)
            .put("notify_on_failure", cursor.int("notify_on_failure") != 0)
            .put("notify_on_success", cursor.int("notify_on_success") != 0)
            .put("notify_on_abort", cursor.int("notify_on_abort") != 0)
            .put("notification_channel_id", if (cursor.isNull(cursor.getColumnIndexOrThrow("notification_channel_id"))) JSONObject.NULL else cursor.long("notification_channel_id"))
            .put("status", cursor.double("status"))
            .put("labels", labels)
            .put("last_run_status", taskRunStatusCode(cursor.string("last_run_status")))
            .put("last_run_at", lastRunAt ?: JSONObject.NULL)
            .put("last_running_time", if (runningIndex >= 0 && !cursor.isNull(runningIndex)) cursor.getDouble(runningIndex) else JSONObject.NULL)
            .put("created_at", cursor.string("created_at"))
            .put("updated_at", cursor.string("updated_at"))
            .put("is_pinned", cursor.getColumnIndex("pinned").takeIf { it >= 0 }?.let { cursor.getInt(it) != 0 } ?: false)
            .put("sort_order", cursor.getColumnIndex("sort_order").takeIf { it >= 0 }?.let { cursor.getInt(it) } ?: 0)
    }

    private fun taskCronExpression(json: JSONObject): String {
        val expressions = json.optJSONArray("cron_expressions")
        if (expressions != null) {
            return (0 until expressions.length()).map { expressions.optString(it).trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        }
        return json.optString("cron_expression")
    }

    private fun taskSuccessExitCodesValue(json: JSONObject): String {
        if (!json.has("success_exit_codes") || json.isNull("success_exit_codes")) return "0"
        val arr = json.optJSONArray("success_exit_codes")
        val codes = if (arr != null) {
            (0 until arr.length()).mapNotNull { arr.optInt(it).takeIf { code -> code in 0..255 } }
        } else {
            json.optString("success_exit_codes").split(Regex("[,，\\s]+")).mapNotNull { it.trim().toIntOrNull()?.takeIf { code -> code in 0..255 } }
        }
        return codes.distinct().joinToString(",").ifEmpty { "0" }
    }

    private fun taskRows(): JSONArray = queryRows(
        "SELECT * FROM tasks ORDER BY id DESC"
    ) { cursor -> taskJson(cursor) }

    private fun listTasks(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val rows = taskRows()
        val keyword = session.parms["keyword"]?.trim().orEmpty()
        val statusStr = session.parms["status"]?.trim().orEmpty()
        val label = session.parms["label"]?.trim().orEmpty()
        val filters = parseTaskListFilters(session.parms["filters"].orEmpty())
        val sortRules = parseTaskListSortRules(session.parms["sort_rules"].orEmpty())
        val wantAll = session.parms["all"]?.trim()?.lowercase() in setOf("1", "true", "yes")
        val page = (session.parms["page"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val requestedSize = session.parms["page_size"]?.toIntOrNull() ?: 20
        val pageSize = if (requestedSize < 1 || requestedSize > 100) 20 else requestedSize
        val matched = ArrayList<JSONObject>()
        for (index in 0 until rows.length()) {
            val item = rows.getJSONObject(index)
            if (keyword.isNotEmpty()) {
                val haystack = (item.optString("name") + "\n" + item.optString("command")).lowercase()
                if (!haystack.contains(keyword.lowercase())) continue
            }
            if (statusStr.isNotEmpty()) {
                val wanted = statusStr.toDoubleOrNull()
                if (wanted != null && item.optDouble("status") != wanted) continue
            }
            if (label.isNotEmpty() && !taskLabelText(item).contains(label)) continue
            if (filters.isNotEmpty() && !taskMatchesFilters(item, filters)) continue
            matched += item
        }
        if (sortRules.isNotEmpty()) {
            matched.sortWith { left, right ->
                for (rule in sortRules) {
                    val compared = compareTaskField(left, right, rule.first)
                    if (compared != 0) return@sortWith if (rule.second == "desc") -compared else compared
                }
                0
            }
        } else {
            matched.sortWith { left, right ->
                val pin = right.optBoolean("is_pinned").compareTo(left.optBoolean("is_pinned"))
                if (pin != 0) return@sortWith pin
                val rank = taskStatusRank(left.optDouble("status")).compareTo(taskStatusRank(right.optDouble("status")))
                if (rank != 0) return@sortWith rank
                val order = left.optInt("sort_order").compareTo(right.optInt("sort_order"))
                if (order != 0) return@sortWith order
                val created = right.optString("created_at").compareTo(left.optString("created_at"))
                if (created != 0) return@sortWith created
                right.optLong("id").compareTo(left.optLong("id"))
            }
        }
        val total = matched.size
        val slice = JSONArray()
        if (wantAll) {
            val limit = total.coerceAtMost(5000)
            for (index in 0 until limit) slice.put(matched[index])
            return ok(JSONObject().put("data", slice).put("total", total).put("page", 1).put("page_size", slice.length()))
        }
        val start = ((page - 1) * pageSize).coerceAtMost(total)
        val end = (start + pageSize).coerceAtMost(total)
        for (index in start until end) slice.put(matched[index])
        return ok(JSONObject().put("data", slice).put("total", total).put("page", page).put("page_size", pageSize))
    }

    private fun parseTaskListFilters(raw: String): List<Triple<String, String, String>> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { index ->
                val obj = arr.optJSONObject(index) ?: return@mapNotNull null
                val field = obj.optString("field").trim()
                val operator = obj.optString("operator").trim()
                val value = obj.optString("value").trim()
                if (field.isEmpty() || operator.isEmpty() || value.isEmpty()) null
                else Triple(field, operator, value)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseTaskListSortRules(raw: String): List<Pair<String, String>> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull { index ->
                val obj = arr.optJSONObject(index) ?: return@mapNotNull null
                val field = obj.optString("field").trim()
                if (field.isEmpty()) null
                else Pair(field, obj.optString("direction").trim().lowercase().let { if (it == "desc") "desc" else "asc" })
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun taskMatchesFilters(item: JSONObject, filters: List<Triple<String, String, String>>): Boolean {
        return filters.all { (field, operator, value) -> matchTaskFilterValues(taskFilterValues(item, field), operator, value) }
    }

    private fun taskFilterValues(item: JSONObject, field: String): List<String> {
        return when (field) {
            "command" -> listOf(item.optString("command"))
            "name" -> listOf(item.optString("name"))
            "cron_expression" -> listOf(item.optString("cron_expression")) + item.optString("cron_expression").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            "status" -> taskStatusFilterValues(item.optDouble("status"))
            "labels" -> taskLabelValues(item)
            else -> emptyList()
        }
    }

    private fun taskStatusFilterValues(status: Double): List<String> {
        val numeric = if (status % 1.0 == 0.0) status.toInt().toString() else status.toString()
        val alias = when (status) {
            0.0 -> listOf("禁用中", "已禁用")
            0.5 -> listOf("排队中")
            2.0 -> listOf("运行中")
            else -> listOf("空闲中", "已启用")
        }
        return listOf(numeric) + alias
    }

    private fun taskLabelValues(item: JSONObject): List<String> {
        val labels = item.optJSONArray("labels") ?: return emptyList()
        return (0 until labels.length()).map { labels.optString(it).trim() }.filter { it.isNotEmpty() }
    }

    private fun taskLabelText(item: JSONObject): String = taskLabelValues(item).joinToString(",")

    private fun matchTaskFilterValues(values: List<String>, operator: String, target: String): Boolean {
        val needle = target.trim().lowercase()
        if (needle.isEmpty()) return true
        val normalized = values.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return when (operator) {
            "contains" -> normalized.any { it.contains(needle) }
            "not_contains" -> normalized.none { it.contains(needle) }
            "equals" -> normalized.any { it == needle }
            "not_equals" -> normalized.none { it == needle }
            else -> true
        }
    }

    private fun compareTaskField(left: JSONObject, right: JSONObject, field: String): Int {
        return when (field) {
            "name", "command", "cron_expression", "created_at", "updated_at" ->
                left.optString(field).compareTo(right.optString(field), ignoreCase = true)
            "status" -> left.optDouble("status").compareTo(right.optDouble("status"))
            "id", "sort_order" -> left.optLong(field).compareTo(right.optLong(field))
            else -> 0
        }
    }

    private fun taskStatusRank(status: Double): Int = when (status) {
        1.0, 0.5, 2.0 -> 0
        0.0 -> 1
        else -> 2
    }

    private fun envRows(): JSONArray = queryRows(
        "SELECT * FROM envs ORDER BY sort_order ASC, id DESC"
    ) { envJson(it) }

    private fun listEnvs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val rows = envRows()
        val keyword = session.parms["keyword"]?.trim().orEmpty()
        val groupFilters = buildList {
            session.parms["groups"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.let(::addAll)
            session.parms["group"]?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }.distinct()
        val enabledRaw = session.parms["enabled"]?.trim().orEmpty()
        val wantAll = session.parms["all"]?.trim()?.lowercase() in setOf("1", "true", "yes")
        val page = (session.parms["page"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val requestedSize = session.parms["page_size"]?.toIntOrNull() ?: 20
        val pageSize = if (requestedSize < 1 || requestedSize > 100) 20 else requestedSize
        val matched = JSONArray()
        for (index in 0 until rows.length()) {
            val item = rows.getJSONObject(index)
            if (keyword.isNotEmpty()) {
                val haystack = listOf(
                    item.optString("name"),
                    item.optString("remarks"),
                    item.optString("value"),
                    item.optString("group"),
                ).joinToString("\n").lowercase()
                if (!haystack.contains(keyword.lowercase())) continue
            }
            if (groupFilters.isNotEmpty()) {
                val envGroups = item.optString("group").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                if (groupFilters.none { it in envGroups }) continue
            }
            if (enabledRaw.isNotEmpty()) {
                val enabled = item.optBoolean("enabled")
                when (enabledRaw.lowercase()) {
                    "1", "true", "yes" -> if (!enabled) continue
                    "0", "false", "no" -> if (enabled) continue
                }
            }
            matched.put(item)
        }
        val total = matched.length()
        val slice = JSONArray()
        if (wantAll) {
            val limit = total.coerceAtMost(5000)
            for (index in 0 until limit) slice.put(matched.getJSONObject(index))
            return ok(JSONObject().put("data", slice).put("total", total).put("page", 1).put("page_size", slice.length()))
        }
        val start = (page - 1) * pageSize
        var index = start
        while (index < total && slice.length() < pageSize) {
            slice.put(matched.getJSONObject(index))
            index++
        }
        return ok(JSONObject().put("data", slice).put("total", total).put("page", page).put("page_size", pageSize))
    }

    private fun envJson(cursor: Cursor): JSONObject {
        val groups = JSONArray(cursor.string("groups_json"))
        val secret = cursor.int("secret") == 1
        return JSONObject()
            .put("id", cursor.long("id"))
            .put("name", cursor.string("name"))
            // 与 Go 面板同一口径：标记为敏感的变量在响应里只回遮蔽串，避免明文出现在
            // 列表、审计日志或浏览器缓存里；脚本运行时仍由 runtimeEnvironment 取真实值。
            .put("value", envResponseValue(cursor.string("value"), secret))
            .put("secret", secret)
            .put("remarks", cursor.string("remarks"))
            .put("enabled", cursor.int("enabled") == 1)
            .put("group", (0 until groups.length()).joinToString(",") { groups.optString(it) })
            .put("groups", groups)
            .put("sort_order", cursor.int("sort_order"))
            .put("created_at", cursor.string("created_at"))
            .put("updated_at", cursor.string("updated_at"))
    }

    private fun envRow(id: Long): JSONObject? =
        queryRows("SELECT * FROM envs WHERE id = ?", arrayOf(id.toString())) { envJson(it) }
            .optJSONObject(0)

    private fun taskRunStatusCode(value: String): Any = when (value.trim().lowercase()) {
        "success" -> 0
        "failed" -> 1
        "aborted", "stopped" -> 3
        "running" -> 2
        else -> JSONObject.NULL
    }

    private fun dependencyRows(session: NanoHTTPD.IHTTPSession): JSONArray {
        runCatching { syncInstalledRuntimeDependencies("Discovered from installed runtime packages") }
        val type = session.parms["type"]?.trim().orEmpty()
        val pythonVersion = session.parms["python_version"]?.trim().orEmpty()
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (type.isNotEmpty()) {
            clauses += "type = ?"
            args += type
        }
        if (type == "python" && pythonVersion.isNotEmpty()) {
            clauses += "python_version = ?"
            args += pythonVersion
        }
        val where = if (clauses.isEmpty()) "" else " WHERE ${clauses.joinToString(" AND ")}"
        return queryRows(
            "SELECT * FROM dependencies$where ORDER BY id DESC",
            args.toTypedArray()
        ) { cursor ->
            JSONObject()
                .put("id", cursor.long("id"))
                .put("name", cursor.string("name"))
                .put("type", cursor.string("type"))
                .put("python_version", cursor.string("python_version"))
                .put("version", cursor.string("version"))
                .put("status", cursor.string("status"))
                .put("created_at", cursor.string("created_at"))
                .put("updated_at", cursor.string("updated_at"))
        }
    }

    private fun scriptsRoot(): File = File(appContext.filesDir, "local-panel/scripts").apply { mkdirs() }

    private fun backupsRoot(): File = File(appContext.filesDir, "backups").apply { mkdirs() }

    private fun restoreTargetRoot(): File = File(appContext.filesDir, "portable-restore").apply { mkdirs() }

    private fun listBackups(): NanoHTTPD.Response {
        val files = JSONArray()
        backupsRoot().listFiles()
            ?.filter { it.isFile && it.name.endsWith(".enc") }
            ?.sortedByDescending { it.lastModified() }
            ?.forEach { file ->
                files.put(
                    JSONObject()
                        .put("filename", file.name)
                        .put("size", file.length())
                        .put("created_at", Instant.ofEpochMilli(file.lastModified()).toString()),
                )
            }
        return ok(JSONObject().put("data", files))
    }

    private fun createBackup(json: JSONObject): NanoHTTPD.Response {
        val password = json.optString("password")
        if (password.isBlank()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "Android 本地备份需要密码")
        val source = buildPortableBackupSource()
        val runtimeRequirements = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("runtimeManifest", "manifest.json")
            .put("platform", "android")
        val bytes = PortableBackupEnvelope().exportDirectory(source, password.toCharArray(), runtimeRequirements)
        val filename = "daidai-android-${DateTimeFormatter.ISO_INSTANT.format(Instant.now()).replace(':', '-')}.enc"
        val output = File(backupsRoot(), filename)
        output.outputStream().use { stream ->
            stream.write(bytes)
            stream.fd.sync()
        }
        source.deleteRecursively()
        DependencyStorage.retainNewest(backupsRoot(), DependencyStorage.MAX_BACKUPS)
        return ok(
            JSONObject()
                .put("filename", filename)
                .put("size", output.length())
                .put("encrypted", true)
                .put("envelope", PortableBackupEnvelope.readManifest(bytes)),
        )
    }

    private fun downloadBackup(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val file = backupFile(session.parms["filename"].orEmpty())
            ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "备份文件不存在")
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/octet-stream",
            file.inputStream(),
            file.length(),
        ).apply {
            addHeader("Content-Disposition", contentDispositionHeader(file.name))
        }
    }

    private fun uploadBackup(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val uploaded = files["file"] ?: files["content"] ?: files.values.firstOrNull()
            ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "缺少备份文件")
        val originalName = session.parms["filename"]
            ?: File(uploaded).name.takeIf { it.endsWith(".enc") }
            ?: "imported-${System.nanoTime()}.enc"
        val clean = originalName.substringAfterLast('/').substringAfterLast('\\')
            .let { if (it.endsWith(".enc")) it else "$it.enc" }
        val bytes = File(uploaded).readBytes()
        PortableBackupEnvelope.readManifest(bytes)
        val output = File(backupsRoot(), clean)
        output.outputStream().use { stream ->
            stream.write(bytes)
            stream.fd.sync()
        }
        DependencyStorage.retainNewest(backupsRoot(), DependencyStorage.MAX_BACKUPS)
        return ok(JSONObject().put("filename", output.name).put("size", output.length()).put("encrypted", true))
    }

    private fun restoreBackup(json: JSONObject): NanoHTTPD.Response {
        val filename = json.optString("filename")
        val password = json.optString("password")
        if (password.isBlank()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "恢复加密备份需要密码")
        val file = backupFile(filename) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "备份文件不存在")
        return try {
            PortableBackupEnvelope().restoreDirectory(file.readBytes(), password.toCharArray(), restoreTargetRoot())
            ok(
                JSONObject()
                    .put("status", "completed")
                    .put("stage", "atomic_restore")
                    .put("filename", filename)
                    .put("message", "备份已完成解密、校验和原子恢复暂存"),
            )
        } catch (_: WrongBackupPasswordException) {
            error(NanoHTTPD.Response.Status.UNAUTHORIZED, "备份密码错误")
        }
    }

    private fun restoreProgress(): NanoHTTPD.Response {
        val progress = RestoreProgressTracker.snapshot()
        progress.put("active_task_ids", JSONArray(activeTaskIds()))
        if (maintenanceGate.isMaintenanceActive() && progress.optString("status") == "idle") {
            progress.put("active", true)
            progress.put("status", "waiting")
            progress.put("stage", "waiting")
            progress.put("percent", 5)
            progress.put("message", "等待任务退出")
        }
        return ok(progress)
    }

    private fun backupFile(filename: String): File? {
        val clean = filename.substringAfterLast('/').substringAfterLast('\\')
        if (clean.isBlank() || !clean.endsWith(".enc")) return null
        val file = File(backupsRoot(), clean).canonicalFile
        return file.takeIf { it.path.startsWith(backupsRoot().canonicalPath) && it.isFile }
    }

    private fun buildPortableBackupSource(): File {
        val source = File(appContext.cacheDir, "portable-backups/portable-backup-${System.nanoTime()}").apply { mkdirs() }
        readableDatabase.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() }
        readableDatabase.path?.let { path ->
            val database = File(path)
            if (database.isFile) database.copyTo(File(source, "database/daidai-local.db").apply { parentFile?.mkdirs() }, overwrite = true)
            listOf("-wal", "-shm").forEach { suffix ->
                val companion = File("$path$suffix")
                if (companion.isFile) {
                    companion.copyTo(
                        File(source, "database/${database.name}$suffix").apply { parentFile?.mkdirs() },
                        overwrite = true,
                    )
                }
            }
        }
        if (scriptsRoot().exists()) {
            scriptsRoot().walkTopDown().filter { it.isFile }.forEach { file ->
                val relative = scriptsRoot().toPath().relativize(file.toPath()).joinToString("/") { it.toString() }
                file.copyTo(File(source, "scripts/$relative").apply { parentFile?.mkdirs() }, overwrite = true)
            }
        }
        File(source, "manifest/runtime-requirements.json").apply {
            parentFile?.mkdirs()
            writeText(JSONObject().put("schemaVersion", SCHEMA_VERSION).put("platform", "android").toString())
        }
        return source
    }

    private fun scriptRows(): JSONArray {
        val rows = JSONArray()
        scriptsRoot().walkTopDown().filter { it.isFile }.forEach { file ->
            val rel = file.relativeTo(scriptsRoot()).path.replace(File.separatorChar, '/')
            rows.put(scriptFileJson(rel, file))
        }
        return rows
    }

    private fun scriptTree(): NanoHTTPD.Response = ok(JSONObject().put("data", buildScriptTree(scriptsRoot())))

    private fun buildScriptTree(dir: File, prefix: String = ""): JSONArray {
        val result = JSONArray()
        val entries = dir.listFiles()?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }).orEmpty()
        for (entry in entries) {
            val rel = if (prefix.isBlank()) entry.name else "$prefix/${entry.name}"
            if (entry.isDirectory) {
                result.put(
                    JSONObject()
                        .put("key", rel)
                        .put("title", entry.name)
                        .put("isLeaf", false)
                        .put("type", "directory")
                        .put("children", buildScriptTree(entry, rel))
                )
            } else {
                result.put(
                    JSONObject()
                        .put("key", rel)
                        .put("title", entry.name)
                        .put("isLeaf", true)
                        .put("type", "file")
                        .put("extension", entry.extension.lowercase().let { if (it.isBlank()) "" else ".$it" })
                        .put("size", entry.length())
                        .put("mtime", entry.lastModified() / 1000.0)
                )
            }
        }
        return result
    }

    private fun scriptContent(path: String): NanoHTTPD.Response {
        val file = scriptFile(path)
        if (!file.exists() || !file.isFile) return error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本不存在")
        return ok(JSONObject().put("data", JSONObject().put("path", path).put("content", file.readText()).put("is_binary", false)))
    }

    private fun downloadScript(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val path = session.parms["path"].orEmpty()
        val file = scriptFile(path)
        if (!file.exists() || !file.isFile) return error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本不存在")
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/octet-stream",
            file.inputStream(),
            file.length()
        ).apply {
            addHeader("Content-Disposition", contentDispositionHeader(file.name))
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun saveScriptContent(json: JSONObject): NanoHTTPD.Response {
        val path = cleanScriptPath(json.optString("path", json.optString("filename")))
        val file = scriptFile(path)
        file.parentFile?.mkdirs()
        val content = json.optString("content")
        file.writeText(content)
        val version = recordScriptVersion(path, content, json.optString("message", "V1 初始版本"))
        return ok(JSONObject().put("message", "保存成功").put("version", version).put("data", scriptFileJson(path, file)))
    }

    private fun createScriptDirectory(json: JSONObject): NanoHTTPD.Response {
        val path = cleanScriptPath(json.optString("path", json.optString("name")))
        val dir = scriptFile(path)
        dir.mkdirs()
        return ok(JSONObject().put("data", JSONObject().put("path", path)))
    }

    private fun uploadScript(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val uploaded = files["file"] ?: files.values.firstOrNull()
        val originalName = firstPresent(
            decodeBase64Utf8(session.parms["filename_b64"]),
            session.parms["filename"],
            session.parms["file"],
            uploaded?.let { File(it).name }
        ) ?: "script.txt"
        val dir = cleanScriptPath(session.parms["dir"].orEmpty(), allowRootAlias = true)
        val name = cleanScriptPath(originalName)
        require('/' !in name) { "上传文件名必须是文件名" }
        val path = listOf(dir, name).filter(String::isNotBlank).joinToString("/")
        val content = when {
            uploaded != null && File(uploaded).isFile -> File(uploaded).readText()
            files["postData"] != null -> files["postData"].orEmpty()
            else -> ""
        }
        val file = scriptFile(path)
        file.parentFile?.mkdirs()
        file.writeText(content)
        recordScriptVersion(path, content, "上传文件")
        return ok(JSONObject().put("message", "上传成功").put("path", path).put("paths", JSONArray().put(path)).put("uploaded_count", 1))
    }

    private fun deleteScript(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val path = session.parms["path"].orEmpty()
        val type = session.parms["type"].orEmpty()
        val file = scriptFile(path)
        if (!file.exists()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本不存在")
        if (type == "directory" || file.isDirectory) file.deleteRecursively() else file.delete()
        return ok(JSONObject().put("message", "删除成功"))
    }

    private fun renameScript(json: JSONObject): NanoHTTPD.Response {
        val oldPath = cleanScriptPath(json.optString("old_path"))
        val newName = cleanScriptPath(json.optString("new_name"))
        require('/' !in newName) { "新名称必须是文件名" }
        val source = scriptFile(oldPath)
        if (!source.exists()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本不存在")
        val targetPath = listOf(oldPath.substringBeforeLast('/', ""), newName.substringAfterLast('/')).filter(String::isNotBlank).joinToString("/")
        val target = scriptFile(targetPath)
        if (target.exists()) return error(NanoHTTPD.Response.Status.CONFLICT, "目标已存在")
        target.parentFile?.mkdirs()
        if (!source.renameTo(target)) return error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "重命名失败")
        return ok(JSONObject().put("message", "重命名成功").put("new_path", targetPath))
    }

    private fun moveScript(json: JSONObject): NanoHTTPD.Response {
        val sourcePath = cleanScriptPath(json.optString("source_path"))
        val targetDir = cleanScriptPath(json.optString("target_dir"), allowRootAlias = true)
        val source = scriptFile(sourcePath)
        if (!source.exists()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本不存在")
        val targetPath = listOf(targetDir, source.name).filter(String::isNotBlank).joinToString("/")
        val target = scriptFile(targetPath)
        if (target.exists()) return error(NanoHTTPD.Response.Status.CONFLICT, "目标已存在")
        target.parentFile?.mkdirs()
        if (!source.renameTo(target)) return error(NanoHTTPD.Response.Status.INTERNAL_ERROR, "移动失败")
        return ok(JSONObject().put("message", "移动成功").put("new_path", targetPath))
    }

    private fun copyScript(json: JSONObject): NanoHTTPD.Response {
        val sourcePath = cleanScriptPath(json.optString("source_path"))
        val targetDir = cleanScriptPath(json.optString("target_dir"), allowRootAlias = true)
        val source = scriptFile(sourcePath)
        if (!source.exists()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本不存在")
        val requestedName = json.optString("new_name")
        val name = if (requestedName.isBlank()) source.name else cleanScriptPath(requestedName)
        require('/' !in name) { "新名称必须是文件名" }
        val targetPath = listOf(targetDir, name).filter(String::isNotBlank).joinToString("/")
        val target = scriptFile(targetPath)
        if (target.exists()) return error(NanoHTTPD.Response.Status.CONFLICT, "目标已存在")
        target.parentFile?.mkdirs()
        if (source.isDirectory) source.copyRecursively(target, overwrite = false) else source.copyTo(target, overwrite = false)
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.CREATED, "application/json; charset=utf-8", JSONObject().put("message", "复制成功").put("new_path", targetPath).toString())
    }

    private fun batchDeleteScripts(json: JSONObject): NanoHTTPD.Response {
        val paths = json.optJSONArray("paths") ?: JSONArray()
        for (index in 0 until paths.length()) {
            val file = scriptFile(paths.optString(index))
            if (file.exists()) {
                if (file.isDirectory) file.deleteRecursively() else file.delete()
            }
        }
        return ok(JSONObject().put("message", "删除成功"))
    }

    private fun formatScript(json: JSONObject): NanoHTTPD.Response {
        val language = json.optString("language").trim().lowercase()
        val content = json.optString("content")
        if (language !in setOf("python", "shell", "go", "json")) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "不支持的语言")
        }
        val formatted = formatScriptContent(language, content)
        val warning = when {
            formatted.second == "none" && language == "python" -> "未找到 black 或 autopep8，已保持原文"
            formatted.second == "none" && language == "go" -> "未找到 gofmt，已保持原文"
            formatted.second == "none" && language == "json" -> "JSON 无法解析，已保持原文"
            formatted.second == "basic" && language == "shell" -> "未找到 shfmt，已做基础去尾空格"
            formatted.second == "none" -> "未找到对应格式化工具，已保持原文"
            else -> ""
        }
        val data = JSONObject()
            .put("content", formatted.first)
            .put("language", language)
            .put("formatter", formatted.second)
        if (warning.isNotEmpty()) {
            data.put("warning", warning)
            data.put("message", warning)
        }
        return ok(JSONObject().put("data", data))
    }

    private fun formatScriptContent(language: String, content: String): Pair<String, String> {
        return when (language) {
            "python" -> formatWithGuest(listOf("/usr/bin/env", "black", "--line-length", "88", "--quiet", "-"), content, "black")
                ?: formatWithGuest(listOf("/usr/bin/python3", "-m", "black", "--line-length", "88", "--quiet", "-"), content, "black")
                ?: formatWithGuest(listOf("/usr/bin/env", "autopep8", "--max-line-length", "88", "-a", "-"), content, "autopep8")
                ?: Pair(content, "none")
            "shell" -> formatWithGuest(listOf("/usr/bin/env", "shfmt", "-i", "2", "-bn", "-ci", "-sr"), content, "shfmt")
                ?: Pair(content.lineSequence().joinToString("\n") { it.trimEnd() }, "basic")
            "go" -> formatWithGuest(listOf("/usr/bin/gofmt"), content, "gofmt")
                ?: formatWithGuest(listOf("/usr/bin/env", "gofmt"), content, "gofmt")
                ?: Pair(content, "none")
            "json" -> formatJsonContent(content)
            else -> Pair(content, "none")
        }
    }

    private fun formatJsonContent(content: String): Pair<String, String> {
        val trimmed = content.trim()
        return try {
            val pretty = if (trimmed.startsWith("[")) JSONArray(trimmed).toString(2) else JSONObject(trimmed).toString(2)
            Pair(pretty, "json")
        } catch (_: Exception) {
            Pair(content, "none")
        }
    }

    private fun formatWithGuest(argv: List<String>, input: String, formatter: String): Pair<String, String>? {
        val command = AndroidLinuxRuntime.guestCommand(appContext, appContext.filesDir, argv) ?: return null
        return try {
            val process = ProcessBuilder(command).redirectErrorStream(true).apply {
                applyProcessEnvironment(command, environment(), appContext.filesDir)
            }.start()
            val writer = Thread {
                runCatching { process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(input) } }
            }.also { it.isDaemon = true; it.start() }
            // 用独立线程并发消费输出，避免主线程 readText() 等待 EOF 时
            // 永远到不了 waitFor 的超时分支（格式化器挂起即永久占用请求线程）。
            val outputBuilder = StringBuilder()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        while (true) {
                            val line = r.readLine() ?: break
                            synchronized(outputBuilder) { outputBuilder.append(line).append('\n') }
                        }
                    }
                }
            }.also { it.isDaemon = true; it.start() }
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(1_000)
                return null
            }
            writer.join(1_000)
            reader.join(5_000)
            val output = synchronized(outputBuilder) { outputBuilder.toString() }
            if (process.exitValue() == 0) Pair(output, formatter) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun runCode(json: JSONObject): NanoHTTPD.Response {
        val language = json.optString("language", "python")
        val code = json.optString("code")
        if (code.isBlank()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "运行代码不能为空")
        val runId = "android-local-${UUID.randomUUID()}"
        val ext = when (language.lowercase()) {
            "javascript", "node", "nodejs" -> ".js"
            "typescript" -> ".ts"
            "shell", "sh", "bash" -> ".sh"
            "go" -> ".go"
            else -> ".py"
        }
        val temp = File(appContext.cacheDir, "script-runs/$runId$ext").apply { parentFile?.mkdirs(); writeText(code) }
        createRunningScriptRun(runId)
        try {
            scriptRunExecutor.execute { executeAsyncScriptRun(runId, temp, "inline-$language$ext", language, true) }
        } catch (_: RejectedExecutionException) {
            finishScriptRun(runId, "failed", 75)
            temp.delete()
            return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "脚本执行队列已满，请稍后重试")
        }
        return startedScriptRun(runId)
    }

    private fun runScript(json: JSONObject): NanoHTTPD.Response {
        val path = cleanScriptPath(json.optString("path", "script.py"))
        val file = scriptFile(path)
        if (!file.exists() || !file.isFile) return error(NanoHTTPD.Response.Status.NOT_FOUND, "脚本不存在")
        val runId = "android-local-${UUID.randomUUID()}"
        createRunningScriptRun(runId)
        try {
            scriptRunExecutor.execute { executeAsyncScriptRun(runId, file, path, json.optString("language"), false) }
        } catch (_: RejectedExecutionException) {
            finishScriptRun(runId, "failed", 75)
            return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "脚本执行队列已满，请稍后重试")
        }
        return startedScriptRun(runId)
    }

    private fun startedScriptRun(runId: String): NanoHTTPD.Response {
        val result = LocalScriptResult(JSONArray(), "running", false, null)
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.CREATED, "application/json; charset=utf-8", scriptRunResponse(runId, result).toString())
    }

    private fun scriptRunResponse(runId: String, result: LocalScriptResult): JSONObject = JSONObject()
        .put("message", "脚本已启动").put("run_id", runId)
        .put("data", JSONObject().put("run_id", runId).put("status", result.status)
            .put("logs", result.logs).put("done", result.done).put("exit_code", result.exitCode))

    private fun executeAsyncScriptRun(runId: String, file: File, displayPath: String, languageHint: String, deleteAfter: Boolean) {
        val scriptToken = issueScriptAccessToken()
        try {
            appendScriptRunLog(runId, "Android local fallback executing script: $displayPath")
            val workingDir = file.parentFile ?: scriptsRoot()
            ensureQingLongShims(workingDir)
            if (!prepareScriptDependencies(runId, file)) { finishScriptRun(runId, "failed", 2); return }
            val result = executeWithAutoInstall(null, runtimeForFile(file), { line -> appendScriptRunLog(runId, line) }) {
                runAsyncScriptProcess(runId, file, displayPath, languageHint, workingDir, scriptToken)
            }
            if (scriptRunStatus(runId) != "stopped") {
                finishScriptRun(runId, result.status, result.exitCode ?: 127)
            }
        } catch (error: Exception) {
            if (scriptRunStatus(runId) != "stopped") { appendScriptRunLog(runId, "Script start failed: ${error.message ?: error.javaClass.simpleName}"); finishScriptRun(runId, "failed", 127) }
        } finally {
            revokeAccessToken(scriptToken, "script.revoke")
            scriptProcesses.remove(runId); scriptRunLocks.remove(runId); scriptRunLogsMemory.remove(runId)
            scriptRunLogCharacters.remove(runId); scriptRunPendingPersistence.remove(runId)
            if (deleteAfter) runCatching { file.delete() }
        }
    }

    private fun runAsyncScriptProcess(runId: String, file: File, displayPath: String, languageHint: String, workingDir: File, scriptToken: String?): LocalScriptResult {
        val logs = JSONArray()
        val command = scriptCommand(file, displayPath, languageHint)
            ?: return LocalScriptResult(
                logs.put("Runtime not available for script type: ${file.extension.ifBlank { "unknown" }}"),
                "failed",
                true,
                127,
            )
        val commandLine = "Command: ${command.first().substringAfterLast('/')}"
        logs.put(commandLine)
        appendScriptRunLog(runId, commandLine)
        return try {
            val process = ProcessBuilder(command).directory(workingDir).redirectErrorStream(true)
                .apply { applyProcessEnvironment(command, environment(), workingDir, scriptTokenEnv(scriptToken)) }.start()
            scriptProcesses[runId] = process
            if (scriptRunStatus(runId) == "stopped") {
                process.destroyForcibly()
                return LocalScriptResult(logs.put("Script stopped before output"), "stopped", true, 130)
            }
            val output = Collections.synchronizedList(mutableListOf<String>())
            val reader = Thread {
                // 同 runLocalProcess 的读线程：停止/超时会关掉管道，InterruptedIOException
                // 属于收尾正常现象，未捕获会把 `:panel` 进程带崩。
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            output += line
                            appendScriptRunLog(runId, line)
                        }
                    }
                }
            }.also { it.start() }
            val finished = process.waitFor(7_200, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(1_000)
                output.forEach { logs.put(it) }
                val line = "Process timed out after 7200 seconds"
                logs.put(line)
                appendScriptRunLog(runId, line)
                return LocalScriptResult(logs, "failed", true, 124)
            }
            reader.join(1_000)
            output.forEach { logs.put(it) }
            val exit = process.exitValue()
            val finalLine = if (exit == 0) "Script completed successfully" else "Script failed with exit code $exit"
            logs.put(finalLine)
            appendScriptRunLog(runId, finalLine)
            LocalScriptResult(logs, if (exit == 0) "success" else "failed", true, exit)
        } catch (error: Exception) {
            val line = "Script start failed: ${error.message ?: error.javaClass.simpleName}"
            appendScriptRunLog(runId, line)
            LocalScriptResult(logs.put(line), "failed", true, 127)
        } finally {
            scriptProcesses.remove(runId)
        }
    }

    private fun executeStructuredCommand(command: String, taskId: Long? = null, onLine: ((String) -> Unit)? = null, timeoutSeconds: Long = 300): LocalScriptResult {
        val logs = JSONArray().put("Android local fallback executing shell command: $command")
        onLine?.invoke("Android local fallback executing shell command: $command")
        if (command.isBlank()) {
            return LocalScriptResult(logs.put("Empty command"), "failed", true, 1)
        }
        val scan = ShellCompatibility.scan(command)
        val shell = if (scan.requiresBash) AndroidLinuxRuntime.GuestShell.BASH else AndroidLinuxRuntime.GuestShell.SH
        if (scan.requiresBash) logs.put("Shell route: /bin/bash (${scan.matchedRules.joinToString()})")
        val rootfsCommand = AndroidLinuxRuntime.shellTextCommand(appContext, appContext.filesDir, command, shell)
            ?: return LocalScriptResult(logs.put("ROOTFS_SHELL_UNAVAILABLE: first-class Linux runtime is required for task commands"), "failed", true, 127)
        return runLocalProcess(rootfsCommand, appContext.filesDir, logs, timeoutSeconds, onLine, taskId)
    }

    private fun executeHookCommand(command: String, taskId: Long, onLine: ((String) -> Unit)? = null): LocalScriptResult {
        val scan = ShellCompatibility.scan(command)
        val shell = if (scan.requiresBash) AndroidLinuxRuntime.GuestShell.BASH else AndroidLinuxRuntime.GuestShell.SH
        val rootfsCommand = AndroidLinuxRuntime.shellTextCommand(appContext, appContext.filesDir, command, shell)
            ?: return LocalScriptResult(JSONArray().put("ROOTFS_SHELL_UNAVAILABLE: task hooks require the Linux runtime"), "failed", true, 127)
        return runLocalProcess(
            rootfsCommand,
            appContext.filesDir,
            JSONArray().put("Android local fallback executing task hook with ${shell.executable}"),
            onLine = onLine,
            taskId = taskId,
        )
    }

    private fun executeScriptFile(file: File, displayPath: String, languageHint: String = "", args: List<String> = emptyList(), timeoutSeconds: Long = 300, extraEnvironment: Map<String, String> = emptyMap(), onLine: ((String) -> Unit)? = null, taskId: Long? = null): LocalScriptResult {
        ensureQingLongShims(file.parentFile ?: scriptsRoot())
        val logs = JSONArray().put("Android local fallback executing script: $displayPath")
        val command = scriptCommand(file, displayPath, languageHint)
            ?: return LocalScriptResult(
                logs.put("Runtime not available for script type: ${file.extension.ifBlank { languageHint.ifBlank { "unknown" } }}. Supported: .sh (shell), .py (python), .js (node)."),
                "failed",
                true,
                127,
            )

        val issued = extraEnvironment["DAIDAI_TOKEN"].isNullOrBlank()
        val token = if (issued) issueScriptAccessToken() else null
        return try {
            runLocalProcess(command + args, file.parentFile ?: scriptsRoot(), logs, timeoutSeconds, onLine, taskId, extraEnvironment + scriptTokenEnv(token)).also { result ->
                recordDetectedDependencies(result.logs)
            }
        } finally {
            if (issued) revokeAccessToken(token, "script.revoke")
        }
    }

    private fun scriptCommand(file: File, displayPath: String, languageHint: String): List<String>? {
        val ext = file.extension.lowercase()
        val nativeDir = appContext.applicationInfo.nativeLibraryDir.orEmpty()
        fun native(name: String): String? = File(nativeDir, name).takeIf { it.isFile && isRuntimeEntryVerified(it) }?.absolutePath
        return when {
            ext in setOf("sh", "bash") || languageHint.equals("shell", ignoreCase = true) || languageHint.equals("bash", ignoreCase = true) -> {
                val scan = ShellCompatibility.scan(runCatching { file.readText(Charsets.UTF_8) }.getOrDefault(""))
                val requiresBash = ext == "bash" || languageHint.equals("bash", true) || scan.requiresBash
                val bashAvailable = AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/bin/bash")
                val shell = if (requiresBash || bashAvailable) AndroidLinuxRuntime.GuestShell.BASH else AndroidLinuxRuntime.GuestShell.SH
                AndroidLinuxRuntime.shellCommand(appContext, file, file.parentFile ?: scriptsRoot(), shell)
            }
            ext == "py" || languageHint.equals("python", ignoreCase = true) -> {
                val guestPythonPath = "/host-files/deps/python/${DependencyStorage.PYTHON_VERSION}/site-packages"
                AndroidLinuxRuntime.guestCommand(appContext, file.parentFile ?: scriptsRoot(), listOf("/usr/bin/env", "PYTHONPATH=$guestPythonPath", "PYTHONUNBUFFERED=1", "/usr/bin/python3", "-u", "/workspace/${file.name}"))
                    ?: run {
                    val sysPy = try {
                        val p = ProcessBuilder("which", "python3").redirectErrorStream(true).start()
                        p.waitFor()
                        if (p.exitValue() == 0) p.inputStream.bufferedReader().readText().trim() else null
                    } catch (_: Exception) { null }
                    if (sysPy != null) listOf(sysPy, file.absolutePath) else null
                }
            }
            ext == "js" || ext == "mjs" || languageHint.equals("javascript", ignoreCase = true) ->
                AndroidLinuxRuntime.guestCommand(appContext, file.parentFile ?: scriptsRoot(), listOf("/usr/bin/env", "NODE_PATH=${AndroidNodeRuntime.guestNodeModulePath()}", "/usr/bin/node", "/workspace/${file.name}"))
            ext == "ts" || languageHint.equals("typescript", ignoreCase = true) -> typeScriptCommand(file)
            ext == "go" || languageHint.equals("go", ignoreCase = true) -> native("libyaegi_exec.so")?.let { listOf(it, file.absolutePath) }
                ?: AndroidLinuxRuntime.guestCommand(appContext, file.parentFile ?: scriptsRoot(), listOf("/usr/bin/go", "run", "/workspace/${file.name}"))
            else -> null
        }
    }

    private fun isRuntimeEntryVerified(file: File): Boolean {
        if (!file.isFile) return false
        val sample = runCatching { file.inputStream().use { it.readBytes().toString(Charsets.ISO_8859_1) } }.getOrDefault("")
        if (sample.contains("RUNTIME_STUB_OK")) return false
        return true
    }

    private fun typeScriptCommand(file: File): List<String>? {
        val working = file.parentFile ?: scriptsRoot()
        val nodePath = "NODE_PATH=${AndroidNodeRuntime.guestNodeModulePath()}"
        val guestFile = "/workspace/${file.name}"
        val tsNodeDir = File(appContext.filesDir, "deps/nodejs/node_modules/ts-node")
        val typescriptDir = File(appContext.filesDir, "deps/nodejs/node_modules/typescript")
        return when {
            tsNodeDir.isDirectory && typescriptDir.isDirectory ->
                AndroidLinuxRuntime.guestCommand(appContext, working, listOf("/usr/bin/env", nodePath, "/usr/bin/node", "--require", "ts-node/register/transpile-only", guestFile))
            AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/ts-node") ->
                AndroidLinuxRuntime.guestCommand(appContext, working, listOf("/usr/bin/env", nodePath, "/usr/bin/ts-node", "--transpile-only", guestFile))
            AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/tsc") -> {
                val escaped = file.name.replace("'", "'\\''")
                AndroidLinuxRuntime.guestCommand(
                    appContext,
                    working,
                    listOf("/bin/sh", "-c", "out=/tmp/daidai-ts-\$\$.js; /usr/bin/tsc --pretty false --module commonjs --target es2019 --esModuleInterop --skipLibCheck --outFile \"\$out\" '/workspace/$escaped' && /usr/bin/node \"\$out\""),
                )
            }
            typescriptDir.isDirectory ->
                AndroidLinuxRuntime.guestCommand(appContext, working, listOf("/usr/bin/env", nodePath, "/usr/bin/node", "-e", typeScriptEvalCode(), guestFile))
            else ->
                AndroidLinuxRuntime.guestCommand(appContext, working, listOf("/usr/bin/node", guestFile))
        }
    }

    private fun typeScriptEvalCode(): String =
        "const fs=require('fs');const vm=require('vm');const ts=require('typescript');" +
            "const file=process.argv[1];const code=fs.readFileSync(file,'utf8');" +
            "const out=ts.transpileModule(code,{compilerOptions:{module:ts.ModuleKind.CommonJS}}).outputText;" +
            "vm.runInThisContext(out,{filename:file});"

    private fun runLocalProcess(command: List<String>, workingDir: File, logs: JSONArray, timeoutSeconds: Long = 300, onLine: ((String) -> Unit)? = null, taskId: Long? = null, extraEnvironment: Map<String, String> = emptyMap(), subscriptionId: Long? = null, dependencyId: Long? = null): LocalScriptResult {
        logs.put("Command: ${command.first().substringAfterLast('/')}")
        var process: Process? = null
        return try {
            process = ProcessBuilder(command)
                .directory(workingDir)
                .redirectErrorStream(true)
                .apply {
                    applyProcessEnvironment(command, environment(), workingDir, extraEnvironment)
                }
                .start()
            val started = process!!
            if (taskId != null && !registerTaskProcess(taskId, started)) {
                return LocalScriptResult(logs.put("Task aborted before process start"), "aborted", true, 130)
            }
            if (subscriptionId != null && !registerSubscriptionProcess(subscriptionId, started)) {
                return LocalScriptResult(logs.put("Subscription pull aborted"), "aborted", true, 130)
            }
            if (dependencyId != null && !registerDependencyProcess(dependencyId, started)) {
                return LocalScriptResult(logs.put("Dependency operation cancelled"), "cancelled", true, 130)
            }
            val output = Collections.synchronizedList(mutableListOf<String>())
            val reader = Thread {
                // 进程被 destroyForcibly / 超时 / 用户停止时会关掉管道，读线程随之抛
                // InterruptedIOException（"read interrupted by close() on another thread"）。
                // 这是收尾阶段的正常现象，必须在这里吞掉——线程里未捕获的异常会直接把
                // `:panel` 进程带崩（真机 logcat 里就是 FATAL EXCEPTION: Thread-15）。
                runCatching {
                    started.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { line -> output += line; onLine?.invoke(line) }
                    }
                }
            }.also { it.start() }
            val finished = started.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                started.destroyForcibly()
                reader.join(1_000)
                output.forEach { logs.put(it) }
                logs.put("Process timed out after $timeoutSeconds seconds")
                LocalScriptResult(logs, "failed", true, 124)
            } else {
                reader.join(1_000)
                output.forEach { logs.put(it) }
                val exit = started.exitValue()
                if (exit == 0) logs.put("Script completed successfully") else logs.put("Script failed with exit code $exit")
                LocalScriptResult(logs, if (exit == 0) "success" else "failed", true, exit)
            }
        } catch (error: Exception) {
            logs.put("Script start failed: ${error.message ?: error.javaClass.simpleName}")
            LocalScriptResult(logs, "failed", true, 127)
        } finally {
            if (taskId != null) taskProcesses.remove(taskId)
            if (subscriptionId != null) {
                process?.let { subscriptionPullProcesses.remove(subscriptionId, it) }
                subscriptionStopRequested.remove(subscriptionId)
            }
            if (dependencyId != null) process?.let { dependencyProcesses.remove(dependencyId, it) }
        }
    }

    private fun registerDependencyProcess(dependencyId: Long, process: Process): Boolean {
        dependencyProcesses[dependencyId] = process
        if (!dependencyCancelRequested.contains(dependencyId)) return true
        terminateTaskProcess(process)
        dependencyProcesses.remove(dependencyId, process)
        return false
    }

    private fun registerSubscriptionProcess(subscriptionId: Long, process: Process): Boolean {
        subscriptionPullProcesses[subscriptionId] = process
        if (!subscriptionStopRequested.contains(subscriptionId)) return true
        terminateTaskProcess(process)
        subscriptionPullProcesses.remove(subscriptionId, process)
        subscriptionStopRequested.remove(subscriptionId)
        return false
    }

    private fun registerTaskProcess(taskId: Long, process: Process): Boolean {
        taskProcesses[taskId] = process
        if (!taskAbortRequested.contains(taskId)) return true
        terminateTaskProcess(process)
        taskProcesses.remove(taskId, process)
        return false
    }

    private fun terminateTaskProcess(process: Process) {
        LocalTaskProcessTerminator.terminate(process)
    }

    private fun runtimeForFile(file: File): String = when (file.extension.lowercase()) {
        "py" -> "python"
        "js", "mjs", "ts" -> "nodejs"
        else -> ""
    }

    private fun runtimeForCommand(command: String): String = when {
        Regex("(^|\\s)(python|python3)(\\s|$)").containsMatchIn(command) -> "python"
        Regex("(^|\\s)(node|nodejs)(\\s|$)").containsMatchIn(command) -> "nodejs"
        else -> ""
    }

    private fun executeWithAutoInstall(
        taskId: Long?,
        runtime: String,
        onLine: ((String) -> Unit)?,
        execute: () -> LocalScriptResult,
    ): LocalScriptResult {
        var result = execute()
        if (!configBool("auto_install_deps", true) || runtime.isBlank()) return result
        val attempted = mutableSetOf<LocalTaskFallbackSemantics.DependencyCandidate>()
        repeat(LocalTaskFallbackSemantics.MAX_DEPENDENCY_INSTALLS) { installCount ->
            if (result.exitCode == 0 || result.status == "aborted") return result
            val output = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
            val candidate = LocalTaskFallbackSemantics.nextDependency(runtime, output, attempted, installCount) ?: return result
            attempted.add(candidate)
            onLine?.invoke("Auto-installing missing dependency: ${candidate.type}/${candidate.name}")
            val install = installDependencyForFallback(candidate.type, candidate.name, onLine, taskId)
            if (install.first != "installed") return result
            onLine?.invoke("Dependency installed; retrying task")
            result = execute()
        }
        return result
    }

    private fun syncInstalledRuntimeDependencies(log: String) {
        queryPipInstalledPackages().forEach { (name, version) ->
            upsertInstalledDependency(name, "python", version, log)
        }
        queryNpmInstalledPackages().forEach { (name, version) ->
            upsertInstalledDependency(name, "nodejs", version, log)
        }
    }

    private fun upsertInstalledDependency(name: String, type: String, version: String = "", log: String) {
        val normalizedName = DependencyStorage.normalizedName(type, name)
        val runtimeVersion = if (type == "python") DependencyStorage.PYTHON_VERSION else ""
        val now = Instant.now().toString()
        val existingId = readableDatabase.query(
            "dependencies",
            arrayOf("id"),
            "name = ? AND type = ? AND python_version = ?",
            arrayOf(normalizedName, type, runtimeVersion),
            null,
            null,
            null,
            "1",
        ).use { cursor -> if (cursor.moveToFirst()) cursor.long("id") else null }
        val values = ContentValues().apply {
            put("name", normalizedName)
            put("type", type)
            put("python_version", runtimeVersion)
            put("version", version)
            put("status", "installed")
            put("log", log)
            put("updated_at", now)
            if (existingId == null) put("created_at", now)
        }
        if (existingId == null) writableDatabase.insertOrThrow("dependencies", null, values)
        else writableDatabase.update("dependencies", values, "id = ?", arrayOf(existingId.toString()))
    }

    private fun prepareScriptDependencies(runId: String, file: File): Boolean {
        val scan = ScriptCompatibility.scan(file)
        if (scan.missingCompanionFiles.isNotEmpty()) {
            scan.missingCompanionFiles.forEach { appendScriptRunLog(runId, "MISSING_COMPANION_FILE: $it (required from ${file.parentFile?.absolutePath})") }
            return false
        }
        val dependencies = (scan.pythonPackages.map { "python" to it } + scan.nodePackages.map { "nodejs" to it })
            .distinct().take(ScriptCompatibility.MAX_AUTO_INSTALLS)
        if (dependencies.isEmpty()) return true
        appendScriptRunLog(runId, "Compatibility scan found ${dependencies.size} allowlisted dependencies; unknown imports are not auto-installed")
        for ((type, name) in dependencies) {
            appendScriptRunLog(runId, "Dependency install started: $type/$name")
            val result = installDependencyForFallback(
                type,
                name,
                onLine = { line -> appendScriptRunLog(runId, line) },
            )
            if (result.second.isNotBlank()) appendScriptRunLog(runId, "Dependency install result: ${result.first}\n${result.second.take(1000)}")
            if (result.first != "installed") {
                appendScriptRunLog(runId, "Dependency install failed: $type/$name (${result.first})")
                return false
            }
            val version = if (type == "python") queryPipInstalledPackages()[DependencyStorage.normalizedName(type, name)].orEmpty()
                else queryNpmInstalledPackages()[DependencyStorage.normalizedName(type, name)].orEmpty()
            upsertInstalledDependency(name, type, version, "Auto-installed while running script")
        }
        return true
    }

    private fun copyManagedHelper(assetName: String, target: File) {
        val content = appContext.assets.open("helpers/$assetName").bufferedReader().use { it.readText() }
        val current = target.takeIf(File::isFile)?.readText()
        // 这些 helper 由 App 管理，内容随 App 升级；旧副本（含无标记的历史版本）需被覆盖。
        if (current != content) {
            target.parentFile?.mkdirs()
            target.writeText(content)
        }
    }

    private fun ensureNodeNotifyPackage(root: File) {
        val target = File(root, "node_modules/notify")
        listOf("package.json", "index.cjs", "index.mjs").forEach { name ->
            val content = appContext.assets.open("helpers/notify-package/$name").bufferedReader().use { it.readText() }
            val file = File(target, name)
            val current = file.takeIf(File::isFile)?.readText()
            // notify helper 包由 App 管理，内容随 App 升级；旧副本需被覆盖。
            if (current != content) {
                file.parentFile?.mkdirs()
                file.writeText(content)
            }
        }
    }

    private fun ensureQingLongShims(workingDir: File) {
        workingDir.mkdirs()
        val scripts = scriptsRoot()
        copyManagedHelper("notify.py", File(scripts, "notify.py"))
        copyManagedHelper("sendNotify.js", File(scripts, "sendNotify.js"))
        ensureNodeNotifyPackage(scripts)
        if (workingDir.canonicalFile != scripts.canonicalFile) {
            copyManagedHelper("notify.py", File(workingDir, "notify.py"))
            copyManagedHelper("sendNotify.js", File(workingDir, "sendNotify.js"))
        }
        val common = File(workingDir, "common.js")
        if (!common.exists()) common.writeText(
            "'use strict';\nmodule.exports = { sleep: ms => new Promise(resolve => setTimeout(resolve, Number(ms) || 0)) };\n"
        )
    }

    private fun runtimeEnvironment(workingDir: File = scriptsRoot()): MutableMap<String, String> {
        val env = AndroidLinuxRuntime.baseEnvironment(appContext, workingDir).apply {
            putAll(
                mapOf(
                    "DAIDAI_ANDROID_LOCAL" to "1",
                    "DAIDAI_SCRIPTS_DIR" to scriptsRoot().absolutePath,
                    "DAIDAI_NOTIFY_PY" to File(scriptsRoot(), "notify.py").absolutePath,
                    "DAIDAI_SEND_NOTIFY_JS" to File(scriptsRoot(), "sendNotify.js").absolutePath,
                    "DAIDAI_NOTIFY_URL" to "${endpointProvider().trimEnd('/')}/api/v1/notifications/send",
                    "DAIDAI_NOTIFY_ORIGIN" to endpointProvider().trimEnd('/'),
                    "DAIDAI_NOTIFY_TOKEN" to localTokenProvider(),
                    "DAIDAI_NOTIFY_LOCAL_TOKEN" to localTokenProvider(),
                    "DAIDAI_NOTIFY_TIMEOUT" to "15000",
                    "DAIDAI_API_BASE" to "${endpointProvider().trimEnd('/')}/api/v1",
                    "DAIDAI_TOKEN" to localTokenProvider(),
                    "QL_DIR" to scriptsRoot().absolutePath,
                    "QL_DATA_DIR" to appContext.filesDir.absolutePath,
                    "QL_SCRIPT_DIR" to workingDir.absolutePath,
                    "DAIDAI_TEST_AUTO_INSTALL" to if (configBool("auto_install_deps", true)) "1" else "0",
                    "PYTHONPATH" to listOf(
                        scriptsRoot().absolutePath,
                        DependencyStorage.pythonSitePackages(appContext.filesDir).absolutePath,
                    ).joinToString(File.pathSeparator),
                    "PIP_TARGET" to DependencyStorage.pythonSitePackages(appContext.filesDir).absolutePath,
                    "NODE_PATH" to listOf(
                        scriptsRoot().absolutePath,
                        AndroidNodeRuntime.bundledModulesDir(appContext).absolutePath,
                        File(appContext.filesDir, "deps/nodejs/node_modules").absolutePath,
                    ).filter(String::isNotBlank).joinToString(File.pathSeparator),
                    "NODE_OPTIONS" to "--require=${File(scriptsRoot(), "sendNotify.js").absolutePath}",
                    "NPM_CONFIG_IGNORE_SCRIPTS" to "true",
                    "NPM_CONFIG_CACHE" to DependencyStorage.npmCache(appContext.filesDir).absolutePath,
                )
            )
        }
        val grouped = linkedMapOf<String, MutableList<String>>()
        readableDatabase.query(
            "envs",
            arrayOf("name", "value"),
            "enabled = 1",
            null,
            null,
            null,
            "id ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.string("name").trim()
                if (name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) && name !in reservedRuntimeEnvironmentNames) {
                    grouped.getOrPut(name) { mutableListOf() } += cursor.string("value")
                }
            }
        }
        grouped.forEach { (name, values) -> env[name] = LocalTaskFallbackSemantics.joinEnvironmentValues(values) }
        return env
    }

    private fun applyProcessEnvironment(
        command: List<String>,
        target: MutableMap<String, String>,
        workingDir: File,
        extraEnvironment: Map<String, String> = emptyMap(),
    ) {
        LocalTaskFallbackSemantics.applyRuntimeEnvironment(target, runtimeEnvironment(workingDir))
        target.putAll(extraEnvironment)
        AndroidLinuxRuntime.applyGuestEnvironment(command, target)
        if (command.firstOrNull()?.substringAfterLast('/') != "libdaidai_proot.so") return
        target.remove("PYTHONHOME")
        target["HOME"] = "/root"
        target["PWD"] = "/workspace"
        target["TMPDIR"] = "/tmp"
        target["PYTHONPATH"] = "/host-files/deps/python/${DependencyStorage.PYTHON_VERSION}/site-packages:/workspace"
        target["PYTHONUNBUFFERED"] = "1"
        target["NODE_PATH"] = AndroidNodeRuntime.guestNodeModulePath(includeWorkspace = true)
        target.remove("NODE_OPTIONS")
        AndroidLinuxRuntime.nodeRuntimeOptions(AndroidLinuxRuntime.currentAbi())?.let { target["NODE_OPTIONS"] = it }
        target["QL_DIR"] = "/host-files"
        target["QL_DATA_DIR"] = "/host-files"
        target["QL_SCRIPT_DIR"] = "/workspace"
    }

    private fun terminalEnvironment(): MutableMap<String, String> = AndroidLinuxRuntime.baseEnvironment(appContext, appContext.filesDir).apply {
        put("HOME", "/root")
        put("PWD", "/host-files")
        put("TMPDIR", "/tmp")
        put("TERM", "xterm-256color")
        put("PATH", AndroidLinuxRuntime.GUEST_PATH)
        remove("PYTHONHOME")
        remove("PYTHONPATH")
        remove("NODE_OPTIONS")
        AndroidLinuxRuntime.nodeRuntimeOptions(AndroidLinuxRuntime.currentAbi())?.let { put("NODE_OPTIONS", it) }
    }

    private val reservedRuntimeEnvironmentNames = setOf(
        "DAIDAI_ANDROID_LOCAL",
        "DAIDAI_SCRIPTS_DIR",
        "DAIDAI_NOTIFY_PY",
        "DAIDAI_SEND_NOTIFY_JS",
        "DAIDAI_NOTIFY_URL",
        "DAIDAI_NOTIFY_ORIGIN",
        "DAIDAI_NOTIFY_TOKEN",
        "DAIDAI_NOTIFY_LOCAL_TOKEN",
        "DAIDAI_NOTIFY_TIMEOUT",
        "DAIDAI_API_BASE",
        "DAIDAI_TOKEN",
        "QL_DIR",
        "QL_DATA_DIR",
        "QL_SCRIPT_DIR",
        "PYTHONHOME",
        "PYTHONPATH",
        "PIP_TARGET",
        "NODE_PATH",
        "NODE_OPTIONS",
        "NPM_CONFIG_GLOBALCONFIG",
        "NPM_CONFIG_IGNORE_SCRIPTS",
        "NPM_CONFIG_CACHE",
        "PATH",
        "LD_LIBRARY_PATH",
        "LD_PRELOAD",
        "PROOT_LOADER",
        "PROOT_TMP_DIR",
        "PROOT_VERBOSE",
    )

    private fun recordDetectedDependencies(logs: JSONArray) {
        val missingPython = Regex("ModuleNotFoundError: No module named ['\"]([^'\"]+)['\"]")
        for (index in 0 until logs.length()) {
            val match = missingPython.find(logs.optString(index)) ?: continue
            recordDependency(match.groupValues[1], "python", "missing", "Detected missing Python module during script execution")
        }
    }

    private fun recordDependency(name: String, type: String, status: String, log: String) {
        val now = Instant.now().toString()
        val values = ContentValues().apply {
            put("name", name)
            put("type", type)
            put("status", status)
            put("log", log)
            put("created_at", now)
            put("updated_at", now)
        }
        writableDatabase.insert("dependencies", null, values)
    }

    private fun scriptRunLogs(runId: String, session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        return readableDatabase.query(
            "script_runs",
            arrayOf("status", "logs_json", "done", "exit_code"),
            "id = ?",
            arrayOf(runId),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use error(NanoHTTPD.Response.Status.NOT_FOUND, "运行记录不存在")
            val persisted = JSONArray(cursor.string("logs_json"))
            val logLines = scriptRunLogsMemory[runId]?.let { memory -> synchronized(memory) { memory.toList() } }
                ?: (0 until persisted.length()).map { persisted.optString(it) }
            val requestedCursor = requestLogCursor(session).coerceAtMost(logLines.size.toLong()).toInt()
            val incrementalLines = logLines.drop(requestedCursor)
            val status = cursor.string("status")
            val failed = status == "failed" || status == "stopped" ||
                (!cursor.isNull(cursor.getColumnIndexOrThrow("exit_code")) && cursor.int("exit_code") != 0)
            val payload = JSONObject()
                .put("logs", JSONArray(incrementalLines))
                .put("content", incrementalLines.joinToString("\n"))
                .put("log_count", logLines.size)
                .put("cursor", logLines.size)
                .put("done", cursor.int("done") == 1)
                .put("status", status)
            ScriptRunLogPresentation.errorSummary(logLines, failed)?.let { payload.put("error", it) }
            if (!cursor.isNull(cursor.getColumnIndexOrThrow("exit_code"))) {
                payload.put("exit_code", cursor.int("exit_code"))
            }
            ok(JSONObject().put("data", payload))
        }
    }

    private fun stopScriptRun(runId: String): NanoHTTPD.Response {
        val currentStatus = scriptRunStatus(runId) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "运行记录不存在")
        if (currentStatus != "running") return ok(JSONObject().put("message", "运行已结束"))
        val process = scriptProcesses[runId]
        process?.destroy()
        if (process != null && !process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
        appendScriptRunLog(runId, "Android local fallback script run stopped")
        finishScriptRun(runId, "stopped", 130)
        return ok(JSONObject().put("message", "已停止"))
    }

    private fun clearScriptRun(runId: String): NanoHTTPD.Response {
        val status = scriptRunStatus(runId) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "运行记录不存在")
        if (status == "running") return error(NanoHTTPD.Response.Status.CONFLICT, "运行中的记录不能清除")
        writableDatabase.delete("script_runs", "id = ?", arrayOf(runId)); scriptRunLogsMemory.remove(runId)
        scriptRunLogCharacters.remove(runId); scriptRunPendingPersistence.remove(runId); scriptRunLocks.remove(runId)
        return ok(JSONObject().put("message", "已清除"))
    }

    private fun createRunningScriptRun(runId: String) {
        val now = Instant.now().toString()
        scriptRunLogsMemory[runId] = Collections.synchronizedList(mutableListOf())
        scriptRunLogCharacters[runId] = 0
        scriptRunPendingPersistence[runId] = 0
        writableDatabase.insertOrThrow("script_runs", null, ContentValues().apply {
            put("id", runId); put("status", "running"); put("logs_json", "[]"); put("done", 0)
            putNull("exit_code"); put("created_at", now); put("updated_at", now)
        })
    }

    private fun scriptRunStatus(runId: String): String? = readableDatabase.query(
        "script_runs", arrayOf("status"), "id = ?", arrayOf(runId), null, null, null
    ).use { if (it.moveToFirst()) it.string("status") else null }

    private fun appendScriptRunLog(runId: String, rawLine: String) {
        synchronized(scriptRunLocks.computeIfAbsent(runId) { Any() }) {
            val memory = scriptRunLogsMemory.computeIfAbsent(runId) { Collections.synchronizedList(mutableListOf()) }
            val line = rawLine.take(MAX_SCRIPT_LOG_LINE_CHARS)
            memory += line
            var characters = (scriptRunLogCharacters[runId] ?: 0) + line.length
            while (memory.size > MAX_SCRIPT_LOG_LINES || characters > MAX_SCRIPT_LOG_TOTAL_CHARS) {
                characters -= memory.removeAt(0).length
            }
            scriptRunLogCharacters[runId] = characters
            val pending = (scriptRunPendingPersistence[runId] ?: 0) + 1
            scriptRunPendingPersistence[runId] = pending
            if (pending >= LOG_PERSIST_BATCH_SIZE) persistScriptRunLogs(runId, memory)
        }
    }

    private fun persistScriptRunLogs(runId: String, memory: List<String>) {
        val logs = JSONArray(); memory.forEach { logs.put(it) }
        writableDatabase.update("script_runs", ContentValues().apply {
            put("logs_json", logs.toString()); put("updated_at", Instant.now().toString())
        }, "id = ?", arrayOf(runId))
        scriptRunPendingPersistence[runId] = 0
    }

    private fun finishScriptRun(runId: String, status: String, exitCode: Int) {
        synchronized(scriptRunLocks.computeIfAbsent(runId) { Any() }) {
            scriptRunLogsMemory[runId]?.let { persistScriptRunLogs(runId, it) }
            writableDatabase.update("script_runs", ContentValues().apply {
                put("status", status); put("done", 1); put("exit_code", exitCode); put("updated_at", Instant.now().toString())
            }, "id = ?", arrayOf(runId))
        }
    }

    private fun saveScriptRun(runId: String, status: String, logs: JSONArray, done: Boolean, exitCode: Int?) {
        val now = Instant.now().toString()
        val bounded = JSONArray()
        val first = (logs.length() - MAX_SCRIPT_LOG_LINES).coerceAtLeast(0)
        for (i in first until logs.length()) bounded.put(logs.optString(i).take(MAX_SCRIPT_LOG_LINE_CHARS))
        val values = ContentValues().apply {
            put("id", runId); put("status", status); put("logs_json", bounded.toString()); put("done", if (done) 1 else 0)
            if (exitCode == null) putNull("exit_code") else put("exit_code", exitCode)
            put("created_at", now); put("updated_at", now)
        }
        writableDatabase.insertWithOnConflict("script_runs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun recordScriptVersion(path: String, content: String, message: String): Int {
        val normalized = cleanScriptPath(path)
        val version = readableDatabase.rawQuery(
            "SELECT COALESCE(MAX(version), 0) + 1 FROM script_versions WHERE script_path = ?",
            arrayOf(normalized)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 1 }
        val values = ContentValues().apply {
            put("script_path", normalized)
            put("content", content)
            put("version", version)
            put("message", message.ifBlank { "V$version 更新" })
            put("created_at", Instant.now().toString())
        }
        writableDatabase.insertOrThrow("script_versions", null, values)
        return version
    }

    private fun listScriptVersions(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val path = cleanScriptPath(session.parms["path"].orEmpty())
        val rows = JSONArray()
        readableDatabase.query(
            "script_versions",
            arrayOf("id", "script_path", "content", "version", "message", "created_at"),
            "script_path = ?",
            arrayOf(path),
            null,
            null,
            "version DESC",
            "50"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows.put(
                    JSONObject()
                        .put("id", cursor.long("id"))
                        .put("script_path", cursor.string("script_path"))
                        .put("version", cursor.int("version"))
                        .put("message", cursor.string("message"))
                        .put("content_length", cursor.string("content").length)
                        .put("created_at", cursor.string("created_at"))
                )
            }
        }
        return ok(JSONObject().put("data", rows))
    }

    private fun clearScriptVersions(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val path = cleanScriptPath(session.parms["path"].orEmpty())
        val deleted = writableDatabase.delete("script_versions", "script_path = ?", arrayOf(path))
        return ok(JSONObject().put("message", "版本历史已清空").put("cleared_count", deleted))
    }

    private fun getScriptVersion(id: Long?): NanoHTTPD.Response {
        if (id == null) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "版本 ID 无效")
        return readableDatabase.query(
            "script_versions",
            arrayOf("id", "script_path", "content", "version", "message", "created_at"),
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use error(NanoHTTPD.Response.Status.NOT_FOUND, "版本不存在")
            ok(
                JSONObject().put(
                    "data",
                    JSONObject()
                        .put("id", cursor.long("id"))
                        .put("script_path", cursor.string("script_path"))
                        .put("content", cursor.string("content"))
                        .put("version", cursor.int("version"))
                        .put("message", cursor.string("message"))
                        .put("content_length", cursor.string("content").length)
                        .put("created_at", cursor.string("created_at"))
                )
            )
        }
    }

    private fun rollbackScriptVersion(id: Long?): NanoHTTPD.Response {
        if (id == null) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "版本 ID 无效")
        return readableDatabase.query(
            "script_versions",
            arrayOf("script_path", "content", "version"),
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use error(NanoHTTPD.Response.Status.NOT_FOUND, "版本不存在")
            val path = cursor.string("script_path")
            val content = cursor.string("content")
            val file = scriptFile(path)
            file.parentFile?.mkdirs()
            file.writeText(content)
            val version = recordScriptVersion(path, content, "回滚到 v${cursor.int("version")}")
            ok(JSONObject().put("message", "回滚成功").put("version", version))
        }
    }

    private fun scriptFile(path: String): File {
        val clean = cleanScriptPath(path)
        val root = scriptsRoot().canonicalFile
        return File(root, clean.replace('/', File.separatorChar)).canonicalFile.also {
            require(it.toPath().startsWith(root.toPath())) { "脚本路径越界" }
        }
    }

    private fun cleanScriptPath(path: String, allowRootAlias: Boolean = false): String =
        normalizeScriptPath(path, allowRootAlias)

    private fun firstPresent(vararg values: String?): String? = values
        .map { it?.trim().orEmpty() }
        .firstOrNull { it.isNotEmpty() }

    private fun decodeBase64Utf8(value: String?): String? = runCatching {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return@runCatching null
        String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
    }.getOrNull()

    private fun scriptFileJson(path: String, file: File): JSONObject = JSONObject()
        .put("path", path)
        .put("name", file.name)
        .put("type", "file")
        .put("size", file.length())
        .put("created_at", Instant.ofEpochMilli(file.lastModified()).toString())
        .put("updated_at", Instant.ofEpochMilli(file.lastModified()).toString())

    private fun createTask(json: JSONObject): NanoHTTPD.Response {
        if (json.optString("command").isBlank()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "任务命令不能为空")
        val channelId = taskNotificationChannelId(json)
            ?: if (json.has("notification_channel_id") && !json.isNull("notification_channel_id") && json.optLong("notification_channel_id") > 0) {
                return error(NanoHTTPD.Response.Status.BAD_REQUEST, "通知渠道不存在")
            } else null
        val now = Instant.now().toString()
        val values = ContentValues().apply {
            put("name", json.optString("name", "未命名任务"))
            put("command", json.optString("command"))
            put("cron_expression", taskCronExpression(json))
            put("task_type", json.optString("task_type", "manual"))
            put("python_version", json.optString("python_version"))
            put("task_before", json.optString("task_before"))
            put("task_after", json.optString("task_after"))
            put("timeout", json.optInt("timeout", 0).coerceIn(0, 604800))
            put("max_retries", json.optInt("max_retries", 0).coerceIn(0, 20))
            put("retry_interval", json.optInt("retry_interval", 60).coerceIn(0, 86400))
            if (json.has("depends_on") && !json.isNull("depends_on")) put("depends_on", json.optLong("depends_on"))
            put("stop_schedule", json.optString("stop_schedule"))
            put("notify_on_failure", if (json.optBoolean("notify_on_failure")) 1 else 0)
            put("notify_on_success", if (json.optBoolean("notify_on_success")) 1 else 0)
            put("notify_on_abort", if (json.optBoolean("notify_on_abort")) 1 else 0)
            channelId?.let { put("notification_channel_id", it) }
            // 运行中状态是瞬时进程状态，导入时归一化为启用，避免恢复出虚假 running
            val importedStatus = json.optDouble("status", 1.0)
            put("status", if (importedStatus == 2.0) 1.0 else importedStatus)
            put("labels", json.optJSONArray("labels")?.toString() ?: "[]")
            put("success_exit_codes", taskSuccessExitCodesValue(json))
            put("allow_multiple_instances", if (json.optBoolean("allow_multiple_instances")) 1 else 0)
            if (json.has("sort_order")) put("sort_order", json.optInt("sort_order"))
            if (json.has("random_delay_seconds") && !json.isNull("random_delay_seconds")) put("random_delay_seconds", json.optInt("random_delay_seconds").coerceAtLeast(0))
            put("created_at", now)
            put("updated_at", now)
        }
        val id = writableDatabase.insertOrThrow("tasks", null, values)
        return created(JSONObject().put("data", taskDetailData(id) ?: JSONObject()))
    }

    private fun taskDetail(id: Long): NanoHTTPD.Response {
        val data = taskDetailData(id) ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "task not found")
        return ok(JSONObject().put("data", data))
    }

    private fun taskDetailData(id: Long): JSONObject? {
        return readableDatabase.query("tasks", null, "id = ?", arrayOf(id.toString()), null, null, null).use { cursor ->
            if (cursor.moveToFirst()) taskJson(cursor) else null
        }
    }

    private fun updateTask(id: Long, json: JSONObject): NanoHTTPD.Response {
        val channelId = taskNotificationChannelId(json)
        if (json.has("notification_channel_id") && !json.isNull("notification_channel_id") && json.optLong("notification_channel_id") > 0 && channelId == null) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "通知渠道不存在")
        }
        val values = ContentValues().apply {
            listOf("name", "command", "cron_expression", "task_type", "python_version", "task_before", "task_after", "stop_schedule").forEach { key ->
                if (json.has(key)) put(key, json.optString(key))
            }
            if (json.has("cron_expressions")) put("cron_expression", taskCronExpression(json))
            listOf("notify_on_failure", "notify_on_success", "notify_on_abort").forEach { key ->
                if (json.has(key)) put(key, if (json.optBoolean(key)) 1 else 0)
            }
            if (json.has("notification_channel_id")) {
                if (json.isNull("notification_channel_id")) putNull("notification_channel_id")
                else if (channelId == null) putNull("notification_channel_id") else put("notification_channel_id", channelId)
            }
            if (json.has("status")) put("status", json.optDouble("status"))
            listOf("timeout", "max_retries", "retry_interval", "sort_order").forEach { key -> if (json.has(key)) put(key, json.optInt(key)) }
            if (json.has("allow_multiple_instances")) put("allow_multiple_instances", if (json.optBoolean("allow_multiple_instances")) 1 else 0)
            if (json.has("random_delay_seconds")) {
                if (json.isNull("random_delay_seconds")) putNull("random_delay_seconds")
                else put("random_delay_seconds", json.optInt("random_delay_seconds").coerceAtLeast(0))
            }
            if (json.has("success_exit_codes")) put("success_exit_codes", taskSuccessExitCodesValue(json))
            if (json.has("depends_on")) { if (json.isNull("depends_on")) putNull("depends_on") else put("depends_on", json.optLong("depends_on")) }
            if (json.has("labels")) put("labels", json.optJSONArray("labels")?.toString() ?: "[]")
            put("updated_at", Instant.now().toString())
        }
        if (writableDatabase.update("tasks", values, "id = ?", arrayOf(id.toString())) != 1) {
            return error(NanoHTTPD.Response.Status.NOT_FOUND, "任务不存在")
        }
        return taskDetail(id)
    }

    private fun taskNotificationChannelId(json: JSONObject): Long? {
        if (!json.has("notification_channel_id") || json.isNull("notification_channel_id")) return null
        val id = json.optLong("notification_channel_id")
        if (id <= 0) return null
        return readableDatabase.query("notification_channels", arrayOf("id"), "id=?", arrayOf(id.toString()), null, null, null)
            .use { if (it.moveToFirst()) id else null }
    }

    private fun updateTaskStatus(id: Long, action: String): NanoHTTPD.Response {
        if (action == "pin" || action == "unpin") {
            if (writableDatabase.update("tasks", ContentValues().apply { put("pinned", if (action == "pin") 1 else 0); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(id.toString())) != 1) {
                return error(NanoHTTPD.Response.Status.NOT_FOUND, "任务不存在")
            }
            return ok(JSONObject().put("data", JSONObject().put("id", id).put("pinned", action == "pin").put("is_pinned", action == "pin")))
        }
        if (action == "stop") {
            val lock = taskRunLocks.computeIfAbsent(id) { Any() }
            synchronized(lock) {
                if (!runningTaskIds.contains(id) || taskFinalizedIds.contains(id)) {
                    return ok(JSONObject().put("data", JSONObject().put("id", id).put("run_status", "finished")))
                }
                taskAbortRequested.add(id)
                taskRetrySignals[id]?.countDown()
                taskProcesses[id]?.let(::terminateTaskProcess)
                settleInterruptedTask(id)
            }
            return ok(JSONObject().put("data", JSONObject().put("id", id).put("run_status", "aborting")))
        }
        val status = when (action) {
            "disable" -> 0.0
            "run" -> 2.0
            else -> 1.0
        }
        val values = ContentValues().apply {
            put("status", status)
            put("updated_at", Instant.now().toString())
        }
        if (action == "run") {
            val operationId = newOperationId("task", id)
            insertOperation(operationId, "task")
            taskRunOperationIds[id] = operationId
            when (enqueueTask(id)) {
                EnqueueTaskResult.ALREADY_RUNNING -> {
                    taskRunOperationIds.remove(id)
                    finishOperation(operationId, "failed", 1, "ALREADY_RUNNING")
                    return error(NanoHTTPD.Response.Status.CONFLICT, "任务正在运行")
                }
                EnqueueTaskResult.QUEUE_FULL -> {
                    taskRunOperationIds.remove(id)
                    finishOperation(operationId, "failed", 1, "QUEUE_FULL")
                    return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "任务执行队列已满，请稍后重试")
                }
                EnqueueTaskResult.MAINTENANCE -> {
                    taskRunOperationIds.remove(id)
                    finishOperation(operationId, "failed", 1, "MAINTENANCE")
                    return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "维护期间暂停提交任务")
                }
                EnqueueTaskResult.NOT_FOUND -> {
                    taskRunOperationIds.remove(id)
                    finishOperation(operationId, "failed", 1, "NOT_FOUND")
                    return error(NanoHTTPD.Response.Status.NOT_FOUND, "任务不存在")
                }
                EnqueueTaskResult.ACCEPTED -> Unit
            }
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                "application/json; charset=utf-8",
                JSONObject()
                    .put("operation_id", operationId)
                    .put("message", "任务已开始")
                    .put("data", JSONObject().put("id", id).put("status", 2.0).put("run_status", "running"))
                    .toString(),
            )
        }
        if (writableDatabase.update("tasks", values, "id = ?", arrayOf(id.toString())) != 1) {
            return error(NanoHTTPD.Response.Status.NOT_FOUND, "任务不存在")
        }
        return ok(JSONObject().put("data", JSONObject().put("id", id).put("status", status)))
    }

    private fun insertTaskLog(taskId: Long, result: LocalScriptResult, startedAt: Instant, endedAt: Instant): Long {
        val content = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
        val statusCode = taskLogStatusCode(result.status)
        val values = ContentValues().apply {
            put("task_id", taskId)
            put("content", content)
            put("logs_json", result.logs.toString())
            put("status", statusCode)
            if (result.exitCode == null) putNull("exit_code") else put("exit_code", result.exitCode)
            put("duration", (endedAt.toEpochMilli() - startedAt.toEpochMilli()) / 1000.0)
            put("started_at", startedAt.toString())
            put("ended_at", endedAt.toString())
            put("created_at", startedAt.toString())
            put("log_cursor", result.logs.length())
        }
        return writableDatabase.insertOrThrow("task_logs_local", null, values)
    }

    private fun createRunningTaskLog(taskId: Long, startedAt: Instant, initialLine: String): Long {
        val values = ContentValues().apply {
            put("task_id", taskId); put("content", initialLine); put("logs_json", JSONArray().put(initialLine).toString())
            put("status", 2); putNull("exit_code"); put("duration", 0.0); put("started_at", startedAt.toString())
            put("ended_at", ""); put("created_at", startedAt.toString()); put("log_cursor", 1)
        }
        return writableDatabase.insertOrThrow("task_logs_local", null, values)
    }

    private fun finishTaskLog(taskId: Long, logId: Long, result: LocalScriptResult, startedAt: Instant, endedAt: Instant) {
        val values = ContentValues().apply {
            put("content", (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) })
            put("logs_json", result.logs.toString()); put("status", taskLogStatusCode(result.status))
            if (result.exitCode == null) putNull("exit_code") else put("exit_code", result.exitCode)
            put("duration", (endedAt.toEpochMilli() - startedAt.toEpochMilli()) / 1000.0)
            put("ended_at", endedAt.toString())
            put("log_cursor", taskRunCursors[taskId] ?: result.logs.length().toLong())
        }
        writableDatabase.update("task_logs_local", values, "id = ?", arrayOf(logId.toString()))
    }

    internal data class ScheduledTask(val id: Long, val cronExpression: String)
    internal data class ScheduledTaskStop(val id: Long, val stopSchedule: String)
    internal data class ScheduledSubscription(val id: Long, val schedule: String)

    internal fun enabledScheduledSubscriptions(): List<ScheduledSubscription> {
        val items = mutableListOf<ScheduledSubscription>()
        readableDatabase.query("local_subscriptions", arrayOf("id", "schedule"), "enabled=1 AND schedule <> ''", null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) items += ScheduledSubscription(cursor.long("id"), cursor.string("schedule"))
        }
        return items
    }

    internal fun runScheduledSubscriptionPull(id: Long) {
        if (subscriptionPullProcesses.containsKey(id)) {
            recordSubscriptionLog(id, "info", "Skip scheduled pull: already running")
            return
        }
        runCatching { pullSubscription(id) }.onFailure { error ->
            recordSubscriptionLog(id, "error", error.message ?: error.javaClass.simpleName)
        }
    }

    internal fun enabledScheduledTasks(): List<ScheduledTask> {
        val tasks = mutableListOf<ScheduledTask>()
        readableDatabase.query("tasks", arrayOf("id", "cron_expression"), "status > 0 AND task_type='cron' AND cron_expression <> ''", null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) tasks += ScheduledTask(cursor.long("id"), cursor.string("cron_expression"))
        }
        return tasks
    }

    internal fun scheduledTaskStops(): List<ScheduledTaskStop> {
        val tasks = mutableListOf<ScheduledTaskStop>()
        readableDatabase.query("tasks", arrayOf("id", "stop_schedule"), "status > 0 AND stop_schedule <> ''", null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) tasks += ScheduledTaskStop(cursor.long("id"), cursor.string("stop_schedule"))
        }
        return tasks
    }

    internal fun stopScheduledTask(id: Long) {
        if (!runningTaskIds.contains(id)) return
        taskAbortRequested.add(id)
        taskRetrySignals[id]?.countDown()
        taskProcesses[id]?.let(::terminateTaskProcess)
    }

    @Synchronized
    internal fun runScheduledBackupIfDue(now: java.time.ZonedDateTime): Boolean {
        if (!maintenanceGate.tryEnterTask()) return true
        return try {
            runScheduledBackupIfDueInsideGate(now)
        } finally {
            maintenanceGate.leaveTask()
        }
    }

    private fun runScheduledBackupIfDueInsideGate(now: java.time.ZonedDateTime): Boolean {
        if (!configBool("backup_schedule_enabled", false)) return true
        val clock = configValue("backup_schedule_time", "03:00").split(':')
        val hour = clock.getOrNull(0)?.toIntOrNull() ?: return true
        val minute = clock.getOrNull(1)?.toIntOrNull() ?: return true
        if (now.hour != hour || now.minute != minute) return true
        val frequency = configValue("backup_schedule_frequency", "daily")
        val matches = when (frequency) {
            "weekly" -> now.dayOfWeek.value % 7 == configValue("backup_schedule_weekday", "0").toIntOrNull()
            "monthly" -> now.dayOfMonth == configValue("backup_schedule_monthday", "1").toIntOrNull()
            else -> frequency == "daily"
        }
        if (!matches) return true
        val key = "$frequency:${now.toLocalDate()}:$hour:$minute"
        if (key == lastScheduledBackupKey) return true
        return runCatching {
            localBackupService.create(JSONObject().put("password", configValue("backup_schedule_password", "")))
        }.onSuccess {
            lastScheduledBackupKey = key
            appLog("Backup", "Scheduled backup completed: ${it.optString("filename")}")
        }
            .onFailure { appLog("Backup", "Scheduled backup failed: ${it.message ?: it.javaClass.simpleName}") }
            .isSuccess
    }

    internal enum class EnqueueTaskResult { ACCEPTED, ALREADY_RUNNING, QUEUE_FULL, MAINTENANCE, NOT_FOUND }

    internal fun enqueueScheduledTask(id: Long): EnqueueTaskResult = enqueueTask(id)

    internal fun activeTaskIds(): List<Long> = runningTaskIds.toList().sorted()

    private fun enqueueTask(id: Long): EnqueueTaskResult {
        if (!maintenanceGate.tryEnterTask()) return EnqueueTaskResult.MAINTENANCE
        if (!runningTaskIds.add(id)) {
            maintenanceGate.leaveTask()
            return EnqueueTaskResult.ALREADY_RUNNING
        }
        val exists = readableDatabase.query("tasks", arrayOf("id"), "id=?", arrayOf(id.toString()), null, null, null).use(Cursor::moveToFirst)
        if (!exists) {
            runningTaskIds.remove(id)
            maintenanceGate.leaveTask()
            return EnqueueTaskResult.NOT_FOUND
        }
        if (writableDatabase.update("tasks", ContentValues().apply {
                put("status", 2.0)
                put("updated_at", Instant.now().toString())
            }, "id=?", arrayOf(id.toString())) != 1
        ) {
            runningTaskIds.remove(id)
            maintenanceGate.leaveTask()
            return EnqueueTaskResult.NOT_FOUND
        }
        val startedAt = Instant.now()
        try {
            initializeTaskRun(id, startedAt, "任务已入队，正在启动...")
        } catch (error: Throwable) {
            writableDatabase.update("tasks", ContentValues().apply { put("status", 1.0); put("updated_at", Instant.now().toString()) }, "id=?", arrayOf(id.toString()))
            runningTaskIds.remove(id)
            maintenanceGate.leaveTask()
            throw error
        }
        try {
            taskRunExecutor.execute {
                try {
                    executeTaskAndSave(id, alreadyClaimed = true)
                } catch (error: Throwable) {
                    appendTaskRunLog(id, "任务执行异常: ${describeCrash(error)}")
                    finishCrashedTask(id, startedAt)
                    appLog("Task", "Task $id crashed: ${describeCrash(error)}")
                } finally {
                    clearTaskRun(id)
                    maintenanceGate.leaveTask()
                }
            }
        } catch (_: RejectedExecutionException) {
            appendTaskRunLog(id, "任务执行队列已满，请稍后重试")
            finishCrashedTask(id, startedAt)
            clearTaskRun(id)
            maintenanceGate.leaveTask()
            return EnqueueTaskResult.QUEUE_FULL
        }
        return EnqueueTaskResult.ACCEPTED
    }

    private fun initializeTaskRun(id: Long, startedAt: Instant, initialLine: String) {
        taskRunStartedAt[id] = startedAt
        taskRunLocks.computeIfAbsent(id) { Any() }
        taskFinalizedIds.remove(id)
        taskRunLogsMemory[id] = Collections.synchronizedList(mutableListOf(initialLine))
        taskRunLogCharacters[id] = initialLine.length
        taskRunPendingPersistence[id] = 0
        taskRunCursors[id] = 1L
        taskRunLogIds[id] = createRunningTaskLog(id, startedAt, initialLine)
    }

    private fun clearTaskRun(id: Long) {
        runningTaskIds.remove(id); taskProcesses.remove(id); taskAbortRequested.remove(id); taskRetrySignals.remove(id); taskFinalizedIds.remove(id)
        taskRunLogIds.remove(id); taskRunCursors.remove(id); taskRunStartedAt.remove(id); taskRunLogsMemory.remove(id)
        taskRunLogCharacters.remove(id); taskRunPendingPersistence.remove(id)
        taskRunLocks.remove(id)
    }

    private fun finishCrashedTask(id: Long, startedAt: Instant) {
        synchronized(taskRunLocks.computeIfAbsent(id) { Any() }) {
            val lines = taskRunLogsMemory[id]?.let { synchronized(it) { it.toList() } }.orEmpty()
            val aborted = taskAbortRequested.contains(id)
            val result = LocalScriptResult(JSONArray(lines), if (aborted) "aborted" else "failed", true, if (aborted) 130 else 1)
            val endedAt = Instant.now()
            taskRunLogIds[id]?.let { finishTaskLog(id, it, result, startedAt, endedAt) }
            writableDatabase.update("tasks", ContentValues().apply {
                put("status", 1.0); put("last_run_status", result.status); put("last_run_logs", result.logs.toString())
                taskRunLogIds[id]?.let { put("last_log_id", it) }; put("updated_at", endedAt.toString())
            }, "id = ?", arrayOf(id.toString()))
            taskFinalizedIds.add(id)
            finalizeTaskOperation(id, result)
        }
    }

    /**
     * 停止路径拿到停止锁后立即结算库内运行态，不等执行线程自己收尾。
     *
     * 进程可能被强杀、执行线程未必走到 executeTaskAndSave 的 synchronized 收尾块，
     * 库里的 status 会永远挂在 2.0（运行中）。这里在停止锁内立刻写回 status=1.0、
     * last_run_status=aborted，并收口 running 日志；执行线程随后若仍能收尾，
     * 会用相同口径覆盖，不冲突。
     */
    private fun settleInterruptedTask(id: Long) {
        val startedAt = taskRunStartedAt[id] ?: return
        val endedAt = Instant.now()
        val duration = (endedAt.toEpochMilli() - startedAt.toEpochMilli()) / 1000.0
        val lines = taskRunLogsMemory[id]?.let { synchronized(it) { it.toList() } }.orEmpty()
        val result = LocalScriptResult(JSONArray(lines), "aborted", true, 130)
        taskRunLogIds[id]?.let { finishTaskLog(id, it, result, startedAt, endedAt) }
        writableDatabase.update("tasks", ContentValues().apply {
            put("status", 1.0)
            put("last_run_status", "aborted")
            put("last_run_logs", result.logs.toString())
            put("last_running_time", duration)
            taskRunLogIds[id]?.let { put("last_log_id", it) }
            put("updated_at", endedAt.toString())
        }, "id = ?", arrayOf(id.toString()))
        taskFinalizedIds.add(id)
    }

    /**
     * 冷启动结算：进程重启后内存进程表是空的，库里残留的 status=2（运行中）必须按真实进程结算。
     * 有 running 日志的说明确实在跑过，收口为 aborted；没有 running 日志的只复位 status，
     * 不写 last_run_status、不建日志，避免把没运行的任务误标成停止。
     */
    private fun settleInterruptedTasksOnStartup(db: SQLiteDatabase) {
        val runningTaskIds = mutableListOf<Long>()
        db.query("tasks", arrayOf("id"), "status = 2", null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) runningTaskIds += cursor.long("id")
        }
        if (runningTaskIds.isEmpty()) return
        val now = Instant.now()
        runningTaskIds.forEach { id ->
            val hasRunningLog = db.query("task_logs_local", arrayOf("id"), "task_id = ? AND status = 2 AND ended_at = ''", arrayOf(id.toString()), null, null, null).use { cursor -> cursor.moveToFirst() }
            if (hasRunningLog) {
                var startedAt: Instant? = null
                db.query("task_logs_local", arrayOf("started_at"), "task_id = ? AND status = 2 AND ended_at = ''", arrayOf(id.toString()), null, null, null).use { cursor ->
                    if (cursor.moveToFirst()) startedAt = runCatching { Instant.parse(cursor.string("started_at")) }.getOrNull()
                }
                val duration = if (startedAt != null) (now.toEpochMilli() - startedAt.toEpochMilli()) / 1000.0 else 0.0
                db.update("task_logs_local", ContentValues().apply {
                    put("status", 3)
                    put("ended_at", now.toString())
                    put("duration", duration)
                }, "task_id = ? AND status = 2 AND ended_at = ''", arrayOf(id.toString()))
                db.update("tasks", ContentValues().apply {
                    put("status", 1.0)
                    put("last_run_status", "aborted")
                    put("last_running_time", duration)
                    put("updated_at", now.toString())
                }, "id = ?", arrayOf(id.toString()))
            } else {
                db.update("tasks", ContentValues().apply {
                    put("status", 1.0)
                    put("updated_at", now.toString())
                }, "id = ?", arrayOf(id.toString()))
            }
        }
    }

    private fun describeCrash(error: Throwable): String {
        val sb = StringBuilder()
        var e: Throwable? = error
        var depth = 0
        while (e != null && depth < 6 && sb.length < MAX_SCRIPT_LOG_LINE_CHARS - 300) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append("#").append(depth).append(" ").append(e.javaClass.name)
            if (e.message != null) sb.append(": ").append(e.message)
            for (frame in e.stackTrace?.take(6).orEmpty()) {
                if (frame.className.startsWith("java.") || frame.className.startsWith("android.") ||
                    frame.className.startsWith("kotlin.") || frame.className.startsWith("jdk.")
                ) continue
                sb.append('\n').append("  at ").append(frame)
            }
            e = e.cause
            depth++
        }
        return sb.toString().take(MAX_SCRIPT_LOG_LINE_CHARS)
    }

    private fun appendTaskRunLog(id: Long, line: String) {
        val logs = taskRunLogsMemory[id] ?: return
        val snapshot = synchronized(logs) {
            val boundedLine = line.take(MAX_SCRIPT_LOG_LINE_CHARS)
            logs += boundedLine
            var characters = (taskRunLogCharacters[id] ?: 0) + boundedLine.length
            while (logs.size > MAX_SCRIPT_LOG_LINES || characters > MAX_SCRIPT_LOG_TOTAL_CHARS) {
                characters -= logs.removeAt(0).length
            }
            taskRunLogCharacters[id] = characters
            logs.toList()
        }
        val cursor = taskRunCursors.compute(id) { _, current -> (current ?: 0L) + 1L } ?: snapshot.size.toLong()
        val pending = taskRunPendingPersistence.compute(id) { _, value -> (value ?: 0) + 1 } ?: 1
        if (pending >= LOG_PERSIST_BATCH_SIZE) {
            taskRunLogIds[id]?.let { logId -> writableDatabase.update("task_logs_local", ContentValues().apply {
                put("content", snapshot.joinToString("\n")); put("logs_json", JSONArray(snapshot).toString()); put("log_cursor", cursor)
            }, "id = ?", arrayOf(logId.toString())) }
            taskRunPendingPersistence[id] = 0
        }
    }

    /** Unified manual/cron execution path. A task cannot overlap itself. */
    internal fun executeTaskAndSave(id: Long, alreadyClaimed: Boolean = false): Pair<LocalScriptResult, Long>? {
        if (!alreadyClaimed && !runningTaskIds.add(id)) return null
        val ownsLifecycle = !alreadyClaimed
        try {
            val startedAt = taskRunStartedAt[id] ?: Instant.now().also { initializeTaskRun(id, it, "任务已启动") }
            appLog("Task", "Running task $id")
            appendTaskRunLog(id, "任务已启动")
            val executed = runTaskNow(id) { line -> appendTaskRunLog(id, line) }
            val lock = taskRunLocks.computeIfAbsent(id) { Any() }
            val final = synchronized(lock) {
                val aborted = taskAbortRequested.contains(id)
                if (aborted) appendTaskRunLog(id, "任务已中止")
                val lines = taskRunLogsMemory[id]?.let { synchronized(it) { it.toList() } }.orEmpty()
                val result = LocalScriptResult(JSONArray(lines), if (aborted) "aborted" else executed.status, true, if (aborted) 130 else executed.exitCode)
                val endedAt = Instant.now()
                val logId = taskRunLogIds[id]?.also { finishTaskLog(id, it, result, startedAt, endedAt) }
                    ?: insertTaskLog(id, result, startedAt, endedAt)
                writableDatabase.update("tasks", ContentValues().apply {
                    put("status", 1.0); put("last_run_status", result.status); put("last_run_logs", result.logs.toString())
                    put("last_log_id", logId); put("updated_at", endedAt.toString())
                }, "id = ?", arrayOf(id.toString()))
                taskFinalizedIds.add(id)
                result to logId
            }
            val result = final.first
            val logId = final.second
            appLog("Task", "Task $id result: ${result.status} exit=${result.exitCode}")
            dispatchTaskCompletionNotification(id, result)
            finalizeTaskOperation(id, result)
            return result to logId
        } finally {
            if (ownsLifecycle) clearTaskRun(id)
        }
    }

    private fun dispatchTaskCompletionNotification(taskId: Long, result: LocalScriptResult) {
        try {
            val settings = readableDatabase.query(
                "tasks",
                arrayOf("name", "notify_on_failure", "notify_on_success", "notify_on_abort", "notification_channel_id"),
                "id=?",
                arrayOf(taskId.toString()),
                null,
                null,
                null,
            ).use { cursor ->
                if (!cursor.moveToFirst()) return
                val channelIndex = cursor.getColumnIndexOrThrow("notification_channel_id")
                TaskNotificationSettings(
                    name = cursor.string("name"),
                    notifyFailure = cursor.int("notify_on_failure") != 0,
                    notifySuccess = cursor.int("notify_on_success") != 0,
                    notifyAbort = cursor.int("notify_on_abort") != 0,
                    channelId = if (cursor.isNull(channelIndex)) null else cursor.getLong(channelIndex),
                )
            }
            val enabled = LocalTaskFallbackSemantics.shouldNotify(
                result.status,
                settings.notifyFailure,
                settings.notifySuccess,
                settings.notifyAbort,
            )
            if (!enabled) return
            val content = when (result.status) {
                "success" -> "任务执行成功"
                "aborted" -> "任务已终止"
                else -> "任务执行失败（exit=${result.exitCode ?: "unknown"}）"
            }
            val response = sendNotificationByIds(settings.name, content, settings.channelId?.let(::setOf), includeDisabled = false)
            if (response.status.requestStatus >= 400) {
                throw IllegalStateException("通知渠道发送失败（HTTP ${response.status.requestStatus}）")
            }
            appLog("Notification", "Task $taskId notification dispatched: ${result.status}")
        } catch (error: Exception) {
            appLog("Notification", "Task $taskId notification failed: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private data class TaskNotificationSettings(
        val name: String,
        val notifyFailure: Boolean,
        val notifySuccess: Boolean,
        val notifyAbort: Boolean,
        val channelId: Long?,
    )

    private fun runTaskNow(id: Long, onLine: ((String) -> Unit)? = null): LocalScriptResult {
        return readableDatabase.query(
            "tasks",
            arrayOf("command", "name", "task_before", "task_after", "timeout", "max_retries", "retry_interval", "depends_on"),
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) {
                return@use LocalScriptResult(JSONArray().put("Task not found"), "failed", true, 404)
            }
            val command = cursor.string("command").trim()
            val before = cursor.string("task_before").trim()
            val after = cursor.string("task_after").trim()
            val timeout = cursor.int("timeout").takeIf { it > 0 }?.toLong() ?: 300L
            val maxRetries = cursor.int("max_retries").coerceIn(0, 20)
            val retryInterval = cursor.int("retry_interval").coerceIn(0, 86400)
            val dependsIndex = cursor.getColumnIndexOrThrow("depends_on")
            if (!cursor.isNull(dependsIndex)) {
                val dependencyID = cursor.getLong(dependsIndex)
                val dependencySucceeded = readableDatabase.query("tasks", arrayOf("last_run_status"), "id=?", arrayOf(dependencyID.toString()), null, null, null).use { dep -> dep.moveToFirst() && dep.string("last_run_status") == "success" }
                if (!dependencySucceeded) return@use LocalScriptResult(JSONArray().put("依赖任务不存在或上次执行未成功"), "failed", true, 3)
            }
            appLog("Task", "Task $id config loaded, command=${command.take(80)}")
            val logs = JSONArray()
            if (before.isNotEmpty()) {
                val hook = executeHookCommand(before, id) { line -> onLine?.invoke("[before] $line") }
                logs.put("[before] ${if (hook.status == "success") "success" else "failed"}")
                for (i in 0 until hook.logs.length()) logs.put("[before] ${hook.logs.optString(i)}")
            }
            appLog("Task", "Task $id before-hook done, entering runMain")
            fun runMain(): LocalScriptResult {
                return if (taskAbortRequested.contains(id)) {
                LocalScriptResult(JSONArray().put("Task aborted before main command"), "aborted", true, 130)
            } else if (Regex("^task(?:\\s|$)").containsMatchIn(command)) {
                val plan = try {
                    LocalTaskFallbackSemantics.parseTaskCommand(command) { candidate ->
                        runCatching { scriptFile(candidate).isFile }.getOrDefault(false)
                    }
                } catch (error: IllegalArgumentException) {
                    return LocalScriptResult(JSONArray().put(error.message ?: "任务命令无效"), "failed", true, 2)
                }
                val scriptPath = cleanScriptPath(plan.scriptPath)
                val file = scriptFile(scriptPath)
                appLog("Task", "Task $id building task environments")
                val environments = try {
                    LocalTaskFallbackSemantics.taskEnvironments(plan, runtimeEnvironment(file.parentFile ?: scriptsRoot()))
                } catch (error: IllegalArgumentException) {
                    return LocalScriptResult(JSONArray().put(error.message ?: "任务环境无效"), "failed", true, 2)
                }
                var result = LocalScriptResult(JSONArray(), "success", true, 0)
                for (selected in environments) {
                    val prefixedOutput: ((String) -> Unit)? = if (plan.mode == "conc") {
                        { line -> onLine?.invoke("[${plan.envName}#${selected.index}] $line") }
                    } else onLine
                    appLog("Task", "Task $id launching script ${file.name} via proot")
                    result = executeWithAutoInstall(id, runtimeForFile(file), prefixedOutput) {
                        executeScriptFile(file, scriptPath, args = plan.scriptArgs, timeoutSeconds = minOf(plan.timeoutSeconds, timeout), extraEnvironment = selected.values, onLine = prefixedOutput, taskId = id)
                    }
                    if (result.status != "success") break
                }
                result
            } else {
                executeWithAutoInstall(id, runtimeForCommand(command), onLine) { executeStructuredCommand(command, id, onLine, timeout) }
                }
            }
            var main = runMain()
            var retry = 0
            while (main.status == "failed" && retry < maxRetries && !taskAbortRequested.contains(id)) {
                retry++
                logs.put("[第 $retry 次重试，等待 $retryInterval 秒]")
                if (retryInterval > 0) {
                    val signal = CountDownLatch(1)
                    taskRetrySignals[id] = signal
                    try {
                        if (taskAbortRequested.contains(id)) signal.countDown()
                        signal.await(retryInterval.toLong(), TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        taskAbortRequested.add(id)
                    } finally {
                        taskRetrySignals.remove(id, signal)
                    }
                }
                if (!taskAbortRequested.contains(id)) main = runMain()
            }
            for (i in 0 until main.logs.length()) logs.put(main.logs.optString(i))
            // after always runs, including when the main command failed. Its failure is diagnostic only.
            if (after.isNotEmpty() && !taskAbortRequested.contains(id)) {
                val hook = executeHookCommand(after, id) { line -> onLine?.invoke("[after] $line") }
                logs.put("[after] ${if (hook.status == "success") "success" else "failed"}")
                for (i in 0 until hook.logs.length()) logs.put("[after] ${hook.logs.optString(i)}")
            }
            LocalScriptResult(logs, main.status, true, main.exitCode)
        }
    }

    /**
     * 批量设置任务通知开关（`PUT /tasks/batch/notify`，issue #149）。
     *
     * 与 Go 侧 `TaskHandler.BatchSetNotify` 逐条对齐：
     *  - 三个开关用「有没有这个键」区分「没传」与「传了 false」，false 也是一次有效修改；
     *  - `all=true` 时改全部任务，否则必须给 `task_ids`；
     *  - 至少设置一项，否则 400；
     *  - 一个任务都没命中时回 404，不能用 200 表达「全军覆没」。
     */
    private fun batchSetTaskNotify(json: JSONObject): NanoHTTPD.Response {
        val values = ContentValues()
        var switches = 0
        for (key in listOf("notify_on_failure", "notify_on_success", "notify_on_abort")) {
            if (json.has(key) && !json.isNull(key)) {
                values.put(key, if (json.optBoolean(key)) 1 else 0)
                switches++
            }
        }
        if (switches == 0) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请至少设置一项通知开关")
        values.put("updated_at", Instant.now().toString())

        val all = json.optBoolean("all", false)
        val ids = json.optJSONArray("task_ids")
        val affected = if (all) {
            writableDatabase.update("tasks", values, null, null)
        } else {
            if (ids == null || ids.length() == 0) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请先选择任务")
            val placeholders = List(ids.length()) { "?" }.joinToString(",")
            val args = Array(ids.length()) { ids.optLong(it).toString() }
            writableDatabase.update("tasks", values, "id IN ($placeholders)", args)
        }
        if (affected == 0) return error(NanoHTTPD.Response.Status.NOT_FOUND, "没有找到要修改的任务")
        return ok(
            JSONObject()
                .put("message", "已更新 $affected 个任务的通知设置")
                .put("success_count", affected),
        )
    }

    private fun serveTaskBatch(
        session: NanoHTTPD.IHTTPSession,
        action: String?
    ): NanoHTTPD.Response {
        val normalizedPath = session.uri.removePrefix("/api/v1").removePrefix("/api").trimEnd('/')
        // notify 是批量设置三个通知开关（issue #149，契约要求 PUT /tasks/batch/notify），
        // 与 enable/disable/delete/run 走同一组路由但语义不同，单独分派。
        if (action == "notify") {
            if (session.method != NanoHTTPD.Method.PUT) {
                return error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "批量设置通知只接受 PUT")
            }
            return batchSetTaskNotify(body(session))
        }
        if (action !in setOf("enable", "disable", "delete", "run")) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "批量任务操作无效")
        if (!isValidTaskBatchRequest(session.method, normalizedPath, action)) return error(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "批量任务操作方法或路径无效")
        val json = body(session)
        val taskIds = validatedBatchTaskIds(json, if (action == "run") 10 else Int.MAX_VALUE)
            ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "task_ids 必须是非空、无重复的正整数数组${if (action == "run") "，且最多 10 项" else ""}")
        val ids = JSONArray(taskIds)
        if (action == "run") {
            val results = JSONArray()
            taskIds.forEach { taskId ->
                val result = enqueueTask(taskId)
                results.put(JSONObject().put("id", taskId).put("status", when (result) {
                    EnqueueTaskResult.ACCEPTED -> "accepted"
                    EnqueueTaskResult.ALREADY_RUNNING -> "already_running"
                    EnqueueTaskResult.QUEUE_FULL -> "queue_full"
                    EnqueueTaskResult.MAINTENANCE -> "maintenance"
                    EnqueueTaskResult.NOT_FOUND -> "not_found"
                }))
            }
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.ACCEPTED,
                "application/json; charset=utf-8",
                JSONObject().put("message", "批量任务已处理").put("data", JSONObject().put("ids", ids).put("results", results)).toString(),
            )
        }
        val values = ContentValues().apply {
            when (action) {
                "enable" -> put("status", 1.0)
                "disable" -> put("status", 0.0)
                "run" -> put("status", 1.0)
            }
            put("updated_at", Instant.now().toString())
        }
        val db = writableDatabase
        var affected = 0
        db.beginTransaction()
        try {
            for (id in taskIds) {
                if (action == "delete") {
                    db.delete(
                        "task_logs_local",
                        "task_id IN (SELECT id FROM tasks WHERE id = ?)",
                        arrayOf(id.toString()),
                    )
                    if (db.delete("tasks", "id = ?", arrayOf(id.toString())) == 1) {
                        affected++
                    }
                } else {
                    affected += db.update("tasks", values, "id = ?", arrayOf(id.toString()))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ok(batchMutationPayload(taskIds, affected))
    }

    private fun latestTaskLogResponse(id: Long): NanoHTTPD.Response {
        val payload = latestTaskLogJson(id)
            ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "该任务还没有日志记录")
        return ok(payload)
    }

    private fun liveTaskLogResponse(id: Long, session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val requestedCursor = requestLogCursor(session)
        if (runningTaskIds.contains(id)) {
            val lines = taskRunLogsMemory[id]?.let { logs ->
                synchronized(logs) { logs.toList() }
            }.orEmpty()
            val startedAt = taskRunStartedAt[id]?.toString() ?: Instant.now().toString()
            val latestCursor = taskRunCursors[id] ?: lines.size.toLong()
            val resumed = LocalTaskFallbackSemantics.linesAfterCursor(lines, requestedCursor, latestCursor)
            val data = JSONObject()
                .put("task_id", id)
                .put("status", 2)
                .put("run_status", "running")
                .put("done", false)
                .put("logs", JSONArray(resumed.map { it.second }))
                .put("content", resumed.joinToString("\n") { it.second })
                .put("cursor", latestCursor)
                .put("log_id", taskRunLogIds[id] ?: JSONObject.NULL)
                .put("started_at", startedAt)
            return ok(JSONObject(data.toString()).put("data", data))
        }
        val payload = latestTaskLogJson(id)
            ?: return ok(JSONObject().put("data", JSONObject()
                .put("task_id", id)
                .put("status", 0.5)
                .put("run_status", "pending")
                .put("done", false)
                .put("logs", JSONArray())
                .put("content", "")
                .put("cursor", requestedCursor)
                .put("log_id", JSONObject.NULL)))
        val data = payload.optJSONObject("data") ?: return ok(payload)
        val lines = data.optJSONArray("logs")?.let { logs -> (0 until logs.length()).map { logs.optString(it) } }.orEmpty()
        val resumed = LocalTaskFallbackSemantics.linesAfterCursor(lines, requestedCursor, data.optLong("cursor", lines.size.toLong()))
        data.put("logs", JSONArray(resumed.map { it.second })).put("content", resumed.joinToString("\n") { it.second })
        payload.put("logs", data.getJSONArray("logs")).put("content", data.getString("content"))
        return ok(payload)
    }

    private fun latestTaskLogJson(taskId: Long): JSONObject? {
        return readableDatabase.rawQuery(
            "SELECT l.*, t.name task_name FROM task_logs_local l LEFT JOIN tasks t ON t.id=l.task_id WHERE l.task_id=? ORDER BY l.id DESC LIMIT 1",
            arrayOf(taskId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            taskLogJson(cursor)
        }
    }

    private fun taskLogByIdJson(logId: Long): JSONObject? {
        return readableDatabase.rawQuery(
            "SELECT l.*, t.name task_name FROM task_logs_local l LEFT JOIN tasks t ON t.id=l.task_id WHERE l.id=?",
            arrayOf(logId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            taskLogJson(cursor)
        }
    }

    private fun taskLogJson(cursor: Cursor): JSONObject {
        val logs = runCatching { JSONArray(cursor.string("logs_json")) }.getOrDefault(JSONArray())
        val payload = JSONObject()
            .put("id", cursor.long("id"))
            .put("task_id", cursor.long("task_id"))
            .put("content", cursor.string("content"))
            .put("logs", logs)
            .put("status", cursor.int("status"))
            .put("run_status", taskLogRunStatus(cursor.int("status")))
            .put("done", taskLogDone(cursor.int("status")))
            .put("exit_code", if (cursor.isNull(cursor.getColumnIndexOrThrow("exit_code"))) JSONObject.NULL else cursor.int("exit_code"))
            .put("duration", cursor.double("duration"))
            .put("started_at", cursor.string("started_at"))
            .put("ended_at", cursor.string("ended_at"))
            .put("created_at", cursor.string("created_at"))
            .put("cursor", cursor.long("log_cursor"))
            .put("log_id", cursor.long("id"))
        val logId = cursor.long("id")
        val taskId = cursor.long("task_id")
        val logFile = LocalLogQueryContract.logFile(
            taskId = taskId,
            logId = logId,
            size = cursor.string("content").toByteArray(Charsets.UTF_8).size.toLong(),
            createdAt = cursor.string("created_at"),
        )
        payload.put("log_path", logFile["path"])
        payload.put("has_raw_log", true)
        cursor.getColumnIndex("task_name").takeIf { it >= 0 }?.let { index ->
            payload.put("task_name", cursor.getString(index) ?: "")
        }
        return JSONObject(payload.toString()).put("data", payload)
    }

    private fun taskLogStream(id: Long, session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val running = runningTaskIds.contains(id)
        val logs = if (running) {
            val lines = taskRunLogsMemory[id]?.let { current ->
                synchronized(current) { current.toList() }
            }.orEmpty()
            JSONArray(lines)
        } else {
            latestTaskLogJson(id)?.optJSONObject("data")?.optJSONArray("logs")
                ?: JSONArray().put("Task log not found")
        }
        val payload = StringBuilder()
        val lines = (0 until logs.length()).map { logs.optString(it) }
        val latestCursor = if (running) taskRunCursors[id] ?: lines.size.toLong()
            else latestTaskLogJson(id)?.optJSONObject("data")?.optLong("cursor", lines.size.toLong()) ?: lines.size.toLong()
        for ((cursor, line) in LocalTaskFallbackSemantics.linesAfterCursor(lines, requestLogCursor(session), latestCursor)) {
            payload.append("id: ").append(cursor).append('\n')
            payload.append("data: ").append(line.replace("\n", "\\n")).append("\n\n")
        }
        payload.append("event: done\n")
        payload.append("data: ").append(if (running) "reconnect" else "finished").append("\n\n")
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "text/event-stream; charset=utf-8",
            payload.toString()
        )
    }

    private fun requestLogCursor(session: NanoHTTPD.IHTTPSession): Long = LocalTaskFallbackSemantics.cursor(
        session.parms["cursor"], session.headers.entries.firstOrNull { it.key.equals("last-event-id", true) }?.value,
    )

    private fun taskStats(id: Long): NanoHTTPD.Response {
        val name = readableDatabase.rawQuery("SELECT name FROM tasks WHERE id=? LIMIT 1", arrayOf(id.toString())).use {
            if (!it.moveToFirst()) null else it.string("name")
        } ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "任务不存在")
        var total = 0
        var success = 0
        var failed = 0
        var aborted = 0
        var durationSum = 0.0
        var durationMax = 0.0
        var durationMin = -1.0
        readableDatabase.rawQuery(
            "SELECT status, duration FROM task_logs_local WHERE task_id=?",
            arrayOf(id.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                total += 1
                when (cursor.getInt(0)) {
                    0 -> success += 1
                    1 -> failed += 1
                    3 -> aborted += 1
                }
                val duration = cursor.getDouble(1)
                durationSum += duration
                if (duration > durationMax) durationMax = duration
                if (durationMin < 0 || duration < durationMin) durationMin = duration
            }
        }
        val finished = success + failed
        val rate = if (finished == 0) 0.0 else success.toDouble() * 100.0 / finished.toDouble()
        val avg = if (total == 0) 0.0 else durationSum / total.toDouble()
        val min = if (durationMin < 0) 0.0 else durationMin
        val stats = JSONObject()
            .put("total_runs", total)
            .put("success_runs", success)
            .put("failed_runs", failed)
            .put("aborted_runs", aborted)
            .put("success_rate", rate)
            .put("avg_duration", avg)
            .put("max_duration", durationMax)
            .put("min_duration", min)
        val recent = queryRows(
            "SELECT * FROM task_logs_local WHERE task_id=? ORDER BY started_at DESC, id DESC LIMIT 10",
            arrayOf(id.toString()),
        ) { taskLogJson(it) }
        return ok(
            JSONObject().put(
                "data",
                JSONObject()
                    .put("task_id", id)
                    .put("task_name", name)
                    .put("total_runs", total)
                    .put("success_runs", success)
                    .put("failed_runs", failed)
                    .put("aborted_runs", aborted)
                    .put("success_rate", rate)
                    .put("stats", stats)
                    .put("recent_logs", recent),
            ),
        )
    }

    private fun cronTemplates(): NanoHTTPD.Response {
        val templates = listOf(
            Triple("每分钟", "0 * * * * *", "高频") to "每分钟执行一次",
            Triple("每5分钟", "0 */5 * * * *", "高频") to "每5分钟执行一次",
            Triple("每10分钟", "0 */10 * * * *", "高频") to "每10分钟执行一次",
            Triple("每15分钟", "0 */15 * * * *", "高频") to "每15分钟执行一次",
            Triple("每30分钟", "0 */30 * * * *", "常用") to "每30分钟执行一次",
            Triple("每小时", "0 0 * * * *", "常用") to "每小时整点执行",
            Triple("每2小时", "0 0 */2 * * *", "常用") to "每2小时执行一次",
            Triple("每6小时", "0 0 */6 * * *", "常用") to "每6小时执行一次",
            Triple("每天0点", "0 0 0 * * *", "每天") to "每天凌晨0点执行",
            Triple("每天6点", "0 0 6 * * *", "每天") to "每天早上6点执行",
            Triple("每天9点", "0 0 9 * * *", "每天") to "每天上午9点执行",
            Triple("每天12点", "0 0 12 * * *", "每天") to "每天中午12点执行",
            Triple("每天18点", "0 0 18 * * *", "每天") to "每天下午6点执行",
            Triple("工作日9点", "0 0 9 * * 1-5", "工作日") to "工作日上午9点执行",
            Triple("工作日18点", "0 0 18 * * 1-5", "工作日") to "工作日下午6点执行",
            Triple("周末10点", "0 0 10 * * 0,6", "周末") to "周末上午10点执行",
            Triple("每周一0点", "0 0 0 * * 1", "每周") to "每周一凌晨0点执行",
            Triple("每月1日0点", "0 0 0 1 * *", "每月") to "每月1日凌晨0点执行",
            Triple("每月15日0点", "0 0 0 15 * *", "每月") to "每月15日凌晨0点执行",
            Triple("每10秒", "*/10 * * * * *", "秒级") to "每10秒执行一次",
            Triple("每30秒", "*/30 * * * * *", "秒级") to "每30秒执行一次",
        )
        val data = JSONArray()
        templates.forEach { (meta, description) ->
            data.put(
                JSONObject()
                    .put("name", meta.first)
                    .put("expression", meta.second)
                    .put("category", meta.third)
                    .put("description", description),
            )
        }
        return ok(JSONObject().put("data", data))
    }

    private fun cronParse(json: JSONObject): NanoHTTPD.Response {
        val expression = json.optString("expression", json.optString("cron_expression")).trim()
        if (expression.isEmpty() || !CronExpression.isValid(expression)) {
            return ok(
                JSONObject().put(
                    "data",
                    JSONObject().put("is_valid", false).put("valid", false).put("error", "Cron 表达式格式无效"),
                ),
            )
        }
        // 传面板时区下的「现在」：任务表单展示的「下次执行」要和真正触发时的时区一致。
        val next = JSONArray(CronExpression.nextRunTimes(expression, 5, panelNow()).map { it.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME) })
        val six = CronExpression.fieldCount(expression) == 6
        return ok(
            JSONObject().put(
                "data",
                JSONObject()
                    .put("valid", true)
                    .put("is_valid", true)
                    .put("expression", expression)
                    .put("description", CronExpression.describe(expression))
                    .put("format", if (six) "扩展格式 (6位含秒)" else "标准格式 (5位)")
                    .put("next_run_times", next)
                    .put("next_runs", next),
            ),
        )
    }

    private fun exportTasks(): NanoHTTPD.Response = ok(JSONObject().put("data", taskRows()))

    private fun importTasks(json: JSONObject): NanoHTTPD.Response {
        val tasks = json.optJSONArray("tasks") ?: json.optJSONArray("data") ?: JSONArray()
        val errors = JSONArray()
        var imported = 0
        for (index in 0 until tasks.length()) {
            val item = tasks.optJSONObject(index)
            if (item == null) {
                errors.put("第 ${index + 1} 条任务格式无效")
                continue
            }
            runCatching {
                upsertTask(item)
                imported++
            }.onFailure { error ->
                errors.put("${item.optString("name", "第 ${index + 1} 条")}: ${error.message ?: "导入失败"}")
            }
        }
        return ok(JSONObject().put("message", "已导入 $imported 个任务").put("imported", imported).put("errors", errors).put("data", JSONObject().put("imported", imported).put("errors", errors)))
    }

    private fun upsertTask(json: JSONObject) {
        if (json.optString("command").isBlank()) {
            throw IllegalArgumentException("任务命令不能为空")
        }
        val now = Instant.now().toString()
        val name = json.optString("name").trim().ifBlank { "未命名任务" }
        val values = ContentValues().apply {
            put("name", name)
            put("command", json.optString("command"))
            put("cron_expression", taskCronExpression(json))
            put("task_type", json.optString("task_type", "manual"))
            put("python_version", json.optString("python_version"))
            put("task_before", json.optString("task_before"))
            put("task_after", json.optString("task_after"))
            // 运行中状态是瞬时进程状态，导入时归一化为启用，避免恢复出虚假 running
            val importedStatus = json.optDouble("status", 1.0)
            put("status", if (importedStatus == 2.0) 1.0 else importedStatus)
            put("labels", (json.optJSONArray("labels") ?: JSONArray()).toString())
            put("timeout", json.optInt("timeout", 0).coerceIn(0, 604800))
            put("max_retries", json.optInt("max_retries", 0).coerceIn(0, 20))
            put("retry_interval", json.optInt("retry_interval", 60).coerceIn(0, 86400))
            put("success_exit_codes", taskSuccessExitCodesValue(json))
            put("allow_multiple_instances", if (json.optBoolean("allow_multiple_instances")) 1 else 0)
            if (json.has("sort_order")) put("sort_order", json.optInt("sort_order"))
            if (json.has("random_delay_seconds") && !json.isNull("random_delay_seconds")) put("random_delay_seconds", json.optInt("random_delay_seconds").coerceAtLeast(0))
            if (json.has("stop_schedule")) put("stop_schedule", json.optString("stop_schedule"))
            put("notify_on_failure", if (json.optBoolean("notify_on_failure")) 1 else 0)
            put("notify_on_success", if (json.optBoolean("notify_on_success")) 1 else 0)
            put("notify_on_abort", if (json.optBoolean("notify_on_abort")) 1 else 0)
            if (json.has("depends_on") && !json.isNull("depends_on")) put("depends_on", json.optLong("depends_on"))
            taskNotificationChannelId(json)?.let { put("notification_channel_id", it) }
            put("updated_at", now)
        }
        val existing = readableDatabase.query("tasks", arrayOf("id"), "name = ?", arrayOf(name), null, null, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.long("id") else 0L
        }
        if (existing > 0) {
            writableDatabase.update("tasks", values, "id = ?", arrayOf(existing.toString()))
        } else {
            values.put("created_at", now)
            writableDatabase.insertOrThrow("tasks", null, values)
        }
    }

    private fun upsertEnvByName(json: JSONObject): NanoHTTPD.Response {
        val name = json.optString("name").trim()
        if (name.isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "变量名不能为空")
        if (!name.matches(Regex("^[A-Za-z_][A-Za-z0-9_]*$"))) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "变量名格式无效")
        val remarks = if (json.has("remarks")) json.optString("remarks") else null
        val matches = ArrayList<Long>()
        val rows = envRows()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            if (row.optString("name") != name) continue
            if (remarks != null && remarks.isNotEmpty() && row.optString("remarks") != remarks) continue
            matches += row.optLong("id")
        }
        if (matches.size > 1) return error(NanoHTTPD.Response.Status.CONFLICT, "存在多条同名环境变量，无法按名称更新")
        return if (matches.isEmpty()) createEnv(json) else updateEnv(matches[0], json)
    }

    private fun validateEnvName(name: String): String? {
        if (name.isBlank()) return "变量名不能为空"
        if (!Regex("^[A-Za-z_][A-Za-z0-9_]*$").matches(name)) return "变量名 '$name' 格式无效：仅支持字母、数字、下划线，且不能以数字开头"
        if (name in reservedRuntimeEnvironmentNames) return "变量名 '$name' 为运行时保留名，不允许使用"
        return null
    }

    private fun createEnv(json: JSONObject): NanoHTTPD.Response {
        validateEnvName(json.optString("name").trim())?.let { return error(NanoHTTPD.Response.Status.BAD_REQUEST, it) }
        val now = Instant.now().toString()
        val values = ContentValues().apply {
            put("name", json.optString("name").trim())
            put("value", json.optString("value"))
            // secret 与 Go 面板同义：标记后只在响应里遮蔽，脚本运行时仍是真实值。
            put("secret", if (json.optBoolean("secret", false)) 1 else 0)
            put("remarks", json.optString("remarks"))
            put("enabled", if (json.optBoolean("enabled", true)) 1 else 0)
            put("groups_json", normalizeGroups(json).toString())
            put("created_at", now)
            put("updated_at", now)
        }
        val id = writableDatabase.insertOrThrow("envs", null, values)
        return created(JSONObject().put("data", JSONObject().put("id", id)))
    }

    /** 把库里的原始行读成 JSON（值取真实值，供备份/内部使用）。 */
    private fun envRowsRaw(): JSONArray = queryRows(
        "SELECT * FROM envs ORDER BY sort_order ASC, id DESC"
    ) { cursor ->
        envJson(cursor).apply { put("value", cursor.string("value")) }
    }

    private fun exportEnvs(asObject: Boolean): NanoHTTPD.Response {
        // 导出与 Go 面板同口径：secret 变量在导出里也只给遮蔽串，并带上 secret 标记。
        // 导入端认得这个遮蔽串，不会把它当真值写库（见 upsertEnv / Go 的 Import）；
        // 这样「导出 → 导入」既不会泄露明文，也不会把真值换成星号。
        val rows = envRows()
        if (!asObject) return ok(JSONObject().put("data", rows))
        val data = JSONObject()
        for (index in 0 until rows.length()) {
            val item = rows.getJSONObject(index)
            data.put(item.optString("name"), item.optString("value"))
        }
        return ok(JSONObject().put("data", data))
    }

    private fun exportEnvFiles(json: JSONObject): NanoHTTPD.Response {
        // 同 exportEnvs：secret 变量同样只给遮蔽串。
        val rows = envRows()
        val dotenv = StringBuilder()
        val jsonObject = JSONObject()
        for (index in 0 until rows.length()) {
            val item = rows.getJSONObject(index)
            if (json.optBoolean("enabled_only") && !item.optBoolean("enabled", true)) continue
            val name = item.optString("name")
            val value = item.optString("value")
            dotenv.append(name).append('=').append(value.replace("\n", "\\n")).append('\n')
            jsonObject.put(name, value)
        }
        return ok(JSONObject().put("data", JSONObject().put("env", dotenv.toString()).put("json", jsonObject.toString())))
    }

    private fun importEnvs(json: JSONObject): NanoHTTPD.Response {
        val envs = json.optJSONArray("envs") ?: json.optJSONArray("data") ?: JSONArray()
        val mode = json.optString("mode", "merge").trim().lowercase()
        if (mode !in setOf("merge", "replace")) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "导入模式仅支持 merge 或 replace")
        val errors = JSONArray()
        var imported = 0
        val items = (0 until envs.length()).map { index ->
            envs.optJSONObject(index)?.also { require(it.optString("name").isNotBlank()) { "第 ${index + 1} 条变量名为空" } }
                ?: throw IllegalArgumentException("第 ${index + 1} 条变量格式无效")
        }
        writableDatabase.beginTransaction()
        try {
            if (mode == "replace") writableDatabase.delete("envs", null, null)
            for (item in items) {
                upsertEnv(item)
                imported++
            }
            writableDatabase.setTransactionSuccessful()
        } catch (error: Exception) {
            errors.put(error.message ?: "导入失败")
        } finally {
            writableDatabase.endTransaction()
        }
        return ok(JSONObject().put("message", "已按 $mode 模式导入 $imported 个环境变量").put("mode", mode).put("imported", imported).put("errors", errors).put("data", JSONObject().put("mode", mode).put("imported", imported).put("errors", errors)))
    }

    private fun upsertEnv(json: JSONObject) {
        val now = Instant.now().toString()
        val name = json.optString("name").trim()
        require(name.isNotBlank()) { "变量名不能为空" }
        val remarks = json.optString("remarks")
        val rawValue = json.optString("value")
        // 导出里 secret 变量只有遮蔽串。命中时：已有行沿用库里的真值，没有的行明确报错，
        // 绝不把 ******** 写进库——那会造出一条「看起来是密钥」的废变量。
        val redacted = !shouldWriteEnvValue(rawValue)
        val existing = readableDatabase.query(
            "envs", arrayOf("id", "value"), "name = ? AND remarks = ?", arrayOf(name, remarks), null, null, null,
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.long("id") to cursor.string("value") else 0L to ""
        }
        val existingId = existing.first
        if (redacted) {
            if (existingId <= 0) {
                throw IllegalArgumentException("变量 $name 只有遮蔽值（导出时已抹掉真值），请手工重填")
            }
        }
        val values = ContentValues().apply {
            put("name", name)
            if (!redacted) put("value", rawValue)
            // 导入文件里带 secret 就照写，保证「导出 → 导入」一圈后敏感标记还在。
            put("secret", if (json.optBoolean("secret", false)) 1 else 0)
            put("remarks", remarks)
            put("enabled", if (json.optBoolean("enabled", true)) 1 else 0)
            put("groups_json", normalizeGroups(json).toString())
            put("updated_at", now)
        }
        if (existingId > 0) {
            writableDatabase.update("envs", values, "id = ?", arrayOf(existingId.toString()))
        } else {
            values.put("created_at", now)
            writableDatabase.insertOrThrow("envs", null, values)
        }
    }

    private fun updateEnv(id: Long, json: JSONObject): NanoHTTPD.Response {
        if (json.has("name")) {
            val newName = json.optString("name").trim()
            val currentName = envRow(id)?.optString("name").orEmpty()
            if (newName != currentName) {
                validateEnvName(newName)?.let { return error(NanoHTTPD.Response.Status.BAD_REQUEST, it) }
            }
        }
        val values = ContentValues().apply {
            listOf("name", "value", "remarks").forEach { key ->
                if (!json.has(key)) return@forEach
                val raw = json.optString(key)
                // 前端拿到的是遮蔽后的 ********，原样回传时不能把真值覆盖成星号。
                // 这条与 Go 面板 handler/env.go 的 RedactedEnvSecretValue 判断同口径。
                if (key == "value" && !shouldWriteEnvValue(raw)) return@forEach
                put(key, if (key == "name") raw.trim() else raw)
            }
            if (json.has("enabled")) put("enabled", if (json.optBoolean("enabled")) 1 else 0)
            if (json.has("secret")) put("secret", if (json.optBoolean("secret")) 1 else 0)
            if (json.has("group") || json.has("groups")) put("groups_json", normalizeGroups(json).toString())
            put("updated_at", Instant.now().toString())
        }
        if (writableDatabase.update("envs", values, "id = ?", arrayOf(id.toString())) != 1) return error(NanoHTTPD.Response.Status.NOT_FOUND, "环境变量不存在")
        return ok(JSONObject().put("data", envRow(id) ?: JSONObject().put("id", id)))
    }

    private fun updateEnvEnabled(id: Long, enabled: Boolean): NanoHTTPD.Response {
        val values = ContentValues().apply {
            put("enabled", if (enabled) 1 else 0)
            put("updated_at", Instant.now().toString())
        }
        if (writableDatabase.update("envs", values, "id = ?", arrayOf(id.toString())) != 1) return error(NanoHTTPD.Response.Status.NOT_FOUND, "环境变量不存在")
        return ok(JSONObject().put("data", JSONObject().put("id", id).put("enabled", enabled)))
    }

    private fun serveEnvBatch(
        session: NanoHTTPD.IHTTPSession,
        action: String?
    ): NanoHTTPD.Response {
        val json = body(session)
        if (action == "rename") return batchRenameEnvs(json)
        val ids = json.optJSONArray("ids") ?: JSONArray()
        writableDatabase.beginTransaction()
        try {
            for (index in 0 until ids.length()) {
                val id = ids.optLong(index)
                when (action) {
                    "enable", "disable" -> updateEnvEnabledRecord(id, action == "enable")
                    "group" -> {
                        val values = ContentValues().apply {
                            put("groups_json", normalizeGroups(json).toString())
                            put("updated_at", Instant.now().toString())
                        }
                        writableDatabase.update("envs", values, "id = ?", arrayOf(id.toString()))
                    }
                    null -> if (session.method == NanoHTTPD.Method.DELETE) {
                        writableDatabase.delete("envs", "id = ?", arrayOf(id.toString()))
                    }
                }
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return ok(JSONObject().put("data", JSONObject().put("ids", ids)))
    }

    private fun batchRenameEnvs(json: JSONObject): NanoHTTPD.Response {
        val ids = json.optJSONArray("ids") ?: JSONArray()
        if (ids.length() == 0) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "请选择要改名的环境变量")
        val namePattern = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        val now = Instant.now().toString()
        val directName = json.optString("name").trim()
        if (directName.isNotEmpty()) {
            if (!namePattern.matches(directName)) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "变量名 '$directName' 格式无效")
            writableDatabase.beginTransaction()
            try {
                for (index in 0 until ids.length()) {
                    val id = ids.optLong(index)
                    if (id <= 0) continue
                    writableDatabase.update(
                        "envs",
                        ContentValues().apply { put("name", directName); put("updated_at", now) },
                        "id=?",
                        arrayOf(id.toString()),
                    )
                }
                writableDatabase.setTransactionSuccessful()
            } finally {
                writableDatabase.endTransaction()
            }
            return ok(JSONObject().put("message", "已将 ${ids.length()} 个变量重命名为 $directName").put("data", JSONObject().put("ids", ids)))
        }
        val search = json.optString("search").trim()
        val replace = json.optString("replace")
        if (search.isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "查找内容不能为空")
        val updates = ArrayList<Pair<Long, String>>()
        for (index in 0 until ids.length()) {
            val id = ids.optLong(index)
            if (id <= 0) continue
            val current = readableDatabase.query("envs", arrayOf("name"), "id=?", arrayOf(id.toString()), null, null, null).use { cursor ->
                if (cursor.moveToFirst()) cursor.string("name") else null
            } ?: continue
            val nextName = current.replace(search, replace)
            if (nextName == current) continue
            if (!namePattern.matches(nextName)) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "变量名 '$nextName' 修改后格式无效")
            updates += id to nextName
        }
        if (updates.isEmpty()) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "选中的变量名中未找到匹配内容")
        writableDatabase.beginTransaction()
        try {
            for ((id, nextName) in updates) {
                writableDatabase.update(
                    "envs",
                    ContentValues().apply { put("name", nextName); put("updated_at", now) },
                    "id=?",
                    arrayOf(id.toString()),
                )
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return ok(JSONObject().put("message", "已批量改名 ${updates.size} 个环境变量").put("data", JSONObject().put("ids", ids)))
    }

    private fun updateEnvEnabledRecord(id: Long, enabled: Boolean) {
        val values = ContentValues().apply {
            put("enabled", if (enabled) 1 else 0)
            put("updated_at", Instant.now().toString())
        }
        writableDatabase.update("envs", values, "id = ?", arrayOf(id.toString()))
    }

    private fun sortEnvs(json: JSONObject): NanoHTTPD.Response {
        val sourceId = json.optLong("source_id")
        val targetId = json.optLong("target_id")
        val values = ContentValues().apply { put("sort_order", targetId) }
        writableDatabase.update("envs", values, "id = ?", arrayOf(sourceId.toString()))
        return ok(JSONObject().put("data", JSONObject().put("source_id", sourceId).put("target_id", targetId)))
    }

    private fun createDependencies(json: JSONObject): NanoHTTPD.Response {
        val names = json.optJSONArray("names") ?: JSONArray()
        // type 必须显式给出（与上游一致）：以前默认成 "nodejs"，把 `{"names":["requests"]}` 这种
        // 没写类型的 Python 包请求当成 npm 包装进依赖表，用户看到的是「装上了」但脚本 import 失败，
        // 而且装进去的是 npm 上同名但完全无关的另一个包。
        val rawType = json.optString("type").trim()
        if (rawType.isEmpty()) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "缺少 type 字段；请求体应为 {\"type\": \"python\"|\"nodejs\"|\"system\", \"names\": [...]}")
        }
        val depType = normalizeDependencyType(rawType)
            ?: return error(NanoHTTPD.Response.Status.BAD_REQUEST, "UNSUPPORTED_DEPENDENCY_TYPE: Android fallback supports pip/python, npm/nodejs, and rootfs system packages")
        if (names.length() == 0) return error(NanoHTTPD.Response.Status.BAD_REQUEST, "缺少 names 数组或内容为空；请求体应为 {\"type\": ..., \"names\": [...]}")
        val now = Instant.now().toString()
        val items = JSONArray()
        for (index in 0 until names.length()) {
            val name = names.optString(index).trim()
            if (name.isEmpty()) continue
            val localSpec = localDependencyFileSpec(depType, name)
            val identityName = DependencyStorage.normalizedName(depType, localSpec?.canonicalName ?: name)
            val runtimeVersion = if (depType == "python") DependencyStorage.PYTHON_VERSION else ""
            var existingId: Long? = null
            var existingInstalled = false
            var existingVersion = ""
            readableDatabase.query("dependencies", arrayOf("id", "status", "version"), "type = ? AND name = ? AND python_version = ?", arrayOf(depType, identityName, runtimeVersion), null, null, null).use { cursor ->
                if (cursor.moveToFirst()) {
                    existingId = cursor.long("id")
                    existingInstalled = cursor.string("status") == "installed"
                    existingVersion = cursor.string("version")
                }
            }
            val dependencyId: Long
            val operationId: String
            val itemStatus: String
            val itemVersion: String
            val itemLog: String
            if (existingInstalled) {
                dependencyId = existingId ?: run {
                    writableDatabase.insertOrThrow("dependencies", null, ContentValues().apply {
                        put("name", identityName); put("type", depType); put("python_version", runtimeVersion)
                        put("version", ""); put("status", "installed"); put("log", "Already installed"); put("created_at", now); put("updated_at", now)
                    })
                }
                operationId = newOperationId("dep", dependencyId)
                insertOperation(operationId, "dependency")
                finishOperation(operationId, "success", 0, null)
                itemStatus = "installed"
                itemVersion = existingVersion
                itemLog = if (existingVersion.isBlank()) "Already installed" else "Already installed: $existingVersion"
            } else {
                dependencyId = existingId ?: run {
                    writableDatabase.insertOrThrow("dependencies", null, ContentValues().apply {
                        put("name", identityName); put("type", depType); put("python_version", runtimeVersion)
                        put("version", ""); put("status", "installing"); put("log", "已加入安装队列"); put("created_at", now); put("updated_at", now)
                    })
                }
                operationId = newOperationId("dep", dependencyId)
                insertOperation(operationId, "dependency")
                scheduleDependencyInstall(depType, name, dependencyId, identityName, operationId)
                itemStatus = "installing"
                itemVersion = ""
                itemLog = "已加入安装队列"
            }
            items.put(
                JSONObject()
                    .put("id", dependencyId)
                    .put("name", identityName)
                    .put("type", depType)
                    .put("version", itemVersion)
                    .put("status", itemStatus)
                    .put("log", itemLog)
                    .put("operation_id", operationId)
            )
        }
        return created(JSONObject().put("data", items))
    }

    private fun scheduleDependencyInstall(depType: String, name: String, dependencyId: Long, identityName: String, operationId: String) {
        dependencyCancelRequested.remove(dependencyId)
        dependencyExecutor.execute {
            val result = try {
                installDependencyForFallback(depType, name, dependencyId = dependencyId)
            } catch (error: Throwable) {
                "crashed" to "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            }
            if (dependencyCancelRequested.remove(dependencyId)) {
                updateDependencyRecord(dependencyId, "cancelled", (result.second + "\nDependency operation cancelled").trim().take(2000), "")
                finishOperation(operationId, "cancelled", 130, "DEPENDENCY_CANCELED")
                return@execute
            }
            val success = result.first == "installed"
            val installedVersion = if (success) {
                when (depType) {
                    "python" -> queryPipInstalledPackages()[identityName].orEmpty()
                    "nodejs" -> queryNpmInstalledPackages()[identityName].orEmpty()
                    else -> ""
                }
            } else {
                ""
            }
            val log = result.second.ifBlank { if (success) "Installed" else "Installation failed" }
            updateDependencyRecord(dependencyId, if (success) "installed" else "failed", log.take(2000), installedVersion)
            finishOperation(operationId, if (success) "success" else "failed", if (success) 0 else 1, if (success) null else "INSTALL_FAILED")
            if (success && depType == "python") recordSubDependenciesAsRows(identityName)
        }
    }

    private fun recordSubDependenciesAsRows(primaryName: String) {
        val installedPkgs = queryPipInstalledPackages()
        if (installedPkgs.isEmpty()) return
        val now = Instant.now().toString()
        val skipNames = setOf("python", "shell", "node", "git", "ssh", "pip")
        writableDatabase.beginTransaction()
        try {
            for ((pkgName, pkgVer) in installedPkgs) {
                if (pkgName == primaryName || pkgName in skipNames) continue
                val cursor = writableDatabase.query("dependencies", arrayOf("id"), "type = ? AND name = ? AND python_version = ?", arrayOf("python", pkgName, DependencyStorage.PYTHON_VERSION), null, null, null)
                val exists = cursor.count > 0
                cursor.close()
                if (!exists) {
                    writableDatabase.insertWithOnConflict("dependencies", null, ContentValues().apply {
                        put("name", pkgName)
                        put("type", "python")
                        put("python_version", DependencyStorage.PYTHON_VERSION)
                        put("version", pkgVer)
                        put("status", "installed")
                        put("log", "Auto-installed as sub-dependency")
                        put("created_at", now)
                        put("updated_at", now)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    private fun queryPipInstalledPackages(): Map<String, String> {
        if (!AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/python3")) return emptyMap()
        val target = DependencyStorage.pythonSitePackages(appContext.filesDir).apply { mkdirs() }
        val guestTarget = "/host-files/deps/python/${DependencyStorage.PYTHON_VERSION}/site-packages"
        val code = "import os,json\n" +
            "from importlib.metadata import distributions\n" +
            "sp=os.environ.get('PIP_TARGET','.')\n" +
            "out={}\n" +
            "for d in distributions(path=[sp]):\n" +
            "    try: out[d.metadata['Name'].lower()]=d.version\n" +
            "    except Exception: pass\n" +
            "print(json.dumps(out))"
        val command = AndroidLinuxRuntime.guestCommand(
            appContext,
            appContext.filesDir,
            listOf("/usr/bin/env", "PYTHONPATH=$guestTarget", "PIP_TARGET=$guestTarget", "/usr/bin/python3", "-c", code),
        ) ?: return emptyMap()
        val logs = JSONArray()
        val result = runLocalProcess(command, target, logs)
        val text = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
        return try {
            val start = text.indexOf("{")
            val end = text.lastIndexOf("}") + 1
            if (start < 0 || end <= start) emptyMap() else {
                val obj = JSONObject(text.substring(start, end))
                obj.keys().asSequence().associateWith { obj.optString(it) }
            }
        } catch (_: Exception) { emptyMap() }
    }

    private fun normalizeDependencyType(raw: String): String? = DependencyStorage.normalizeDependencyTypeValue(raw)

    private fun installedPipResponse(): NanoHTTPD.Response {
        if (!AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/python3")) {
            return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "RUNTIME_PACKAGE_MANAGER_UNAVAILABLE: packaged rootfs Python runtime is not ready")
        }
        val packages = queryPipInstalledPackages()
        val rows = JSONArray()
        packages.toSortedMap().forEach { (name, version) -> rows.put(JSONObject().put("name", name).put("version", version)) }
        return ok(rows)
    }

    private fun queryNpmInstalledPackages(): Map<String, String> {
        if (!AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/npm")) return emptyMap()
        val deps = File(appContext.filesDir, "deps/nodejs").apply { mkdirs() }.also(DependencyStorage::ensureNodePackageManifest)
        val command = AndroidLinuxRuntime.guestCommand(appContext, appContext.filesDir, listOf("/usr/bin/npm", "list", "--json", "--depth=0", "--prefix", "/host-files/deps/nodejs"))
            ?: return emptyMap()
        val result = runLocalProcess(command, deps, JSONArray())
        val text = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}') + 1
        if (start < 0 || end <= start) return emptyMap()
        return try {
            val dependencies = JSONObject(text.substring(start, end)).optJSONObject("dependencies") ?: JSONObject()
            dependencies.keys().asSequence().associate { name ->
                DependencyStorage.normalizedName("nodejs", name) to dependencies.optJSONObject(name)?.optString("version").orEmpty()
            }
        } catch (_: Exception) { emptyMap() }
    }

    private fun installedNpmResponse(): NanoHTTPD.Response {
        if (!AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/npm")) {
            return error(NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE, "RUNTIME_PACKAGE_MANAGER_UNAVAILABLE: packaged rootfs Node.js runtime is not ready")
        }
        val dependencies = JSONObject()
        queryNpmInstalledPackages().toSortedMap().forEach { (name, version) ->
            dependencies.put(name, JSONObject().put("version", version))
        }
        return ok(JSONObject().put("dependencies", dependencies))
    }

    private data class LocalDependencyFileSpec(val canonicalName: String, val version: String?, val guestPath: String)

    private fun localDependencyFileSpec(depType: String, spec: String): LocalDependencyFileSpec? {
        val raw = spec.trim()
        if (raw.isEmpty() || raw.startsWith("-")) return null
        val hostFile = File(raw)
        val guestPath: String
        val parsedName: String
        val parsedVersion: String?
        if (hostFile.isFile) {
            guestPath = guestPathForHostFile(hostFile)
            val parsed = when (depType) {
                "python" -> pythonWheelMetadata(hostFile) ?: fileSpecFromFileName(hostFile.name)
                else -> nodeTarballMetadata(hostFile) ?: fileSpecFromFileName(hostFile.name)
            }
            parsedName = parsed.first
            parsedVersion = parsed.second
        } else if (raw.startsWith("/tmp/host-cache/") || raw.startsWith("/host-files/")) {
            guestPath = raw
            val parsed = fileSpecFromFileName(raw.substringAfterLast('/'))
            parsedName = parsed.first
            parsedVersion = parsed.second
        } else {
            return null
        }
        return LocalDependencyFileSpec(DependencyStorage.normalizedName(depType, parsedName), parsedVersion, guestPath)
    }

    private fun guestPathForHostFile(file: File): String {
        val cache = appContext.cacheDir.absolutePath
        val files = appContext.filesDir.absolutePath
        val absolute = file.absolutePath
        return when {
            absolute.startsWith("$cache/") -> "/tmp/host-cache" + absolute.removePrefix(cache)
            absolute.startsWith("$files/") -> "/host-files" + absolute.removePrefix(files)
            else -> {
                val stagedDir = File(appContext.filesDir, "deps/staging").apply { mkdirs() }
                val staged = File(stagedDir, file.name)
                if (!staged.isFile || staged.length() != file.length()) file.copyTo(staged, overwrite = true)
                "/host-files/deps/staging/${staged.name}"
            }
        }
    }

    private fun pythonWheelMetadata(file: File): Pair<String, String?>? {
        if (!file.name.endsWith(".whl", true)) return null
        try {
            java.util.zip.ZipFile(file).use { zip ->
                val metaEntry = zip.entries().asSequence()
                    .filter { it.name.endsWith(".dist-info/METADATA") || it.name.endsWith(".egg-info/PKG-INFO") }
                    .firstOrNull()
                if (metaEntry != null) {
                    val text = zip.getInputStream(metaEntry).bufferedReader().readText()
                    val name = Regex("(?m)^Name:\\s*(.+?)\\s*$").find(text)?.groupValues?.get(1)
                    if (!name.isNullOrBlank()) {
                        val version = Regex("(?m)^Version:\\s*(.+?)\\s*$").find(text)?.groupValues?.get(1)
                        return name to version
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun nodeTarballMetadata(file: File): Pair<String, String?>? {
        if (!file.name.endsWith(".tgz", true) && !file.name.endsWith(".tar.gz", true)) return null
        try {
            java.util.zip.GZIPInputStream(file.inputStream()).use { input ->
                while (true) {
                    val header = ByteArray(512)
                    if (readFullyInto(input, header) < 512) return null
                    var end = 0
                    while (end < header.size && header[end] != 0.toByte()) end++
                    val entryName = String(header, 0, end, Charsets.UTF_8)
                    val size = header.copyOfRange(124, 136).toString(Charsets.US_ASCII).trim().toLongOrNull(8) ?: 0L
                    if (entryName == "package/package.json") {
                        val data = ByteArray(size.toInt())
                        readFullyInto(input, data)
                        val json = JSONObject(String(data, Charsets.UTF_8))
                        val name = json.optString("name")
                        if (!name.isBlank()) return name to (json.optString("version").ifBlank { null })
                    }
                    skipFrom(input, ((size + 511) / 512) * 512)
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun fileSpecFromFileName(fileName: String): Pair<String, String?> {
        var base = fileName
        sequenceOf(".whl", ".tar.gz", ".tgz", ".tar.bz2", ".tar.xz", ".zip").forEach { ext ->
            if (base.endsWith(ext, true)) base = base.dropLast(ext.length)
        }
        val segments = base.split('-')
        val versionIndex = segments.indexOfFirst { it.isNotEmpty() && it.first().isDigit() }
        if (versionIndex <= 0) return base to null
        val name = segments.subList(0, versionIndex).joinToString("-")
        val version = segments.subList(versionIndex, segments.size).joinToString("-")
        return name to version
    }

    private fun readFullyInto(input: java.io.InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) break
            offset += count
        }
        return offset
    }

    private fun skipFrom(input: java.io.InputStream, bytes: Long) {
        var remaining = bytes
        val scratch = ByteArray(8192)
        while (remaining > 0) {
            val count = input.read(scratch, 0, Math.min(remaining, scratch.size.toLong()).toInt())
            if (count < 0) return
            remaining -= count
        }
    }

    private fun installDependencyForFallback(depType: String, name: String, onLine: ((String) -> Unit)? = null, taskId: Long? = null, dependencyId: Long? = null): Pair<String, String> {
        val runtimeVersion = when (depType) {
            "python" -> DependencyStorage.PYTHON_VERSION
            "nodejs" -> DependencyStorage.NODE_VERSION
            else -> "rootfs"
        }
        return DependencyStorage.withInstallLock(depType, name, runtimeVersion) {
            if (depType == "python" && AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/python3")) {
                return@withInstallLock installDependencyForFallbackUnlocked(depType, name, onLine, taskId, dependencyId)
            }
            if (depType == "nodejs" && AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/npm")) {
                return@withInstallLock installDependencyForFallbackUnlocked(depType, name, onLine, taskId, dependencyId)
            }
            val installedVersion = when (depType) {
                "python" -> queryPipInstalledPackages()[DependencyStorage.normalizedName(depType, name)]
                "nodejs" -> queryNpmInstalledPackages()[DependencyStorage.normalizedName(depType, name)]
                else -> null
            }
            if (DependencyStorage.satisfies(depType, name, installedVersion)) {
                return@withInstallLock "installed" to "Already installed${installedVersion?.let { ": $it" }.orEmpty()}; skipped network installation"
            }
            installDependencyForFallbackUnlocked(depType, name, onLine, taskId, dependencyId)
        }
    }

    private fun installDependencyForFallbackUnlocked(depType: String, name: String, onLine: ((String) -> Unit)? = null, taskId: Long? = null, dependencyId: Long? = null): Pair<String, String> {
        val mirrors = AndroidLinuxRuntime.mirrorConfig(appContext)
        val localSpec = localDependencyFileSpec(depType, name)
        if (depType == "python") {
            if (AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/pip3")) {
                val target = DependencyStorage.pythonSitePackages(appContext.filesDir).apply { mkdirs() }
                val importName = LocalTaskFallbackSemantics.pythonImportName(localSpec?.canonicalName ?: name)
                    ?: return "blocked" to "UNSAFE_PYTHON_IMPORT_NAME"
                val distName = DependencyStorage.normalizedName("python", localSpec?.canonicalName ?: name)
                val existing = verifyRootfsPythonImport(importName, distName, target, taskId)
                if (existing.first && localSpec == null) return "installed" to "Rootfs import verification confirmed $importName"
                val guestTarget = "/host-files/deps/python/${DependencyStorage.PYTHON_VERSION}/site-packages"
                val installArg = localSpec?.guestPath ?: name
                AndroidLinuxRuntime.ensureRootfsReady(appContext)
                val pipMirror = AndroidLinuxRuntime.runtimeMirrorUrl(appContext, mirrors.pipMirror)
                val pipArgs = if (localSpec == null) {
                    AndroidLinuxRuntime.pipInstallArguments(pipMirror, guestTarget, installArg)
                } else {
                    listOf("install", "--no-input", "--no-cache-dir", "--timeout", "60", "--retries", "5", "--target", guestTarget, "--", installArg)
                }
                val command = AndroidLinuxRuntime.guestCommand(appContext, appContext.filesDir, listOf("/usr/bin/pip3") + pipArgs)
                    ?: return "unavailable" to "ROOTFS_PYTHON_UNAVAILABLE"
                var result = runLocalProcess(command, target, JSONArray().put("Installing Python dependency in ${AndroidLinuxRuntime.currentAbi()} rootfs"), ScriptCompatibility.INSTALL_TIMEOUT_SECONDS, onLine, taskId, dependencyId = dependencyId)
                if (dependencyId != null && dependencyCancelRequested.contains(dependencyId)) return "cancelled" to textOf(result)
                if (result.exitCode != 0 && installRootfsBuildToolchain(onLine, taskId, dependencyId)) {
                    onLine?.invoke("Native build toolchain installed; retrying Python dependency")
                    result = runLocalProcess(command, target, JSONArray().put("Retrying Python dependency with rootfs build toolchain"), ScriptCompatibility.INSTALL_TIMEOUT_SECONDS, onLine, taskId, dependencyId = dependencyId)
                }
                val text = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
                if (dependencyId != null && dependencyCancelRequested.contains(dependencyId)) return "cancelled" to text
                if (result.exitCode != 0) return "failed" to text
                val verified = verifyRootfsPythonImport(importName, distName, target, taskId)
                return if (verified.first) "installed" to "$text\nPost-install import verification confirmed $importName"
                else "failed" to "$text\nPOST_VERIFY_FAILED: ${verified.second}"
            }
            return "unavailable" to "RUNTIME_PACKAGE_MANAGER_UNAVAILABLE: packaged rootfs Python runtime is not ready"
        }
        if (depType == "nodejs") {
            if (AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/npm")) {
                val deps = File(appContext.filesDir, "deps/nodejs").apply { mkdirs() }.also(DependencyStorage::ensureNodePackageManifest)
                val installSpec = localSpec?.guestPath ?: DependencyStorage.nodeInstallPackageSpec(name)
                AndroidLinuxRuntime.ensureRootfsReady(appContext)
                val npmMirror = AndroidLinuxRuntime.runtimeMirrorUrl(appContext, mirrors.npmMirror)
                val sourceArgs = if (localSpec == null) AndroidLinuxRuntime.npmMirrorArguments(npmMirror) else emptyList()
                val command = AndroidLinuxRuntime.guestCommand(appContext, appContext.filesDir, listOf("/usr/bin/npm", "install", "--no-audit", "--no-fund", "--prefix", "/host-files/deps/nodejs") + sourceArgs + listOf("--", installSpec))
                    ?: return "unavailable" to "ROOTFS_NODE_UNAVAILABLE"
                var result = runLocalProcess(command, deps, JSONArray().put(DependencyStorage.nodeInstallCompatibilityNotice(name)).put("Installing Node dependency in ${AndroidLinuxRuntime.currentAbi()} rootfs: $installSpec"), ScriptCompatibility.INSTALL_TIMEOUT_SECONDS, onLine, taskId, npmLifecycleEnvironment(), dependencyId)
                if (dependencyId != null && dependencyCancelRequested.contains(dependencyId)) return "cancelled" to textOf(result)
                if (result.exitCode != 0 && installRootfsBuildToolchain(onLine, taskId, dependencyId)) {
                    onLine?.invoke("Native build toolchain installed; retrying Node dependency")
                    result = runLocalProcess(command, deps, JSONArray().put("Retrying Node dependency with rootfs build toolchain"), ScriptCompatibility.INSTALL_TIMEOUT_SECONDS, onLine, taskId, npmLifecycleEnvironment(), dependencyId)
                }
                val text = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
                if (dependencyId != null && dependencyCancelRequested.contains(dependencyId)) return "cancelled" to text
                return if (result.exitCode == 0) "installed" to text else "failed" to text
            }
            return "unavailable" to "RUNTIME_PACKAGE_MANAGER_UNAVAILABLE: packaged rootfs Node.js runtime is not ready"
        }
        if (depType in setOf("system", "linux", "os", "apk", "apt", "apt-get", "yum", "dnf")) {
            val preferredManager = when (depType) {
                "apk", "apt", "apt-get", "yum", "dnf" -> depType
                else -> ""
            }
            if (!AndroidLinuxRuntime.isSafeSystemPackageSpec(name)) {
                return "blocked" to "UNSAFE_SYSTEM_PACKAGE_SPEC: only package names with letters, digits, dots, underscores, plus, colon, and dash are allowed"
            }
            val command = AndroidLinuxRuntime.systemPackageInstallCommand(appContext, name, preferredManager, mirrors)
                ?: return "unavailable" to "ROOTFS_PACKAGE_MANAGER_UNAVAILABLE: packaged rootfs, PRoot, BusyBox, or supported package manager is missing"
            val logs = JSONArray()
                .put("Installing rootfs system package: $name")
                .put("preferred_package_manager=${preferredManager.ifBlank { "auto" }}")
            val result = runLocalProcess(command, appContext.filesDir, logs, ScriptCompatibility.INSTALL_TIMEOUT_SECONDS, onLine, taskId, dependencyId = dependencyId)
            val text = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
            if (dependencyId != null && dependencyCancelRequested.contains(dependencyId)) return "cancelled" to text
            return if (result.exitCode == 0) "installed" to text else "failed" to text
        }
        return "unavailable" to "RUNTIME_PACKAGE_MANAGER_UNAVAILABLE: $depType is not supported on Android fallback"
    }

    private fun verifyRootfsPythonImport(importName: String, distName: String, target: File, taskId: Long?): Pair<Boolean, String> {
        val guestTarget = "/host-files/deps/python/${DependencyStorage.PYTHON_VERSION}/site-packages"
        val safeDist = distName.takeIf { Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}").matches(it) }.orEmpty()
        val command = AndroidLinuxRuntime.guestCommand(
            appContext,
            appContext.filesDir,
            listOf(
                "/usr/bin/env",
                "PYTHONPATH=$guestTarget",
                "DAIDAI_VERIFY_IMPORT=$importName",
                "DAIDAI_VERIFY_DIST=$safeDist",
                "/usr/bin/python3",
                "-c",
                LocalTaskFallbackSemantics.PYTHON_IMPORT_VERIFY_SCRIPT,
            ),
        ) ?: return false to "ROOTFS_PYTHON_UNAVAILABLE"
        val result = runLocalProcess(command, target, JSONArray().put("Verifying rootfs Python import: $importName"), 30, taskId = taskId)
        val text = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
        return (result.exitCode == 0 && text.contains("PYTHON_IMPORT_OK")) to text
    }

    private fun npmLifecycleEnvironment(): Map<String, String> = mapOf(
        "NPM_CONFIG_IGNORE_SCRIPTS" to "false",
        "npm_config_ignore_scripts" to "false",
    )

    private fun textOf(result: LocalScriptResult): String =
        (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }

    private fun installRootfsBuildToolchain(onLine: ((String) -> Unit)?, taskId: Long?, dependencyId: Long? = null): Boolean {
        val command = AndroidLinuxRuntime.guestCommand(
            appContext,
            appContext.filesDir,
            AndroidLinuxRuntime.nativeBuildToolchainCommand(appContext),
        ) ?: return false
        onLine?.invoke("Installing rootfs native build toolchain")
        return runLocalProcess(
            command,
            appContext.filesDir,
            JSONArray().put("Installing rootfs native build toolchain"),
            ScriptCompatibility.INSTALL_TIMEOUT_SECONDS,
            onLine,
            taskId,
            dependencyId = dependencyId,
        ).exitCode == 0
    }

    private fun dependencyLog(id: Long): NanoHTTPD.Response {
        val row = readableDatabase.query(
            "dependencies",
            arrayOf("status", "log"),
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use {
            if (!it.moveToFirst()) null else it.string("status") to it.string("log")
        } ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "依赖不存在")
        val status = row.first
        // The app renders every `data:` frame verbatim, so replay the log as plain lines, each
        // tagged with a stable id: the SSE client drops ids it already rendered, which keeps
        // reconnects (this fallback streams fixed-length snapshots) free of duplicated lines.
        val payload = StringBuilder()
        var index = 0
        for (line in row.second.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            if (line.isEmpty()) continue
            payload.append("id: ").append(index++).append('\n')
            payload.append("data: ").append(line).append("\n\n")
        }
        // A finished install reports its terminal status; an install still in flight must ask for
        // a reconnect instead, because the app maps the raw status to a finished install and would
        // otherwise report success while the package is still being built.
        payload.append("event: done\n")
        payload.append("data: ").append(
            if (dependencyStatusInFlight(status)) "reconnect" else status,
        ).append("\n\n")
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "text/event-stream; charset=utf-8",
            payload.toString()
        ).apply { addHeader("Cache-Control", "no-cache") }
    }

    private fun dependencyStatus(id: Long): NanoHTTPD.Response {
        return readableDatabase.query(
            "dependencies",
            arrayOf("id", "status", "log"),
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use error(NanoHTTPD.Response.Status.NOT_FOUND, "依赖不存在")
            ok(
                JSONObject().put(
                    "data",
                    JSONObject()
                        .put("id", cursor.long("id"))
                        .put("status", cursor.string("status"))
                        .put("log", cursor.string("log"))
                )
            )
        }
    }

    private fun cancelDependency(id: Long): NanoHTTPD.Response {
        val status = readableDatabase.query(
            "dependencies",
            arrayOf("status"),
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "依赖不存在")
            cursor.string("status")
        }
        if (!dependencyStatusInFlight(status)) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "当前依赖任务未在处理中")
        }
        dependencyCancelRequested.add(id)
        dependencyProcesses[id]?.let(::terminateTaskProcess)
        updateDependencyRecord(id, "cancelled", "Dependency operation cancelled", "")
        return ok(JSONObject().put("message", "取消请求已提交").put("data", JSONObject().put("id", id).put("status", "cancelled")))
    }

    private fun updateDependencyStatus(id: Long, status: String, log: String): NanoHTTPD.Response {
        val values = ContentValues().apply {
            put("status", status)
            put("log", log)
            put("updated_at", Instant.now().toString())
        }
        writableDatabase.update("dependencies", values, "id = ?", arrayOf(id.toString()))
        return ok(JSONObject().put("data", JSONObject().put("id", id).put("status", status)))
    }

    private fun deleteDependencies(json: JSONObject): NanoHTTPD.Response {
        val ids = json.optJSONArray("ids") ?: JSONArray()
        val statuses = JSONArray()
        for (index in 0 until ids.length()) {
            val id = ids.optLong(index)
            val record = readableDatabase.query("dependencies", arrayOf("name", "type"), "id = ?", arrayOf(id.toString()), null, null, null).use { cursor ->
                if (cursor.moveToFirst()) cursor.string("name") to cursor.string("type") else null
            }
            if (record == null) continue
            val operationId = newOperationId("dep", id)
            insertOperation(operationId, "dependency")
            scheduleDependencyUninstall(id, record.second, record.first, operationId)
            statuses.put(JSONObject().put("id", id).put("status", "uninstalling").put("operation_id", operationId))
        }
        return ok(JSONObject().put("data", JSONObject().put("ids", ids).put("statuses", statuses)))
    }

    private fun deleteDependency(id: Long): NanoHTTPD.Response {
        val record = readableDatabase.query("dependencies", arrayOf("name", "type"), "id=?", arrayOf(id.toString()), null, null, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.string("name") to cursor.string("type") else null
        } ?: return error(NanoHTTPD.Response.Status.NOT_FOUND, "依赖不存在")
        val operationId = newOperationId("dep", id)
        insertOperation(operationId, "dependency")
        scheduleDependencyUninstall(id, record.second, record.first, operationId)
        return ok(JSONObject().put("message", "卸载任务已启动").put("data", JSONObject().put("id", id).put("status", "uninstalling").put("operation_id", operationId)))
    }

    private fun scheduleDependencyUninstall(dependencyId: Long, depType: String, name: String, operationId: String) {
        dependencyCancelRequested.remove(dependencyId)
        dependencyExecutor.execute {
            val result = try {
                uninstallDependencyForFallback(depType, name, dependencyId)
            } catch (error: Throwable) {
                false to "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            }
            if (dependencyCancelRequested.remove(dependencyId)) {
                updateDependencyRecord(dependencyId, "cancelled", "Dependency operation cancelled", "")
                finishOperation(operationId, "cancelled", 130, "DEPENDENCY_CANCELED")
                return@execute
            }
            if (dependencyCancelRequested.remove(dependencyId)) {
                updateDependencyRecord(dependencyId, "cancelled", "Dependency operation cancelled", "")
                finishOperation(operationId, "cancelled", 130, "DEPENDENCY_CANCELED")
                return@execute
            }
            if (result.first) {
                writableDatabase.delete("dependencies", "id = ?", arrayOf(dependencyId.toString()))
                finishOperation(operationId, "success", 0, null)
            } else {
                updateDependencyRecord(dependencyId, "failed", result.second.ifBlank { "物理卸载失败" }.take(2000), "")
                finishOperation(operationId, "failed", 1, "UNINSTALL_FAILED")
            }
        }
    }

    private fun uninstallDependencyForFallback(depType: String, name: String, dependencyId: Long? = null): Pair<Boolean, String> {
        val normalized = DependencyStorage.normalizedName(depType, name)
        val runtimeVersion = if (depType == "python") DependencyStorage.PYTHON_VERSION else DependencyStorage.NODE_VERSION
        return DependencyStorage.withInstallLock(depType, name, runtimeVersion) {
            val command = when (depType) {
                "python" -> {
                    if (!AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/pip3")) {
                        return@withInstallLock false to "Packaged rootfs Python runtime is not ready"
                    }
                    val guestTarget = "/host-files/deps/python/${DependencyStorage.PYTHON_VERSION}/site-packages"
                    AndroidLinuxRuntime.guestCommand(appContext, appContext.filesDir, listOf("/usr/bin/env", "PYTHONPATH=$guestTarget", "PIP_TARGET=$guestTarget", "/usr/bin/pip3", "uninstall", "--break-system-packages", "-y", "--", normalized))
                        ?: return@withInstallLock false to "Rootfs Python runtime is not ready"
                }
                "nodejs" -> {
                    if (!AndroidLinuxRuntime.guestRuntimeAvailable(appContext, "/usr/bin/npm")) {
                        return@withInstallLock false to "Packaged rootfs Node.js runtime is not ready"
                    }
                    AndroidLinuxRuntime.guestCommand(appContext, appContext.filesDir, listOf("/usr/bin/npm", "uninstall", "--ignore-scripts", "--prefix", "/host-files/deps/nodejs", "--", normalized))
                        ?: return@withInstallLock false to "Rootfs Node runtime is not ready"
                }
                else -> return@withInstallLock false to "Physical uninstall is unavailable for $depType"
            }
            val workingDir = if (depType == "python") DependencyStorage.pythonSitePackages(appContext.filesDir) else File(appContext.filesDir, "deps/nodejs").also(DependencyStorage::ensureNodePackageManifest)
            val result = runLocalProcess(command, workingDir.apply { mkdirs() }, JSONArray(), ScriptCompatibility.INSTALL_TIMEOUT_SECONDS, dependencyId = dependencyId)
            val log = (0 until result.logs.length()).joinToString("\n") { result.logs.optString(it) }
            (result.exitCode == 0) to log
        }
    }

    private fun reinstallDependency(id: Long): NanoHTTPD.Response {
        val record = readableDatabase.query("dependencies", arrayOf("name", "type"), "id = ?", arrayOf(id.toString()), null, null, null).use { cursor ->
            if (!cursor.moveToFirst()) return error(NanoHTTPD.Response.Status.NOT_FOUND, "依赖不存在")
            cursor.string("name") to cursor.string("type")
        }
        val depType = normalizeDependencyType(record.second)
        if (depType == null) {
            val message = "UNSUPPORTED_DEPENDENCY_TYPE: ${record.second} cannot be installed on Android fallback"
            updateDependencyRecord(id, "failed", message, "")
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, message)
        }
        val result = installDependencyForFallback(depType, record.first)
        val status = if (result.first == "installed") "installed" else "failed"
        val version = when (depType) {
            "python" -> queryPipInstalledPackages()[DependencyStorage.normalizedName("python", record.first)].orEmpty()
            else -> queryNpmInstalledPackages()[DependencyStorage.normalizedName("nodejs", record.first)].orEmpty()
        }
        updateDependencyRecord(id, status, result.second, version)
        return ok(JSONObject().put("data", JSONObject().put("id", id).put("status", status).put("version", version)))
    }

    private fun updateDependencyRecord(id: Long, status: String, log: String, version: String) {
        writableDatabase.update("dependencies", ContentValues().apply {
            put("status", status); put("log", log); put("version", version); put("updated_at", Instant.now().toString())
        }, "id = ?", arrayOf(id.toString()))
    }

    private fun reinstallDependencies(json: JSONObject): NanoHTTPD.Response {
        val ids = json.optJSONArray("ids") ?: JSONArray()
        val statuses = JSONArray()
        for (index in 0 until ids.length()) {
            val id = ids.optLong(index)
            reinstallDependency(id)
            val status = readableDatabase.query("dependencies", arrayOf("status"), "id = ?", arrayOf(id.toString()), null, null, null).use { cursor ->
                if (cursor.moveToFirst()) cursor.string("status") else "failed"
            }
            statuses.put(JSONObject().put("id", id).put("status", status))
        }
        return ok(JSONObject().put("data", JSONObject().put("ids", ids).put("statuses", statuses)))
    }

    private fun pythonRuntimes(): NanoHTTPD.Response = ok(
        JSONObject()
            .put("default_version", DependencyStorage.PYTHON_VERSION)
            .put(
                "data",
                JSONArray().put(
                    JSONObject()
                        .put("version", DependencyStorage.PYTHON_VERSION)
                        .put("label", "Python ${DependencyStorage.PYTHON_VERSION}")
                        .put("default", true)
                        .put("available", true)
                        .put("venv_healthy", true)
                        .put("message", "Android 本地兼容运行时可用")
                )
            )
    )

    private fun envGroups(): NanoHTTPD.Response {
        val unique = linkedSetOf<String>()
        val rows = envRows()
        for (index in 0 until rows.length()) {
            val groups = rows.getJSONObject(index).optJSONArray("groups") ?: continue
            for (groupIndex in 0 until groups.length()) unique += groups.optString(groupIndex)
        }
        return ok(JSONObject().put("data", JSONArray(unique.toList())))
    }

    // ===== v2.1.1 补齐:任务标签/分组计数、变量名列表、系统角标、用户偏好、MCP、通知渠道别名 =====

    private fun taskLabelCounts(): NanoHTTPD.Response {
        val counts = mutableMapOf<String, Int>()
        try {
            readableDatabase.rawQuery(
                "SELECT labels FROM tasks WHERE labels IS NOT NULL AND labels != '' AND labels != '[]'",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val raw = cursor.getString(0) ?: continue
                    try {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            val label = arr.optString(i)
                            if (label.isBlank() || label.startsWith("分组:") || label.startsWith("subscription:")) continue
                            counts[label] = (counts[label] ?: 0) + 1
                        }
                    } catch (_: org.json.JSONException) { }
                }
            }
        } catch (_: Exception) { }
        val data = JSONArray()
        counts.entries.sortedBy { it.key }.forEach { (name, count) ->
            data.put(JSONObject().put("name", name).put("count", count))
        }
        return ok(JSONObject().put("data", data))
    }

    private fun taskGroupCounts(): NanoHTTPD.Response {
        val counts = mutableMapOf<String, Int>()
        try {
            readableDatabase.rawQuery(
                "SELECT labels FROM tasks WHERE labels LIKE ?",
                arrayOf("%分组:%")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val raw = cursor.getString(0) ?: continue
                    try {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            val label = arr.optString(i)
                            if (label.startsWith("分组:")) {
                                val name = label.removePrefix("分组:")
                                if (name.isNotBlank()) counts[name] = (counts[name] ?: 0) + 1
                            }
                        }
                    } catch (_: org.json.JSONException) { }
                }
            }
        } catch (_: Exception) { }
        val data = JSONArray()
        counts.entries.sortedBy { it.key }.forEach { (name, count) ->
            data.put(JSONObject().put("name", name).put("count", count))
        }
        return ok(JSONObject().put("data", data))
    }

    private fun envNameCounts(): NanoHTTPD.Response {
        val data = JSONArray()
        try {
            readableDatabase.rawQuery(
                "SELECT name, COUNT(*) AS cnt FROM envs WHERE name != '' GROUP BY name ORDER BY name ASC",
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    data.put(JSONObject().put("name", cursor.getString(0)).put("count", cursor.getInt(1)))
                }
            }
        } catch (_: Exception) { }
        return ok(JSONObject().put("data", data))
    }

    fun serveSystemBadges(): NanoHTTPD.Response {
        val db = readableDatabase
        val tasksRunning = try {
            db.rawQuery("SELECT COUNT(*) FROM tasks WHERE status = 2", null).use { it.moveToFirst(); it.getLong(0) }
        } catch (_: Exception) { 0L }
        // 侧栏角标的「今日失败数」同样按面板时区切日，与仪表盘的 today_logs 口径保持一致。
        val today = java.time.LocalDate.now(panelZone()).atStartOfDay(panelZone()).toString()
        val logsFailedToday = try {
            db.rawQuery("SELECT COUNT(*) FROM task_logs_local WHERE created_at >= ? AND status = 1", arrayOf(today)).use { it.moveToFirst(); it.getLong(0) }
        } catch (_: Exception) { 0L }
        val subsFailed = try {
            db.rawQuery("SELECT COUNT(*) FROM local_subscriptions WHERE status = 1", null).use { it.moveToFirst(); it.getLong(0) }
        } catch (_: Exception) { 0L }
        val depsFailed = try {
            db.rawQuery("SELECT COUNT(*) FROM local_dependencies WHERE status = 'failed'", null).use { it.moveToFirst(); it.getLong(0) }
        } catch (_: Exception) { 0L }
        val depsInstalling = try {
            db.rawQuery("SELECT COUNT(*) FROM local_dependencies WHERE status = 'installing'", null).use { it.moveToFirst(); it.getLong(0) }
        } catch (_: Exception) { 0L }
        return ok(JSONObject().put("data", JSONObject()
            .put("tasks_running", tasksRunning)
            .put("logs_failed_today", logsFailedToday)
            .put("subs_failed", subsFailed)
            .put("deps_failed", depsFailed)
            .put("deps_installing", depsInstalling)))
    }

    private fun ensureUserPreferencesTable() {
        writableDatabase.execSQL(
            "CREATE TABLE IF NOT EXISTS user_preferences (user_id INTEGER PRIMARY KEY, preferences TEXT NOT NULL DEFAULT '{}')"
        )
    }

    private fun getUserPreferences(userId: Long): NanoHTTPD.Response {
        ensureUserPreferencesTable()
        val stored = try {
            readableDatabase.rawQuery(
                "SELECT preferences FROM user_preferences WHERE user_id = ?",
                arrayOf(userId.toString())
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        } catch (_: Exception) { null }
        val payload = if (stored != null) {
            try { JSONObject(stored) } catch (_: Exception) { JSONObject() }
        } else {
            JSONObject()
        }
        return ok(JSONObject().put("data", payload))
    }

    private fun updateUserPreferences(userId: Long, requestBody: JSONObject): NanoHTTPD.Response {
        ensureUserPreferencesTable()
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO user_preferences (user_id, preferences) VALUES (?, ?)",
            arrayOf(userId.toString(), requestBody.toString())
        )
        return ok(JSONObject().put("message", "更新成功"))
    }

    fun serveNotificationChannelsList(): NanoHTTPD.Response {
        return ok(JSONObject().put("data", notificationRows()))
    }

    // ===== 内置 MCP 服务（与 Go 侧 handler/mcp.go + mcptools 对齐）=====

    /** MCP 总开关：未开启时所有 MCP 请求一律 403，文案与服务端逐字一致。 */
    internal fun mcpEnabled(): Boolean = configBool(MCP_ENABLED_KEY, false)

    /** 写入档开关（运行/停止任务、改环境变量、管理脚本、拉订阅等）。 */
    internal fun mcpAllowMutations(): Boolean = configBool(MCP_ALLOW_MUTATIONS_KEY, false)

    /** 执行代码档开关；必须与写入档同时为真才生效（单独打开没有意义）。 */
    internal fun mcpAllowExec(): Boolean = configBool(MCP_ALLOW_EXEC_KEY, false)

    /** initialize 响应里的 serverInfo.version。 */
    internal fun mcpServerVersion(): String = installedVersionName()

    /**
     * 用开放 API 应用的 app_key:app_secret 换一枚内部回放用的应用令牌。
     *
     * 与 Go 侧 `authenticateMCPBasic` 同口径：应用必须存在、启用、且 scopes 显式含 `mcp`。
     * 失败返回 null（调用方回 401/403），成功返回令牌串。
     */
    internal fun mcpIssueAppTokenByCredentials(appKey: String, appSecret: String): String? {
        val row = readableDatabase.query(
            "open_api_apps", arrayOf("id", "secret", "enabled", "scopes"), "app_key = ?", arrayOf(appKey), null, null, null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) null
            else Triple(cursor.long("id"), cursor.string("secret"), cursor.int("enabled") == 1) to cursor.string("scopes")
        } ?: return null
        if (!secretsEqual(row.first.second, appSecret)) return null
        if (!row.first.third) return null
        if (!McpProtocol.scopesAllowMcp(row.second)) return null
        return issueOpenApiTokenForApp(row.first.first)
    }

    /**
     * 已有应用令牌是否可用于 MCP。
     *
     * 与管理端同一套判定：令牌必须属于「已启用、且 scopes 显式含 mcp」的应用。
     * 管理员去掉 mcp 勾选后旧令牌立即失效——这里按数据库里应用的当前 scopes 判定，不看令牌签发时的快照。
     */
    internal fun mcpAppTokenAllowed(token: String): Boolean {
        val row = readableDatabase.rawQuery(
            "SELECT a.id, a.enabled, a.scopes, t.expires_at FROM open_api_tokens t " +
                "JOIN open_api_apps a ON a.id = t.app_id WHERE t.access_token = ?",
            arrayOf(token),
        ).use { cursor ->
            if (!cursor.moveToFirst()) null
            else Quad(cursor.long("id"), cursor.int("enabled") == 1, cursor.string("scopes"), cursor.string("expires_at"))
        } ?: return false
        if (!row.second) return false
        if (!McpProtocol.scopesAllowMcp(row.third)) return false
        val expires = runCatching { Instant.parse(row.fourth) }.getOrNull() ?: return false
        return expires.isAfter(Instant.now())
    }

    /**
     * 在进程内把一次调用回放到面板自己的接口上。
     *
     * 与 Go 侧 `handler/mcp_dispatch.go` 同地位：不绕过任何鉴权，走的就是 [serve] 这条路径，
     * 所以开放 API 的 scope 校验、速率限制、调用审计全部照旧生效。
     *
     * 返回 `HTTP 状态码 to 响应体`。
     */
    internal fun mcpReplay(
        method: String,
        apiPath: String,
        authorization: String,
        body: String?,
        contentType: String,
    ): Pair<Int, String> {
        val headers = HashMap<String, String>()
        headers["authorization"] = authorization
        headers["host"] = "127.0.0.1"
        headers["origin"] = endpointProvider().trimEnd('/')
        if (contentType.isNotEmpty()) headers["content-type"] = contentType
        val session = ReplaySession(method.uppercase(), "/api/v1" + apiPath, headers, body ?: "")
        val response = try {
            dispatchReplay(session)
        } catch (error: Exception) {
            return 500 to JSONObject().put("error", error.message ?: error.javaClass.simpleName).toString()
        }
        val text = readResponseText(response)
        return statusCodeOf(response) to text
    }

    /**
     * 按路径把回放请求分派给对应的 handler——与 [LocalPanelHttpServer] 的分派口径一致，
     * 所以回放走的就是正常请求那条路，鉴权与审计不会被跳过。
     */
    private fun dispatchReplay(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val uri = session.uri
        val api = normalizeApiPath(uri)
        return when {
            api.startsWith("/api/tasks") -> serveTasks(session)
            api.startsWith("/api/logs") -> serveLogs(session)
            api.startsWith("/api/envs") -> serveEnvs(session)
            api.startsWith("/api/scripts") -> serveScripts(session)
            api.startsWith("/api/subscriptions") -> serveSubscriptions(session)
            api.startsWith("/api/deps") -> serveDependencies(session)
            api.startsWith("/api/notifications") -> serveNotifications(session)
            api.startsWith("/api/open-api") -> serveOpenApiToken(session)
            api.startsWith("/api/configs") -> serveConfigs(session)
            api.startsWith("/api/system/dashboard") -> serveDashboard(session)
            api.startsWith("/api/system/stats") -> ok(serveDashboardStats())
            api.startsWith("/api/system/backups") || api.startsWith("/api/system/backup") ||
                api.startsWith("/api/system/restore") -> serveBackup(session)
            api.startsWith("/api/system/info") || api.startsWith("/api/system/machine-code") ->
                ok(
                    JSONObject().put(
                        "data",
                        JSONObject()
                            .put("mode", "android_local")
                            .put("version", installedVersionName())
                            .put("hostname", android.os.Build.MODEL ?: "android")
                            .put("os", "Android ${android.os.Build.VERSION.RELEASE}")
                            .put("arch", AndroidLinuxRuntime.currentAbi()),
                    ),
                )
            else -> error(NanoHTTPD.Response.Status.NOT_FOUND, "回放接口不存在：$api")
        }
    }

    private class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    /**
     * 只读 MCP 回放用的最小 IHTTPSession 实现：带方法、URI、头与已读好的请求体。
     *
     * ⚠️ parms 必须真的从 query 串解析出来：面板里大量 handler 是
     * `scriptContent(session.parms["path"].orEmpty())` 这样直接读 parms 的
     * （NanoHTTPD 在真实请求里会替它解析好）。回放时如果给空表，
     * 这些接口会一律报「脚本路径不能为空」。
     */
    private class ReplaySession(
        private val httpMethod: String,
        private val requestUri: String,
        private val requestHeaders: MutableMap<String, String>,
        private val rawBody: String,
    ) : NanoHTTPD.IHTTPSession {
        private val queryParms: MutableMap<String, String> =
            LocalPanelStore.parseReplayQuery(requestUri.substringAfter('?', ""))
        private val queryParameters: MutableMap<String, MutableList<String>> =
            queryParms.entries.groupBy({ it.key }, { it.value })
                .mapValues { (_, values) -> values.toMutableList() }
                .toMutableMap()

        override fun execute() = Unit
        override fun getCookies(): fi.iki.elonen.NanoHTTPD.CookieHandler? = null
        override fun getHeaders(): MutableMap<String, String> = requestHeaders
        override fun getInputStream(): java.io.InputStream = rawBody.byteInputStream(Charsets.UTF_8)
        override fun getMethod(): NanoHTTPD.Method = runCatching { NanoHTTPD.Method.valueOf(httpMethod) }
            .getOrDefault(NanoHTTPD.Method.GET)
        override fun getParms(): MutableMap<String, String> = queryParms
        override fun getParameters(): MutableMap<String, MutableList<String>> = queryParameters
        override fun getQueryParameterString(): String = requestUri.substringAfter('?', "")
        // 真实 NanoHTTPD 会把 query 从 uri 里剥掉、只把路径给 handler：
        // 面板的路由普遍写成 `normalizedUri == "/scripts/versions"` 这种精确比较，
        // 回放时若把 `?path=x` 留在 uri 里，这些路由会全部落到「接口尚未实现」。
        override fun getUri(): String = requestUri.substringBefore('?')
        override fun parseBody(files: MutableMap<String, String>) {
            files["postData"] = rawBody
        }
        override fun getRemoteIpAddress(): String = "127.0.0.1"
        override fun getRemoteHostName(): String = "127.0.0.1"
    }

    /** 把 NanoHTTPD 响应体读成字符串（MCP 回放要把它们再解析一遍）。 */
    private fun readResponseText(response: NanoHTTPD.Response): String = runCatching {
        val stream = response.data ?: return ""
        stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }.getOrDefault("")

    /** 取 NanoHTTPD 响应的 HTTP 状态码（getStatus 返回的是 IStatus 接口）。 */
    private fun statusCodeOf(response: NanoHTTPD.Response): Int = runCatching {
        response.status.requestStatus
    }.getOrDefault(200)

    fun serveMcp(): NanoHTTPD.Response {
        // 真实实现见 McpEndpoint（JSON-RPC + 三档工具 + 开放 API 鉴权）。
        // 这里保留兜底：McpEndpoint 未被挂上时明确报错，而不是假装「未开启」骗用户去设置里找。
        return error(
            NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
            "MCP 端点未初始化",
        )
    }

    private fun normalizeGroups(json: JSONObject): JSONArray {
        val groups = json.optJSONArray("groups")
        if (groups != null) return groups
        return JSONArray(
            json.optString("group")
                .split(',')
                .map(String::trim)
                .filter(String::isNotEmpty)
        )
    }

    private fun delete(table: String, id: Long): NanoHTTPD.Response {
        if (writableDatabase.delete(table, "id = ?", arrayOf(id.toString())) != 1) return error(NanoHTTPD.Response.Status.NOT_FOUND, "记录不存在")
        return ok(JSONObject().put("data", JSONObject().put("id", id)))
    }

    private fun body(session: NanoHTTPD.IHTTPSession): JSONObject {
        val raw = readUtf8JsonBody(session) ?: run {
            val files = HashMap<String, String>()
            try { session.parseBody(files) } catch (_: Exception) {}
            when {
                files["postData"] != null -> files["postData"].orEmpty()
                files["content"] != null -> runCatching { File(files.getValue("content")).readText() }.getOrDefault("")
                else -> ""
            }.trim()
        }
        return if (raw.isEmpty()) JSONObject() else JSONObject(raw)
    }

    private fun bodyOrUploadedJson(session: NanoHTTPD.IHTTPSession): JSONObject {
        val raw = readUtf8JsonBody(session) ?: run {
            val files = HashMap<String, String>()
            try { session.parseBody(files) } catch (_: Exception) {}
            when {
                files["file"] != null -> runCatching { File(files.getValue("file")).readText() }.getOrDefault("")
                files["content"] != null -> runCatching { File(files.getValue("content")).readText() }.getOrDefault("")
                files["postData"] != null -> files["postData"].orEmpty()
                else -> ""
            }.trim()
        }
        return if (raw.isEmpty()) JSONObject() else JSONObject(raw)
    }

    private fun paginated(name: String, rows: JSONArray): NanoHTTPD.Response = ok(
        JSONObject()
            .put("data", rows)
            .put("total", rows.length())
            .put("page", 1)
            .put("page_size", rows.length())
            .put("resource", name)
    )

    private fun ok(json: JSONObject): NanoHTTPD.Response = NanoHTTPD.newFixedLengthResponse(
        NanoHTTPD.Response.Status.OK,
        "application/json; charset=utf-8",
        json.toString()
    )

    private fun created(json: JSONObject): NanoHTTPD.Response = NanoHTTPD.newFixedLengthResponse(
        NanoHTTPD.Response.Status.CREATED,
        "application/json; charset=utf-8",
        json.toString()
    )

    private fun ok(json: JSONArray): NanoHTTPD.Response = NanoHTTPD.newFixedLengthResponse(
        NanoHTTPD.Response.Status.OK,
        "application/json; charset=utf-8",
        json.toString()
    )

    private fun error(status: NanoHTTPD.Response.Status, message: String, extra: JSONObject = JSONObject()): NanoHTTPD.Response {
        val payload = JSONObject().put("error", message)
        val extraKeys = extra.keys()
        while (extraKeys.hasNext()) {
            val key = extraKeys.next().toString()
            payload.put(key, extra.get(key))
        }
        return NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", payload.toString())
    }

    private fun newOperationId(kind: String, refId: Long): String =
        "${kind}_${refId}_${System.currentTimeMillis()}_${operationIdCounter.incrementAndGet()}"

    private fun operationsDatabase(): SQLiteDatabase? {
        synchronized(operationsDatabaseLock) {
            operationsDatabaseHandle?.takeIf { it.isOpen }?.let { return it }
            return runCatching {
                val file = File(appContext.filesDir, "local-panel/daidai.db")
                file.parentFile?.mkdirs()
                SQLiteDatabase.openOrCreateDatabase(file, null).also { db ->
                    db.execSQL(
                        """CREATE TABLE IF NOT EXISTS operations (
                            id TEXT NOT NULL UNIQUE,
                            kind TEXT NOT NULL,
                            state TEXT NOT NULL,
                            phase TEXT,
                            progress REAL NOT NULL DEFAULT 0,
                            exit_code INTEGER,
                            error_code TEXT,
                            started_at TEXT,
                            ended_at TEXT,
                            log_cursor INTEGER NOT NULL DEFAULT 0,
                            sequence INTEGER PRIMARY KEY AUTOINCREMENT
                        )"""
                    )
                    operationsDatabaseHandle = db
                }
            }.getOrNull()
        }
    }

    private fun insertOperation(id: String, kind: String) {
        val db = operationsDatabase() ?: return
        synchronized(operationsDatabaseLock) {
            runCatching {
                val now = Instant.now().toString()
                db.insertWithOnConflict("operations", null, ContentValues().apply {
                    put("id", id)
                    put("kind", kind)
                    put("state", "running")
                    put("phase", "running")
                    put("progress", 0.0)
                    putNull("exit_code")
                    putNull("error_code")
                    put("started_at", now)
                    putNull("ended_at")
                    put("log_cursor", 0L)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    private fun finishOperation(id: String, state: String, exitCode: Int?, errorCode: String?) {
        val db = operationsDatabase() ?: return
        synchronized(operationsDatabaseLock) {
            runCatching {
                db.update(
                    "operations",
                    ContentValues().apply {
                        put("state", state)
                        put("phase", state)
                        put("progress", 1.0)
                        if (exitCode == null) putNull("exit_code") else put("exit_code", exitCode)
                        if (errorCode == null) putNull("error_code") else put("error_code", errorCode)
                        put("ended_at", Instant.now().toString())
                    },
                    "id = ? AND state = ?",
                    arrayOf(id, "running")
                )
            }
        }
    }

    private fun finalizeTaskOperation(id: Long, result: LocalScriptResult) {
        val operationId = taskRunOperationIds.remove(id) ?: return
        val state = when (result.status.trim().lowercase()) {
            "success" -> "success"
            "aborted", "stopped" -> "aborted"
            else -> "failed"
        }
        finishOperation(operationId, state, result.exitCode, if (state == "success") null else result.status)
    }

    private fun initializeAdmin(json: JSONObject): NanoHTTPD.Response {
        val username = json.optString("username").trim()
        val password = json.optString("password")
        if (username.length < 2 || password.length < 6) {
            return error(NanoHTTPD.Response.Status.BAD_REQUEST, "用户名至少 2 位，密码至少 6 位")
        }
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val now = Instant.now().toString()
        val values = ContentValues().apply {
            put("username", username)
            put("password_hash", hashPassword(password, salt))
            put("password_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("created_at", now)
            put("updated_at", now)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (count(db, "local_users") > 0) return error(NanoHTTPD.Response.Status.CONFLICT, "本地管理员已经初始化")
            values.put("role", "admin")
            values.put("enabled", 1)
            db.insertOrThrow("local_users", null, values)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ok(JSONObject().put("message", "initialized"))
    }

    private fun checkLoginLock(ip: String, username: String): Boolean {
        val cursor = readableDatabase.query(
            "security_login_attempts",
            arrayOf("count", "expires_at"),
            "ip = ? AND username = ?",
            arrayOf(ip, username),
            null, null, null
        )
        return cursor.use {
            if (!it.moveToFirst()) return@use false
            val count = it.getInt(0)
            if (count < MAX_LOGIN_ATTEMPTS) return@use false
            val expires = runCatching { Instant.parse(it.getString(1)) }.getOrNull() ?: return@use false
            expires.isAfter(Instant.now())
        }
    }

    private fun recordFailedLogin(ip: String, username: String): Int {
        val now = Instant.now()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertWithOnConflict("security_login_attempts", null, ContentValues().apply {
                put("ip", ip); put("username", username); put("count", 0); put("locked_at", "")
                put("expires_at", now.plusSeconds(LOGIN_LOCK_DURATION_SECONDS).toString())
                put("created_at", now.toString()); put("updated_at", now.toString())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.execSQL("UPDATE security_login_attempts SET count=count+1,updated_at=? WHERE ip=? AND username=?", arrayOf(now.toString(), ip, username))
            val count = db.query("security_login_attempts", arrayOf("count"), "ip=? AND username=?", arrayOf(ip, username), null, null, null).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
            if (count >= MAX_LOGIN_ATTEMPTS) {
                db.update("security_login_attempts", ContentValues().apply {
                    put("locked_at", now.toString())
                    put("expires_at", now.plusSeconds(LOGIN_LOCK_DURATION_SECONDS * (count - MAX_LOGIN_ATTEMPTS + 1)).toString())
                }, "ip=? AND username=?", arrayOf(ip, username))
            }
            db.setTransactionSuccessful()
            return count
        } finally {
            db.endTransaction()
        }
    }

    private fun clearLoginAttempts(ip: String, username: String) {
        writableDatabase.delete("security_login_attempts", "ip = ? AND username = ?", arrayOf(ip, username))
    }

    private fun login(session: NanoHTTPD.IHTTPSession, json: JSONObject): NanoHTTPD.Response {
        val username = json.optString("username").trim()
        val password = json.optString("password")
        val ip = requestIp(session)
        if (checkLoginLock(ip, username)) {
            // 用 429 而不是 401：401 在这条路径上代表「账号或密码不对」，客户端会据此
            // 提示用户重输密码；被锁定其实是「先别试了」，两者必须能区分。
            // 与 Go 面板「请求过于频繁」的限流口径保持一致（那边也是 429）。
            return error(
                NanoHTTPD.Response.Status.TOO_MANY_REQUESTS,
                "登录失败次数过多，请稍后再试",
                JSONObject().put("code", "login_locked").put("retry_after_seconds", LOGIN_LOCK_DURATION_SECONDS),
            )
        }
        val cursor = readableDatabase.query(
            "local_users",
            arrayOf("id", "password_hash", "password_salt", "enabled"),
            "username = ?",
            arrayOf(username),
            null,
            null,
            null
        )
        val user = cursor.use {
            if (!it.moveToFirst()) null
            else {
                val salt = Base64.decode(it.string("password_salt"), Base64.NO_WRAP)
                Pair(it.long("id"), it.int("enabled") != 0 && hashPassword(password, salt) == it.string("password_hash"))
            }
        }
        val valid = user?.second == true
        val now = Instant.now().toString()
        if (!valid) {
            writableDatabase.insert("security_login_logs", null, ContentValues().apply { put("username", username); put("ip", ip); put("status", 1); put("message", "用户名或密码错误"); put("client_name", clientName(session)); put("user_agent", session.headers["user-agent"].orEmpty()); put("created_at", now) })
            recordFailedLogin(ip, username)
            return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "用户名或密码错误")
        }
        val totp = twoFaRecord(user!!.first)
        if (totp?.enabled == true) {
            val totpCode = json.optString("totp_code", json.optString("totp")).trim()
            if (totpCode.isEmpty()) {
                return error(
                    NanoHTTPD.Response.Status.UNAUTHORIZED,
                    "请输入两步验证码",
                    JSONObject().put("code", "two_factor_required").put("two_factor_required", true),
                )
            }
            if (!Totp.validate(totp.secret, totpCode)) {
                writableDatabase.insert("security_login_logs", null, ContentValues().apply { put("username", username); put("ip", ip); put("status", 1); put("message", "两步验证码错误"); put("client_name", clientName(session)); put("user_agent", session.headers["user-agent"].orEmpty()); put("created_at", now) })
                recordFailedLogin(ip, username)
                return error(
                    NanoHTTPD.Response.Status.UNAUTHORIZED,
                    "两步验证码错误",
                    JSONObject().put("code", "invalid_totp").put("two_factor_required", true),
                )
            }
        }
        writableDatabase.insert("security_login_logs", null, ContentValues().apply { put("username", username); put("ip", ip); put("status", 0); put("message", "登录成功"); put("client_name", clientName(session)); put("user_agent", session.headers["user-agent"].orEmpty()); put("created_at", now) })
        clearLoginAttempts(ip, username)
        val accessToken = randomToken()
        val refreshToken = randomToken()
        val values = ContentValues().apply {
            put("user_id", user!!.first)
            put("access_token", accessToken)
            put("refresh_token", refreshToken)
            put("expires_at", Instant.now().plusSeconds(ACCESS_TOKEN_TTL_SECONDS).toString())
            put("refresh_expires_at", Instant.now().plusSeconds(REFRESH_TOKEN_TTL_SECONDS).toString())
            put("updated_at", Instant.now().toString())
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow("local_sessions", null, values)
            db.insertOrThrow("security_sessions", null, ContentValues().apply { put("user_id", user.first); put("username", username); put("access_token", accessToken); put("ip", requestIp(session)); put("client_name", clientName(session)); put("user_agent", session.headers["user-agent"].orEmpty()); put("created_at", now); put("expires_at", Instant.now().plusSeconds(ACCESS_TOKEN_TTL_SECONDS).toString()) })
            db.insert("security_audit_logs", null, ContentValues().apply { put("username", username); put("ip", requestIp(session)); put("action", "auth.login"); put("detail", "登录成功"); put("created_at", now) })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ok(JSONObject().put("message", "登录成功").put("access_token", accessToken).put("refresh_token", refreshToken).put("user", userJson(user.first)))
    }

    private fun listSponsors(): NanoHTTPD.Response {
        val now = System.currentTimeMillis()
        cachedSponsors?.takeIf { now - cachedSponsorsAtMillis < 10 * 60 * 1000L }?.let { return ok(JSONObject().put("data", it)) }
        return try {
            val connection = java.net.URL("https://dumblist.linzixuan.top/").openConnection() as HttpURLConnection
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.setRequestProperty("User-Agent", "daidai-android-local")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            connection.disconnect()
            val parsed = JSONObject(body)
            val sponsors = parsed.optJSONArray("sponsors") ?: JSONArray()
            val summary = JSONObject()
                .put("sponsors", sponsors)
                .put("count", parsed.optInt("count", sponsors.length()))
                .put("total_amount", parsed.optDouble("total_amount", 0.0))
                .put("updated_at", parsed.opt("updated_at") ?: JSONObject.NULL)
                .put("unavailable", false)
            cachedSponsors = summary
            cachedSponsorsAtMillis = now
            ok(JSONObject().put("data", summary))
        } catch (error: Exception) {
            ok(
                JSONObject().put(
                    "data",
                    JSONObject()
                        .put("sponsors", JSONArray())
                        .put("count", 0)
                        .put("total_amount", 0)
                        .put("updated_at", JSONObject.NULL)
                        .put("unavailable", true)
                        .put("message", error.message ?: error.javaClass.simpleName),
                ),
            )
        }
    }

    private fun issueScriptAccessToken(): String? {
        val user = readableDatabase.rawQuery(
            "SELECT id, username FROM local_users WHERE enabled=1 ORDER BY CASE role WHEN 'admin' THEN 0 ELSE 1 END, id LIMIT 1",
            null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.long("id") to cursor.string("username")
        } ?: return null
        val accessToken = randomToken()
        val refreshToken = randomToken()
        val now = Instant.now()
        val expires = now.plusSeconds(SCRIPT_TOKEN_TTL_SECONDS).toString()
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.insertOrThrow(
                "local_sessions",
                null,
                ContentValues().apply {
                    put("user_id", user.first)
                    put("access_token", accessToken)
                    put("refresh_token", refreshToken)
                    put("expires_at", expires)
                    put("refresh_expires_at", expires)
                    put("updated_at", now.toString())
                },
            )
            db.insertOrThrow(
                "security_sessions",
                null,
                ContentValues().apply {
                    put("user_id", user.first)
                    put("username", user.second)
                    put("access_token", accessToken)
                    put("ip", "127.0.0.1")
                    put("client_name", "script-run")
                    put("user_agent", "daidai-android-script")
                    put("created_at", now.toString())
                    put("expires_at", expires)
                },
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return accessToken
    }

    private fun scriptTokenEnv(token: String?): Map<String, String> {
        if (token.isNullOrBlank()) return emptyMap()
        return mapOf("DAIDAI_TOKEN" to token, "DAIDAI_NOTIFY_TOKEN" to token)
    }

    private fun revokeAccessToken(token: String?, action: String) {
        if (token == null) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("security_sessions", "access_token=?", arrayOf(token))
            db.delete("local_sessions", "access_token=?", arrayOf(token))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun refresh(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val refreshToken = bearerToken(session)
            ?: return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "缺少刷新凭据")
        val now = Instant.now()
        val accessToken = randomToken()
        val newRefreshToken = randomToken()
        val values = ContentValues().apply {
            put("access_token", accessToken)
            put("refresh_token", newRefreshToken)
            put("expires_at", now.plusSeconds(ACCESS_TOKEN_TTL_SECONDS).toString())
            put("refresh_expires_at", now.plusSeconds(REFRESH_TOKEN_TTL_SECONDS).toString())
            put("updated_at", now.toString())
        }
        val db = writableDatabase
        var rotated = false
        db.beginTransaction()
        try {
            val oldAccessToken = db.rawQuery(
                "SELECT s.access_token FROM local_sessions s JOIN local_users u ON u.id=s.user_id WHERE s.refresh_token=? AND s.refresh_expires_at>? AND u.enabled=1",
                arrayOf(refreshToken, now.toString()),
            ).use { if (it.moveToFirst()) it.getString(0) else null }
            if (oldAccessToken != null && db.update(
                    "local_sessions", values,
                    "refresh_token=? AND refresh_expires_at>?",
                    arrayOf(refreshToken, now.toString()),
                ) == 1
            ) {
                val securityChanged = db.update("security_sessions", ContentValues().apply {
                    put("access_token", accessToken)
                    put("expires_at", now.plusSeconds(ACCESS_TOKEN_TTL_SECONDS).toString())
                }, "access_token=?", arrayOf(oldAccessToken))
                if (securityChanged == 1) {
                    db.setTransactionSuccessful()
                    rotated = true
                }
            }
        } finally {
            db.endTransaction()
        }
        if (!rotated) return error(NanoHTTPD.Response.Status.UNAUTHORIZED, "刷新凭据已失效或已过期")
        return ok(JSONObject().put("access_token", accessToken).put("refresh_token", newRefreshToken))
    }

    private fun userJson(userId: Long): JSONObject {
        val payload = readableDatabase.rawQuery(
            "SELECT id, username, role, enabled, avatar_url, created_at, updated_at FROM local_users WHERE id=?",
            arrayOf(userId.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use JSONObject()
            JSONObject()
                .put("id", cursor.long("id"))
                .put("username", cursor.string("username"))
                .put("role", cursor.string("role"))
                .put("enabled", cursor.getInt(cursor.getColumnIndexOrThrow("enabled")) != 0)
                .put("avatar_url", cursor.string("avatar_url"))
                .put("created_at", cursor.string("created_at"))
                .put("updated_at", cursor.string("updated_at"))
        }
        if (payload.has("username")) {
            payload.put("last_login_at", lastLoginAtValue(payload.optString("username")))
        }
        return payload
    }

    private fun authenticated(
        session: NanoHTTPD.IHTTPSession,
        action: (Long) -> NanoHTTPD.Response
    ): NanoHTTPD.Response = currentUser(session)?.let { action(it.id) }
        ?: error(NanoHTTPD.Response.Status.UNAUTHORIZED, "本地会话已失效")

    private fun bearerToken(session: NanoHTTPD.IHTTPSession): String? {
        val value = session.headers["authorization"]?.trim().orEmpty()
        if (!value.startsWith("Bearer ", ignoreCase = true)) return null
        return value.substringAfter(' ').trim().takeIf(String::isNotEmpty)
    }

    private fun hashPassword(password: String, salt: ByteArray): String {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec)
            .encoded
        spec.clearPassword()
        return Base64.encodeToString(hash, Base64.NO_WRAP)
    }

    private fun randomToken(): String {
        val bytes = ByteArray(32).also(SecureRandom()::nextBytes)
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    private fun count(db: SQLiteDatabase, table: String, selection: String? = null): Int {
        val query = "SELECT COUNT(*) FROM $table${if (selection == null) "" else " WHERE $selection"}"
        return db.rawQuery(query, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun countTaskLogs(start: Instant, end: Instant, status: Int? = null): Long {
        val statusClause = if (status == null) "" else " AND status=?"
        val args = mutableListOf(start.toString(), end.toString()).apply {
            if (status != null) add(status.toString())
        }
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM task_logs_local WHERE created_at>=? AND created_at<?$statusClause",
            args.toTypedArray(),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
    }

    private fun queryRows(
        sql: String,
        args: Array<String> = emptyArray(),
        convert: (Cursor) -> JSONObject
    ): JSONArray {
        val result = JSONArray()
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) result.put(convert(cursor))
        }
        return result
    }

    private fun lastLoginAtValue(username: String): Any {
        if (username.isBlank()) return JSONObject.NULL
        return readableDatabase.rawQuery(
            "SELECT created_at FROM security_login_logs WHERE username=? AND status=0 ORDER BY id DESC LIMIT 1",
            arrayOf(username),
        ).use { cursor ->
            if (!cursor.moveToFirst()) JSONObject.NULL
            else cursor.string("created_at").ifBlank { JSONObject.NULL }
        }
    }

    private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column)) ?: ""
    private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))
    private fun Cursor.int(column: String): Int = getInt(getColumnIndexOrThrow(column))
    private fun Cursor.double(column: String): Double = getDouble(getColumnIndexOrThrow(column))
    override fun close() {
        terminalSessions.close()
        scriptProcesses.values.forEach(::terminateTaskProcess)
        taskProcesses.values.forEach(::terminateTaskProcess)
        dependencyProcesses.values.forEach(::terminateTaskProcess)
        scriptProcesses.clear()
        taskProcesses.clear()
        dependencyProcesses.clear()
        dependencyCancelRequested.clear()
        scriptRunExecutor.shutdownNow()
        taskRunExecutor.shutdownNow()
        runningTaskIds.clear()
        taskAbortRequested.clear()
        taskRunLogIds.clear()
        taskRunCursors.clear()
        taskRunLocks.clear()
        taskFinalizedIds.clear()
        taskRunLogsMemory.clear()
        taskRunLogCharacters.clear()
        taskRunPendingPersistence.clear()
        taskRunStartedAt.clear()
        scriptRunLogsMemory.clear()
        scriptRunLogCharacters.clear()
        scriptRunPendingPersistence.clear()
        scriptRunLocks.clear()
        super.close()
    }

}
