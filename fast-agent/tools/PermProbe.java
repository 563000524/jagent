import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * 「工具授权确认」可行性探针。
 *
 * <p>只回答一个问题：<b>builder.permissionContext(...) 的规则，到底能不能作用到已存在的会话状态上</b>。
 * 已有会话的 agent_state.json 里 permission_context 是 null，如果框架不回填，旧会话就永远不会触发 ASK。
 *
 * <p>做法（不调模型、不联网）：
 * <ol>
 *   <li>把真实会话状态文件拷进临时 state 目录（permission_context: null）→ 老会话场景；</li>
 *   <li>用带 ask 规则的 permissionContext 构建 HarnessAgent → 读该会话的 AgentState；</li>
 *   <li>对比「全新会话」；</li>
 *   <li>再把该会话状态写成 trivial（DEFAULT + 无规则）并清缓存重读，看配置能否再次覆盖。</li>
 * </ol>
 */
public class PermProbe {

    private static final String USER = "probeuser";

    public static void main(String[] args) throws Exception {
        Path root = Paths.get("target/perm-probe");
        Path stateRoot = root.resolve("state");
        Files.createDirectories(stateRoot);

        // 从真实数据目录拷一份「老会话」状态（permission_context = null）
        Path real = Paths.get("C:/IDEAWorkSpace/015-fast-agent/.jagentspace/.state/cjh/s1e78c44188ce/agent_state.json");
        String oldSid = "s1e78c44188ce";
        if (Files.exists(real)) {
            Path dst = stateRoot.resolve(USER).resolve(oldSid);
            Files.createDirectories(dst);
            Files.copy(real, dst.resolve("agent_state.json"), StandardCopyOption.REPLACE_EXISTING);
            System.out.println("PROBE 拷贝老会话状态: " + real);
        } else {
            System.out.println("PROBE 找不到真实状态文件，跳过老会话场景: " + real);
        }

        Model model = OpenAIChatModel.builder()
                .apiKey("sk-probe-not-a-real-key")
                .baseUrl("https://api.siliconflow.cn/v1")
                .modelName("probe")
                .stream(true)
                .build();

        PermissionContextState ctx = PermissionContextState.builder()
                .mode(PermissionMode.BYPASS)
                .addAskRule("write_file", new PermissionRule("write_file", null, PermissionBehavior.ASK, "probe"))
                .addAskRule("edit_file", new PermissionRule("edit_file", null, PermissionBehavior.ASK, "probe"))
                .addAskRule("ask_user", new PermissionRule("ask_user", null, PermissionBehavior.ASK, "probe"))
                .build();
        System.out.println("PROBE 配置的 context: trivial=" + ctx.isTrivial()
                + " mode=" + ctx.getMode()
                + " askKeys=" + ctx.getAskRules().keySet());

        JsonFileAgentStateStore store = new JsonFileAgentStateStore(stateRoot);
        HarnessAgent agent = HarnessAgent.builder()
                .name("perm-probe")
                .sysPrompt("探针")
                .model(model)
                .workspace(root.resolve("workspace"))
                .stateStore(store)
                .permissionContext(ctx)
                .build();
        Files.createDirectories(root.resolve("workspace"));

        // 场景 1：老会话（磁盘上有状态、permission_context=null）
        if (Files.exists(real)) {
            dump("老会话(permission_context=null)", store, agent, USER, oldSid);
        }

        // 场景 2：全新会话
        dump("全新会话", store, agent, USER, "sBrandNew");

        // 场景 3：把老会话状态改成 trivial 后重读，看配置能否覆盖
        if (Files.exists(real)) {
            AgentState st = store.get(USER, oldSid, "agent_state", AgentState.class).orElse(null);
            if (st != null) {
                st.setPermissionContext(PermissionContextState.builder().build());
                store.save(USER, oldSid, "agent_state", st);
                agent.clearStateCache(USER, oldSid);
            }
            dump("老会话(改回trivial后重读)", store, agent, USER, oldSid);
        }

        // 场景 4：迁移 —— 把落盘状态的 permissionContext 换成本工程配置，清缓存后重读
        if (Files.exists(real)) {
            AgentState st = store.get(USER, oldSid, "agent_state", AgentState.class).orElse(null);
            if (st != null) {
                st.setPermissionContext(ctx);
                store.save(USER, oldSid, "agent_state", st);
                agent.clearStateCache(USER, oldSid);
            }
            dump("老会话(迁移后)", store, agent, USER, oldSid);
        }

        // 场景 5：直接用 ReActAgent（core 语义，可读 state 细节）
        io.agentscope.core.ReActAgent react = io.agentscope.core.ReActAgent.builder()
                .name("perm-probe-react")
                .sysPrompt("探针")
                .model(model)
                .stateStore(store)
                .permissionContext(ctx)
                .build();
        AgentState st2 = react.getAgentState(USER, oldSid);
        dumpState("ReActAgent 老会话", st2);
        AgentState st3 = react.getAgentState(USER, "sReactNew");
        dumpState("ReActAgent 全新会话", st3);
    }

    private static void dump(String label, JsonFileAgentStateStore store, HarnessAgent agent,
                             String user, String sid) {
        Object mode = null;
        try {
            mode = agent.getPermissionMode(user, sid);
        } catch (Exception e) {
            mode = "异常:" + e;
        }
        AgentState st = store.get(user, sid, "agent_state", AgentState.class).orElse(null);
        System.out.println("PROBE [" + label + "] getPermissionMode=" + mode
                + " 落盘=" + (st == null ? "无状态文件" : desc(st.getPermissionContext())));
    }

    private static void dumpState(String label, AgentState st) {
        System.out.println("PROBE [" + label + "] 内存态=" + desc(st.getPermissionContext()));
    }

    private static String desc(PermissionContextState pc) {
        if (pc == null) {
            return "null";
        }
        return "trivial=" + pc.isTrivial() + " mode=" + pc.getMode()
                + " askKeys=" + pc.getAskRules().keySet()
                + " allowKeys=" + pc.getAllowRules().keySet()
                + " denyKeys=" + pc.getDenyRules().keySet();
    }
}
