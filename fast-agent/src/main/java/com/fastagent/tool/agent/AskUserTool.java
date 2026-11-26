package com.fastagent.tool.agent;

import com.fastagent.service.agent.AgentService;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 让模型主动向用户提问的工具（单选 / 多选 / 自定义输入）。
 *
 * <p><b>为什么是工具而不是技能</b>：本工程需要的是「停下来问、拿到答案再继续」这种
 * <b>可中断 + 可恢复</b>的交互，而 AgentScope 的中断/恢复机制
 * （{@code RequireUserConfirmEvent} → 用户答复 → {@code ConfirmResult}）只挂在
 * <b>工具调用</b>上。技能（{@code SkillRepository} 里的 md）只是给模型看的资料，
 * 既不能中断推理循环，也无法把用户答案变成工具结果。所以机制由本工具承载，
 * 「什么时候该问」的策略写在系统提示词里（见 {@code AgentService.ASK_USER_HINT}）。
 *
 * <p><b>工作方式</b>：本工具在 {@code AgentService} 里被登记为「需要用户确认」
 * （{@code PermissionBehavior.ASK}）。模型调用它时，框架不会执行它，而是先中断本轮
 * 并向前端发 {@code REQUIRE_USER_CONFIRM} 事件；前端在输入框上方渲染一张<b>内嵌表单</b>（不是弹窗，
 * 消息区照常可滚动），用户作答或跳过之后带着 {@code editedArgs} 恢复运行 ——
 * 此时本方法才真正执行，把答案原样回给模型。
 *
 * <p>用户点「跳过 / ✕」时上层同样会走这条 resolved 通道，只是没答的题会带
 * {@code skipped: true}（见 {@link #askUser}），因为「让模型自己判断」也需要把这份信息交给它。
 *
 * <p>参数里的 {@link RuntimeContext} 由框架注入，不会出现在给模型看的 schema 里。
 */
public class AskUserTool {

    /**
     * 提问工具名。授权规则、前端识别（{@code metadata.toolName}）都依赖这个名字，
     * 改名字要同步 {@code AgentService.PERMISSION_CONTEXT} 与 {@code InterruptDialog.vue}。
     */
    public static final String TOOL_NAME = "ask_user";

    @Tool(name = TOOL_NAME, description = """
            当缺少做决定所必需的信息时，用这个工具向用户提问：界面上会出现一张表单，用户作答后你继续任务。
            适合问：需求有歧义（要不要覆盖原文件、用哪种技术栈、目标平台）、必须由用户拍板的取舍、
            只有用户知道的输入（账号、路径、日期范围、风格偏好、业务口径）。
            不要问：自己能查到的（read_file / list_files / glob_files / web_search）、
            能合理默认的、以及「要不要继续」这类无关紧要的确认 —— 不要滥用，一次任务尽量只问一轮。
            用户有「跳过」的权利：跳过的题会在 answers 里带 skipped 标记，此时按最合理的默认继续，
            不要反复追问同一个点。
            参数 questions 是 JSON 数组的**字符串**（不是数组字面量），每项字段：
              id        必填，唯一标识，答案按它回填
              question  必填，题干
              type      必填，single（单选）| multiple（多选）| text（自由输入）
              options   single / multiple 必填，候选项字符串数组
              allowCustom  可选，true 表示除候选项外还允许用户自己输入
              placeholder  可选，text 的输入提示
              required  可选，默认 true
            示例：
              questions = "[{\\"id\\":\\"platform\\",\\"question\\":\\"目标平台是？\\",\\"type\\":\\"single\\",\\
              \\"options\\":[\\"Windows\\",\\"macOS\\",\\"Linux\\"],\\"allowCustom\\":true},{\\"id\\":\\"feat\\",\\
              \\"question\\":\\"需要哪些功能？\\",\\"type\\":\\"multiple\\",\\"options\\":[\\"导出\\",\\"打印\\",\\"批量导入\\"]}]"
            参数 answers 由界面在用户作答后填充，**你调用时必须留空**。
            """)
    public String askUser(
            RuntimeContext ctx,
            @ToolParam(name = "title", required = false,
                    description = "表单标题，一句话，如「确认几个细节」（可选）")
            String title,
            @ToolParam(name = "questions", required = true,
                    description = "JSON 数组字符串，见工具说明")
            String questions,
            @ToolParam(name = "answers", required = false,
                    description = "用户答案（JSON 字符串），由界面填充，模型必须留空")
            String answers) {

        if (answers == null || answers.isBlank()) {
            // 正常情况下走不到这里：没有答案时该调用会先被「用户确认」拦住。
            return "用户还没有作答。请等待用户在界面上填写表单。";
        }
        String head = title == null || title.isBlank() ? "用户已回答：" : "用户已回答（" + title + "）：";
        StringBuilder sb = new StringBuilder(head).append('\n').append(answers);
        if (answers.contains("\"skipped\":true")) {
            // 用户点了「跳过 / ✕」：已答的部分照用，没答的交给模型自己拍板
            sb.append("\n其中 value 为 null 且 skipped 为 true 的问题，用户明确跳过了。")
                    .append("不要再重复追问这些点 —— 请按最合理的默认值或你的最佳判断继续完成任务，")
                    .append("并在最终回答里用一句话说明你替用户做了哪些假设，方便他纠正。");
        } else {
            sb.append("\n请据此继续任务；仍有歧义时最多再问一轮。");
        }
        return sb.toString();
    }
}
