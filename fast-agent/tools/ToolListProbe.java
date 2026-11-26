import com.fastagent.service.agent.AssetService;
import com.fastagent.service.agent.AgentService;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.tools.ToolsConfig;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 「设置 → 工具」面板里能看到哪些工具？勾掉之后真的会消失吗？
 *
 * <p>三件事：
 * <ol>
 *   <li>面板数据源 {@link AssetService#builtinToolNames()} 里有没有自有工具（{@code ask_user} /
 *       {@code deliver_file}）—— 修复前是一个都没有，所以界面上根本找不到可以勾选 ask_user 的项；</li>
 *   <li>面板清单 ⊇ {@code AgentService.ownToolNames()}：两份清单同源，不会各说各话；</li>
 *   <li>把 {@code ask_user} 放进 deny 后，真正构建出来的 agent 里它是否<b>真的没了</b>
 *       （harness 的 ToolFilter 调的是 {@code Toolkit.removeTool}，是物理移除；但它必须发生在
 *       所有工具注册之后 —— 顺序错了「关掉」就会变成摆设）。</li>
 * </ol>
 *
 * <p>不联网、不调模型。<b>必须隔离运行</b>（{@code -Dfastagent.data.dir} + {@code -Duser.home}），
 * 否则临时探测目录会落进真实数据根。
 */
public class ToolListProbe {

    public static void main(String[] args) throws Exception {
        String dataDir = System.getProperty("fastagent.data.dir");
        if (dataDir == null || System.getProperty("user.home") == null) {
            System.out.println("PROBE 必须用 -Dfastagent.data.dir 与 -Duser.home 隔离，已中止");
            System.exit(2);
        }
        Path work = Path.of(dataDir).resolve("probe").toAbsolutePath();
        Files.createDirectories(work.resolve("ws"));

        // ---------- 1. 面板清单 ----------
        List<String> panel = new AssetService().builtinToolNames();
        System.out.println("PROBE[面板] 共 " + panel.size() + " 项");
        System.out.println("PROBE[面板] 含 ask_user=" + panel.contains("ask_user")
                + " 含 deliver_file=" + panel.contains("deliver_file"));

        // ---------- 2. 与真实注册清单对照 ----------
        List<String> own = AgentService.ownToolNames();
        System.out.println("PROBE[自有] AgentService.ownToolNames()=" + own);
        System.out.println("PROBE 面板覆盖自有工具=" + panel.containsAll(own));

        // ---------- 3. deny 是否真的把它从 agent 里拿掉 ----------
        System.out.println("PROBE[构建·无 deny] " + builtAgent(work, List.of()).getToolkit().getToolNames()
                .contains("ask_user"));
        ToolsConfig config = new ToolsConfig();
        config.setDeny(new ArrayList<>(List.of("ask_user")));
        HarnessAgent denied = builtAgent(work, List.of("ask_user"));
        System.out.println("PROBE[构建·deny ask_user] 仍含 ask_user="
                + denied.getToolkit().getToolNames().contains("ask_user"));
        System.out.println("PROBE[构建·deny ask_user] 还剩自有工具="
                + denied.getToolkit().getToolNames().stream().filter(own::contains).toList());
    }

    /**
     * 按 AgentService 的装配方式构建一个真实 agent（只是模型指向一个必然连不上的地址，
     * 我们只读工具集、不跑推理），用来验证 tools.json 的 deny 是否落到最终工具集里。
     */
    private static HarnessAgent builtAgent(Path work, List<String> deny) throws Exception {
        Model stub = OpenAIChatModel.builder()
                .apiKey("probe")
                .baseUrl("http://127.0.0.1:1/v1")
                .modelName("probe")
                .stream(true)
                .build();
        HarnessAgent.Builder b = HarnessAgent.builder()
                .name("tool-list-probe")
                .sysPrompt("probe")
                .model(stub)
                .toolkit(ownTools(false))
                .workspace(work.resolve("ws"))
                .stateStore(new JsonFileAgentStateStore(work.resolve("state")));
        if (!deny.isEmpty()) {
            ToolsConfig c = new ToolsConfig();
            c.setDeny(new ArrayList<>(deny));
            b.toolsConfig(c);
        }
        return b.build();
    }

    /** 反射取私有的 toolkitWithOwnTools —— 探针在默认包，拿不到 private 成员 */
    private static Toolkit ownTools(boolean fullAccess) throws Exception {
        AgentService svc = new AgentService(null, null, null, null, null);
        Method m = AgentService.class.getDeclaredMethod("toolkitWithOwnTools", boolean.class);
        m.setAccessible(true);
        return (Toolkit) m.invoke(svc, fullAccess);
    }
}
