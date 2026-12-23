package com.pilot.server.model;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.pilot.core.util.Texts;

/**
 * 配置文件里的模型默认值；options 为界面下拉候选名，可通过 pilot.model.options 覆盖。
 */
@ConfigurationProperties(prefix = "pilot.model")
public record ModelProperties(String apiKey, String endpoint, String model, List<String> options) {

    public static final List<String> DEFAULT_OPTIONS = List.of("gpt-6-sol", "gpt-5.1", "gpt-5.1-mini", "deepseek-chat");

    public ModelProperties {
        options = options == null || options.isEmpty() ? DEFAULT_OPTIONS : List.copyOf(options);
    }

    /** 覆盖默认 toString，避免 Spring 配置诊断或日志打印明文密钥 */
    @Override
    public String toString() {
        return "ModelProperties[apiKey=" + (!Texts.isBlank(apiKey) ? "***" : "") + ", endpoint=" + endpoint + ", model="
            + model + ", options=" + options + "]";
    }
}
