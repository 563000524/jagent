import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

import java.util.List;

/** 用真实 OpenAIChatModel 向本地 Mock 模型 API 发一次提问。 */
public class ModelApiProbe {
    public static void main(String[] args) {
        OpenAIChatModel model = OpenAIChatModel.builder()
                .apiKey("sk-mock-1234567890abcdef")
                .baseUrl("http://127.0.0.1:18080")
                .endpointPath("/v1/chat/completions")
                .modelName("mock-model")
                .stream(true)
                .build();

        Msg system = Msg.builder()
                .role(MsgRole.SYSTEM)
                .textContent("你是 fast-agent 的助手，回答要简短。")
                .build();

        Msg msg = Msg.builder()
                .role(MsgRole.USER)
                .textContent("你好，请用一句话介绍你自己。")
                .build();

        GenerateOptions opts = GenerateOptions.builder().temperature(0.7).build();

        StringBuilder sb = new StringBuilder();
        model.stream(List.of(system, msg), List.of(), opts)
                .doOnNext(r -> {
                    for (var c : r.getContent()) {
                        if (c instanceof io.agentscope.core.message.TextBlock tb) {
                            sb.append(tb.getText());
                        }
                    }
                })
                .blockLast();

        System.out.println("模型返回: " + sb);
    }
}
