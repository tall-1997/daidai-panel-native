package com.daidai.daidai_app

import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP 工具的执行层：把一次工具调用翻译成面板 `/api/v1` 接口调用。
 *
 * 与 Go 侧 `mcptools` 的关键一致点：
 *  - 不直接读写数据库，一律走接口（[McpDispatcher]），这样开放 API 的 scope 校验、
 *    速率限制与调用审计都照旧生效；
 *  - 非 2xx 一律翻译成带面板原始提示的错误（见 [apiError]），错误会以 `isError` 结果返回给 AI；
 *  - 大字段在字段级先截断（日志保留末尾、脚本内容分段读），最后再整体兜底到 64KB。
 */
internal class McpTools(
    private val dispatcher: McpDispatcher,
    private val allowExec: Boolean,
) {
    /** 一次工具调用：返回可以 JSON 序列化的结果，或抛出 [McpToolException] 让调用方包成 isError。 */
    fun execute(name: String, arguments: JSONObject): Any {
        return when (name) {
            // ---- 只读：任务与日志 ----
            "list_tasks" -> listTasks(arguments)
            "get_task" -> getTask(arguments)
            "get_task_log" -> getTaskLog(arguments)
            "list_task_labels" -> listTaskLabels()
            "list_logs" -> listLogs(arguments)
            "get_log" -> getLog(arguments)
            // ---- 只读：环境变量 / 脚本 / 订阅 ----
            "list_envs" -> listEnvs(arguments)
            "list_scripts" -> listScripts(arguments)
            "read_script" -> readScript(arguments)
            "list_script_versions" -> listScriptVersions(arguments)
            "get_script_tree" -> getScriptTree(arguments)
            "export_envs" -> exportEnvs(arguments)
            "list_subscriptions" -> listSubscriptions(arguments)
            "list_backups" -> listBackups()
            // ---- 只读：系统 ----
            "get_system_info" -> getSystemInfo()
            "get_dashboard" -> getDashboard()
            // ---- 写入 ----
            "run_task" -> runTask(arguments)
            "stop_task" -> stopTask(arguments)
            "set_task_enabled" -> setTaskEnabled(arguments)
            "batch_task_action" -> batchTaskAction(arguments)
            "batch_set_task_notify" -> batchSetTaskNotify(arguments)
            "create_env" -> createEnv(arguments)
            "update_env" -> updateEnv(arguments)
            "delete_env" -> deleteEnv(arguments)
            "batch_env_action" -> batchEnvAction(arguments)
            "import_envs" -> importEnvs(arguments)
            "delete_script" -> deleteScript(arguments)
            "rename_script" -> renameScript(arguments)
            "move_script" -> moveScript(arguments)
            "copy_script" -> copyScript(arguments)
            "batch_delete_scripts" -> batchDeleteScripts(arguments)
            "delete_subscription" -> deleteSubscription(arguments)
            "set_subscription_enabled" -> setSubscriptionEnabled(arguments)
            "pull_subscription" -> pullSubscription(arguments)
            "send_notification" -> sendNotification(arguments)
            "create_backup" -> createBackup(arguments)
            // ---- 执行代码（还要 allowExec）----
            "run_code", "run_script", "save_script", "rollback_script",
            "create_task", "update_task", "create_subscription", "update_subscription" ->
                if (!allowExec) {
                    throw McpToolException("工具 $name 属于执行代码档，需要管理员在面板「系统设置 → MCP 服务」开启「允许执行代码类工具」。")
                } else executeExecTool(name, arguments)
            else -> throw McpToolException("未知工具：$name")
        }
    }

    // ---- 只读实现 ----------------------------------------------------------

    private fun listTasks(args: JSONObject): Any {
        val query = linkedMapOf<String, String>()
        args.optString("keyword").trim().takeIf { it.isNotEmpty() }?.let { query["keyword"] = it }
        args.optString("status").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val mapped = TASK_STATUS_ALIASES[raw.lowercase()]
                ?: throw McpToolException("status 只能是 disabled、idle、queued、running（或 0、1、0.5、2），收到 \"$raw\"")
            query["status"] = mapped
        }
        args.optString("label").trim().takeIf { it.isNotEmpty() }?.let { query["label"] = it }
        args.optString("group").trim().takeIf { it.isNotEmpty() }?.let { group ->
            query["filters"] = JSONArray()
                .put(JSONObject().put("field", "group").put("operator", "equals").put("value", group))
                .toString()
        }
        setPageQuery(query, args)
        val result = call("GET", "/tasks", query)
        val items = itemsOf(result).map { item ->
            val out = pickFields(
                item, "id", "name", "command", "cron_expression", "task_type", "labels",
                "is_pinned", "last_run_at", "last_running_time", "next_run_at", "schedule_hint", "env_scope",
            )
            decorateTask(out, item)
            out
        }
        return paginated(result, items)
    }

    private fun getTask(args: JSONObject): Any {
        val id = requireId(args, "id")
        // 面板没有 GET /tasks/:id（APP 也是这样取详情），用列表 all=1 取全量再按 ID 挑。
        val result = call("GET", "/tasks", mapOf("all" to "1"))
        for (item in itemsOf(result)) {
            if (item.optLong("id") == id) {
                // 详情给全量字段，额外补上派生字段（与 Go 侧 taskDetail 一致）
                decorateTask(item, item)
                return item
            }
        }
        throw McpToolException("任务 $id 不存在")
    }

    private fun getTaskLog(args: JSONObject): Any {
        val id = requireId(args, "id")
        val result = call("GET", "/tasks/$id/latest-log", emptyMap())
        return formatLogDetail(result)
    }

    private fun listTaskLabels(): Any {
        // 面板的 GET /tasks/labels 返回 {"data":[{name,count}...]}（包了一层 data），
        // 与 Go 面板的裸数组不同，这里按本机实现的实际形态解析。
        val result = call("GET", "/tasks/labels", emptyMap())
        val array = result.optJSONArray("data") ?: JSONArray()
        val labels = JSONArray()
        for (i in 0 until array.length()) labels.put(array.optJSONObject(i) ?: JSONObject())
        return JSONObject().put("total", labels.length()).put("labels", labels)
    }

    private fun listLogs(args: JSONObject): Any {
        val query = linkedMapOf<String, String>()
        args.optLong("task_id", 0L).takeIf { it > 0 }?.let { query["task_id"] = it.toString() }
        args.optString("status").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val mapped = LOG_STATUS_ALIASES[raw.lowercase()]
                ?: throw McpToolException("status 只能是 success、failed、running、aborted（或 0、1、2、3），收到 \"$raw\"")
            query["status"] = mapped
        }
        args.optString("keyword").trim().takeIf { it.isNotEmpty() }?.let { query["keyword"] = it }
        setPageQuery(query, args)
        val result = call("GET", "/logs", query)
        val items = itemsOf(result).map { item ->
            // env_account 是 conc/desi 多账号运行时这次用的是哪个账号（#191）
            pickFields(
                item, "id", "task_id", "task_name", "status", "status_text", "started_at", "ended_at",
                "duration", "exit_code", "env_account",
            )
        }
        return paginated(result, items)
    }

    private fun getLog(args: JSONObject): Any {
        val id = requireId(args, "id")
        val result = call("GET", "/logs/$id", emptyMap())
        return formatLogDetail(result)
    }

    private fun listEnvs(args: JSONObject): Any {
        val query = linkedMapOf<String, String>()
        args.optString("keyword").trim().takeIf { it.isNotEmpty() }?.let { query["keyword"] = it }
        args.optString("group").trim().takeIf { it.isNotEmpty() }?.let { query["group"] = it }
        if (args.has("enabled") && !args.isNull("enabled")) {
            query["enabled"] = if (args.optBoolean("enabled")) "1" else "0"
        }
        setPageQuery(query, args)
        val result = call("GET", "/envs", query)
        // MCP 从不返回环境变量明文：无论库里是不是 secret，值一律遮蔽。
        val items = itemsOf(result).map { item ->
            pickFields(item, "id", "name", "remarks", "group", "groups", "enabled", "important", "secret")
                .apply {
                    put("value", LocalPanelStore.REDACTED_ENV_SECRET)
                    put("value_masked", true)
                }
        }
        return paginated(result, items).apply {
            put("value_note", "MCP 不返回环境变量明文，需要明文请在面板网页端查看")
        }
    }

    private fun listScripts(args: JSONObject): Any {
        val tree = args.optBoolean("tree", false)
        if (tree) {
            return JSONObject().put("tree", call("GET", "/scripts/tree", emptyMap()).opt("data"))
        }
        val result = call("GET", "/scripts", emptyMap())
        val keyword = args.optString("keyword").trim().lowercase()
        val files = itemsOf(result)
            .filter { keyword.isEmpty() || it.optString("path").lowercase().contains(keyword) }
            .map { pickFields(it, "path", "name", "type", "size", "updated_at") }
        return paginated(result, files)
    }

    private fun readScript(args: JSONObject): Any {
        val path = requireText(args, "path")
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val limit = args.optInt("limit", READ_SCRIPT_CHUNK).coerceIn(1, READ_SCRIPT_CHUNK)
        val result = call("GET", "/scripts/content", mapOf("path" to path))
        val data = objectOf(result)
        if (data.optBoolean("is_binary", false)) {
            return JSONObject()
                .put("path", path)
                .put("is_binary", true)
                .put("note", "二进制文件不返回内容")
        }
        val content = data.optString("content")
        val bytes = content.toByteArray(Charsets.UTF_8)
        val total = bytes.size
        if (offset >= total) {
            return JSONObject()
                .put("path", path).put("total_bytes", total).put("offset", offset)
                .put("next_offset", total).put("truncated", false).put("content", "")
        }
        val end = minOf(offset + limit, total)
        // 分段必须落在 UTF-8 字符边界上，否则客户端拼起来会得到半个字符。
        // 注意 cut 可能等于 total（读到文件末尾），此时不能去读 bytes[cut]——会下标越界。
        var cut = end
        while (cut > offset && cut < total && (bytes[cut].toInt() and 0xC0) == 0x80) cut--
        val chunk = String(bytes, offset, cut - offset, Charsets.UTF_8)
        return JSONObject()
            .put("path", path)
            .put("total_bytes", total)
            .put("offset", offset)
            .put("next_offset", cut)
            .put("truncated", cut < total)
            .put("content", chunk)
    }

    private fun listScriptVersions(args: JSONObject): Any {
        val path = requireText(args, "path")
        val result = call("GET", "/scripts/versions", mapOf("path" to path))
        return JSONObject().put("path", path).put("versions", result.opt("data"))
    }

    private fun getScriptTree(args: JSONObject): Any {
        val query = linkedMapOf<String, String>()
        args.optString("path").trim().takeIf { it.isNotEmpty() }?.let { query["path"] = it }
        args.optInt("max_depth", 0).takeIf { it > 0 }?.let { query["max_depth"] = it.toString() }
        return JSONObject().put("tree", call("GET", "/scripts/tree", query).opt("data"))
    }

    private fun exportEnvs(args: JSONObject): Any {
        val query = linkedMapOf<String, String>()
        val ids = args.optJSONArray("ids")
        if (ids != null && ids.length() > 0) {
            query["ids"] = (0 until ids.length()).joinToString(",") { ids.optLong(it).toString() }
        }
        if (args.optBoolean("enabled_only", false)) query["enabled_only"] = "1"
        return JSONObject()
            .put("data", call("GET", "/envs/export-all", query).opt("data"))
            .put("value_note", "secret 变量的值是遮蔽串，这是刻意的")
    }

    private fun listSubscriptions(args: JSONObject): Any {
        val query = linkedMapOf<String, String>()
        args.optString("keyword").trim().takeIf { it.isNotEmpty() }?.let { query["keyword"] = it }
        args.optString("type").trim().takeIf { it.isNotEmpty() }?.let { query["type"] = it }
        if (args.has("enabled") && !args.isNull("enabled")) {
            query["enabled"] = if (args.optBoolean("enabled")) "1" else "0"
        }
        setPageQuery(query, args)
        val result = call("GET", "/subscriptions", query)
        val items = itemsOf(result).map { item ->
            pickFields(
                item, "id", "name", "url", "type", "enabled", "branch", "schedule", "save_dir",
                "last_sync", "last_pull_at", "status", "whitelist", "blacklist", "auto_add_task",
            )
        }
        return paginated(result, items)
    }

    private fun listBackups(): Any =
        JSONObject().put("data", call("GET", "/system/backups", emptyMap()).opt("data"))

    private fun getSystemInfo(): Any = JSONObject().put("data", objectOf(call("GET", "/system/info", emptyMap())))

    private fun getDashboard(): Any = JSONObject().put("data", objectOf(call("GET", "/system/stats", emptyMap())))

    // ---- 写入实现 ----------------------------------------------------------

    private fun runTask(args: JSONObject): Any {
        val id = requireId(args, "id")
        val body = JSONObject()
        args.optString("args").trim().takeIf { it.isNotEmpty() }?.let { body.put("args", it) }
        return JSONObject().put("data", objectOf(call("PUT", "/tasks/$id/run", emptyMap(), body)))
    }

    private fun stopTask(args: JSONObject): Any {
        val id = requireId(args, "id")
        return JSONObject().put("data", objectOf(call("PUT", "/tasks/$id/stop", emptyMap())))
    }

    private fun setTaskEnabled(args: JSONObject): Any {
        val id = requireId(args, "id")
        if (!args.has("enabled")) throw McpToolException("enabled 必填")
        val action = if (args.optBoolean("enabled")) "enable" else "disable"
        return JSONObject().put("data", objectOf(call("PUT", "/tasks/$id/$action", emptyMap())))
    }

    private fun batchTaskAction(args: JSONObject): Any {
        val ids = requireIds(args, "ids")
        val action = requireText(args, "action")
        // 面板 /tasks/batch/* 的契约（isValidTaskBatchRequest）：
        //   动作只支持 enable / disable / delete / run；
        //   run 是 POST，enable 与 disable 是 PUT，delete 是 DELETE。
        // 请求体字段名是 task_ids（不是 ids）。这里照面板契约发，不要自造 "stop"。
        val method = when (action) {
            "run" -> "POST"
            "enable", "disable" -> "PUT"
            "delete" -> "DELETE"
            else -> throw McpToolException("action 只能是 enable、disable、delete、run，收到 \"$action\"")
        }
        if (action == "run" && ids.size > 10) throw McpToolException("run 一次最多 10 个任务")
        val body = JSONObject().put("task_ids", JSONArray(ids))
        return JSONObject().put("data", objectOf(call(method, "/tasks/batch/$action", emptyMap(), body)))
    }

    private fun batchSetTaskNotify(args: JSONObject): Any {
        val ids = requireIds(args, "ids")
        // 契约字段与 Go 侧 BatchSetNotify 一致：task_ids + notify_on_failure/success/abort
        val body = JSONObject().put("task_ids", JSONArray(ids))
        if (args.has("notify_on_failure")) body.put("notify_on_failure", args.optBoolean("notify_on_failure"))
        if (args.has("notify_on_success")) body.put("notify_on_success", args.optBoolean("notify_on_success"))
        if (args.has("notify_on_abort")) body.put("notify_on_abort", args.optBoolean("notify_on_abort"))
        return JSONObject().put("data", objectOf(call("PUT", "/tasks/batch/notify", emptyMap(), body)))
    }

    private fun createEnv(args: JSONObject): Any {
        val name = requireText(args, "name")
        if (!args.has("value")) throw McpToolException("value 必填")
        val body = JSONObject().put("name", name).put("value", args.optString("value"))
        args.optString("remarks").takeIf { it.isNotEmpty() }?.let { body.put("remarks", it) }
        args.optString("group").takeIf { it.isNotEmpty() }?.let { body.put("group", it) }
        if (args.has("enabled")) body.put("enabled", args.optBoolean("enabled"))
        if (args.has("secret")) body.put("secret", args.optBoolean("secret"))
        return JSONObject().put("data", objectOf(call("POST", "/envs", emptyMap(), body)))
    }

    private fun updateEnv(args: JSONObject): Any {
        val id = requireId(args, "id")
        val body = JSONObject()
        listOf("name", "value", "remarks", "group").forEach { key ->
            if (args.has(key)) body.put(key, args.optString(key))
        }
        listOf("enabled", "secret").forEach { key ->
            if (args.has(key)) body.put(key, args.optBoolean(key))
        }
        return JSONObject().put("data", objectOf(call("PUT", "/envs/$id", emptyMap(), body)))
    }

    private fun deleteEnv(args: JSONObject): Any {
        val id = requireId(args, "id")
        return JSONObject().put("data", objectOf(call("DELETE", "/envs/$id", emptyMap())))
    }

    private fun batchEnvAction(args: JSONObject): Any {
        val ids = requireIds(args, "ids")
        val action = requireText(args, "action")
        if (action !in setOf("enable", "disable", "delete")) {
            throw McpToolException("action 只能是 enable、disable、delete，收到 \"$action\"")
        }
        val body = JSONObject().put("ids", JSONArray(ids))
        return JSONObject().put("data", objectOf(call("POST", "/envs/batch/$action", emptyMap(), body)))
    }

    private fun importEnvs(args: JSONObject): Any {
        val envs = args.optJSONArray("envs") ?: throw McpToolException("envs 必填")
        if (envs.length() == 0 || envs.length() > 1000) throw McpToolException("envs 需要 1 到 1000 条")
        val body = JSONObject().put("envs", envs)
        args.optString("mode").takeIf { it.isNotEmpty() }?.let { body.put("mode", it) }
        return JSONObject().put("data", objectOf(call("POST", "/envs/import", emptyMap(), body)))
    }

    private fun deleteScript(args: JSONObject): Any {
        val path = requireText(args, "path")
        val query = linkedMapOf("path" to path)
        args.optString("type").takeIf { it.isNotEmpty() }?.let { query["type"] = it }
        return JSONObject().put("data", objectOf(call("DELETE", "/scripts", query)))
    }

    private fun renameScript(args: JSONObject): Any {
        // 面板 renameScript 读的是 old_path（不是 path），见 LocalPanelStore.renameScript
        val body = JSONObject().put("old_path", requireText(args, "path")).put("new_name", requireText(args, "new_name"))
        return JSONObject().put("data", objectOf(call("PUT", "/scripts/rename", emptyMap(), body)))
    }

    private fun moveScript(args: JSONObject): Any {
        // 面板 moveScript 读的是 source_path + target_dir；根目录要用空串表示，
        // 传 "." 会被 normalizeScriptPath 判成「包含无效段」（它只认空串或 "/"）。
        val body = JSONObject()
            .put("source_path", requireText(args, "path"))
            .put("target_dir", scriptRootAlias(args.optString("target_dir")))
        return JSONObject().put("data", objectOf(call("PUT", "/scripts/move", emptyMap(), body)))
    }

    private fun copyScript(args: JSONObject): Any {
        // 面板 copyScript 读的是 source_path + target_dir + new_name，根目录同样用空串。
        val body = JSONObject()
            .put("source_path", requireText(args, "path"))
            .put("target_dir", scriptRootAlias(args.optString("target_dir")))
        args.optString("new_name").takeIf { it.isNotEmpty() }?.let { body.put("new_name", it) }
        return JSONObject().put("data", objectOf(call("POST", "/scripts/copy", emptyMap(), body)))
    }

    /** 把用户熟悉的 "." / "./" / "/" 统一成面板认的「脚本根目录」空串。 */
    private fun scriptRootAlias(raw: String): String {
        val value = raw.trim()
        return if (value.isEmpty() || value == "." || value == "./" || value == "/") "" else value
    }

    private fun batchDeleteScripts(args: JSONObject): Any {
        val paths = args.optJSONArray("paths") ?: throw McpToolException("paths 必填")
        val body = JSONObject().put("paths", paths)
        args.optString("type").takeIf { it.isNotEmpty() }?.let { body.put("type", it) }
        return JSONObject().put("data", objectOf(call("DELETE", "/scripts/batch", emptyMap(), body)))
    }

    private fun deleteSubscription(args: JSONObject): Any {
        val id = requireId(args, "id")
        return JSONObject().put("data", objectOf(call("DELETE", "/subscriptions/$id", emptyMap())))
    }

    private fun setSubscriptionEnabled(args: JSONObject): Any {
        val id = requireId(args, "id")
        if (!args.has("enabled")) throw McpToolException("enabled 必填")
        val enabled = args.optBoolean("enabled")
        return JSONObject().put("data", objectOf(call("PUT", "/subscriptions/$id", emptyMap(), JSONObject().put("enabled", enabled))))
    }

    private fun pullSubscription(args: JSONObject): Any {
        val id = requireId(args, "id")
        return JSONObject().put("data", objectOf(call("PUT", "/subscriptions/$id/pull", emptyMap())))
    }

    private fun sendNotification(args: JSONObject): Any {
        val body = JSONObject()
            .put("title", requireText(args, "title"))
            .put("content", requireText(args, "content"))
        args.optString("content_type").takeIf { it.isNotEmpty() }?.let { body.put("content_type", it) }
        listOf("channel_ids", "channel_names", "channel_types").forEach { key ->
            args.optJSONArray(key)?.takeIf { it.length() > 0 }?.let { body.put(key, it) }
        }
        return JSONObject().put("data", objectOf(call("POST", "/notifications/send", emptyMap(), body)))
    }

    private fun createBackup(args: JSONObject): Any {
        val body = JSONObject()
        args.optString("name").takeIf { it.isNotEmpty() }?.let { body.put("name", it) }
        args.optString("password").takeIf { it.isNotEmpty() }?.let { body.put("password", it) }
        args.optJSONArray("include")?.takeIf { it.length() > 0 }?.let { body.put("include", it) }
        return JSONObject().put("data", objectOf(call("POST", "/system/backup", emptyMap(), body)))
    }

    // ---- 执行代码实现 ------------------------------------------------------

    private fun executeExecTool(name: String, args: JSONObject): Any = when (name) {
        "run_code" -> {
            // 面板的 POST /scripts/run-code 读的是 {language, code}：语言由文件扩展名推不出来，
            // 这里按 name 的扩展名映射（.js/.ts/.sh/.go，其余当 python），与 Go 侧 run_code 同义。
            val fileName = requireText(args, "name")
            val language = when (fileName.substringAfterLast('.', "").lowercase()) {
                "js", "mjs" -> "javascript"
                "ts" -> "typescript"
                "sh", "bash" -> "shell"
                "go" -> "go"
                else -> "python"
            }
            val body = JSONObject().put("language", language).put("code", requireText(args, "content"))
            JSONObject().put("data", objectOf(call("POST", "/scripts/run-code", emptyMap(), body)))
        }
        "run_script" -> {
            // 面板 runScript 读的是 path（不是 name）：见 LocalPanelStore.runScript
            //   val path = cleanScriptPath(json.optString("path", "script.py"))
            val body = JSONObject().put("path", requireText(args, "path"))
            args.optString("args").takeIf { it.isNotEmpty() }?.let { body.put("args", it) }
            JSONObject().put("data", objectOf(call("POST", "/scripts/run", emptyMap(), body)))
        }
        "save_script" -> JSONObject().put(
            "data",
            objectOf(
                call(
                    "PUT", "/scripts/content", emptyMap(),
                    JSONObject().put("path", requireText(args, "path")).put("content", requireText(args, "content")),
                ),
            ),
        )
        "rollback_script" -> {
            val id = requireId(args, "version_id")
            JSONObject().put("data", objectOf(call("PUT", "/scripts/versions/$id/rollback", emptyMap())))
        }
        "create_task" -> {
            val body = JSONObject()
                .put("name", requireText(args, "name"))
                .put("command", requireText(args, "command"))
            args.optString("task_type").takeIf { it.isNotEmpty() }?.let { body.put("task_type", it) }
            args.optString("cron_expression").takeIf { it.isNotEmpty() }?.let { body.put("cron_expression", it) }
            if (args.has("enabled")) body.put("enabled", args.optBoolean("enabled"))
            JSONObject().put("data", objectOf(call("POST", "/tasks", emptyMap(), body)))
        }
        "update_task" -> {
            val id = requireId(args, "id")
            val body = JSONObject()
            listOf("name", "command", "cron_expression").forEach { key ->
                if (args.has(key)) body.put(key, args.optString(key))
            }
            if (args.has("enabled")) body.put("enabled", args.optBoolean("enabled"))
            JSONObject().put("data", objectOf(call("PUT", "/tasks/$id", emptyMap(), body)))
        }
        "create_subscription" -> {
            val body = JSONObject()
                .put("name", requireText(args, "name"))
                .put("url", requireText(args, "url"))
            listOf("type", "branch", "save_dir").forEach { key ->
                args.optString(key).takeIf { it.isNotEmpty() }?.let { body.put(key, it) }
            }
            JSONObject().put("data", objectOf(call("POST", "/subscriptions", emptyMap(), body)))
        }
        "update_subscription" -> {
            val id = requireId(args, "id")
            val body = JSONObject()
            listOf("name", "url", "branch").forEach { key ->
                if (args.has(key)) body.put(key, args.optString(key))
            }
            if (args.has("enabled")) body.put("enabled", args.optBoolean("enabled"))
            JSONObject().put("data", objectOf(call("PUT", "/subscriptions/$id", emptyMap(), body)))
        }
        else -> throw McpToolException("未知工具：$name")
    }

    // ---- 公共辅助 ----------------------------------------------------------

    private fun call(method: String, path: String, query: Map<String, String>, body: JSONObject? = null): JSONObject {
        val (status, payload) = dispatcher.request(method, path, query, body)
        if (status !in 200..299) throw apiError(status, payload)
        if (payload.isBlank()) return JSONObject()
        return runCatching { JSONObject(payload) }
            .getOrElse { throw McpToolException("面板接口返回了无法解析的内容（HTTP $status）") }
    }

    /** 把非 2xx 翻译成带面板原始提示的错误，并补上该去哪儿改权限。 */
    private fun apiError(status: Int, payload: String): McpToolException {
        var message = ""
        runCatching {
            val body = JSONObject(payload)
            message = body.optString("error").ifEmpty { body.optString("message") }
        }
        if (message.isEmpty()) {
            val trimmed = payload.trim()
            message = if (trimmed.length > 300) McpProtocol.headText(trimmed, 300).first + "…" else trimmed
        }
        if (message.isEmpty()) message = "HTTP $status"
        val hint = when (status) {
            401 -> "（凭据无效或已过期）"
            403 -> "（当前应用无权执行此操作：请在「开放 API」给应用勾选对应模块的权限范围）"
            429 -> if (message.contains("开放 API")) "" else "（应用调用频率超限，可在「开放 API」调整速率限制）"
            else -> ""
        }
        return McpToolException("面板接口返回 HTTP $status：$message$hint")
    }

    private fun itemsOf(result: JSONObject): List<JSONObject> {
        val array = result.optJSONArray("data") ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }

    private fun objectOf(result: JSONObject): JSONObject = result.optJSONObject("data") ?: result

    private fun pickFields(item: JSONObject, vararg keys: String): JSONObject {
        val out = JSONObject()
        for (key in keys) if (item.has(key)) out.put(key, item.opt(key))
        return out
    }

    private fun paginated(result: JSONObject, items: List<JSONObject>): JSONObject {
        val out = JSONObject().put("items", JSONArray(items))
        for (key in listOf("total", "page", "page_size")) if (result.has(key)) out.put(key, result.opt(key))
        return out
    }

    private fun setPageQuery(query: MutableMap<String, String>, args: JSONObject) {
        args.optInt("page", 0).takeIf { it > 0 }?.let { query["page"] = it.toString() }
        val size = args.optInt("page_size", 0)
        if (size > 0) query["page_size"] = size.coerceAtMost(100).toString()
    }

    private fun requireId(args: JSONObject, key: String): Long {
        val id = args.optLong(key, 0L)
        if (id <= 0) throw McpToolException("$key 必须是正整数")
        return id
    }

    private fun requireIds(args: JSONObject, key: String): List<Long> {
        val array = args.optJSONArray(key) ?: throw McpToolException("$key 必填")
        if (array.length() == 0 || array.length() > 100) throw McpToolException("$key 需要 1 到 100 个 ID")
        return (0 until array.length()).map { array.optLong(it) }.filter { it > 0 }
            .ifEmpty { throw McpToolException("$key 必须包含正整数 ID") }
    }

    private fun requireText(args: JSONObject, key: String): String {
        val value = args.optString(key).trim()
        if (value.isEmpty()) throw McpToolException("$key 必填")
        return value
    }

    /** 任务 / 日志的派生字段：status_text 与 enabled，口径与 Go 侧 decorateTask 一致。 */
    private fun decorateTask(out: JSONObject, item: JSONObject) {
        val status = item.optDouble("status", 1.0)
        out.put("status", status)
        out.put("enabled", status != 0.0)
        out.put(
            "status_text", when (status) {
                0.0 -> "禁用"
                0.5 -> "排队中"
                2.0 -> "运行中"
                else -> "空闲"
            },
        )
    }

    /** 日志详情：content 字段按末尾截断（报错通常在最后）。 */
    private fun formatLogDetail(result: JSONObject): JSONObject {
        val data = objectOf(result)
        val content = data.optString("content")
        if (content.isEmpty()) return data
        val (tail, truncated) = McpProtocol.tailText(content, McpProtocol.CONTENT_BUDGET_BYTES)
        return JSONObject(data.toString()).apply {
            put("content", tail)
            if (truncated) put("content_truncated", true)
        }
    }

    companion object {
        /** read_script 单段上限，与 Go 侧一致。 */
        const val READ_SCRIPT_CHUNK = 48 * 1024

        val TASK_STATUS_ALIASES = mapOf(
            "disabled" to "0", "禁用" to "0",
            "queued" to "0.5", "排队" to "0.5", "排队中" to "0.5",
            "idle" to "1", "enabled" to "1", "空闲" to "1",
            "running" to "2", "运行中" to "2",
            "0" to "0", "0.5" to "0.5", "1" to "1", "2" to "2",
        )

        val LOG_STATUS_ALIASES = mapOf(
            "success" to "0", "成功" to "0",
            "failed" to "1", "失败" to "1",
            "running" to "2", "运行中" to "2",
            "aborted" to "3", "已终止" to "3", "终止" to "3",
            "0" to "0", "1" to "1", "2" to "2", "3" to "3",
        )
    }
}

/** 工具执行失败：调用方会包成 `isError: true` 的 CallToolResult。 */
internal class McpToolException(message: String) : Exception(message)

/**
 * 把工具调用回放到面板自己的接口上。
 *
 * 与 Go 侧 `handler/mcp_dispatch.go` 的地位相同：进程内直接调 [LocalPanelStore.serve]，
 * 不经过网络，也不绕过任何鉴权——回放时带的是「该应用」身份签发的令牌。
 */
internal fun interface McpDispatcher {
    /** 返回 HTTP 状态码与响应体原文。 */
    fun request(method: String, path: String, query: Map<String, String>, body: JSONObject?): Pair<Int, String>
}
