package com.fastagent.controller.system.resp;

/** 目录选择结果；用户取消时 dir 为空串、cancelled 为 true。 */
public record DirectoryResp(String dir, boolean cancelled) {
}
