package com.fastagent.controller.config.resp;

import com.fastagent.UserPaths;
import com.fastagent.entity.config.AppConfig;

import java.util.Map;

/**
 * 设置视图：系统提示词、生成参数，以及唯一一处数据根目录。
 *
 * <p>路径不可配置，界面只展示数据根并允许用户打开它；其余子目录由各配置页自行展示。
 * 模型相关（供应商 / Key / 模型名）不在这里，见 {@code /api/models}。
 */
public class ConfigView {

    private String systemPrompt;
    private double temperature;
    private boolean enableThinking;
    private int maxHistory;
    private Map<String, AppConfig.Preset> presets;

    /** 数据根目录：~/.jagent/<userId>/，只读 */
    private String agentDir;

    public static ConfigView of(String userId, AppConfig cfg, Map<String, AppConfig.Preset> presets) {
        ConfigView v = new ConfigView();
        v.systemPrompt = cfg.getSystemPrompt();
        v.temperature = cfg.getTemperature();
        v.enableThinking = cfg.isEnableThinking();
        v.maxHistory = cfg.getMaxHistory();
        v.presets = presets;

        UserPaths p = UserPaths.of(userId);
        p.ensureLayout();
        v.agentDir = p.root().toString();
        return v;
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

    public int getMaxHistory() {
        return maxHistory;
    }

    public void setMaxHistory(int maxHistory) {
        this.maxHistory = maxHistory;
    }

    public Map<String, AppConfig.Preset> getPresets() {
        return presets;
    }

    public void setPresets(Map<String, AppConfig.Preset> presets) {
        this.presets = presets;
    }

    public String getAgentDir() {
        return agentDir;
    }

    public void setAgentDir(String agentDir) {
        this.agentDir = agentDir;
    }
}
