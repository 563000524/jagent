package com.fastagent.controller.workspace.req;

/** 新建工作空间：目录由用户指定，不存在会自动创建。 */
public record CreateWorkspaceReq(String name, String directory, String description) {
}
