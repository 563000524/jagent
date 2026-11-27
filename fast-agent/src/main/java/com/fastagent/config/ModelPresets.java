package com.fastagent.config;

import com.fastagent.entity.model.ModelEntry;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 预设模型：随应用发布，写在 {@code application.yml} 的 {@code fastagent.models} 下。
 *
 * <p><b>与 {@code models.json} 的分工</b>：这里放「开箱可用」的几条（含 Key），
 * 用户的 {@code models.json} 只放自己新增的自定义模型。界面上两者一起列出，
 * 预设只读（可设为默认、可在对话里选用），不进用户文件，因此升级应用时预设会跟着更新。
 *
 * <p>Key 直接写在配置里是刻意的：这是个人本机应用，预设就是「拿来就能用」；
 * 需要换 Key 时改 {@code application.yml} 重建即可，不用每台机器重新填一遍。
 * 逐用户的隔离由 {@code models.json} 承担（自定义模型与用户的 Key 仍然每个账号各一份）。
 */
@Component
@ConfigurationProperties(prefix = "fastagent")
public class ModelPresets {

    /** 预设模型列表，顺序即界面顺序 */
    private List<ModelEntry> models = new ArrayList<>();

    public List<ModelEntry> getModels() {
        return models;
    }

    public void setModels(List<ModelEntry> models) {
        this.models = models == null ? new ArrayList<>() : models;
    }

    /** 规整后的副本：配置是共享的，任何调用方都不该改到这里 */
    public List<ModelEntry> list() {
        List<ModelEntry> out = new ArrayList<>();
        for (ModelEntry m : models) {
            if (m == null || m.getId() == null || m.getId().isBlank()) {
                continue;
            }
            ModelEntry c = m.copy();
            c.normalize();
            c.setActive(false);
            out.add(c);
        }
        return out;
    }
}
