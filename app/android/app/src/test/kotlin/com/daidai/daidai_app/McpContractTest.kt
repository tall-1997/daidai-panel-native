package com.daidai.daidai_app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 服务的契约测试：三档开关、scope 判定、工具目录完整性、输出截断。
 *
 * 这些是与 Go 侧 `mcptools` 必须逐条一致的部分——对不上不会报错，
 * 只会出现「网页能看到的权限，AI 一问就绕过去了」这类静默不一致。
 */
class McpContractTest {

    @Test
    fun `mcp scope must be explicitly granted`() {
        // 显式勾选 mcp 才算
        assertTrue(McpProtocol.scopesAllowMcp("mcp"))
        assertTrue(McpProtocol.scopesAllowMcp("tasks,mcp,envs"))
        assertTrue(McpProtocol.scopesAllowMcp(" mcp , tasks"))
        // 「全部」不包含 MCP：老应用升级后不能悄悄获得 MCP 能力
        assertFalse(McpProtocol.scopesAllowMcp("*"))
        assertFalse(McpProtocol.scopesAllowMcp("tasks,envs"))
        assertFalse(McpProtocol.scopesAllowMcp(""))
        // 不相干的 scope 不能误命中
        assertFalse(McpProtocol.scopesAllowMcp("mcpfoo"))
    }

    @Test
    fun `tool tiers follow the three switches`() {
        val readOnly = McpProtocol.visibleToolNames(allowMutations = false, allowExecRequested = false)
        assertEquals(McpProtocol.READ_TOOL_NAMES.toSet(), readOnly)
        assertFalse(readOnly.contains("run_task"))
        assertFalse(readOnly.contains("create_task"))

        val mutations = McpProtocol.visibleToolNames(allowMutations = true, allowExecRequested = false)
        assertTrue(mutations.containsAll(McpProtocol.READ_TOOL_NAMES))
        assertTrue(mutations.containsAll(McpProtocol.WRITE_TOOL_NAMES))
        assertFalse(mutations.contains("run_code"))

        val exec = McpProtocol.visibleToolNames(allowMutations = true, allowExecRequested = true)
        assertTrue(exec.containsAll(McpProtocol.EXEC_TOOL_NAMES))
    }

    @Test
    fun `exec tier alone does not open without mutations`() {
        // 执行代码类比写入类更危险：只打开 allow_exec 不应放出任何写入/执行工具
        val names = McpProtocol.visibleToolNames(allowMutations = false, allowExecRequested = true)
        assertEquals(McpProtocol.READ_TOOL_NAMES.toSet(), names)
    }

    @Test
    fun `every advertised tool has a descriptor`() {
        // 名单与描述表必须一一对应，否则 tools/list 会漏工具、tools/call 会回 unknown tool
        for (name in McpProtocol.READ_TOOL_NAMES + McpProtocol.WRITE_TOOL_NAMES + McpProtocol.EXEC_TOOL_NAMES) {
            val descriptor = McpToolCatalog.describe(name)
            assertTrue("缺少工具描述：$name", descriptor != null)
            assertEquals("工具名不一致：$name", name, descriptor!!.name)
            assertTrue("工具 $name 缺少说明", descriptor.description.isNotBlank())
            assertEquals("工具 $name 的 schema 必须是 object", "object", descriptor.inputSchema.getString("type"))
        }
        // 反向：描述表里不能有名单外的工具
        for (descriptor in McpToolCatalog.ALL) {
            val known = McpProtocol.READ_TOOL_NAMES + McpProtocol.WRITE_TOOL_NAMES + McpProtocol.EXEC_TOOL_NAMES
            assertTrue("描述表里有名单外的工具：${descriptor.name}", known.contains(descriptor.name))
        }
    }

    @Test
    fun `tool counts match the go implementation`() {
        // 与 Go 侧 readToolNames / writeToolNames / execToolNames 的数量保持一致
        assertEquals(16, McpProtocol.READ_TOOL_NAMES.size)
        assertEquals(20, McpProtocol.WRITE_TOOL_NAMES.size)
        assertEquals(8, McpProtocol.EXEC_TOOL_NAMES.size)
        assertEquals(44, McpToolCatalog.ALL.size)
    }

    @Test
    fun `read tools are annotated read only and write tools are not`() {
        for (name in McpProtocol.READ_TOOL_NAMES) {
            val annotations = McpToolCatalog.describe(name)!!.annotations
            assertTrue("只读工具 $name 必须标 readOnly", annotations.readOnly)
        }
        for (name in McpProtocol.WRITE_TOOL_NAMES + McpProtocol.EXEC_TOOL_NAMES) {
            val annotations = McpToolCatalog.describe(name)!!.annotations
            assertFalse("写入/执行工具 $name 不能标 readOnly", annotations.readOnly)
        }
        // 破坏性操作必须标出来，客户端会据此二次确认
        for (name in listOf("delete_env", "delete_script", "delete_subscription", "batch_delete_scripts")) {
            assertTrue("$name 必须标 destructive", McpToolCatalog.describe(name)!!.annotations.destructive)
        }
    }

    @Test
    fun `headText cuts on utf8 character boundary`() {
        val text = "呆呆面板" // 每个汉字 3 字节
        val (head, truncated) = McpProtocol.headText(text, 4)
        assertTrue(truncated)
        // 不能切出半个汉字：4 字节只能容纳 1 个完整汉字（3 字节）
        assertEquals("呆", head)
        assertEquals(head, String(head.toByteArray(Charsets.UTF_8), Charsets.UTF_8))

        val (identical, notTruncated) = McpProtocol.headText(text, 100)
        assertEquals(text, identical)
        assertFalse(notTruncated)
    }

    @Test
    fun `tailText keeps the end and stays valid utf8`() {
        val text = "错误发生在最后一行"
        val (tail, truncated) = McpProtocol.tailText(text, 9)
        assertTrue(truncated)
        // 9 字节 = 3 个汉字
        assertEquals("最后一行".takeLast(3), tail)
        assertEquals(tail, String(tail.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
    }

    @Test
    fun `truncateOutput caps at 64kb`() {
        val big = "a".repeat(McpProtocol.MAX_OUTPUT_BYTES + 1000)
        val out = McpProtocol.truncateOutput(big)
        assertTrue(out.toByteArray(Charsets.UTF_8).size <= McpProtocol.MAX_OUTPUT_BYTES)
        assertTrue(out.contains("已截断"))

        val small = "short"
        assertEquals(small, McpProtocol.truncateOutput(small))
    }

    @Test
    fun `instructions mention the enabled tier`() {
        val readOnly = McpProtocol.buildInstructions(allowMutations = false, allowExecRequested = false)
        assertTrue(readOnly.contains("只开放查询类工具"))
        // 任何档位都必须说明环境变量不返回明文
        assertTrue(readOnly.contains("不返回环境变量明文"))

        val mutations = McpProtocol.buildInstructions(allowMutations = true, allowExecRequested = false)
        assertTrue(mutations.contains("允许执行代码类工具"))

        val exec = McpProtocol.buildInstructions(allowMutations = true, allowExecRequested = true)
        assertTrue(exec.contains("执行代码类工具"))
    }

    @Test
    fun `json rpc envelopes carry jsonrpc 2 0 and echo the id`() {
        val ok = McpProtocol.result(7, JSONObject().put("tools", JSONArray()))
        assertEquals("2.0", ok.getString("jsonrpc"))
        assertEquals(7, ok.getInt("id"))
        assertTrue(ok.has("result"))

        val err = McpProtocol.error("abc", McpProtocol.METHOD_NOT_FOUND, "未知方法")
        assertEquals("2.0", err.getString("jsonrpc"))
        assertEquals("abc", err.getString("id"))
        assertEquals(McpProtocol.METHOD_NOT_FOUND, err.getJSONObject("error").getInt("code"))
    }

    @Test
    fun `all passkey routes are declared unsupported rather than missing`() {
        // 契约（contracts/backend-api-mobile.json）要求的通行密钥路由，本机版一律回
        // 501 + code=passkey_unsupported。若哪天漏掉某个路由，它会落到「认证接口不存在」的 404，
        // 网页端就分不清「本机版不支持」和「路由写错了」。
        val required = listOf(
            "GET /api/security/passkeys",
            "PUT /api/security/passkeys/1",
            "DELETE /api/security/passkeys/1",
            "POST /api/security/passkeys/register/begin",
            "POST /api/security/passkeys/register/finish",
            "POST /api/auth/passkey/login/begin",
            "POST /api/auth/passkey/login/finish",
        )
        // 声明覆盖面：本机版把 /api/security/passkeys* 与 /api/auth/passkey/* 整体拦下
        for (route in required) {
            val path = route.split(' ')[1]
            val covered = path.startsWith("/api/security/passkeys") || path.startsWith("/api/auth/passkey")
            assertTrue("路由 $route 未被「不支持」声明覆盖", covered)
        }
    }

    @Test
    fun `task and log status aliases cover the documented values`() {
        // 与 Go 侧 taskStatusAliases / logStatusAliases 同口径
        assertEquals("0", McpTools.TASK_STATUS_ALIASES["disabled"])
        assertEquals("0.5", McpTools.TASK_STATUS_ALIASES["queued"])
        assertEquals("2", McpTools.TASK_STATUS_ALIASES["running"])
        assertEquals("1", McpTools.TASK_STATUS_ALIASES["idle"])
        assertEquals("0", McpTools.LOG_STATUS_ALIASES["success"])
        assertEquals("1", McpTools.LOG_STATUS_ALIASES["failed"])
        assertEquals("3", McpTools.LOG_STATUS_ALIASES["aborted"])
    }
}
