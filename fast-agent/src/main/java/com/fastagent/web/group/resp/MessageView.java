package com.fastagent.web.group.resp;

import com.fastagent.entity.file.FileView;

import java.util.List;
import java.util.Map;

/**
 * 返回给前端的一条消息。
 *
 * <p>除「谁说的 + 说了什么」，还带上时间、用量与<b>思考过程</b>（界面在回答下方显示一行小字，
 * 思考过程单独折叠）。这些全部来自会话流水里的那一轮事件文件，不另存一份。
 *
 * <p>各项都做了缺失兜底：模型服务不回传用量时取空串 / 0，由界面决定不显示。
 *
 * @param reasoning    思考过程。取自 {@code THINKING_BLOCK_DELTA} 拼出来的文本，
 *                     与回答（{@code TEXT_BLOCK_DELTA}）严格分开；
 *                     非推理模型、或没开 {@code enable_thinking} 时为空串。
 * @param timestamp    时间串，来自该轮事件流的 {@code createdAt}
 * @param inputTokens  输入 token，0 表示模型没回传
 * @param outputTokens 输出 token
 * @param totalTokens  总 token
 * @param durationMs   耗时（毫秒）。取该轮事件文件里首末两条的落盘时间差，
 *                     即 agent 实际执行时间；老数据没有时间戳时为 0，界面不显示
 * @param files        这一轮产出/改动过的文件，挂在回答下方显示卡片。
 *                     来源是那一轮事件文件里的 {@code CUSTOM(file)} 事件
 * @param widgets      这一轮模型生成的 SVG/HTML 卡片（show_widget），来源 {@code CUSTOM(widget)}。
 *                     纯 Map（{key,title,code}），不能用 Jackson2 ObjectNode —— Spring Boot 4
 *                     的 Jackson3 会把它反射成 getter 垃圾
 * @param threadId     本次提问/回答所属的 thread（界面在一行小字里显示，方便 debug）
 */
public record MessageView(String role, String content, String reasoning,
                          String timestamp,
                          int inputTokens, int outputTokens, int totalTokens,
                          long durationMs,
                          List<FileView> files,
                          List<Map<String, Object>> widgets,
                          List<ConfirmView> confirmations,
                          String threadId) {
}
