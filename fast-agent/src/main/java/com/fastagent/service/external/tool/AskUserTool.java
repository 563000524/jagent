package com.fastagent.service.external.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

/**
 * 让模型向用户提问（单选 / 多选 / 文本输入）。
 *
 * <p>机制：本工具在 {@code AgentService.PERMISSION_CONTEXT} 里被登记为 ASK。模型调用它时
 * 框架<b>不执行</b>，先挂起本轮并发 {@code RequireUserConfirmEvent}；前端据此渲染表单。
 * 用户填完答案后走 {@code POST /api/chat/confirm}，把答案合并进工具参数（editedArgs），
 * 带 {@code ConfirmResult} 恢复 —— 这时本方法才真正执行，把答案回灌给模型。
 *
 * <p>{@code questions} 是 JSON 数组字符串（工具 schema 对数组的描述能力有限），每项字段：
 * id / question / type(single|multiple|text) / options / placeholder / required。
 * {@code answers} 由前端在恢复时填，**模型调用时必须留空**。
 */
@Component
public class AskUserTool {

    public static final String TOOL_NAME = "ask_user";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Tool(name = TOOL_NAME, description = """
            缺少做决定所必需的信息时，用本工具向用户提问：界面会弹一张表单，用户填完你再继续。
            该问：需求本身有歧义（覆盖还是新建、目标平台、技术栈、交付格式）、只能用户拍板的取舍、
            只有用户知道的输入（账号、路径、日期范围、业务口径）。
            不该问：自己能查到的（read_file / glob_files / web_search）、能按常理默认的、
            以及「要不要继续」这类无关紧要的确认。一次任务尽量只问一轮，把问题合并。
            参数 questions 是 JSON 数组的字符串（不是数组字面量），每项字段：
              id        必填，唯一标识，答案按它回填
              question  必填，题干
              type      必填，single（单选）| multiple（多选）| text（自由输入）
              options   single/multiple 必填，候选项字符串数组
              placeholder  可选，text 的输入提示
              required  可选，默认 true
            示例：
              questions = "[{\\"id\\":\\"platform\\",\\"question\\":\\"目标平台？\\",\\"type\\":\\"single\\",\\
              \\"options\\":[\\"Windows\\",\\"macOS\\",\\"Linux\\"]},{\\"id\\":\\"feat\\",\\
              \\"question\\":\\"需要哪些功能？\\",\\"type\\":\\"multiple\\",\\
              \\"options\\":[\\"导出\\",\\"打印\\",\\"批量导入\\"]}]"
            参数 answers 由界面在用户作答后填充，**你调用时必须留空**。
            """)
    public String askUser(
            RuntimeContext ctx,
            @ToolParam(name = "title", required = false,
                    description = "表单标题，一句话（可选）") String title,
            @ToolParam(name = "questions", required = true,
                    description = "JSON 数组字符串，见工具说明") String questions,
            @ToolParam(name = "answers", required = false,
                    description = "用户答案（JSON 字符串），由界面填充，模型必须留空") String answers) {

        if (answers == null || answers.isBlank()) {
            return "用户还没有作答。界面应弹出表单等待用户填写。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(title == null || title.isBlank() ? "用户已回答：" : "用户已回答（" + title + "）：")
                .append('\n').append(answers);
        try {
            JsonNode arr = JSON.readTree(answers);
            if (arr.isArray() && arr.toString().contains("\"skipped\":true")) {
                sb.append("\n其中 skipped 为 true 的问题用户明确跳过了，请按最合理的默认继续，")
                        .append("并在最终回答里用一句话说明你替用户做的假设。");
            } else {
                sb.append("\n请据此继续任务；仍有歧义时最多再问一轮。");
            }
        } catch (Exception ignore) {
            sb.append("\n请据此继续任务。");
        }
        return sb.toString();
    }
}
