package com.fastagent.web.model;

import com.fastagent.web.model.resp.BalanceView;
import com.fastagent.web.model.resp.ModelView;
import com.fastagent.web.model.resp.ModelsView;

import com.fastagent.util.UserPaths;
import com.fastagent.util.AuthSupport;
import com.fastagent.entity.model.ModelEntry;
import com.fastagent.service.biz.model.BalanceService;
import com.fastagent.service.biz.model.ModelsService;
import com.fastagent.service.bus.chat.ChatService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;

/**
 * 模型配置接口，读写 {@code ~/.jagent/<userId>/models.json}（按用户隔离）。
 *
 * <p>注意：模型 id 里通常带斜杠（如 {@code deepseek-ai/DeepSeek-V4-Flash}），
 * 放进路径会被 Tomcat 拦掉，因此 id 一律走查询参数或请求体。
 */
@RestController
@RequestMapping("/api/models")
public class ModelsController {

    @Autowired
    private ModelsService modelsService;
    @Autowired
    private ChatService chatService;
    @Autowired
    private BalanceService balanceService;


    @PostMapping("/list")
    public ModelsView list(HttpServletRequest req) {
        return view(AuthSupport.requireUserId(req));
    }

    /** 整表替换（界面上的「保存」） */
    @PostMapping("/save-all")
    public ModelsView saveAll(@RequestBody List<ModelView> incoming, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        List<ModelEntry> entries = incoming == null ? List.of()
                : incoming.stream().map(ModelView::toEntry).toList();
        modelsService.saveAll(userId, entries);
        chatService.invalidateAgents(userId);
        return view(userId);
    }

    /**
     * 新增或更新一条。
     *
     * <p>{@code originalId} 只在「编辑并改了模型名」时需要：id 同时是发给模型的模型名，
     * 界面上可以改，但改完必须仍是同一条记录（重命名），不能变成新增。
     * 不传即新增；新增时同名会被覆盖。
     */
    @PostMapping
    public ModelsView upsert(@RequestBody ModelView incoming,
                             @RequestParam(value = "originalId", required = false) String originalId,
                             HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        modelsService.upsert(userId, originalId, incoming.toEntry());
        chatService.invalidateAgents(userId);
        return view(userId);
    }

    /**
     * 调整顺序（数组顺序即优先级）。
     *
     * <p>只接收 id 数组，其余字段从现有配置取 —— 让排序成为一个不会碰到 Key 的纯操作。
     */
    @PostMapping("/reorder")
    public ModelsView reorder(@RequestBody List<String> ids, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        modelsService.reorder(userId, ids);
        chatService.invalidateAgents(userId);
        return view(userId);
    }

    @PostMapping("/delete")
    public ModelsView delete(@RequestParam("id") String id, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        modelsService.delete(userId, id);
        chatService.invalidateAgents(userId);
        return view(userId);
    }

    /** 切换当前使用的模型 */
    @PostMapping("/activate")
    public ModelsView activate(@RequestParam("id") String id, HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        modelsService.activate(userId, id);
        chatService.invalidateAgents(userId);
        return view(userId);
    }

    /**
     * 查询账户余额（目前对应 DeepSeek 的 {@code GET /user/balance}）。
     *
     * <p>{@code id} 不传就用当前激活的模型 —— 界面上切换模型后会立刻重新查一次。
     * 失败不抛异常，一律返回 {@code ok=false} + message，前端据此决定要不要显示。
     */
    @PostMapping("/balance")
    public BalanceView balance(@RequestParam(value = "id", required = false) String id,
                               HttpServletRequest req) {
        String userId = AuthSupport.requireUserId(req);
        ModelEntry model = (id == null || id.isBlank())
                ? modelsService.active(userId)
                : modelsService.byId(userId, id);
        return balanceService.query(model);
    }

    private ModelsView view(String userId) {
        ModelEntry active = modelsService.active(userId);
        String activeId = active == null ? null : active.getId();
        java.util.Set<String> presetIds = modelsService.presets().stream()
                .map(ModelEntry::getId)
                .collect(java.util.stream.Collectors.toSet());
        List<ModelView> list = modelsService.list(userId).stream()
                .map((e) -> ModelView.of(e, presetIds.contains(e.getId()),
                        e.getId() != null && e.getId().equals(activeId)))
                .toList();
        return ModelsView.of(list, activeId,
                UserPaths.of(userId).modelsFile().toString(),
                new LinkedHashMap<>(com.fastagent.entity.config.AppConfig.presets()));
    }
}
