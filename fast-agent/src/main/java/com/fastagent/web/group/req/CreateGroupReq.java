package com.fastagent.web.group.req;

/**
 * 新建分组：绑定一个项目目录。
 *
 * @param projectPath 项目目录绝对路径（由界面的「选择文件夹」得到，后端会校验存在）
 * @param name        显示名，可为空 —— 为空时取目录名
 */
public record CreateGroupReq(String projectPath, String name) {
}
