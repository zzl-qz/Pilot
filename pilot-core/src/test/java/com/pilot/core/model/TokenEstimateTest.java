package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;

class TokenEstimateTest {
    @Test
    void handlesEmptyNullAndBasicAsciiProse() {
        assertEquals(0, TokenEstimate.of((String)null));
        assertEquals(0, TokenEstimate.of(""));
        assertEquals(0, TokenEstimate.of(List.of()));
        assertEquals(0, TokenEstimate.exactBpe((String)null));
        assertEquals(0, TokenEstimate.exactBpe(""));
        assertEquals(3, TokenEstimate.of("hello world"));
    }

    @Test
    void accountsForCodePunctuationMixedCjkAndSurrogatePairs() {
        String plain = "a".repeat(40);
        String denseCode = "{a:1,b:[2,3],c:(x+y)==z?1:0;d=\"ok\";e=f()}";
        assertTrue(TokenEstimate.of(denseCode) > TokenEstimate.of(plain), "高密度代码/JSON 符号应比同长度纯字母估算更高，避免长代码上下文低估");

        String mixed = "排查MemoryStore中Tantivy索引的BM25与Hybrid重排精度";
        int mixedTokens = TokenEstimate.of(mixed);
        assertTrue(mixedTokens >= 20 && mixedTokens <= 40, "中英混排估算应落在合理区间: " + mixedTokens);

        // Emoji 代理对（增补平面）按每码点 2 token 计，BMP 符号按 1 token 计
        assertEquals(6, TokenEstimate.of("🚀🔥🎉"));
        assertEquals(1, TokenEstimate.of("✅"));
    }

    @Test
    void remainsConservativeOnRepeatedOpaquePayloadsAndConsistentAcrossMessages() {
        assertEquals(8_000, TokenEstimate.of("x".repeat(32_000)));
        assertEquals(6_500, TokenEstimate.of("旧".repeat(6_500)));

        Message msg = Message.assistant("回复", List.of(new ToolCall("c1", "read_file", Map.of("path", "src/A.java"))),
            "思考过程".repeat(20));
        assertTrue(TokenEstimate.of(List.of(msg)) > 80);
    }

    @Test
    void exactBpeFallsBackGracefullyWhenNativeDisabled() {
        String sample = "public class Engine { /* 支付超时重试策略 */ }";
        String prev = System.getProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        try {
            assertEquals(TokenEstimate.of(sample), TokenEstimate.exactBpe(sample));
            assertEquals(TokenEstimate.of(sample), TokenEstimate.exactBpe(sample, "cl100k_base"));
            List<Message> msgs = List.of(Message.user(sample));
            assertEquals(TokenEstimate.of(msgs), TokenEstimate.exactBpe(msgs, "cl100k_base"));
        } finally {
            if (prev == null) {
                System.clearProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
            } else {
                System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, prev);
            }
            PilotNativeLibrary.resetForTests();
        }
    }
}
