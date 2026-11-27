package com.fastagent.entity.group;

import java.time.OffsetDateTime;

/**
 * 一条分组登记：<b>一个分组 = 一个项目目录</b>。
 *
 * <p>新建分组时由用户选一个目录（{@link #projectPath}），agent 就在这个目录里干活。
 * 记忆 / 技能 / 状态 / 会话日志都由 AgentScope 管在数据根下
 * {@code ~/.jagent/.agentscope/<userId>/}，应用自己的数据（会话列表、每轮事件流）放
 * {@code ~/.jagent/<userId>/group/<id>/} —— <b>都不往用户项目里写</b>。
 * 默认分组没有项目目录，回落到该用户数据目录下的 {@code projects/default/}。
 */
public class Group {

    private String id;
    private String name;
    private String description = "";
    /** 归属用户：列表按它过滤，也是数据目录的命名空间 */
    private String ownerId;
    /**
     * 项目目录（绝对路径）。agent 的 cwd 与产出文件都在这里。
     * 为空表示「还没绑定目录」，此时回落到 {@code ~/.jagent/<userId>/projects/<id>/}。
     */
    private String projectPath = "";
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public Group() {
    }

    public Group(String id, String name, String ownerId) {
        this(id, name, ownerId, "");
    }

    public Group(String id, String name, String ownerId, String projectPath) {
        this.id = id;
        this.name = name;
        this.ownerId = ownerId;
        this.projectPath = projectPath == null ? "" : projectPath;
        OffsetDateTime now = OffsetDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    public String getProjectPath() {
        return projectPath;
    }

    public void setProjectPath(String projectPath) {
        this.projectPath = projectPath == null ? "" : projectPath;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
