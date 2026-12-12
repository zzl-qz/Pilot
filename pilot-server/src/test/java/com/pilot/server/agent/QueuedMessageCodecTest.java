package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.Attachment;
import com.pilot.server.run.RunStarter.QueueRequirements;
import com.pilot.server.run.RunStarter.QueuedMessage;

/** 队列条目的统一 JSON 编解码回归。 */
class QueuedMessageCodecTest {
    @Test
    void plainMessageRoundTripsAsJson() {
        String encoded = QueuedMessageCodec.encode(new QueuedMessage("普通消息", List.of(), List.of()));
        assertTrue(encoded.startsWith("{"));
        assertEquals("普通消息", QueuedMessageCodec.decode(encoded).content());
    }

    @Test
    void requirementsRoundTripAndSurviveWithoutAttachments() {
        var requirements = new QueueRequirements(List.of("别动 pom", "保留 API"), List.of("覆盖失败路径"));
        String encoded = QueuedMessageCodec.encode(new QueuedMessage("补测试", List.of(), List.of(), requirements));
        var decoded = QueuedMessageCodec.decode(encoded);
        assertEquals("补测试", decoded.content());
        assertEquals(List.of("别动 pom", "保留 API"), decoded.requirements().constraints());
        assertEquals(List.of("覆盖失败路径"), decoded.requirements().acceptance());
        assertTrue(decoded.attachments().isEmpty());
    }

    @Test
    void attachmentsAndRequirementsRoundTripTogether() {
        var attachment = new Attachment("a.png", "image/png", "/tmp/a.png");
        var requirements = new QueueRequirements(List.of(), List.of("通过"));
        var decoded = QueuedMessageCodec
            .decode(QueuedMessageCodec.encode(new QueuedMessage("看图", List.of(attachment), List.of(0), requirements)));
        assertEquals("看图", decoded.content());
        assertEquals(1, decoded.attachments().size());
        assertEquals(List.of(0), decoded.imagePositions());
        assertEquals(List.of("通过"), decoded.requirements().acceptance());
    }

    @Test
    void blankRequirementLinesAreDropped() {
        var requirements = new QueueRequirements(Arrays.asList("  ", "保留 API ", null), Arrays.asList(""));
        assertEquals(List.of("保留 API"), requirements.constraints());
        assertTrue(requirements.acceptance().isEmpty());
        assertTrue(!requirements.empty());
    }

    @Test
    void queueKeepsOverridesWhenEditedAndLoadsOlderEntriesWithoutAProfile() {
        var queued = new QueuedMessage("继续", List.of(), List.of(), null, "plan", "inspect", "max", "relay", true);
        var decoded = QueuedMessageCodec.decode(QueuedMessageCodec.encode(queued)).withContent("继续核实")
            .withRequirements(new QueueRequirements(List.of(), List.of("测试通过")));
        assertEquals("max", decoded.reasoningEffort());
        assertEquals("relay", decoded.modelProfileId());
        assertTrue(decoded.boost());
        var old = QueuedMessageCodec.decode("{\"content\":\"旧记录\"}");
        assertEquals("旧记录", old.content());
        assertNull(old.reasoningEffort());
        assertNull(old.modelProfileId());
        assertTrue(!old.boost());
    }

    @Test
    void skillRoundTripsInQueuedMessage() {
        String encoded =
            QueuedMessageCodec.encode(new QueuedMessage("审阅本次改动", List.of(), List.of(), null, "plan", "code-review"));
        var decoded = QueuedMessageCodec.decode(encoded);
        assertEquals("审阅本次改动", decoded.content());
        assertEquals("plan", decoded.mode());
        assertEquals("code-review", decoded.skill());

        var edited = decoded.withContent("改一下审阅重点");
        assertEquals("code-review", edited.skill(), "编辑排队消息正文不应丢失已绑定的技能");

        var minimal = QueuedMessageCodec.decode("{\"content\":\"普通\",\"attachments\":[],\"imagePositions\":[]}");
        assertNull(minimal.skill());
        assertNull(minimal.requirements());
    }
}
