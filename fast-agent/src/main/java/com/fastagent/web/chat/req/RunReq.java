package com.fastagent.web.chat.req;

import java.util.List;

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
 *   <li>{@code attachments} —— 附件，每项是<b>磁盘上已存在的文件路径</b> + 展示信息。</li>
 * </ul>
 *
 * <p>为什么附件只传路径、不传字节：界面跑在 JavaFX WebView 里，它的 FormData 一旦
 * 含 File/Blob 就整个 body 发不出去（实测 body 长度为 0 —— WebKit 读不到文件内容）。
 * 而文件本来就在磁盘上：Ctrl+V 由 JavaFX 侧落盘、{@code +} 按钮由原生文件框直接给路径。
 * 所以前端只回传路径，后端按路径复制到用户数据根的 uploads 目录，全程不经过浏览器。
 * threadId 由后端生成并从 run 接口返回，前端不用传。
 */
public record RunReq(
        String sessionId,
        String groupId,
        String modelId,
        String text,
        List<Attachment> attachments) {

    /** 一个附件：{@code path} 是磁盘绝对路径，其余字段只用于展示与能力判断 */
    public record Attachment(String path, String name, long size, String type) {
    }
}
