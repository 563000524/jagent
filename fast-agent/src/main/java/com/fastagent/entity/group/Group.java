package com.fastagent.entity.group;

import java.time.OffsetDateTime;

/**
 * 一条分组登记。
 *
 * <p>分组数据目录固定为 {@code ~/.jagent/<userId>/group/<id>/}，不再让用户指定项目目录；
 * 登记文件 {@code group.json} 只存 id/名称/描述等元信息，派生路径不落盘。
 * AgentScope 数据空间（记忆 / 技能 / 会话日志）按用户隔离，落在
 * {@code ~/.jagent/<userId>/workspace/}，同一用户的所有分组共用。
 *
 * <pre>
 * ~/.jagent/&lt;userId&gt;/workspace/
 * ├── AGENTS.md                agent 人格与项目约定（用户自己放，应用不代写）
 * └── &lt;userId&gt;/               AgentScope 按 RuntimeContext 的 userId 再分一层
 *     ├── MEMORY.md            长期记忆（agent 自动维护）
 *     ├── memory/&lt;日期&gt;.md      每日记录（agent 自动维护）
 *     └── agents/ws-&lt;id&gt;/sessions/*.jsonl   会话原始日志
 * </pre>
 */
public class Group {

    private String id;
    private String name;
    private String description = "";
    /** 归属用户：列表按它过滤，也是数据目录的命名空间 */
    private String ownerId;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public Group() {
    }

    public Group(String id, String name, String ownerId) {
        this.id = id;
        this.name = name;
        this.ownerId = ownerId;
        OffsetDateTime now = OffsetDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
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
