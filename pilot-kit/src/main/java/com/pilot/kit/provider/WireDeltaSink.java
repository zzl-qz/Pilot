package com.pilot.kit.provider;

import lombok.Getter;

import java.util.function.Consumer;

/**
 * 流式输出的增量回调盒子：把模型陆续吐出来的正文片段和思考片段分别转给上层，空片段自动忽略
 */
@Getter
public class WireDeltaSink {

    public static final WireDeltaSink NOOP = new WireDeltaSink(null, null); // 不关心流式增量时的空占位

    private final Consumer<String> text; // 正文增量回调
    private final Consumer<String> reasoning; // 思考过程增量回调

    public WireDeltaSink(Consumer<String> text, Consumer<String> reasoning) {
        this.text = text;
        this.reasoning = reasoning;
    }

    /**
     * 推送一段非空正文增量，未注册回调或内容为空时直接跳过
     */
    public void emitText(String piece) {
        if (text == null || piece == null || piece.isEmpty()) return;
        text.accept(piece);
    }

    /**
     * 推送一段非空思考过程增量，未注册回调或内容为空时直接跳过
     */
    public void emitReasoning(String piece) {
        if (reasoning == null || piece == null || piece.isEmpty()) return;
        reasoning.accept(piece);
    }
}
