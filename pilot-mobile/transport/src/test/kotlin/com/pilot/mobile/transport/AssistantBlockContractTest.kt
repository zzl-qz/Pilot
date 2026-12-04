package com.pilot.mobile.transport

import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AssistantBlockContractTest {
    private fun event(json: String) = Protocol.json.parseToJsonElement(json).jsonObject

    @Test
    fun reducesNativeBlocksIdempotentlyAcrossPreviewsRetriesReconnectAndDualWrite() {
        val conv = Conversation()
        conv.historyVersion(0)

        // 与 Java / Web 端共享同一契约事件流：思考 -> 过程说明 -> 工具 -> 重试作废 -> 最终块 + 双写 delta
        val stream = listOf(
            """{"sequence":1,"type":"run.started","runId":"r1","payload":{"input":"排查问题"}}""",
            """{"sequence":1,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":1,"payload":{"blockId":"r1:0:0","ordinal":0,"kind":"reasoning","revision":1,"delta":"先定位根因"}}""",
            """{"sequence":2,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:0:0","ordinal":0,"kind":"reasoning","revision":2,"text":"先定位根因","settled":true}}""",
            """{"sequence":2,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":2,"payload":{"blockId":"r1:0:1","ordinal":1,"kind":"text","revision":1,"delta":"先读配置。"}}""",
            """{"sequence":3,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:0:1","ordinal":1,"kind":"text","revision":2,"text":"先读配置。","settled":true,"phase":"commentary"}}""",
            """{"sequence":4,"type":"tool.started","runId":"r1","payload":{"callId":"c1","name":"read_file","summary":"path=a.kt"}}""",
            """{"sequence":4,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":3,"payload":{"blockId":"r1:0:2","ordinal":2,"kind":"tool","revision":1,"toolCall":{"callId":"c1","name":"read_file","args":"path=a.kt","status":"run"}}}""",
            """{"sequence":5,"type":"tool.completed","runId":"r1","payload":{"callId":"c1","resultSummary":"OK","latencyMs":15}}""",
            """{"sequence":6,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:0:2","ordinal":2,"kind":"tool","revision":2,"toolCall":{"callId":"c1","name":"read_file","args":"path=a.kt","status":"ok","body":"OK","meta":"15 ms"},"settled":true}}""",
            // 复读作废块：必须被隐藏，且不能阻挡重试块
            """{"sequence":6,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":4,"payload":{"blockId":"r1:0:3","ordinal":3,"kind":"text","revision":1,"delta":"错误重复"}}""",
            """{"sequence":7,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:0:3","ordinal":3,"kind":"text","revision":3,"settled":false,"aborted":true}}""",
            // 重试新块 + 重复投递旧 revision
            """{"sequence":7,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":5,"payload":{"blockId":"r1:1:3","ordinal":3,"kind":"text","revision":1,"delta":"最终"}}""",
            """{"sequence":7,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":6,"payload":{"blockId":"r1:1:3","ordinal":3,"kind":"text","revision":2,"delta":"结论"}}""",
            """{"sequence":7,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":7,"payload":{"blockId":"r1:1:3","ordinal":3,"kind":"text","revision":1,"delta":"过期碎片"}}""",
            """{"sequence":8,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:1:3","ordinal":3,"kind":"text","revision":3,"text":"最终结论","settled":true,"phase":"final"}}""",
            // 双写旧 delta 不得产生重复正文
            """{"sequence":9,"type":"assistant.delta","runId":"r1","payload":{"text":"最终结论"}}""",
            """{"sequence":10,"type":"run.completed","runId":"r1","payload":{"summary":"最终结论"}}"""
        )

        for (raw in stream) conv.accept(event(raw))
        assertEquals(10L, conv.cursor)

        val blocks = conv.blocksForRun("r1")
        assertEquals(listOf("r1:0:0", "r1:0:1", "r1:0:2", "r1:1:3"), blocks.map { it.blockId })
        assertEquals(listOf(0, 1, 2, 3), blocks.map { it.ordinal })
        assertEquals(listOf("reasoning", "text", "tool", "text"), blocks.map { it.kind })
        assertEquals("commentary", blocks[1].phase)
        assertEquals("先读配置。", blocks[1].text)
        assertEquals("ok", blocks[2].toolCall?.status)
        assertEquals("final", blocks[3].phase)
        assertEquals("最终结论", blocks[3].text)

        val rows = conv.snapshot()
        assertEquals(1, rows.count { it.role == "assistant" && it.phase == "final" })
        assertEquals(1, rows.count { it.role == "assistant" && it.phase == "commentary" })
        assertTrue(rows.none { it.text.contains("错误重复") || it.text.contains("过期碎片") })
    }

    @Test
    fun reconnectStreamPreviewRestoresInFlightBlocksAndContinues() {
        val conv = Conversation()
        conv.historyVersion(0)
        conv.accept(event("""{"sequence":1,"type":"run.started","runId":"r1","payload":{"input":"继续"}}"""))
        conv.accept(event("""{"type":"stream.preview","payload":{"runId":"r1","previewId":"p1","previewOffset":3,"baseSequence":1,"historyRevision":0,"text":"旧文本","reasoning":"","complete":true,"blocks":[{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":2,"settled":false,"text":"已经吐出"}]}}"""))
        assertEquals(listOf("已经吐出"), conv.snapshot().filter { it.role == "assistant" }.map { it.text })

        conv.accept(event("""{"sequence":1,"type":"assistant.block.preview","runId":"r1","previewId":"p1","previewOffset":4,"payload":{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":3,"delta":"的一半"}}"""))
        assertEquals(listOf("已经吐出的一半"), conv.snapshot().filter { it.role == "assistant" }.map { it.text })

        conv.accept(event("""{"sequence":2,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":4,"text":"已经吐出的一半完成","settled":true,"phase":"final"}}"""))
        assertEquals(listOf("已经吐出的一半完成"), conv.snapshot().filter { it.role == "assistant" }.map { it.text })
    }
}
