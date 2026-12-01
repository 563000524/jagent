package com.fastagent.web.chat.req;

/**
 * 一轮对话的请求体（{@code POST /api/chat/run}）。
 *
 * <p>扁平业务参数：
 * <ul>
 *   <li>{@code sessionId} —— 会话 id，同一会话的多轮共用同一个上下文窗口；
 *       空串表示新建会话，真实 id 由 run 接口返回。</li>
 *   <li>{@code groupId} —— 分组 id（对应 AgentScope 工作空间）。</li>
 *   <li>{@code modelId} —— 本轮模型，空串表示按会话记录 / 默认模型解析。</li>
 *   <li>{@code text} —— 本轮用户消息。</li>
 *   <li>{@code attachments} —— 本轮附带的文件（输入框 Ctrl+V / 拖拽上传的），
 *       每项含 path/name/size/type；后端把路径清单注入给模型，由 agent 用文件工具读取。</li>
 * </ul>
 * threadId 由后端生成并从 run 接口返回，前端不用传。
 */
public record RunReq(
        String sessionId,
        String groupId,
        String modelId,
        String text,
        java.util.List<Attachment> attachments) {

    public record Attachment(String path, String name, long size, String type) {
    }

    /** 把附件拼进送给模型的文本；没有附件时原样返回 */
    public String textWithAttachments() {
        if (attachments == null || attachments.isEmpty()) return text;
        StringBuilder sb = new StringBuilder(text == null ? "" : text);
        sb.append("\n\n[用户附加的文件，请用文件工具读取后分析]");
        for (Attachment a : attachments) {
            if (a == null || a.path() == null) continue;
            sb.append("\n- ").append(a.name() == null ? a.path() : a.name())
                    .append(" → ").append(a.path());
        }
        return sb.toString();
    }
}
