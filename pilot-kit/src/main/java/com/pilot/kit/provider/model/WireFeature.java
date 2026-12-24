package com.pilot.kit.provider.model;

/**
 * 各家模型协议对外声明支持的原生能力开关
 */
public enum WireFeature {

    PROMPT_CACHING, // 支持前缀提示词缓存
    EXTENDED_THINKING, // 支持思考过程（Reasoning / Thinking）
    ENCRYPTED_REASONING, // 支持加密回传的思考签名
    NATIVE_WEB_SEARCH, // 支持厂商内置联网搜索
    NATIVE_WEB_FETCH, // 支持厂商内置网页抓取
    STREAM_USAGE, // 流式响应里会带上 Token 用量
    TOOL_CALLS // 支持函数/工具调用
}
