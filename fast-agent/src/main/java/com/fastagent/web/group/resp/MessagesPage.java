package com.fastagent.web.group.resp;

import java.util.List;

/**
 * 会话历史的一页（从最新往旧分页）。
 *
 * @param messages 这一页的气泡，按时间正序（一轮 = 一条提问 + 一条回答）
 * @param hasMore  还能不能继续往上加载
 * @param count    本页轮数（前端下次整页刷新时作为 limit 传回，避免把已加载的历史又缩回 10 轮）
 * @param before   上一页游标：本页最早那一轮的 threadId；没有更早的为 null
 */
public record MessagesPage(List<MessageView> messages, boolean hasMore, int count, String before) {
}
