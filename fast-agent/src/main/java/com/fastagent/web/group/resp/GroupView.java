package com.fastagent.web.group.resp;

import com.fastagent.constant.AppConstants;
import com.fastagent.util.UserPaths;
import com.fastagent.entity.group.Group;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;

/**
 * 分组视图：登记信息 + 派生的目录。
 *
 * <p>不直接返回 {@link Group}：派生字段是算出来的，混进实体里会被一起写进登记表。
 *
 * @param projectDir 项目目录（agent 干活的地方）；默认分组回落 {@code <用户目录>/projects/default}
 * @param agentDir   项目目录下的 {@code .jagent/}（首次会话时才创建）
 * @param dataDir    应用自己的数据目录 {@code ~/.jagent/<userId>/group/<id>}（会话列表 + 事件流）
 */
public record GroupView(
        String id,
        String name,
        String description,
        String ownerId,
        String projectDir,
        String agentDir,
        boolean agentDirExists,
        // 分组数据目录：~/.jagent/<userId>/group/<id>
        String dataDir,
        boolean dataDirExists,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public static GroupView of(Group g) {
        Path data = UserPaths.of(g.getOwnerId()).groupDir(g.getId());
        Path project = projectOf(g);
        Path agent = project.resolve(AppConstants.PROJECT_AGENT_DIR);
        return new GroupView(
                g.getId(),
                g.getName(),
                g.getDescription(),
                g.getOwnerId(),
                project.toString(),
                agent.toString(),
                Files.isDirectory(agent),
                data.toString(),
                Files.isDirectory(data),
                g.getCreatedAt(),
                g.getUpdatedAt());
    }

    /** 项目目录：绑定的就用绑定的，没绑定回落内置 projects/&lt;id&gt;/ */
    private static Path projectOf(Group g) {
        String p = g.getProjectPath();
        if (p != null && !p.isBlank()) {
            return Path.of(p).toAbsolutePath().normalize();
        }
        return UserPaths.of(g.getOwnerId()).defaultProjectDir(g.getId());
    }
}
