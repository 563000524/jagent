import com.fastagent.controller.workspace.resp.MessageView;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;

import java.nio.file.Path;

/**
 * 用真实落盘的会话状态验证「上下文压缩摘要」那条合成的 USER 消息能被认出来。
 *
 * <p>背景：AgentScope 压缩上下文后会在上下文最前面插一条 role=USER、
 * name={@code __compaction_summary__} 的消息，正文是「对话已被压缩」的说明加一段摘要。
 * {@code SessionController.messages()} 靠 {@link MessageView#COMPACTION_SUMMARY} 这个
 * 名字把它换成系统提示 —— 名字认不出来，用户就会在自己的提问位置上看到一段模型写的摘要。
 *
 * <p>这个探针只做一件事：把 {@code .state/<user>/<sid>/agent_state.json} 真读回来，
 * 按 {@code SessionController} 同一条判据过一遍，看摘要有没有被挑出来。
 *
 * <p>用法（在 fast-agent 目录下，编译与运行都要带 -Dfile.encoding=UTF-8）：
 * <pre>
 * javac -encoding UTF-8 -cp "target/classes;$(cat target/cp.txt)" -d target/probe tools/SummaryProbe.java
 * java -Dfile.encoding=UTF-8 -cp "target/probe;target/classes;$(cat target/cp.txt)" SummaryProbe
 * </pre>
 */
public class SummaryProbe {

    public static void main(String[] args) {
        String user = args.length > 0 ? args[0] : "cjh";
        String sid = args.length > 1 ? args[1] : "s82b41add80b6";
        Path root = Path.of(args.length > 2 ? args[2] : ".jagentspace", ".state");

        AgentState state = new JsonFileAgentStateStore(root)
                .get(user, sid, "agent_state", AgentState.class)
                .orElse(null);
        if (state == null) {
            System.out.println("没有读到状态: " + root + " / " + user + " / " + sid);
            return;
        }

        boolean sawSummary = false;
        boolean sawUserQuestion = false;
        int n = 0;
        for (Msg m : state.getContext()) {
            MessageView v = MessageView.of(m);
            if (v == null) {
                continue;
            }
            boolean summary = MessageView.COMPACTION_SUMMARY.equals(m.getName());
            sawSummary |= summary;
            sawUserQuestion |= !summary && "user".equals(v.role()) && !v.content().isBlank();
            n++;
            System.out.printf("%-10s %-9s %-24s %6d 字  %s%n",
                    summary ? "[摘要]" : "message",
                    v.role(),
                    m.getName() == null ? "-" : m.getName(),
                    v.content().length(),
                    summary ? "→ 会被换成系统提示" : "");
        }
        System.out.println();
        System.out.println("上下文条数=" + n + " 认出压缩摘要=" + sawSummary
                + " 还有真实用户提问=" + sawUserQuestion);
        System.out.println("系统提示样例: " + MessageView.notice("较早的对话已压缩为摘要").role()
                + " / " + MessageView.notice("较早的对话已压缩为摘要").content());
    }
}
