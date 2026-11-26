package com.fastagent.controller.group.req;

/** 新建分组：只需名称与描述，数据目录由后端按固定规则生成。 */
public record CreateGroupReq(String name, String description) {
}
