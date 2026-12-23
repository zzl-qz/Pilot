package com.pilot.kit.provider;

import lombok.Getter;

import java.util.function.Consumer;

/**
 * 流式模型输出的增量回调接收器（分别承接正文片段与思考片段）
 */
@Getter
public class WireDeltaSink {

    public static final WireDeltaSink NOOP = new WireDeltaSink(null, null);

    private final Consumer<String> text; // 正文增量回调
    private final Consumer<String> reasoning; // 思考过程增量回调

    public WireDeltaSink(Consumer<String> text, Consumer<String> reasoning) {
        this.text = text;
        this.reasoning = reasoning;
    }

    public void emitText(String piece) {
        if (text != null && piece != null && !piece.isEmpty()) {
            text.accept(piece);
        }
    }

    public void emitReasoning(String piece) {
        if (reasoning != null && piece != null && !piece.isEmpty()) {
            reasoning.accept(piece);
        }
    }
}
