package com.daidai.daidai_app

import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本机版 MCP 服务的 HTTP 入口（`POST /api/v1/mcp`）。
 *
 * 处理顺序与 Go 侧 `handler/mcp.go` 一致：
 *   1. 总开关 `mcp_enabled`（未开启回 403，文案与服务端逐字一致）；
 *   2. 鉴权：只认开放 API 应用（Basic app_key:app_secret 或 Bearer 应用令牌），
 *      且应用 scopes 里必须显式含 `mcp`；登录令牌/脚本令牌一律 403；
 *   3. 每次请求现读 `mcp_allow_mutations` / `mcp_allow_exec`，管理员改完立即生效；
 *   4. 交给 JSON-RPC 处理。
 *
 * 传输是 MCP Streamable HTTP 的无状态子集：只支持 `POST`，直接回 `application/json`。
 * `GET` / `DELETE`（服务端推送流与会话删除）在无状态模式下没有意义，按规范回 405 并带 `Allow: POST`。
 */
internal class McpEndpoint(
    private val store: LocalPanelStore,
    private val appContext: android.content.Context,
) {
    /** 发通知等工具回放接口时用的本机令牌（与面板内部调用同一枚）。 */
    private var localTokenProvider: () -> String = { "" }

    fun bindLocalToken(provider: () -> String) {
        localTokenProvider = provider
    }

    /** 处理一次 MCP 请求。返回 null 表示「不是 MCP 请求」，由调用方继续分发。 */
    fun handle(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response? {
        // normalizeApiPath 把 /api/v1/mcp 归一到 /api/v1/mcp（不去掉 /api 前缀），
        // 所以这里匹配的是带前缀的形态。
        val uri = LocalPanelStore.normalizeApiPath(session.uri ?: "")
        if (uri != "/api/v1/mcp" && uri != "/api/mcp") return null

        if (!store.mcpEnabled()) {
            return LocalPanelStore.mcpJsonError(
                NanoHTTPD.Response.Status.FORBIDDEN, "MCP 服务未开启，请管理员在「系统设置 → MCP 服务」中启用",
            )
        }

        // 无状态传输只支持 POST
        if (session.method != NanoHTTPD.Method.POST) {
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "application/json",
                """{"jsonrpc":"2.0","error":{"code":-32000,"message":"Method Not Allowed: 本机版 MCP 为无状态模式，只支持 POST"}}""",
            ).apply { addHeader("Allow", "POST") }
        }

        val authorization = authenticate(session)
            ?: return LocalPanelStore.mcpJsonError(NanoHTTPD.Response.Status.UNAUTHORIZED, "缺少授权凭据")

        val allowMutations = store.mcpAllowMutations()
        val allowExec = store.mcpAllowExec()

        val payload = try {
            LocalPanelStore.readSessionBody(session)
        } catch (error: Exception) {
            return LocalPanelStore.mcpJsonError(NanoHTTPD.Response.Status.BAD_REQUEST, "请求体读取失败")
        }
        if (payload.isBlank()) {
            return LocalPanelStore.mcpJsonError(NanoHTTPD.Response.Status.BAD_REQUEST, "请求体为空")
        }

        val tools = McpTools(ReplayDispatcher(authorization), allowMutations && allowExec)
        val visible = McpProtocol.visibleToolNames(allowMutations, allowExec)
        val response = handleJsonRpc(payload, tools, visible)
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "application/json", response.toString(),
        )
    }

    // ---- JSON-RPC ----------------------------------------------------------

    /**
     * 处理一条（或一批）JSON-RPC 消息。
     *
     * 按 MCP 规范：`initialize` / `ping` / `tools/list` / `tools/call` 是服务端方法；
     * 通知（没有 `id`）不需要回响应。
     */
    private fun handleJsonRpc(payload: String, tools: McpTools, visible: Set<String>): JSONObject {
        val message = runCatching { JSONObject(payload) }.getOrNull()
            ?: return McpProtocol.error(null, McpProtocol.PARSE_ERROR, "解析 JSON 失败")
        val method = message.optString("method")
        val id = if (message.has("id")) message.opt("id") else null

        // 通知（无 id）：客户端初始化完成通知等，不需要回包。HTTP 上按规范回 202 更方便，
        // 但无状态模式下回一个空 result 也能被客户端接受，这里统一回 result。
        if (id == null && method.isNotEmpty()) {
            return McpProtocol.result(null, JSONObject())
        }

        return when (method) {
            "initialize" -> McpProtocol.result(
                id,
                JSONObject()
                    .put("protocolVersion", McpProtocol.PROTOCOL_VERSION)
                    .put(
                        "capabilities",
                        JSONObject().put("tools", JSONObject().put("listChanged", false)),
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", McpProtocol.SERVER_NAME)
                            .put("title", McpProtocol.SERVER_TITLE)
                            .put("version", store.mcpServerVersion()),
                    )
                    .put(
                        "instructions",
                        McpProtocol.buildInstructions(store.mcpAllowMutations(), store.mcpAllowExec()),
                    ),
            )
            "ping" -> McpProtocol.result(id, JSONObject())
            "tools/list" -> McpProtocol.result(id, JSONObject().put("tools", McpProtocol.toolListJson(visible)))
            "tools/call" -> handleToolCall(id, message, tools)
            "resources/list" -> McpProtocol.result(id, JSONObject().put("resources", JSONArray()))
            "prompts/list" -> McpProtocol.result(id, JSONObject().put("prompts", JSONArray()))
            else -> McpProtocol.error(id, McpProtocol.METHOD_NOT_FOUND, "未知方法：$method")
        }
    }

    private fun handleToolCall(id: Any?, message: JSONObject, tools: McpTools): JSONObject {
        val params = message.optJSONObject("params")
            ?: return McpProtocol.error(id, McpProtocol.INVALID_PARAMS, "缺少 params")
        val name = params.optString("name")
        if (name.isEmpty()) return McpProtocol.error(id, McpProtocol.INVALID_PARAMS, "缺少工具名 name")
        val arguments = params.optJSONObject("arguments") ?: JSONObject()

        // SDK 对未注册的工具一律回 unknown tool：这里同样不区分「不存在」与「没开档位」，
        // 避免把只读应用能看到写工具的细节泄露出去。
        if (McpToolCatalog.describe(name) == null) {
            return McpProtocol.error(id, McpProtocol.INVALID_PARAMS, "未知工具：$name")
        }

        return try {
            val output = tools.execute(name, arguments)
            val text = McpProtocol.truncateOutput(
                if (output is JSONObject || output is JSONArray) output.toString()
                else JSONObject().put("data", output).toString(),
            )
            McpProtocol.result(
                id,
                JSONObject()
                    .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
                    .put("isError", false),
            )
        } catch (error: McpToolException) {
            // 工具错误按 MCP 规范包成 isError 结果，AI 能看到原因并自行调整参数
            McpProtocol.result(
                id,
                JSONObject()
                    .put(
                        "content",
                        JSONArray().put(JSONObject().put("type", "text").put("text", error.message ?: "工具调用失败")),
                    )
                    .put("isError", true),
            )
        } catch (error: Exception) {
            McpProtocol.result(
                id,
                JSONObject()
                    .put(
                        "content",
                        JSONArray().put(
                            JSONObject().put("type", "text").put("text", "工具调用失败：${error.message ?: error.javaClass.simpleName}"),
                        ),
                    )
                    .put("isError", true),
            )
        }
    }

    // ---- 鉴权 --------------------------------------------------------------

    /**
     * 校验 MCP 请求凭据，返回回放接口时要带的 `Authorization` 头值；失败返回 null（已写响应）。
     *
     * 支持两种写法（与 Go 侧 v4.0.4 一致）：
     *  - `Basic base64(app_key:app_secret)`：直接用应用凭据；
     *  - `Bearer <应用令牌>`：`POST /open-api/token` 换来的、username 以 `app:` 开头的令牌。
     * 登录令牌、脚本令牌一律拒绝。
     */
    private fun authenticate(session: NanoHTTPD.IHTTPSession): String? {
        val header = session.headers["authorization"] ?: session.headers["Authorization"] ?: return null
        val trimmed = header.trim()
        if (trimmed.startsWith("Basic ", ignoreCase = true)) {
            val decoded = runCatching {
                String(java.util.Base64.getDecoder().decode(trimmed.substringAfter(' ').trim()), Charsets.UTF_8)
            }.getOrNull() ?: return null
            val appKey = decoded.substringBefore(':', "")
            val appSecret = decoded.substringAfter(':', "")
            if (appKey.isEmpty()) return null
            val issued = store.mcpIssueAppTokenByCredentials(appKey, appSecret) ?: return null
            return "Bearer $issued"
        }
        val token = trimmed.removePrefix("Bearer ").removePrefix("bearer ").trim()
        if (token.isEmpty()) return null
        if (!store.mcpAppTokenAllowed(token)) return null
        return "Bearer $token"
    }

    /**
     * 把工具调用回放到面板自己的接口上。
     *
     * 走的正是 [LocalPanelStore.serve] 这条路径，所以开放 API 的 scope 校验、速率限制、
     * 调用审计全部照旧生效。
     */
    private inner class ReplayDispatcher(private val authorization: String) : McpDispatcher {
        override fun request(
            method: String,
            path: String,
            query: Map<String, String>,
            body: JSONObject?,
        ): Pair<Int, String> {
            val queryString = if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") {
                "${java.net.URLEncoder.encode(it.key, "UTF-8")}=${java.net.URLEncoder.encode(it.value, "UTF-8")}"
            }
            return store.mcpReplay(
                method = method,
                apiPath = path + queryString,
                authorization = authorization,
                body = body?.toString(),
                contentType = "application/json",
            )
        }
    }
}
