import io.agentscope.core.agui.encoder.AguiEventEncoder;
import io.agentscope.core.agui.event.AguiEvent;

import java.util.List;
import java.util.Map;

/**
 * 看一眼 AG-UI 的 {@code RUN_FINISHED + 中断} 编成 JSON 长什么样。
 *
 * <p>结论关键：本版本的 {@code AguiEvent.Interrupt} <b>不是</b> {@code AguiEvent} 的实现，
 * {@code AguiEventType} 里也没有 INTERRUPT —— 中断只能挂在 RUN_FINISHED 的 outcome 上。
 * 前端要按下面这个形状解析。
 */
public class AguiInterruptEncodeProbe {

    public static void main(String[] args) {
        AguiEvent.Interrupt it = new AguiEvent.Interrupt(
                "reply-1:call-1",
                "tool_call",
                "tool write_file requires confirmation",
                "call-1",
                Map.of("type", "object",
                        "properties", Map.of("approved", Map.of("type", "boolean"),
                                "editedArgs", Map.of("type", "object")),
                        "required", List.of("approved")),
                null,
                Map.of("toolName", "write_file",
                        "toolInput", Map.of("path", "a.txt", "content", "hi"),
                        "agentscope.interruptKind", "permission_confirm",
                        "replyId", "reply-1"));

        AguiEvent finished = new AguiEvent.RunFinished("thread-1", "run-1", null,
                new AguiEvent.RunFinishedInterruptOutcome(List.of(it)));
        System.out.println("PROBE RUN_FINISHED+interrupt = " + new AguiEventEncoder().encodeToJson(finished));

        AguiEvent plain = new AguiEvent.RunFinished("thread-1", "run-1", "done", null);
        System.out.println("PROBE RUN_FINISHED(无中断) = " + new AguiEventEncoder().encodeToJson(plain));
    }
}
