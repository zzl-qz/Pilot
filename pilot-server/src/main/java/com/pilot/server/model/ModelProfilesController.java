package com.pilot.server.model;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pilot.kit.util.Checks;

/**
 * 多模型配置预设管理接口：保存、编辑、删除、备用故障转移配置与一键切换。
 */
@RestController
@RequestMapping("/api/settings/model/profiles")
public class ModelProfilesController {

    private final ModelProfileStore profiles; // 模型预设存储服务

    public ModelProfilesController(ModelProfileStore profiles) {
        this.profiles = Checks.isNotNull(profiles, "profiles 不能为空");
    }

    /** 列出全部已保存模型预设及激活/备用状态 */
    @GetMapping
    public ModelProfileStore.ProfilesView list() {
        return profiles.list();
    }

    /** 新建模型预设，可选择立即激活 */
    @PostMapping
    public ModelProfileStore.ProfilesView create(@RequestBody(required = false) ModelProfileStore.SaveRequest request) {
        return profiles.create(request);
    }

    /** 编辑指定模型预设 */
    @PutMapping("/{id}")
    public ModelProfileStore.ProfilesView update(@PathVariable String id,
        @RequestBody(required = false) ModelProfileStore.SaveRequest request) {
        return profiles.update(id, request);
    }

    /** 删除指定模型预设 */
    @DeleteMapping("/{id}")
    public ModelProfileStore.ProfilesView delete(@PathVariable String id) {
        return profiles.delete(id);
    }

    /** 一键激活指定模型预设 */
    @PostMapping("/{id}/activate")
    public ModelProfileStore.ProfilesView activate(@PathVariable String id) {
        return profiles.activate(id);
    }

    /** 指定或清除自动故障转移备用预设 */
    @PutMapping("/fallback")
    public ModelProfileStore.ProfilesView setFallback(@RequestBody(required = false) FallbackRequest request) {
        return profiles.setFallback(request == null ? "" : request.profileId());
    }

    public record FallbackRequest(String profileId) {
    }
}
