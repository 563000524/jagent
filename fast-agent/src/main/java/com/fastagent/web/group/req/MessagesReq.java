package com.fastagent.web.group.req;

/**
 * 取会话历史的一页。
 *
 * <p>从<b>最新往旧</b>取：不传 {@code before} 就是最后 {@code limit} 轮；
 * 往上滚动加载时传上一页返回的 {@code before}（那一页最早的 threadId）。
 *
 * @param before 游标：只取这个 threadId 之前的轮次；null / 空 = 从最新开始
 * @param limit  这一页最多几轮；null / 非正数按默认 10
 */
public record MessagesReq(String before, Integer limit) {
}
