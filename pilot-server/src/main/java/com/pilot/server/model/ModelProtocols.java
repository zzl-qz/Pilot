package com.pilot.server.model;

/**
 * 模型接口协议常量：同时作为用户设置中「原生网页搜索策略」的持久化取值，协议名不可变更。
 */
final class ModelProtocols {

    static final String ANTHROPIC_MESSAGES = "anthropic-messages"; // Anthropic Messages 协议
    static final String OPENAI_RESPONSES = "openai-responses"; // OpenAI Responses 协议
    static final String CHAT_COMPLETIONS = "chat-completions"; // OpenAI 兼容 Chat Completions 协议
    static final String GEMINI_GENERATE_CONTENT = "gemini-generate-content"; // Google Gemini GenerateContent 协议
    static final String AUTO = "auto"; // 设置取值：自动识别协议与原生能力
    static final String LOCAL = "local"; // 设置取值：仅使用 Pilot 本地搜索，不启用服务端原生工具
    static final String MODELS = "models"; // 能力探测内部使用的模型列表查询路由

    private ModelProtocols() {
    }
}
