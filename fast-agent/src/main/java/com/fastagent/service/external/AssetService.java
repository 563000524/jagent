package com.fastagent.service.external;

import com.fastagent.AppLog;
import com.fastagent.AppPaths;
import com.fastagent.service.bus.agent.AgentService;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 内置工具名枚举（仅给探针用）。
 *
 * <p>原来的 {@code memory/memory.md}、{@code tool/tools.json}、{@code skill/skills.json}
 * 已删除：AgentScope 工作空间会自动管理 {@code MEMORY.md}/{@code memory/}、
 * {@code tools.json} 与 {@code skills/}，应用不再自己读写这些配置。
 */
@Service
public class AssetService {

    /** 内置工具名缓存：取一次要构建一个临时 agent，代价不低，且与用户无关，缓存住 */
    private volatile List<String> builtinTools;

    /**
     * 内置工具名：构建一个不带任何配置的临时 agent 拿一次，之后走缓存。
     *
     * <p>临时 agent 是<b>裸的</b>（没有 {@code .toolkit(...)}），所以它只看得见 harness 自带
     * 的那批工具；本工程自己注册的 {@code deliver_file} 必须另外并进来，
     * 否则探针会漏掉一个真实存在的工具。
     */
    public List<String> builtinToolNames() {
        List<String> cached = builtinTools;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (builtinTools != null) {
                return builtinTools;
            }
            List<String> names = new ArrayList<>();
            // 本工程自有工具：与 AgentService 的注册清单同源，不会跑偏
            names.addAll(AgentService.ownToolNames());
            Path tmp = AppPaths.baseDir().resolve(".tmp-toolprobe");
            try {
                Files.createDirectories(tmp.resolve("ws"));
                Files.createDirectories(tmp.resolve("state"));
                Model stub = OpenAIChatModel.builder()
                        .apiKey("probe")
                        .baseUrl("http://127.0.0.1:1/v1")
                        .modelName("probe")
                        .stream(true)
                        .build();
                try (HarnessAgent a = HarnessAgent.builder()
                        .name("tool-probe")
                        .sysPrompt("probe")
                        .model(stub)
                        .workspace(tmp.resolve("ws"))
                        .stateStore(new JsonFileAgentStateStore(tmp.resolve("state")))
                        .build()) {
                    names.addAll(a.getToolkit().getToolNames());
                }
                names.sort(String::compareTo);
            } catch (Exception e) {
                AppLog.warn("枚举内置工具失败: %s", e.getMessage());
            }
            builtinTools = names;
            return names;
        }
    }
}
