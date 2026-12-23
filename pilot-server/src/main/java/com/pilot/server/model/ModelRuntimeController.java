package com.pilot.server.model;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;

/**
 * 当前模型运行时参数查询与更新接口。
 */
@RestController
@RequestMapping("/api/settings/model/runtime")
public class ModelRuntimeController {

    private final ModelRuntimeSettings settings; // 模型运行时设置服务

    public ModelRuntimeController(ModelRuntimeSettings settings) {
        this.settings = Checks.isNotNull(settings, "settings 不能为空");
    }

    /** 读取当前生效模型的运行时选项、协议、能力与超时视图 */
    @GetMapping
    public ModelRuntimeSettings.View current() {
        return settings.current();
    }

    public record Update(String model, String endpoint, ModelRuntimeSettings.Options options) {
    }

    /** 保存当前模型的运行时选项，校验失败时返回 400 */
    @PutMapping
    public ModelRuntimeSettings.View update(@RequestBody Update value) {
        try {
            Update body = Checks.isNotNull(value, "请求体不能为空");
            return settings.update(body.model(), body.endpoint(), body.options());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }
}
