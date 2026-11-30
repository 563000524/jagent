package com.fastagent.entity.config;

import com.fastagent.constant.AppConstants;
import com.fastagent.service.biz.model.ModelsService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 应用级设置，落盘于 {@code .fastagent/config.yaml}。
 *
 * <p>模型相关的字段（供应商 / URL / Key / 模型名）已经搬到 {@code models.json}，
 * 由 {@link ModelsService} 统一管理，这里只留与模型无关的部分。
 */
public class AppConfig {

    private String systemPrompt;
    private double temperature = 0.7;
    private boolean enableThinking = true;
    private int maxHistory = 20;

    /**
     * 当前默认模型的 id（新会话默认用它）。
     *
     * <p>为什么不写进 {@code models.json}：那份文件只放「自定义模型」，
     * 预设模型来自 {@code application.yml}，不在用户文件里，因此「选了哪一条」
     * 只能记在用户自己的设置里。留空表示按列表顺序取第一个可用的。
     */
    private String activeModelId = "";

    /**
     * 出厂系统提示词。
     *
     * <p>正文放在 {@code resources/prompts/system-prompt.md}，不写死在代码里 ——
     * 改提示词是运营动作，不该每次都重新编译；也能被用户在自己的 {@code config.yaml} 里覆盖。
     * 这里读不到资源时才退回一句兜底文案。
     */
    public static final String DEFAULT_SYSTEM_PROMPT = loadDefaultPrompt();

    /** 旧版默认文案。用户没改过提示词时，启动时把它换成新版（normalize 里判断） */
    private static final String LEGACY_SYSTEM_PROMPT =
            "你是 JAgent，一个专业、严谨的办公助手，擅长公文写作、会议纪要整理、数据汇总分析与日常事务处理。"
                    + "回答需结构化、结论先行、简洁准确。";

    private static String loadDefaultPrompt() {
        try (var in = AppConfig.class.getResourceAsStream("/prompts/system-prompt.md")) {
            if (in != null) {
                String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        } catch (Exception e) {
            // 读不到就是打包出了问题，但不该让应用起不来
            System.err.println("读取默认系统提示词失败: " + e.getMessage());
        }
        return "你是 JAgent，一个运行在用户本机上的办公智能体。回答结构化、结论先行、简洁准确。";
    }

    /** 新增模型时的供应商预设：填好 URL 与模型名，用户只需补 Key */
    public static Map<String, Preset> presets() {
        Map<String, Preset> m = new LinkedHashMap<>();
        m.put(AppConstants.PROVIDER_SILICONFLOW, new Preset("SiliconFlow",
                "https://api.siliconflow.cn/v1/chat/completions", "deepseek-ai/DeepSeek-V4-Flash"));
        m.put(AppConstants.PROVIDER_DEEPSEEK, new Preset("DeepSeek",
                "https://api.deepseek.com/chat/completions", "deepseek-v4-flash"));
        m.put(AppConstants.PROVIDER_GLM, new Preset("GLM Coding Plan",
                "https://open.bigmodel.cn/api/coding/paas/v4/chat/completions", "glm-5"));
        m.put(AppConstants.PROVIDER_OPENAI, new Preset("OpenAI",
                "https://api.openai.com/v1/chat/completions", "gpt-4o-mini"));
        m.put(AppConstants.PROVIDER_OLLAMA, new Preset("Ollama",
                "http://127.0.0.1:11434/v1/chat/completions", "qwen2.5:7b"));
        return m;
    }

    public static AppConfig defaults() {
        AppConfig c = new AppConfig();
        c.systemPrompt = DEFAULT_SYSTEM_PROMPT;
        c.temperature = 0.7;
        c.enableThinking = true;
        c.maxHistory = 20;
        return c;
    }

    /** 归一化：补齐默认值，避免手工改坏配置导致启动异常 */
    public void normalize() {
        if (activeModelId == null) {
            activeModelId = "";
        }
        if (maxHistory <= 0) {
            maxHistory = 20;
        }
        if (temperature < 0 || temperature > 2) {
            temperature = 0.7;
        }
        // 空、或还是旧版默认文案 —— 都当成「用户没自己改过」，升级到新版提示词。
        // 用户改过的一律保留，不要覆盖他的东西。
        if (systemPrompt == null || systemPrompt.isBlank()
                || LEGACY_SYSTEM_PROMPT.equals(systemPrompt.trim())) {
            systemPrompt = DEFAULT_SYSTEM_PROMPT;
        }
    }

    public AppConfig copy() {
        AppConfig c = new AppConfig();
        c.systemPrompt = systemPrompt;
        c.temperature = temperature;
        c.enableThinking = enableThinking;
        c.maxHistory = maxHistory;
        c.activeModelId = activeModelId;
        return c;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    public boolean isEnableThinking() {
        return enableThinking;
    }

    public void setEnableThinking(boolean enableThinking) {
        this.enableThinking = enableThinking;
    }

    public String getActiveModelId() {
        return activeModelId;
    }

    public void setActiveModelId(String activeModelId) {
        this.activeModelId = activeModelId == null ? "" : activeModelId;
    }

    public int getMaxHistory() {
        return maxHistory;
    }

    public void setMaxHistory(int maxHistory) {
        this.maxHistory = maxHistory;
    }

    /** 供应商预设 */
    public record Preset(String vendor, String url, String model) {
    }
}
