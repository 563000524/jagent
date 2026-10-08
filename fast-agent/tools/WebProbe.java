import io.agentscope.harness.agent.tool.WebTools;

/**
 * 探针：直接调用 harness 内置的 web_fetch / web_search，验证联网能力边界。
 *
 * 为什么要有它：这两个工具是 harness 无条件注册的（HarnessAgent.Builder.build 里没有开关），
 * 但「注册了」不等于「能出网」——本机需要代理才能连境外站点，而 Java 的 HttpClient
 * 只认系统属性代理（http(s).proxyHost/Port），harness 里没有注入 ProxySelector 的入口。
 * 这个探针就是用来区分「工具缺失」与「网络不通 / 缺 key」的。
 *
 * 编译：javac -encoding UTF-8 -cp "target/classes;$(cat target/cp.txt)" -d target/probe tools/WebProbe.java
 * 运行：java -Dfile.encoding=UTF-8 -cp "target/probe;target/classes;$(cat target/cp.txt)" WebProbe <url> [maxChars]
 */
public class WebProbe {

    public static void main(String[] args) {
        if (args.length < 1) {
            System.out.println("usage: WebProbe <url> [maxChars]");
            return;
        }
        int max = args.length > 1 ? Integer.parseInt(args[1]) : 300;
        WebTools.WebFetchTool fetch = new WebTools.WebFetchTool();
        long t0 = System.currentTimeMillis();
        String out = fetch.webFetch(args[0], max);
        long ms = System.currentTimeMillis() - t0;
        System.out.println("== web_fetch " + args[0] + " (" + ms + "ms) ==");
        System.out.println(out);

        // 顺便看 web_search 在无 key 时的表现（不联网，纯本地判断）
        WebTools.WebSearchTool search = new WebTools.WebSearchTool();
        System.out.println("== web_search ==");
        System.out.println(search.webSearch("fast-agent", 2));
    }
}
