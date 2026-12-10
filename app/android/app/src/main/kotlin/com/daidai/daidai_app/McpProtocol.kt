package com.daidai.daidai_app

import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机版内置 MCP 服务（对应 Go 侧 `panel/server/mcptools` + `handler/mcp.go`）。
 *
 * 设计口径与 Go 版本逐条对齐：
 *  - 传输：MCP Streamable HTTP 的无状态子集，`POST /api/v1/mcp` 收发 JSON-RPC 2.0，
 *    直接回 `application/json`（不用 SSE：工具都是一问一答，也免得经反代时被缓冲）。
 *  - 鉴权：只认「开放 API 应用」凭据（Basic app_key:app_secret 或 Bearer 应用令牌），
 *    且应用的 scopes 里必须**显式**含 `mcp`——「全部（*）」不包含它，老应用升级后不会悄悄获得 MCP 能力。
 *  - 三档：只读工具总可用；写入工具要 `mcp_allow_mutations`；
 *    执行代码类工具要 `mcp_allow_mutations` 与 `mcp_allow_exec` **同时**为真。
 *  - 工具实现不直接改库，一律回放到面板自己的 `/api/v1` 接口，这样 scope 校验、限流、
 *    调用审计全部照旧生效，MCP 没有多开任何一条绕过鉴权的路。
 *  - 输出上限 64KB（与 Go 的 MaxOutputBytes 一致），大字段按 UTF-8 字符边界截断。
 */
internal object McpProtocol {
    /** 与 Go 侧 mcptools.MaxOutputBytes 一致。 */
    const val MAX_OUTPUT_BYTES = 64 * 1024

    /** 内容类字段（日志正文、脚本内容）单独截断的预算，留余量保证截完仍是合法 JSON。 */
    const val CONTENT_BUDGET_BYTES = 48 * 1024

    const val SERVER_NAME = "daidai-panel"
    const val SERVER_TITLE = "呆呆面板"

    /** 协议版本：与官方 SDK 当前主版本一致。 */
    const val PROTOCOL_VERSION = "2025-06-18"

    // ---- JSON-RPC 错误码（MCP 规范）----
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603

    /** 应用 scopes 里是否显式含 `mcp`。刻意不认 `*`（见类注释）。 */
    fun scopesAllowMcp(scopes: String): Boolean =
        LocalPanelStore.parseOpenApiScopes(scopes).any { it == "mcp" }

    /**
     * 按三档开关算出这次请求可见的工具集合。
     *
     * `allowExec` 单独为真没有意义——执行代码类比写入类更危险，必须先是写入档。
     */
    fun visibleToolNames(allowMutations: Boolean, allowExecRequested: Boolean): LinkedHashSet<String> {
        val exec = allowMutations && allowExecRequested
        val names = LinkedHashSet<String>()
        names += READ_TOOL_NAMES
        if (allowMutations) names += WRITE_TOOL_NAMES
        if (exec) names += EXEC_TOOL_NAMES
        return names
    }

    // ---- 工具名单：与 Go 侧 readToolNames / writeToolNames / execToolNames 逐条一致 ----
    val READ_TOOL_NAMES = listOf(
        "list_tasks", "get_task", "get_task_log", "list_logs", "get_log",
        "list_envs", "list_scripts", "read_script", "list_subscriptions",
        "get_system_info", "get_dashboard",
        "get_script_tree", "list_script_versions", "export_envs", "list_backups",
        "list_task_labels",
    )
    val WRITE_TOOL_NAMES = listOf(
        "run_task", "stop_task", "set_task_enabled", "batch_task_action",
        "create_env", "update_env", "delete_env",
        "pull_subscription",
        "delete_script", "rename_script", "move_script", "copy_script", "batch_delete_scripts",
        "delete_subscription", "set_subscription_enabled",
        "batch_env_action", "import_envs",
        "send_notification", "create_backup",
        "batch_set_task_notify",
    )
    val EXEC_TOOL_NAMES = listOf(
        "run_code", "run_script", "save_script", "rollback_script",
        "create_task", "update_task",
        "create_subscription", "update_subscription",
    )

    /** initialize 响应的 instructions：按档位给出该做什么、什么被关掉了。 */
    fun buildInstructions(allowMutations: Boolean, allowExecRequested: Boolean): String {
        val exec = allowMutations && allowExecRequested
        val base = "这是呆呆面板（定时任务、脚本、环境变量管理面板）的内置 MCP 服务。" +
            "所有工具都经面板的开放接口执行，能访问哪些模块由当前应用的权限范围决定，没有权限时工具会返回错误。" +
            "MCP 不返回环境变量明文：所有环境变量的值一律遮蔽（带 value_masked: true），需要明文请在面板网页端查看。"
        return when {
            exec -> base + "当前开放查询、写入与执行代码类工具（运行代码与脚本、保存脚本、新建与修改任务和订阅等），" +
                "执行前请先向用户确认；删除、覆盖这类操作不可撤销。"
            allowMutations -> base + "当前开放查询与写入类工具（运行与停止任务、修改环境变量、管理脚本文件、拉取订阅等），" +
                "执行前请先向用户确认；删除、覆盖这类操作不可撤销。" +
                "运行代码与脚本、保存脚本、新建与修改任务和订阅，以及修改 NODE_OPTIONS、PATH 这类影响脚本运行方式的环境变量，" +
                "需要管理员在面板「系统设置 → MCP 服务」开启「允许执行代码类工具」。"
            else -> base + "当前只开放查询类工具；写入与执行代码类工具需要管理员在面板「系统设置 → MCP 服务」中开启。"
        }
    }

    /** 工具在 tools/list 里的注解：只读 / 写入 / 执行三档。 */
    data class ToolAnnotations(
        val readOnly: Boolean,
        val destructive: Boolean = false,
        val idempotent: Boolean = false,
        val openWorld: Boolean = false,
    )

    /** 一个工具的静态描述（名字、标题、说明、输入 schema、注解）。 */
    data class ToolDescriptor(
        val name: String,
        val title: String,
        val description: String,
        val inputSchema: JSONObject,
        val annotations: ToolAnnotations,
    )

    fun toolListJson(names: Set<String>): JSONArray {
        val array = JSONArray()
        for (name in names) {
            val descriptor = McpToolCatalog.describe(name) ?: continue
            array.put(
                JSONObject()
                    .put("name", descriptor.name)
                    .put("title", descriptor.title)
                    .put("description", descriptor.description)
                    .put("inputSchema", descriptor.inputSchema)
                    .put("annotations", annotationsJson(descriptor.annotations)),
            )
        }
        return array
    }

    private fun annotationsJson(annotations: ToolAnnotations): JSONObject = JSONObject()
        .put("readOnlyHint", annotations.readOnly)
        .put("destructiveHint", annotations.destructive)
        .put("idempotentHint", annotations.idempotent)
        .put("openWorldHint", annotations.openWorld)

    /** 构造一个 JSON-RPC 成功响应。 */
    fun result(id: Any?, result: JSONObject): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("result", result)

    /** 构造一个 JSON-RPC 错误响应。 */
    fun error(id: Any?, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("error", JSONObject().put("code", code).put("message", message))

    /**
     * 按 UTF-8 字符边界把文本截到不超过 [limit] 字节。
     *
     * 返回 `text to truncated`。绝不切半个字符——AI 客户端拿到非法 UTF-8 会直接报协议错误。
     */
    fun headText(text: String, limit: Int): Pair<String, Boolean> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= limit) return text to false
        var cut = limit.coerceAtLeast(0)
        // 回退到字符起始字节（0xxxxxxx 或 11xxxxxx）；cut 必须 < size 才能读 bytes[cut]
        while (cut > 0 && cut < bytes.size && (bytes[cut].toInt() and 0xC0) == 0x80) cut--
        return String(bytes, 0, cut, Charsets.UTF_8) to true
    }

    /** 保留末尾不超过 [limit] 字节（日志的报错通常在最后）。 */
    fun tailText(text: String, limit: Int): Pair<String, Boolean> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= limit) return text to false
        var start = (bytes.size - limit).coerceAtLeast(0)
        // 前进到字符起始字节；循环天然有 start < size 的上界
        while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) start++
        return String(bytes, start, bytes.size - start, Charsets.UTF_8) to true
    }

    /** 最后一道闸：保证单次输出不超过 64KB。截断会破坏 JSON 结构，所以只兜底。 */
    fun truncateOutput(text: String): String {
        if (text.toByteArray(Charsets.UTF_8).size <= MAX_OUTPUT_BYTES) return text
        val (head, _) = headText(text, MAX_OUTPUT_BYTES - 512)
        val original = text.toByteArray(Charsets.UTF_8).size
        return "$head\n…[输出超过 64KB 已截断，原始 $original 字节。请缩小范围，例如减小 page_size、加 keyword 或按 ID 查询]"
    }
}
