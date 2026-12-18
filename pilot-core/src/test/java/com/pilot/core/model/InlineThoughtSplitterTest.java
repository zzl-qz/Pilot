package com.pilot.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class InlineThoughtSplitterTest {
    @Test
    void splitsThinkThinkingAndThoughtTagsAcrossStreamingChunks() {
        String[] chunks = {"前导说明", "<thin",
            "king>**Implementing bounded body snapshot API****Implementing streaming snapshots**</thin", "king>正文继续",
            "<thought>Second step</thought>", "<THINK>Third step</THINK>尾声"};
        StringBuilder answer = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        InlineThoughtSplitter splitter = new InlineThoughtSplitter();
        for (String chunk : chunks) {
            splitter.accept(chunk, answer::append, reasoning::append);
        }
        splitter.finish(answer::append, reasoning::append);

        assertEquals("前导说明正文继续尾声", answer.toString());
        assertEquals(
            "**Implementing bounded body snapshot API**\n\n**Implementing streaming snapshots**Second stepThird step",
            reasoning.toString());
    }

    @Test
    void preservesCodeFencesAndInlineBacktickMentions() {
        String input =
            "示例：`<thinking>` 标签与代码块：\n```xml\n<thinking>literal</thinking>\n```\n<thinking>real thought</thinking>done";
        StringBuilder answer = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        InlineThoughtSplitter splitter = new InlineThoughtSplitter();
        splitter.accept(input, answer::append, reasoning::append);
        splitter.finish(answer::append, reasoning::append);

        assertEquals("示例：`<thinking>` 标签与代码块：\n```xml\n<thinking>literal</thinking>\n```\ndone", answer.toString());
        assertEquals("real thought", reasoning.toString());
    }

    @Test
    void normalizesGluedBoldHeadingsWithoutBreakingHorizontalRules() {
        assertTrue(InlineThoughtSplitter.containsOpeningTag("prefix <Thinking>hi</Thinking>"));
        assertFalse(InlineThoughtSplitter.containsOpeningTag("plain text"));
        assertEquals("**A**\n\n**B**\n\n****\n\n**C**",
            InlineThoughtSplitter.normalizeReasoningMarkdown("**A****B**\n\n****\n\n**C**"));
    }
}
