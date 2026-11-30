package com.fastagent.service.biz.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具的静态清单：给「设置 → 工具」页展示与开关用。
 *
 * <p>为什么是静态清单而不是运行时枚举 toolkit：枚举要构建一个完整 agent（模型、工作空间、
 * 状态存储全都要），配置页打开时可能还没有任何会话，代价太高。清单里的 {@code name}
 * 必须与工具实际注册名一致 —— 写错了开关不会生效（harness 只会打一条 unknown 警告）。
 *
 * <p>{@code wbName} 是 WorkBuddy 里对应的工具名，用于界面上并排展示；
 * 没有对应实现的能力（A2A、延迟工具加载、SVG 组件渲染等）标 {@code implemented=false}，
 * 开关置灰。
 */
public final class ToolCatalog {

    private ToolCatalog() {
    }

    /** 一个可开关的工具 */
    public record Item(String name, String wbName, String label, String desc, boolean implemented) {
    }

    /** 一栏 */
    public record Group(String key, String label, List<Item> tools) {
    }

    /** 全部已实现工具的名字（含「有对应实现但改了名」的），保存时据此算出 deny */
    public static List<String> implementedNames() {
        return groups().stream()
                .flatMap(g -> g.tools().stream())
                .filter(Item::implemented)
                .map(Item::name)
                .toList();
    }

    public static Map<String, Item> byName() {
        Map<String, Item> m = new LinkedHashMap<>();
        for (Group g : groups()) {
            for (Item t : g.tools()) {
                m.put(t.name(), t);
            }
        }
        return m;
    }

    public static List<Group> groups() {
        return List.of(
                new Group("file", "文件与检索", List.of(
                        new Item("read_file", "Read", "读取文件", "按行读取文件内容", true),
                        new Item("write_file", "Write", "写入文件", "新建或覆盖文件", true),
                        new Item("edit_file", "Edit", "编辑文件", "对文件做精确文本替换", true),
                        new Item("glob_files", "Glob", "按名查找", "用通配符匹配文件路径", true),
                        new Item("grep_files", "Grep", "按内容搜索", "正则在文件内容里搜索", true),
                        new Item("list_files", "—", "列目录", "列出目录下的条目", true))),

                new Group("exec", "命令执行", List.of(
                        new Item("execute", "Bash", "命令执行", "用 Git Bash 语法执行命令（实测工具名是 execute）", true),
                        new Item("powershell", "PowerShell", "PowerShell 命令", "用 Windows PowerShell 执行命令", true))),

                new Group("vision", "图像", List.of(
                        new Item("view_image", "ViewImage", "查看图片",
                                "把本地图片作为多模态内容送入上下文（需模型开启 supportsImages）", true))),

                new Group("web", "联网", List.of(
                        new Item("web_fetch", "WebFetch", "抓取网页", "取 URL 正文", true),
                        new Item("web_search", "WebSearch", "联网搜索", "搜索引擎查询", true))),

                new Group("task", "任务板", List.of(
                        new Item("todo_create", "TaskCreate", "新建任务", "登记一条待办", true),
                        new Item("todo_get", "TaskGet", "查看任务", "按 id 取任务详情", true),
                        new Item("todo_update", "TaskUpdate", "更新任务", "改状态/标题/描述", true),
                        new Item("todo_list", "TaskList", "任务列表", "列出全部任务", true),
                        new Item("task_output", "TaskOutput", "后台任务输出", "取异步任务结果", true),
                        new Item("task_cancel", "—", "取消后台任务", "停止一个异步任务", true),
                        new Item("wait_async_results", "—", "等待后台任务", "等待多个异步任务完成", true))),

                new Group("interact", "人机交互", List.of(
                        new Item("ask_user", "AskUserQuestion", "询问用户", "当前 agent 未注册，需要用户选择时直接在正文提问", false))),

                new Group("agent", "子智能体与协作", List.of(
                        new Item("agent_spawn", "Agent", "派生子智能体", "起一个隔离的子 agent", true),
                        new Item("agent_send", "SendMessage", "给子智能体发消息", "继续一个子 agent 的会话", true),
                        new Item("agent_list", "—", "子智能体列表", "列出活跃的子 agent", true),
                        new Item("agent_generate", "—", "生成子智能体定义", "当前 agent 未注册", false))),

                new Group("skill", "技能", List.of(
                        new Item("load_skill_through_path", "Skill", "加载技能", "读取技能文档与资源", true),
                        new Item("skill_manage", "—", "管理技能", "当前 agent 未注册", false),
                        new Item("propose_skill", "—", "提议技能", "当前 agent 未注册", false))),

                new Group("plan", "计划模式", List.of(
                        new Item("plan_enter", "—", "进入计划模式", "当前 agent 未注册", false),
                        new Item("plan_write", "—", "写计划", "当前 agent 未注册", false),
                        new Item("plan_exit", "—", "退出计划模式", "当前 agent 未注册", false))),

                new Group("memory", "记忆与会话检索", List.of(
                        new Item("memory_save", "—", "保存记忆", "写入长期记忆", true),
                        new Item("memory_search", "—", "搜索记忆", "在记忆里检索", true),
                        new Item("memory_get", "—", "读取记忆", "按行取记忆内容", true),
                        new Item("session_search", "—", "搜索历史会话", "在过往会话里找内容", true),
                        new Item("session_list", "—", "会话列表", "列出历史会话", true),
                        new Item("session_history", "—", "会话详情", "读取某会话的往来", true))),

                new Group("deliver", "交付", List.of(
                        new Item("deliver_file", "present_files", "交付文件卡片",
                                "content（给内容）或 path（给路径）二选一，合并了 WorkBuddy 的 deliver_file 与 present_files", true),
                        new Item("deliver_artifact", "—", "交付产物", "交付工作空间里已有的文件", true))),

                new Group("todo", "暂未实现（WorkBuddy 有、本应用无对应能力）", List.of(
                        new Item("a2a_get_agent_card", "A2AGetAgentCard", "A2A 能力卡", "外部智能体互访", false),
                        new Item("a2a_send_message", "A2ASendMessage", "A2A 发消息", "调用外部智能体", false),
                        new Item("a2a_get_task", "A2AGetTask", "A2A 查询任务", "查询外部任务", false),
                        new Item("a2a_cancel_task", "A2ACancelTask", "A2A 取消任务", "取消外部任务", false),
                        new Item("tool_search", "ToolSearch", "工具检索", "按关键词搜可用工具名与说明", true),
                        new Item("defer_execute_tool", "DeferExecuteTool", "执行延迟工具", "按工具名+参数调用已注册工具", true),
                        new Item("show_widget", "show_widget", "渲染卡片", "在回答里渲染模型生成的 SVG/HTML 卡片", true),
                        new Item("widget_guidelines", "widget_guidelines", "卡片设计规范", "取卡片渲染规范（先取再画）", true),
                        new Item("automation_update", "automation_update", "定时任务", "创建/管理定时自动化", false))));
    }
}
