package com.daidai.daidai_app

import org.json.JSONArray
import org.json.JSONObject

/**
 * MCP 工具的静态描述表：名字、标题、说明、输入 schema、注解。
 *
 * 与 Go 侧 `panel/server/mcptools` 的注册逐条对齐（同样的 16 只读 / 20 写入 / 8 执行代码）。
 * 这里只负责「怎么说」，真正干活在 [McpTools.execute]。
 */
internal object McpToolCatalog {

    private fun schema(vararg properties: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val props = JSONObject()
        for ((name, spec) in properties) props.put(name, spec)
        return JSONObject()
            .put("type", "object")
            .put("properties", props)
            .apply { if (required.isNotEmpty()) put("required", JSONArray(required)) }
    }

    private fun str(description: String): JSONObject =
        JSONObject().put("type", "string").put("description", description)

    private fun integer(description: String): JSONObject =
        JSONObject().put("type", "integer").put("description", description)

    private fun bool(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    private fun arrayOf(description: String, itemType: String = "string"): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("items", JSONObject().put("type", itemType))
            .put("description", description)

    /** 只读工具的注解固定：readOnly + idempotent + openWorld=false。 */
    private val READ = McpProtocol.ToolAnnotations(readOnly = true, idempotent = true, openWorld = false)

    private fun write(destructive: Boolean, idempotent: Boolean = false, openWorld: Boolean = false) =
        McpProtocol.ToolAnnotations(readOnly = false, destructive = destructive, idempotent = idempotent, openWorld = openWorld)

    private val PAGE = "page" to integer("页码，从 1 开始，默认 1")
    private val PAGE_SIZE = "page_size" to integer("每页条数，默认 20，最大 100")

    /** 全部工具（按登记顺序）。只有被三档开关放行的才会出现在 tools/list 里。 */
    val ALL: List<McpProtocol.ToolDescriptor> = listOf(
        // ---- 只读 ----
        desc(
            "list_tasks", "查询任务列表",
            "分页查询定时任务，可按关键词、运行状态、分组、标签筛选。返回精简字段：enabled 是启用开关（与是否正在运行无关），status_text 是运行状态。",
            schema(
                "keyword" to str("按任务名称或命令模糊搜索"),
                "status" to str("按运行状态筛选：disabled（禁用）、idle（空闲）、queued（排队中）、running（运行中），也可以直接填 0、1、0.5、2"),
                "group" to str("按分组筛选（任务标签里的「分组:名称」，精确匹配名称）"),
                "label" to str("按标签模糊匹配"),
                PAGE, PAGE_SIZE,
            ),
            READ,
        ),
        desc("get_task", "查看任务详情", "按 ID 查看一个定时任务的完整配置与状态。",
            schema("id" to integer("任务 ID，可从 list_tasks 获得"), required = listOf("id")), READ),
        desc("get_task_log", "查看任务最近一次日志", "查看某个任务最近一次执行的日志正文；日志过长时只保留末尾（报错通常在最后）。",
            schema("id" to integer("任务 ID，可从 list_tasks 获得"), required = listOf("id")), READ),
        desc("list_task_labels", "查询任务标签",
            "列出全部任务用过的自定义标签，以及各自挂在多少个任务上（count），按名称升序。",
            schema(), READ),
        desc("list_logs", "查询执行记录",
            "分页查询任务执行记录，可按任务、结果（成功 / 失败 / 运行中 / 已终止）筛选，适合巡检失败任务。不含日志正文，正文用 get_log 查看。",
            schema(
                "task_id" to integer("只看某个任务的执行记录"),
                "status" to str("按结果筛选：success（成功）、failed（失败）、running（运行中）、aborted（已终止），也可直接填 0、1、2、3"),
                "keyword" to str("按任务名称模糊搜索"),
                PAGE, PAGE_SIZE,
            ),
            READ,
        ),
        desc("get_log", "查看一条执行日志", "按执行记录 ID 查看日志正文；过长时只保留末尾。",
            schema("id" to integer("执行记录（日志）ID，可从 list_logs 获得"), required = listOf("id")), READ),
        desc("list_envs", "查询环境变量",
            "分页查询环境变量。MCP 不返回环境变量明文：所有变量的值一律遮蔽，并带 value_masked: true，需要明文请在面板网页端查看。" +
                "keyword 只匹配名称、备注与分组，不匹配值。" +
                "每条带 important：用户标为「重要」的变量，删除或替换导入前务必先向用户确认。",
            schema(
                "keyword" to str("按变量名、备注或分组模糊搜索，不按值匹配"),
                "group" to str("按分组筛选"),
                "enabled" to bool("只看启用（true）或禁用（false）的变量"),
                PAGE, PAGE_SIZE,
            ),
            READ,
        ),
        desc("list_scripts", "查询脚本文件", "列出脚本目录里的文件（默认扁平列表，可按路径关键词过滤），或返回目录树。",
            schema(
                "keyword" to str("只列出路径包含该关键词的文件（不区分大小写，仅扁平列表模式有效）"),
                "tree" to bool("为 true 时返回目录树（含空目录），默认返回扁平文件列表"),
            ),
            READ,
        ),
        desc("read_script", "读取脚本内容",
            "按字节分段读取一个脚本文件：offset 是起始字节（默认 0），limit 是本段最多字节数（默认且最多 49152）。" +
                "返回 total_bytes、offset、next_offset 与 truncated；truncated 为 true 表示还没读完，用 next_offset 作为下一次的 offset 继续读。" +
                "分段一定落在 UTF-8 字符边界上，各段按顺序拼起来就是完整文件。二进制文件不返回内容。",
            schema(
                "path" to str("脚本相对路径（相对脚本目录），例如 demo/test.py，可从 list_scripts 获得"),
                "offset" to integer("从第几个字节开始读（从 0 开始），续读时填上一次返回的 next_offset"),
                "limit" to integer("本段最多读取的字节数，默认且最多 49152"),
                required = listOf("path"),
            ),
            READ,
        ),
        desc("list_subscriptions", "查询订阅", "分页查询订阅（Git 仓库 / 单文件），包括白名单、黑名单、依赖规则与最近拉取时间。",
            schema(
                "keyword" to str("按名称或地址模糊搜索"),
                "type" to str("按类型筛选：git-repo（Git 仓库）或 single-file（单文件）"),
                "enabled" to bool("只看启用（true）或禁用（false）的订阅"),
                PAGE, PAGE_SIZE,
            ),
            READ,
        ),
        desc("get_system_info", "查看系统信息", "查看面板所在机器的资源占用、面板版本与部署形态。",
            schema(), READ),
        desc("get_dashboard", "查看概览统计", "查看面板概览页的统计数据（任务数量、执行成功与失败次数等）。",
            schema(), READ),
        desc("get_script_tree", "查看脚本目录树",
            "按需展开脚本目录树：max_depth 控制展开层数，超出层数的目录只给 child_count 不展开，适合大目录。",
            schema(
                "path" to str("只返回这个子目录下的树（相对脚本目录），默认整个脚本目录"),
                "max_depth" to integer("最多展开几层目录，默认不限；超出层数的目录只给出 child_count，不展开"),
            ),
            READ,
        ),
        desc("list_script_versions", "查询脚本历史版本", "列出某个脚本保存过的历史版本，可用于回滚前确认。",
            schema("path" to str("脚本相对路径（相对脚本目录）"), required = listOf("path")), READ),
        desc("export_envs", "导出环境变量",
            "按 export 接口导出环境变量：可只导指定 ID 或只导启用的。注意 secret 变量的值仍是遮蔽串，这是刻意的。",
            schema(
                "ids" to arrayOf("只导出这些 ID 的变量（ID 可从 list_envs 获得），默认导出全部", "integer"),
                "enabled_only" to bool("为 true 时只导出启用的变量"),
            ),
            READ,
        ),
        desc("list_backups", "查询备份文件", "列出已有备份文件（文件名、大小、创建时间、是否加密）。",
            schema(), READ),

        // ---- 写入 ----
        desc("run_task", "运行任务", "立即运行一个定时任务，可指定要透传给脚本的参数。",
            schema(
                "id" to integer("任务 ID，可从 list_tasks 获得"),
                "args" to str("透传给脚本的参数，可空"),
                required = listOf("id"),
            ),
            write(destructive = false, idempotent = false),
        ),
        desc("stop_task", "停止任务", "停止正在运行的任务；排队中的任务也会被取消排队。",
            schema("id" to integer("任务 ID，可从 list_tasks 获得"), required = listOf("id")),
            write(destructive = false, idempotent = true)),
        desc("set_task_enabled", "启用或禁用任务", "打开或关掉任务的启用开关，不影响正在运行的那一次。",
            schema(
                "id" to integer("任务 ID"),
                "enabled" to bool("true 启用、false 禁用"),
                required = listOf("id", "enabled"),
            ),
            write(destructive = false, idempotent = true),
        ),
        desc("batch_task_action", "批量操作任务", "对多个任务一次性做启用 / 禁用 / 运行 / 停止。",
            schema(
                "ids" to arrayOf("任务 ID 列表（1 到 100 个）", "integer"),
                "action" to str("操作：enable、disable、run、stop"),
                required = listOf("ids", "action"),
            ),
            write(destructive = false),
        ),
        desc("create_env", "新建环境变量", "新建一条环境变量。值以明文存库，secret 变量在接口响应里遮蔽。",
            schema(
                "name" to str("变量名（字母/数字/下划线，不以数字开头）"),
                "value" to str("变量值"),
                "remarks" to str("备注，同名多条时用于区分"),
                "group" to str("分组，多个用逗号分隔"),
                "enabled" to bool("是否启用，默认 true"),
                "secret" to bool("是否标记为敏感（响应里遮蔽，脚本运行时仍取真值）"),
                required = listOf("name", "value"),
            ),
            write(destructive = false),
        ),
        desc("update_env", "修改环境变量", "按 ID 修改一条环境变量；只传要改的字段。",
            schema(
                "id" to integer("环境变量 ID，可从 list_envs 获得"),
                "name" to str("新变量名"),
                "value" to str("新值"),
                "remarks" to str("新备注"),
                "group" to str("新分组"),
                "enabled" to bool("是否启用"),
                "secret" to bool("是否标记为敏感"),
                required = listOf("id"),
            ),
            write(destructive = false),
        ),
        desc("delete_env", "删除环境变量", "按 ID 删除一条环境变量，不可恢复。",
            schema("id" to integer("环境变量 ID，可从 list_envs 获得"), required = listOf("id")),
            write(destructive = true)),
        desc("pull_subscription", "拉取订阅", "触发一次订阅拉取（Git 仓库 clone/pull 或单文件下载）。",
            schema("id" to integer("订阅 ID，可从 list_subscriptions 获得"), required = listOf("id")),
            write(destructive = false)),
        desc("delete_script", "删除脚本", "删除一个脚本文件或目录，不可恢复。删非空目录必须传 type=directory。",
            schema(
                "path" to str("要删除的文件或目录（相对脚本目录）"),
                "type" to str("file（文件，默认）或 directory（目录，连同里面的全部内容）"),
                required = listOf("path"),
            ),
            write(destructive = true),
        ),
        desc("rename_script", "重命名脚本", "把脚本文件或目录改名。",
            schema(
                "path" to str("原路径（相对脚本目录）"),
                "new_name" to str("新名称（同一目录下的文件名）"),
                required = listOf("path", "new_name"),
            ),
            write(destructive = false),
        ),
        desc("move_script", "移动脚本", "把脚本文件或目录移动到另一个目录。",
            schema(
                "path" to str("原路径（相对脚本目录）"),
                "target_dir" to str("目标目录（相对脚本目录）"),
                required = listOf("path", "target_dir"),
            ),
            write(destructive = false)),
        desc("copy_script", "复制脚本", "把脚本文件或目录复制到另一个目录。",
            schema(
                "path" to str("原路径（相对脚本目录）"),
                "target_dir" to str("目标目录（相对脚本目录）"),
                "new_name" to str("复制后的名称，默认沿用原名"),
                required = listOf("path", "target_dir"),
            ),
            write(destructive = false),
        ),
        desc("batch_delete_scripts", "批量删除脚本", "一次性删除多个脚本文件或目录，不可恢复。",
            schema(
                "paths" to arrayOf("要删除的路径列表（相对脚本目录）"),
                "type" to str("file（文件，默认）或 directory（目录）"),
                required = listOf("paths"),
            ),
            write(destructive = true),
        ),
        desc("delete_subscription", "删除订阅", "按 ID 删除一个订阅，不可恢复。已生成的任务不会被自动删除。",
            schema("id" to integer("订阅 ID"), required = listOf("id")),
            write(destructive = true)),
        desc("set_subscription_enabled", "启用或禁用订阅", "打开或关掉订阅的启用开关。",
            schema(
                "id" to integer("订阅 ID"),
                "enabled" to bool("true 启用、false 禁用"),
                required = listOf("id", "enabled"),
            ),
            write(destructive = false, idempotent = true),
        ),
        desc("batch_env_action", "批量操作环境变量", "对多条环境变量做启用 / 禁用 / 删除。",
            schema(
                "ids" to arrayOf("环境变量 ID 列表（1 到 100 个）", "integer"),
                "action" to str("操作：enable（启用）、disable（禁用）、delete（删除，不可恢复）"),
                required = listOf("ids", "action"),
            ),
            write(destructive = true),
        ),
        desc("import_envs", "导入环境变量",
            "按文件内容导入环境变量。mode=merge 默认覆盖同名同备注、其余新增；replace 会先清空再导入。" +
                "导出文件里 secret 变量的值是遮蔽串，导入时命中已有行会沿用库里真值，不会把真值换成星号。",
            schema(
                "envs" to arrayOf("要导入的变量对象列表，1 到 1000 条", "object"),
                "mode" to str("merge（默认）、merge_value 或 replace"),
                required = listOf("envs"),
            ),
            write(destructive = true),
        ),
        desc("send_notification", "发送通知", "向配置好的通知渠道推送一条消息。",
            schema(
                "title" to str("通知标题"),
                "content" to str("通知正文"),
                "content_type" to str("正文格式：text、markdown 或 html；不传按渠道配置"),
                required = listOf("title", "content"),
            ),
            write(destructive = false, openWorld = true),
        ),
        desc("create_backup", "创建备份", "创建一份面板备份，可设置密码加密。",
            schema(
                "name" to str("备份文件名（不含扩展名），留空按时间自动生成"),
                "password" to str("加密密码；设置后备份加密保存，恢复时需要同一密码"),
                "include" to arrayOf("只备份这几项，默认全部：configs、tasks、subscriptions、env_vars、dependencies、logs"),
            ),
            write(destructive = false),
        ),
        desc("batch_set_task_notify", "批量设置任务通知", "批量设置任务失败 / 成功 / 中止时是否发通知。",
            schema(
                "ids" to arrayOf("任务 ID 列表（1 到 100 个）", "integer"),
                "notify_on_failure" to bool("失败时通知"),
                "notify_on_success" to bool("成功时通知"),
                "notify_on_abort" to bool("中止时通知"),
                required = listOf("ids"),
            ),
            write(destructive = false, idempotent = true),
        ),

        // ---- 执行代码 ----
        desc("run_code", "运行临时脚本代码", "把一段代码作为临时脚本直接运行并返回执行结果。",
            schema(
                "name" to str("脚本文件名（带扩展名，决定用哪个运行时，例如 probe.py）"),
                "content" to str("脚本内容"),
                required = listOf("name", "content"),
            ),
            write(destructive = false),
        ),
        desc("run_script", "运行脚本文件", "运行脚本目录里已有的一个脚本文件并返回执行结果。",
            schema(
                "path" to str("脚本相对路径（相对脚本目录）"),
                "args" to str("透传给脚本的参数，可空"),
                required = listOf("path"),
            ),
            write(destructive = false),
        ),
        desc("save_script", "保存脚本内容", "把一个脚本文件的内容整份覆盖保存（会留下历史版本）。",
            schema(
                "path" to str("脚本相对路径（相对脚本目录）"),
                "content" to str("新的脚本内容"),
                required = listOf("path", "content"),
            ),
            write(destructive = true)),
        desc("rollback_script", "回滚脚本版本", "把脚本回滚到某个历史版本。",
            schema(
                "version_id" to integer("历史版本 ID，可从 list_script_versions 获得"),
                required = listOf("version_id"),
            ),
            write(destructive = true)),
        desc("create_task", "新建任务", "新建一个定时任务。command 通常写成 `task 路径/脚本.py`。",
            schema(
                "name" to str("任务名称"),
                "command" to str("任务命令，例如 task demo/run.py"),
                "task_type" to str("cron（默认）或 manual"),
                "cron_expression" to str("cron 表达式，task_type=cron 时必填"),
                "enabled" to bool("是否启用，默认 true"),
                required = listOf("name", "command"),
            ),
            write(destructive = false),
        ),
        desc("update_task", "修改任务", "按 ID 修改任务配置；只传要改的字段。",
            schema(
                "id" to integer("任务 ID"),
                "name" to str("新任务名称"),
                "command" to str("新任务命令"),
                "cron_expression" to str("新 cron 表达式"),
                "enabled" to bool("是否启用"),
                required = listOf("id"),
            ),
            write(destructive = false),
        ),
        desc("create_subscription", "新建订阅", "新建一个订阅（Git 仓库或单文件）。",
            schema(
                "name" to str("订阅名称"),
                "url" to str("仓库地址或文件地址（仅 http/https）"),
                "type" to str("git_repo（默认）或 single_file"),
                "branch" to str("Git 分支，默认用仓库默认分支"),
                "save_dir" to str("保存到脚本目录下的哪个子目录"),
                required = listOf("name", "url"),
            ),
            write(destructive = false),
        ),
        desc("update_subscription", "修改订阅", "按 ID 修改订阅配置；只传要改的字段。",
            schema(
                "id" to integer("订阅 ID"),
                "name" to str("新名称"),
                "url" to str("新地址"),
                "branch" to str("新分支"),
                "enabled" to bool("是否启用"),
                required = listOf("id"),
            ),
            write(destructive = false),
        ),
    )

    private fun desc(
        name: String,
        title: String,
        description: String,
        inputSchema: JSONObject,
        annotations: McpProtocol.ToolAnnotations,
    ) = McpProtocol.ToolDescriptor(name, title, description, inputSchema, annotations)

    /**
     * 按名字取工具描述。
     *
     * 刻意每次现查 [ALL] 而不是用惰性 map：Kotlin 的 object 属性按声明顺序初始化，
     * 如果 byName 定义在 ALL 之前（或反过来被更早的初始化块引用），会拿到 null 的 map。
     * 44 个元素的线性查找开销可以忽略，换来的是不会因为声明顺序踩坑。
     */
    fun describe(name: String): McpProtocol.ToolDescriptor? = ALL.firstOrNull { it.name == name }
}
