import com.fastagent.service.agent.AgentService;
import com.fastagent.tool.agent.AskUserTool;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionEngine;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.Toolkit;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * 人机交互相关的探针：不调模型、不联网，只验「配置是否真的生效」。
 *
 * <ol>
 *   <li>ask_user 注册后的 schema：{@code RuntimeContext} 不能漏进参数，questions 必须是 string；</li>
 *   <li><b>普通模式</b>：mode=BYPASS 下显式 ask 规则仍然生效（否则 ask_user 会被自动放行，永不中断）；</li>
 *   <li><b>完全访问模式</b>：一条 ask 规则都不剩、工具判定为 ALLOW，
 *       且 Toolkit 里<b>根本没有 ask_user</b>（「禁用 ask_user」必须是真的不在清单里，
 *       只给 DENY 规则的话模型仍看得见、仍会白调一次）。</li>
 * </ol>
 */
public class AskUserProbe {

    public static void main(String[] args) throws Exception {
        // ---------- 普通模式 ----------
        Toolkit safe = ownTools(false);
        System.out.println("PROBE[普通] 自有工具=" + safe.getToolNames());
        System.out.println("PROBE[普通] 含 ask_user=" + safe.getToolNames().contains("ask_user"));
        dumpSchema(safe);

        PermissionContextState askCtx = AgentService.PERMISSION_CONTEXT;
        System.out.println("PROBE[普通] 策略: mode=" + askCtx.getMode()
                + " askKeys=" + askCtx.getAskRules().keySet());
        PermissionEngine askEngine = new PermissionEngine(askCtx);
        System.out.println("PROBE[普通] 权限[ask_user]=" + behavior(askEngine, safe, "ask_user"));

        // ---------- 完全访问模式 ----------
        Toolkit full = ownTools(true);
        System.out.println("PROBE[完全访问] 自有工具=" + full.getToolNames());
        System.out.println("PROBE[完全访问] 含 ask_user=" + full.getToolNames().contains("ask_user"));

        PermissionContextState fullCtx = AgentService.PERMISSION_CONTEXT_FULL;
        System.out.println("PROBE[完全访问] 策略: mode=" + fullCtx.getMode()
                + " askKeys=" + fullCtx.getAskRules().keySet()
                + " trivial=" + fullCtx.isTrivial());
        // 用「含 ask_user 的那份 Toolkit」去问：规则没拦住它才算默认授权
        PermissionEngine fullEngine = new PermissionEngine(fullCtx);
        System.out.println("PROBE[完全访问] 权限[ask_user]=" + behavior(fullEngine, safe, "ask_user"));
        System.out.println("PROBE 两套策略互不相等="
                + !AgentService.PERMISSION_CONTEXT.equals(AgentService.PERMISSION_CONTEXT_FULL));
    }

    /** 反射取私有的 toolkitWithOwnTools —— 只为在探针里看到真实的自有工具清单 */
    private static Toolkit ownTools(boolean fullAccess) throws Exception {
        AgentService svc = new AgentService(null, null, null, null, null);
        Method m = AgentService.class.getDeclaredMethod("toolkitWithOwnTools", boolean.class);
        m.setAccessible(true);
        return (Toolkit) m.invoke(svc, fullAccess);
    }

    private static String behavior(PermissionEngine engine, Toolkit tk, String tool) {
        ToolBase t = (ToolBase) tk.getTool(tool);
        if (t == null) {
            return "工具未注册";
        }
        PermissionDecision d = engine.checkPermission(t, Map.of()).block();
        return d == null ? "null" : d.getBehavior() + " reason=" + d.getDecisionReason();
    }

    private static void dumpSchema(Toolkit tk) {
        for (ToolSchema s : tk.getToolSchemas()) {
            if (!s.getName().equals(AskUserTool.TOOL_NAME)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> props = (Map<String, Object>) s.getParameters().get("properties");
            System.out.println("PROBE schema.params=" + (props == null ? "null" : props.keySet()));
            System.out.println("PROBE schema.required=" + s.getParameters().get("required"));
            // RuntimeContext 是框架注入的，漏进 schema 会让模型被迫编一个 ctx 出来
            System.out.println("PROBE 泄漏 ctx=" + (props != null && props.containsKey("ctx")));
            if (props != null && props.get("questions") instanceof Map<?, ?> q) {
                System.out.println("PROBE questions.type=" + q.get("type"));
            }
            System.out.println("PROBE 参数顺序=" + List.copyOf(props.keySet()));
        }
    }
}
