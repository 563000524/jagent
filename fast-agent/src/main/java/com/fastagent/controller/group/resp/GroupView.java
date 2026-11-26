package com.fastagent.controller.group.resp;

import com.fastagent.UserPaths;
import com.fastagent.entity.group.Group;

import java.nio.file.Files;
import java.time.OffsetDateTime;

/**
 * 分组视图：登记信息 + 派生的数据目录。
 *
 * <p>不直接返回 {@link Group}：派生字段是算出来的，混进实体里会被一起写进登记表。
 */
public record GroupView(
        String id,
        String name,
        String description,
        String ownerId,
        // 分组数据目录：~/.jagent/<userId>/group/<id>
        String dataDir,
        boolean dataDirExists,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public static GroupView of(Group g) {
        java.nio.file.Path dir = UserPaths.of(g.getOwnerId()).groupDir(g.getId());
        return new GroupView(
                g.getId(),
                g.getName(),
                g.getDescription(),
                g.getOwnerId(),
                dir.toString(),
                Files.isDirectory(dir),
                g.getCreatedAt(),
                g.getUpdatedAt());
    }
}
