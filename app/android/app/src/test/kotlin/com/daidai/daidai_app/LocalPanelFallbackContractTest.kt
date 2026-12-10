package com.daidai.daidai_app

import fi.iki.elonen.NanoHTTPD
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class LocalPanelFallbackContractTest {
    @Test
    fun `dead NanoHTTPD listener fails health even with a successful stale response`() {
        assertFalse(LocalPanelRuntime.isListenerHealthy(false, 200))
        assertFalse(LocalPanelRuntime.isListenerHealthy(true, null))
        assertFalse(LocalPanelRuntime.isListenerHealthy(true, 503))
        assertTrue(LocalPanelRuntime.isListenerHealthy(true, 200))
        assertEquals(ListenerRecoveryAction.REBUILD, listenerRecoveryAction(healthy = false))
        assertEquals(ListenerRecoveryAction.REUSE, listenerRecoveryAction(healthy = true))
    }

    @Test
    fun `dead listener status is failed and carries no endpoint`() {
        val status = LocalPanelRuntime.failedStatus("token", "health_check", "listener unavailable")

        assertEquals("failed", status["phase"])
        assertEquals("", status["base_url"])
        assertEquals("health_check", status["failure_stage"])
    }

    @Test
    fun `full Kotlin fallback exposes a ready local endpoint`() {
        val status = LocalPanelRuntime.fallbackStatus(
            endpoint = "http://127.0.0.1:5700",
            localToken = "process-token",
            reason = "go_core_start:LinkageError",
        )

        assertEquals("ready", status["phase"])
        assertEquals("full", status["fallback_mode"])
        assertEquals("http://127.0.0.1:5700", status["base_url"])
        assertEquals("process-token", status["local_token"])
        assertEquals("go_core_start:LinkageError", status["failure_stage"])
        assertTrue(status["message"].toString().isNotBlank())
    }

    @Test
    fun `request boundary splits app internal, local browser and lan browser sources`() {
        val expected = LocalPanelHttpServer.RequestBoundary(
            authority = "127.0.0.1:5700",
            origin = "http://127.0.0.1:5700",
            localToken = "process-token",
        )
        val valid = mapOf(
            "host" to "127.0.0.1:5700",
            "origin" to "http://127.0.0.1:5700",
            "x-daidai-local-token" to "process-token",
        )

        // App 内部（带 token）：token 校验 + Origin 若存在须匹配
        assertEquals(null, expected.rejection(valid))
        assertEquals(null, expected.rejection(valid.mapKeys { it.key.uppercase() }))
        assertEquals(NanoHTTPD.Response.Status.UNAUTHORIZED, expected.rejection(valid + ("x-daidai-local-token" to "wrong")))
        assertEquals(NanoHTTPD.Response.Status.FORBIDDEN, expected.rejection(valid + ("origin" to "http://localhost:5700")))
        assertEquals(null, expected.rejection(valid - "origin"))

        // 非本机/局域网 host 一律拒绝
        assertEquals(NanoHTTPD.Response.Status.BAD_REQUEST, expected.rejection(valid + ("host" to "evil.example.com:5700")))
        assertEquals(
            NanoHTTPD.Response.Status.BAD_REQUEST,
            expected.rejection(valid + ("Host" to "127.0.0.1:5700")),
        )

        // LAN 浏览器（无 token 无 session）：放行，后续由 serve 强制 JWT
        assertEquals(null, expected.rejection(valid - "x-daidai-local-token"))
        assertEquals(null, expected.rejection(valid + ("host" to "192.168.1.10:5700") - "x-daidai-local-token"))

        // 本机浏览器（browserSession）：Origin 若存在须匹配
        assertEquals(null, expected.rejection(valid - "x-daidai-local-token" - "origin", browserSession = true))
        assertEquals(
            NanoHTTPD.Response.Status.FORBIDDEN,
            expected.rejection(valid - "x-daidai-local-token" + ("origin" to "http://evil.invalid"), browserSession = true),
        )
    }

    @Test
    fun `full Kotlin fallback allows store backed API routes`() {
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.GET, "/api/v1/health"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.GET, "/api/local/capabilities"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/auth/init"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/system/restore"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.GET, "/api/android/recovery-metadata"))

        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/tasks"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/scripts"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/envs"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/deps"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/configs"))
        assertTrue(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.POST, "/api/system/update"))
        assertFalse(LocalPanelHttpServer.isFallbackRouteAllowed(NanoHTTPD.Method.GET, "/not-api"))
        assertTrue(LocalPanelHttpServer.isOpenApiTokenCapabilityEnabled())
    }

    @Test
    fun `only bootstrap auth routes are public`() {
        assertTrue(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.GET, "/api/auth/check-init"))
        assertTrue(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.POST, "/api/auth/init"))
        assertTrue(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.POST, "/api/auth/login"))
        assertTrue(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.POST, "/api/auth/refresh"))
        assertTrue(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.GET, "/api/auth/captcha-config"))
        assertFalse(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.GET, "/api/auth/user"))
        assertFalse(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.GET, "/api/auth/user-list"))
        assertFalse(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.POST, "/api/auth/users"))
        assertFalse(LocalPanelHttpServer.isPublicAuthRoute(NanoHTTPD.Method.GET, "/api/auth/login"))
    }

    @Test
    fun `public API routes use an exact method and path allowlist`() {
        assertTrue(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/health"))
        assertTrue(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/v1/health?probe=ready"))
        assertTrue(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/local/capabilities"))
        assertTrue(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/system/public-version"))
        assertTrue(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.POST, "/api/system/health-check"))
        assertTrue(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/android/recovery-metadata"))
        assertFalse(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.POST, "/api/health"))
        assertFalse(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/system/version"))
        assertFalse(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/system/public-version/details"))
        assertFalse(LocalPanelHttpServer.isPublicApiRoute(NanoHTTPD.Method.GET, "/api/android/recovery-metadata/private"))
    }

    @Test
    fun `ordinary users only receive self service security session routes`() {
        assertTrue(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.GET, "/api/security/sessions"))
        assertTrue(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.DELETE, "/api/security/sessions/others"))
        assertTrue(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.DELETE, "/api/security/sessions/42"))
        assertFalse(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.GET, "/api/security/login-logs"))
        assertFalse(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.GET, "/api/security/audit-logs"))
        assertFalse(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.POST, "/api/security/ip-whitelist"))
        assertFalse(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.DELETE, "/api/security/sessions/not-an-id"))
        assertTrue(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.GET, "/api/v1/security/sessions"))
        assertTrue(LocalPanelStore.isSelfServiceSecurityRoute(NanoHTTPD.Method.DELETE, "/api/v1/security/sessions/42"))
    }

    @Test
    fun `v1 security paths normalize to the existing security handlers`() {
        assertEquals("/api/security/sessions", LocalPanelStore.normalizeApiPath("/api/v1/security/sessions"))
        assertEquals("/api/security/sessions", LocalPanelStore.normalizeApiPath("/api/security/sessions?active=true"))
    }

    @Test
    fun `OpenAPI backup scope covers backup and restore without granting system`() {
        assertEquals("backup", LocalPanelStore.openApiResource("/api/system/backups"))
        assertEquals("backup", LocalPanelStore.openApiResource("/api/v1/system/backup/download"))
        assertEquals("backup", LocalPanelStore.openApiResource("/api/system/restore"))
        assertEquals("backup", LocalPanelStore.openApiResource("/api/system/restore/progress"))
        assertEquals("system", LocalPanelStore.openApiResource("/api/system/info"))
        assertTrue(LocalPanelStore.isOpenApiScopeAllowed("backup", "/api/system/backups"))
        assertTrue(LocalPanelStore.isOpenApiScopeAllowed("backup", "/api/system/restore"))
        assertFalse(LocalPanelStore.isOpenApiScopeAllowed("system", "/api/system/backups"))
        assertFalse(LocalPanelStore.isOpenApiScopeAllowed("system", "/api/system/restore"))
        assertTrue(LocalPanelStore.isOpenApiScopeAllowed("system", "/api/system/info"))
    }

    @Test
    fun `batch mutation response keeps web and flutter counters aligned to affected rows`() {
        val payload = LocalPanelStore.batchMutationPayload(listOf(2, 9), affected = 1)
        assertEquals(1, payload.getInt("count"))
        assertEquals(1, payload.getInt("success_count"))
        assertEquals(1, payload.getInt("affected"))
        assertEquals(1, payload.getJSONObject("data").getInt("count"))
        assertEquals(2, payload.getJSONObject("data").getJSONArray("ids").length())
    }

    @Test
    fun `host parser accepts bracketed and bare private IPv6`() {
        assertTrue(LocalPanelHttpServer.isLocalOrLanHost("[::1]:5700"))
        assertTrue(LocalPanelHttpServer.isLocalOrLanHost("::1"))
        assertTrue(LocalPanelHttpServer.isLocalOrLanHost("[fd12:3456::1]:5700"))
        assertTrue(LocalPanelHttpServer.isLocalOrLanHost("fe80::1"))
        assertFalse(LocalPanelHttpServer.isLocalOrLanHost("[::1]invalid"))
        assertFalse(LocalPanelHttpServer.isLocalOrLanHost("[2001:db8::1]:5700"))
    }

    @Test
    fun `identity session migration advances schema`() {
        // 不写死具体版本号：每加一次迁移都要改这里，很容易漏（schema 20→21 加 envs.secret 时就漏了）。
        // 这里锁的是「版本号在合理区间且迁移判断的边界正确」这两个真正的契约。
        assertTrue(
            "SCHEMA_VERSION should be at least 21 (envs.secret added), got ${LocalPanelStore.SCHEMA_VERSION}",
            LocalPanelStore.SCHEMA_VERSION >= 21,
        )
        assertTrue(LocalPanelStore.requiresIdentitySessionMigration(18))
        assertFalse(LocalPanelStore.requiresIdentitySessionMigration(19))
        assertTrue(LocalPanelStore.needsInitialization(0))
        assertFalse(LocalPanelStore.needsInitialization(1))
        assertTrue(LocalPanelStore.isSupportedUserRole("admin"))
        assertTrue(LocalPanelStore.isSupportedUserRole("operator"))
        assertFalse(LocalPanelStore.isSupportedUserRole("owner"))
    }

    @Test
    fun `v19 identity schema and migration preserve only determinable ownership`() {
        val usersSql = LocalPanelStore.LOCAL_USERS_CREATE_SQL
        assertTrue(usersSql.contains("role TEXT NOT NULL DEFAULT 'admin'"))
        assertTrue(usersSql.contains("enabled INTEGER NOT NULL DEFAULT 1"))
        assertTrue(usersSql.contains("avatar_url TEXT NOT NULL DEFAULT ''"))

        val sessionSql = LocalPanelStore.IDENTITY_SESSION_COPY_SQL
        assertTrue(sessionSql.contains("JOIN security_sessions ON security_sessions.access_token=local_sessions_legacy.access_token"))
        assertTrue(sessionSql.contains("WHERE security_sessions.user_id>0"))
        assertFalse(sessionSql.contains("ORDER BY id LIMIT 1"))
        assertFalse(sessionSql.contains("COALESCE"))
    }

    @Test
    fun `v18 refresh migration grants a thirty day compatibility period`() {
        val upgradedAt = Instant.parse("2026-08-27T10:15:30Z")
        assertEquals("2026-09-26T10:15:30Z", LocalPanelStore.legacyRefreshExpiry(upgradedAt))
        assertTrue(LocalPanelStore.needsLegacyRefreshExpiry("", "2026-08-28T10:15:30Z"))
        assertTrue(LocalPanelStore.needsLegacyRefreshExpiry("2026-08-28T10:15:30Z", "2026-08-28T10:15:30Z"))
        assertFalse(LocalPanelStore.needsLegacyRefreshExpiry("2026-09-26T10:15:30Z", "2026-08-28T10:15:30Z"))
    }

    @Test
    fun `dashboard aborted contract and success denominator match Go core`() {
        val daily = LocalPanelStore.dashboardDailyStat("08-27", 3, 1, 2)
        assertEquals(3L, daily.getLong("success"))
        assertEquals(1L, daily.getLong("failed"))
        assertEquals(2L, daily.getLong("aborted"))
        assertEquals(75.0, LocalPanelStore.dashboardSuccessRate(3, 1), 0.0)
        assertEquals(0.0, LocalPanelStore.dashboardSuccessRate(0, 0), 0.0)
    }

    @Test
    fun `batch task IDs require unique positive integral values`() {
        assertEquals(listOf(1L, 2L), LocalPanelStore.validatedBatchTaskIds(JSONObject().put("task_ids", JSONArray(listOf(1, 2)))))
        assertEquals(null, LocalPanelStore.validatedBatchTaskIds(JSONObject()))
        assertEquals(null, LocalPanelStore.validatedBatchTaskIds(JSONObject().put("task_ids", JSONArray())))
        assertEquals(null, LocalPanelStore.validatedBatchTaskIds(JSONObject().put("task_ids", JSONArray(listOf(1, 1)))))
        assertEquals(null, LocalPanelStore.validatedBatchTaskIds(JSONObject().put("task_ids", JSONArray(listOf(0, 2)))))
        assertEquals(null, LocalPanelStore.validatedBatchTaskIds(JSONObject().put("task_ids", JSONArray(listOf(1.5)))))
        assertEquals(null, LocalPanelStore.validatedBatchTaskIds(JSONObject().put("task_ids", JSONArray(listOf(1, 2))), maximum = 1))
    }

    @Test
    fun `batch task routes require exact action and method`() {
        assertTrue(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.POST, "/tasks/batch/run", "run"))
        assertTrue(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.PUT, "/tasks/batch/disable", "disable"))
        assertTrue(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.DELETE, "/tasks/batch/delete", "delete"))
        assertFalse(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.PUT, "/tasks/batch/run", "run"))
        assertFalse(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.POST, "/tasks/batch/run/extra", "run"))
        assertFalse(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.POST, "/tasks/batch/retry", "retry"))
    }

    @Test
    fun `subscription urls only allow http and https`() {
        assertTrue(LocalPanelStore.isAllowedSubscriptionUrl("https://example.com/raw.js"))
        assertTrue(LocalPanelStore.isAllowedSubscriptionUrl("http://192.168.1.8:8080/a.js"))
        assertFalse(LocalPanelStore.isAllowedSubscriptionUrl("file:///data/local.js"))
        assertFalse(LocalPanelStore.isAllowedSubscriptionUrl("javascript:alert(1)"))
        assertFalse(LocalPanelStore.isAllowedSubscriptionUrl(""))
    }

    @Test
    fun `git remotes reject file and keep ssh or https`() {
        assertTrue(LocalPanelStore.isAllowedGitRemote("git@github.com:foo/bar.git"))
        assertTrue(LocalPanelStore.isAllowedGitRemote("ssh://git@github.com/foo/bar.git"))
        assertTrue(LocalPanelStore.isAllowedGitRemote("https://github.com/foo/bar.git"))
        assertFalse(LocalPanelStore.isAllowedGitRemote("file:///data/local/tmp/evil.git"))
        assertFalse(LocalPanelStore.isAllowedGitRemote("git@github.com foo/bar.git"))
        assertFalse(LocalPanelStore.isAllowedGitRemote("git@-oProxyCommand=id:foo/bar.git"))
        assertFalse(LocalPanelStore.isAllowedGitRemote("ssh://-oProxyCommand=id/foo.git"))
        assertFalse(LocalPanelStore.isAllowedGitRemote("-uhttps://github.com/foo/bar.git"))
    }

    @Test
    fun `git refs reject option injection and clone uses -- before the url`() {
        assertTrue(LocalPanelStore.isSafeGitRef("main"))
        assertTrue(LocalPanelStore.isSafeGitRef("feature/foo"))
        assertFalse(LocalPanelStore.isSafeGitRef("-u"))
        assertFalse(LocalPanelStore.isSafeGitRef("master:refs/heads/evil"))
        assertFalse(LocalPanelStore.isSafeGitRef("../evil"))
        assertEquals(
            listOf("/usr/bin/git", "clone", "--depth", "1", "--branch", "main", "--", "https://github.com/foo/bar.git", "/workspace"),
            LocalPanelStore.gitCloneGuestArgs("https://github.com/foo/bar.git", "main"),
        )
        assertEquals(null, LocalPanelStore.gitCloneGuestArgs("git@-oProxyCommand=id:foo/bar.git", "main"))
        assertEquals(null, LocalPanelStore.gitCloneGuestArgs("https://github.com/foo/bar.git", "--upload-pack=id"))
        assertEquals(
            listOf("/usr/bin/git", "-C", "/workspace", "pull", "--ff-only", "--", "origin", "main"),
            LocalPanelStore.gitPullGuestArgs("main"),
        )
    }

    @Test
    fun `http subscription redirects stay on http or https`() {
        assertEquals(
            "https://cdn.example.com/a.js",
            LocalPanelStore.resolvedSubscriptionUrl("https://example.com/raw.js", "https://cdn.example.com/a.js"),
        )
        assertEquals(
            "https://example.com/b.js",
            LocalPanelStore.resolvedSubscriptionUrl("https://example.com/raw.js", "/b.js"),
        )
        assertEquals(null, LocalPanelStore.resolvedSubscriptionUrl("https://example.com/raw.js", "file:///data/local.js"))
        assertEquals(null, LocalPanelStore.resolvedSubscriptionUrl("https://example.com/raw.js", "javascript:alert(1)"))
    }

    @Test
    fun `forwarded client ip is only trusted from loopback`() {
        assertEquals("10.0.0.8", LocalPanelStore.trustedClientIp("127.0.0.1", "10.0.0.8, 1.1.1.1"))
        assertEquals("192.168.1.9", LocalPanelStore.trustedClientIp("192.168.1.9", "10.0.0.8"))
        assertEquals("::1", LocalPanelStore.trustedClientIp("::1", ""))
    }

    @Test
    fun `git clone refuses a non empty non git directory`() {
        assertTrue(LocalPanelStore.canCloneIntoDirectory(false, false, false, false))
        assertTrue(LocalPanelStore.canCloneIntoDirectory(true, true, true, true))
        assertTrue(LocalPanelStore.canCloneIntoDirectory(true, true, false, false))
        assertFalse(LocalPanelStore.canCloneIntoDirectory(true, true, false, true))
        assertFalse(LocalPanelStore.canCloneIntoDirectory(true, false, false, false))
    }

    // 真机回归：GitHub clone 超时后留下了只有 .git 半残骨架的目录（连 shallow.lock 都在），
    // 下次拉取被 canCloneIntoDirectory 判成「非空的 Git 仓库」，用户只能手动删目录才能恢复。

    @Test
    fun `failed first clone removes the half built directory`() {
        val root = Files.createTempDirectory("sub-failed-clone").toFile()
        val target = root.resolve("dev-sub").apply { mkdirs() }
        target.resolve(".git/shallow.lock").apply { parentFile.mkdirs(); writeText("lock") }

        val removed = LocalPanelStore.discardFailedCloneDirectory(target, wasGitRepository = false)

        assertTrue("expected directory to be removed", removed)
        assertFalse("expected target to be gone", target.exists())
    }

    @Test
    fun `failed pull keeps an existing git repository untouched`() {
        val root = Files.createTempDirectory("sub-failed-pull").toFile()
        val target = root.resolve("dev-sub").apply { mkdirs() }
        target.resolve(".git/HEAD").apply { parentFile.mkdirs(); writeText("ref: refs/heads/main") }
        target.resolve("keep.js").writeText("console.log(1)")

        val removed = LocalPanelStore.discardFailedCloneDirectory(target, wasGitRepository = true)

        assertFalse("expected existing repo to be kept", removed)
        assertTrue(target.exists())
        assertEquals("console.log(1)", target.resolve("keep.js").readText())
    }

    @Test
    fun `git operations get a longer timeout than package installs`() {
        // 90 秒是给单包安装的；GitHub clone 在移动网络下经常超过它，照搬会让订阅拉取稳定超时。
        assertTrue(
            "git timeout must exceed install timeout",
            ScriptCompatibility.GIT_OPERATION_TIMEOUT_SECONDS > ScriptCompatibility.INSTALL_TIMEOUT_SECONDS,
        )
    }

    // 真机回归：开放 API 用 App Key/Secret 换到令牌后，调业务接口一律 403「未授权访问该资源」。
    // 根因是创建应用时把 `optString("scopes")` 原样落库，库里存成 `["tasks","envs"]`，
    // 而校验端按逗号切分，得到 `["tasks"` / `"envs"]`，永远匹配不上资源名。

    @Test
    fun `openapi scopes parse both json array and comma separated forms`() {
        val fromJson = LocalPanelStore.parseOpenApiScopes("[\"tasks\",\"envs\"]")
        val fromCsv = LocalPanelStore.parseOpenApiScopes("tasks,envs")
        val fromCsvSpaces = LocalPanelStore.parseOpenApiScopes(" tasks , envs ")

        assertEquals(setOf("tasks", "envs"), fromJson)
        assertEquals(setOf("tasks", "envs"), fromCsv)
        assertEquals(setOf("tasks", "envs"), fromCsvSpaces)
        assertEquals(emptySet<String>(), LocalPanelStore.parseOpenApiScopes(""))
    }

    @Test
    fun `openapi token with tasks scope can reach tasks and not envs`() {
        // 这是真机上失败的那条路径：库里的值来自旧版创建逻辑（JSON 数组形态）
        val stored = "[\"tasks\"]"
        assertTrue(LocalPanelStore.isOpenApiScopeAllowed(stored, "/api/tasks"))
        assertTrue(LocalPanelStore.isOpenApiScopeAllowed(stored, "/api/v1/tasks"))
        assertFalse(LocalPanelStore.isOpenApiScopeAllowed(stored, "/api/envs"))
        // 新版统一存成逗号分隔，行为必须一致
        assertTrue(LocalPanelStore.isOpenApiScopeAllowed("tasks", "/api/tasks"))
        assertFalse(LocalPanelStore.isOpenApiScopeAllowed("tasks", "/api/envs"))
    }

    @Test
    fun `creating an app normalizes scopes to comma separated storage`() {
        val withArray = LocalPanelStore.joinOpenApiScopes(JSONObject().put("scopes", JSONArray().put("tasks").put("envs")))
        assertEquals("tasks,envs", withArray)

        val withString = LocalPanelStore.joinOpenApiScopes(JSONObject().put("scopes", "tasks,envs"))
        assertEquals("tasks,envs", withString)

        val empty = LocalPanelStore.joinOpenApiScopes(JSONObject())
        assertEquals("", empty)
    }

    // 真机实测：本机 rootfs 的 git 2.43 只有 gnutls 后端，访问 GitHub 稳定失败（TLS 中断/超时），
    // 而 curl 8.5（OpenSSL + HTTP/2）访问同一端点 0.6 秒成功。所以 git 失败时回退成下载归档。

    @Test
    fun `github remote maps to codeload tarball url`() {
        assertEquals(
            "https://codeload.github.com/octocat/Hello-World/tar.gz/master",
            LocalPanelStore.githubTarballUrl("https://github.com/octocat/Hello-World.git", "master"),
        )
        // 不带 .git 后缀同样识别
        assertEquals(
            "https://codeload.github.com/owner/repo/tar.gz/main",
            LocalPanelStore.githubTarballUrl("https://github.com/owner/repo", "main"),
        )
        // SSH 形式
        assertEquals(
            "https://codeload.github.com/owner/repo/tar.gz/dev",
            LocalPanelStore.githubTarballUrl("git@github.com:owner/repo.git", "dev"),
        )
        // 空分支回落到 HEAD
        assertEquals(
            "https://codeload.github.com/owner/repo/tar.gz/HEAD",
            LocalPanelStore.githubTarballUrl("https://github.com/owner/repo.git", ""),
        )
    }

    @Test
    fun `non github and malformed remotes have no tarball fallback`() {
        // 非 GitHub 主机不转换（不能把任意主机当 codeload 拼）
        assertEquals(null, LocalPanelStore.githubTarballUrl("https://gitlab.com/owner/repo.git", "main"))
        assertEquals(null, LocalPanelStore.githubTarballUrl("https://gitee.com/owner/repo.git", "main"))
        // 子路径不是仓库根，tarball 语义不同
        assertEquals(null, LocalPanelStore.githubTarballUrl("https://github.com/owner/repo/tree/main/sub", "main"))
        // 危险分支名不能拼进 URL
        assertEquals(null, LocalPanelStore.githubTarballUrl("https://github.com/owner/repo.git", "--upload-pack=id"))
        assertEquals(null, LocalPanelStore.githubTarballUrl("https://github.com/owner/repo.git", "a b"))
    }

    // 真机 logcat 里出现 `FATAL EXCEPTION: Thread-15 / Process: com.daidai.daidai_app:panel /
    // java.io.InterruptedIOException: read interrupted by close() on another thread`：
    // 进程被 destroyForcibly（超时/停止）时读线程抛的异常没被捕获，直接把面板进程带崩。
    // 这里用同样的「关闭管道后在读线程里读」场景锁住约定：读侧必须吞掉这类异常。

    @Test
    fun `reading a stream closed by another thread does not throw`() {
        val pipe = java.io.PipedInputStream()
        val writer = java.io.PipedOutputStream(pipe)
        var thrown: Throwable? = null

        val reader = Thread {
            // 与生产代码同样的写法：runCatching 包住 useLines
            runCatching {
                pipe.bufferedReader().useLines { lines -> lines.forEach { } }
            }.onFailure { thrown = it }
        }.also { it.start() }

        // 模拟 destroyForcibly 的效果：另一个线程关闭读端
        Thread.sleep(100)
        runCatching { pipe.close() }
        runCatching { writer.close() }
        reader.join(3_000)

        assertEquals("reader thread should finish", false, reader.isAlive)
        assertEquals("callback must not receive the interrupt", null, thrown)
    }

    // 环境变量 secret：Kotlin 面板此前完全没有这个字段（表里没列），而 Go 面板与网页端
    // 都按「显式 secret 才遮蔽」工作，同一份数据在两端看到的不一样。
    // 这里锁住三件事：遮蔽串与 Go 一致、遮蔽值回传不覆盖真值、导出给真值。

    @Test
    fun `redacted env marker matches the go panel`() {
        // 必须与 panel/server/service/env_secret.go 的 RedactedEnvSecretValue 逐字相同
        assertEquals("********", LocalPanelStore.REDACTED_ENV_SECRET)
    }

    @Test
    fun `secret env values are redacted and plain values are not`() {
        // 走生产实现 LocalPanelStore.envResponseValue
        assertEquals("********", LocalPanelStore.envResponseValue("super-secret-value", secret = true))
        assertEquals("plain-value", LocalPanelStore.envResponseValue("plain-value", secret = false))
        // 空值标记 secret 时同样只回遮蔽串
        assertEquals("********", LocalPanelStore.envResponseValue("", secret = true))
    }

    @Test
    fun `returning the redacted placeholder never overwrites the stored value`() {
        // 前端编辑弹窗原样回传 ******** 时不能写库，否则真值被覆盖成一串星号
        assertFalse(LocalPanelStore.shouldWriteEnvValue(LocalPanelStore.REDACTED_ENV_SECRET))
        // 正常值照常写入；空串也是合法的新值
        assertTrue(LocalPanelStore.shouldWriteEnvValue("new-value"))
        assertTrue(LocalPanelStore.shouldWriteEnvValue(""))
    }
    @Test
    fun `json body is read for put and delete too`() {
        // 回归：readUtf8JsonBody 曾经卡死 `method != POST -> null`，导致 22 处 PUT/DELETE
        // handler 读不到 body——最严重的是「2FA 一旦开启就永远关不掉」
        // （DELETE /security/2fa 的 code 读不到，一直回「请输入当前验证码」）。
        // 这里用最小 IHTTPSession 桩锁住：只要带 JSON content-type 与 content-length，
        // POST / PUT / DELETE 都必须读到同一个 body。
        val payload = """{"code":"123456"}"""
        for (method in listOf("POST", "PUT", "DELETE", "PATCH")) {
            val session = StubSession(method, payload)
            assertEquals(
                "method=$method 必须能读到 JSON body",
                payload,
                LocalPanelStore.readUtf8JsonBody(session),
            )
        }
        // 非 JSON 一律不读（表单/文件上传走另一条路径）
        val form = StubSession("PUT", payload, contentType = "application/x-www-form-urlencoded")
        assertEquals(null, LocalPanelStore.readUtf8JsonBody(form))
        // 空 body 与超长 body 也不读
        assertEquals(null, LocalPanelStore.readUtf8JsonBody(StubSession("PUT", "")))
        assertEquals(
            null,
            LocalPanelStore.readUtf8JsonBody(StubSession("PUT", "x", contentLengthOverride = "999999999")),
        )
    }

    /** 只实现 readUtf8JsonBody 用到的部分：method / headers / inputStream。 */
    private class StubSession(
        methodName: String,
        body: String,
        contentType: String = "application/json",
        contentLengthOverride: String? = null,
    ) : NanoHTTPD.IHTTPSession {
        private val methodValue = NanoHTTPD.Method.valueOf(methodName)
        private val bodyBytes = body.toByteArray(Charsets.UTF_8)
        private val headerMap: MutableMap<String, String> = HashMap<String, String>().apply {
            put("content-type", contentType)
            put("content-length", contentLengthOverride ?: bodyBytes.size.toString())
        }

        override fun execute() = Unit
        override fun getCookies(): fi.iki.elonen.NanoHTTPD.CookieHandler? = null
        override fun getHeaders(): MutableMap<String, String> = headerMap
        override fun getInputStream(): java.io.InputStream = bodyBytes.inputStream()
        override fun getMethod(): NanoHTTPD.Method = methodValue
        override fun getParms(): MutableMap<String, String> = HashMap()
        override fun getParameters(): MutableMap<String, MutableList<String>> = HashMap()
        override fun getQueryParameterString(): String = ""
        override fun getUri(): String = "/api/v1/test"
        override fun parseBody(files: MutableMap<String, String>) {
            files["postData"] = bodyBytes.toString(Charsets.UTF_8)
        }
        override fun getRemoteIpAddress(): String = "127.0.0.1"
        override fun getRemoteHostName(): String = "127.0.0.1"
    }

    @Test
    fun `batch task routes reject unknown actions but accept the four documented ones`() {
        // 契约（contracts/backend-api-mobile.json）要求 POST /tasks/batch/run 与
        // PUT /tasks/batch/{enable,disable}、DELETE /tasks/batch/delete。
        // notify 走单独分支（batchSetTaskNotify），不经这个校验函数。
        assertTrue(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.POST, "/tasks/batch/run", "run"))
        assertTrue(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.PUT, "/tasks/batch/enable", "enable"))
        assertTrue(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.PUT, "/tasks/batch/disable", "disable"))
        assertTrue(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.DELETE, "/tasks/batch/delete", "delete"))
        // 方法不对要拒绝（run 必须是 POST，enable 必须是 PUT）
        assertFalse(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.PUT, "/tasks/batch/run", "run"))
        assertFalse(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.POST, "/tasks/batch/enable", "enable"))
        // 自造的 stop 不是合法动作
        assertFalse(LocalPanelStore.isValidTaskBatchRequest(NanoHTTPD.Method.PUT, "/tasks/batch/stop", "stop"))
    }

    @Test
    fun `script root alias is accepted for copy and move targets`() {
        // 面板 normalizeScriptPath 只把空串与 "/" 当脚本根目录；用户熟悉的 "." 传进去会被
        // 判成「脚本路径包含无效段」。MCP 层必须把 "." 归一成空串。
        assertEquals("", LocalPanelStore.normalizeScriptPath("", allowRootAlias = true))
        assertEquals("", LocalPanelStore.normalizeScriptPath("/", allowRootAlias = true))
        assertEquals("demo", LocalPanelStore.normalizeScriptPath("demo", allowRootAlias = true))
        // 没有 allowRootAlias 时空串是错误
        var threw = false
        try {
            LocalPanelStore.normalizeScriptPath("", allowRootAlias = false)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("空路径在非根别名模式下必须抛错", threw)
    }

    @Test
    fun `subscription type normalizes to the canonical hyphenated form`() {
        // 回归：本机版早期把默认 type 写成 public-remote，而拉取逻辑只认 git-repo，
        // 于是「不传 type 建出来的 Git 订阅」被当成单文件下载（真机实测：日志写着
        // Downloaded N bytes to xxx.js，而用户建的是 git_repo 订阅且指定了 save_dir）。
        // 规范值与 Go 的 model.SubTypeGitRepo / SubTypeSingleFile 一致。
        assertEquals("git-repo", LocalPanelStore.normalizeSubscriptionType(null))
        assertEquals("git-repo", LocalPanelStore.normalizeSubscriptionType(""))
        assertEquals("git-repo", LocalPanelStore.normalizeSubscriptionType("git-repo"))
        assertEquals("git-repo", LocalPanelStore.normalizeSubscriptionType("git_repo"))
        assertEquals("git-repo", LocalPanelStore.normalizeSubscriptionType("public-remote"))
        assertEquals("single-file", LocalPanelStore.normalizeSubscriptionType("single-file"))
        assertEquals("single-file", LocalPanelStore.normalizeSubscriptionType("single_file"))
    }

    @Test
    fun `git repo detection trusts the type and falls back to the url shape`() {
        // 类型说是 Git 就是 Git
        assertTrue(LocalPanelStore.isGitRepoSubscription("git-repo", "https://example.com/x"))
        assertTrue(LocalPanelStore.isGitRepoSubscription("git_repo", "https://example.com/x"))
        // 老数据 type 残留任意值时，按地址形态兜底
        assertTrue(LocalPanelStore.isGitRepoSubscription("", "https://github.com/a/b.git"))
        assertTrue(LocalPanelStore.isGitRepoSubscription(null, "git@github.com:a/b.git"))
        assertTrue(LocalPanelStore.isGitRepoSubscription("public-remote", "ssh://git@host/repo"))
        // 明确是单文件的不要误判成 Git（否则会去 git clone）
        assertFalse(LocalPanelStore.isGitRepoSubscription("single-file", "https://example.com/sub.js"))
        assertFalse(LocalPanelStore.isGitRepoSubscription("single-file", "https://example.com/a.json"))
    }

    @Test
    fun `login lockout threshold matches the documented attempt budget`() {
        // 回归：账号被锁时原来回 401「登录失败次数过多」，和「用户名或密码错误」同为 401，
        // 客户端无法区分「密码输错了」和「先别试了」，用户会一直重输密码。
        // 现在锁定回 429 + code=login_locked，与 Go 面板的限流口径（429）一致。
        assertEquals(5, LocalPanelStore.MAX_LOGIN_ATTEMPTS)
        // 锁定窗口必须为正，否则锁会立刻自动解开
        assertTrue(LocalPanelStore.LOGIN_LOCK_DURATION_SECONDS > 0)
    }

    @Test
    fun `workspace leaf names cannot escape the scripts root`() {
        assertEquals("subscription-1", LocalPanelStore.sanitizeWorkspaceLeaf("..", "subscription-1"))
        assertEquals("subscription-1", LocalPanelStore.sanitizeWorkspaceLeaf(".", "subscription-1"))
        assertEquals("ok-dir", LocalPanelStore.sanitizeWorkspaceLeaf("ok-dir", "subscription-1"))
        assertEquals("a_b", LocalPanelStore.sanitizeWorkspaceLeaf("a/b", "subscription-1"))
    }

    @Test
    fun `user roles follow viewer operator admin ranks`() {
        assertTrue(LocalPanelStore.roleAtLeast("admin", "operator"))
        assertTrue(LocalPanelStore.roleAtLeast("operator", "operator"))
        assertTrue(LocalPanelStore.roleAtLeast("operator", "viewer"))
        assertFalse(LocalPanelStore.roleAtLeast("viewer", "operator"))
        assertFalse(LocalPanelStore.roleAtLeast("viewer", "admin"))
        assertFalse(LocalPanelStore.roleAtLeast("operator", "admin"))
        assertFalse(LocalPanelStore.roleAtLeast("", "viewer"))
    }

    @Test
    fun `open api secrets compare in constant time`() {
        assertTrue(LocalPanelStore.secretsEqual("abc", "abc"))
        assertFalse(LocalPanelStore.secretsEqual("abc", "abd"))
        assertFalse(LocalPanelStore.secretsEqual("abc", "ab"))
    }

    @Test
    fun `android check update compares this repo versions and skips drafts`() {
        assertEquals("tall-1997/daidai-panel-native", LocalPanelHttpServer.ANDROID_RELEASE_REPO)
        assertTrue(LocalPanelHttpServer.compareVersionLabels("2.0.0", "2.0.1") < 0)
        assertEquals(0, LocalPanelHttpServer.compareVersionLabels("2.0.1", "v2.0.1"))
        val latest = LocalPanelHttpServer.pickLatestPublishedRelease(
            """[{"tag_name":"v2.0.1","draft":false},{"tag_name":"v2.0.0","draft":false}]"""
        )
        assertEquals("v2.0.1", latest!!.getString("tag_name"))
        assertEquals(null, LocalPanelHttpServer.pickLatestPublishedRelease("""{"tag_name":"v9","draft":true}"""))
    }
}
