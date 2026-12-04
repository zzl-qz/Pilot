package com.pilot.mobile.transport

import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 移动端传输归约器对抗性测试：
 * 覆盖作废块复活攻击、delta 先于 block 到达时的重复行防护、未知块类型向前兼容、
 * 异常终态未定稿块收敛、畸形 JSON 容错以及长会话内存上限约束。
 */
class AssistantBlockAdversarialTest {
    private fun event(json: String) = Protocol.json.parseToJsonElement(json).jsonObject

    @Test
    fun abortedBlockCannotBeResurrectedByHigherRevisionEventPreviewOrSnapshot() {
        val conv = Conversation()
        conv.accept(event("""{"type":"stream.ready","payload":{"historyRevision":1}}"""))
        conv.accept(event("""{"sequence":1,"type":"run.started","runId":"r1","payload":{"input":"复活测试"}}"""))
        conv.accept(event("""{"sequence":1,"type":"assistant.block.preview","runId":"r1","payload":{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":1,"delta":"草稿"}}"""))
        conv.accept(event("""{"sequence":2,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":2,"settled":false,"aborted":true}}"""))
        // 试图用更高 revision 的 settled 块、预览与重连快照复活
        conv.accept(event("""{"sequence":3,"type":"assistant.block","runId":"r1","payload":{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":99,"text":"恶意复活正文","settled":true,"phase":"final"}}"""))
        conv.accept(event("""{"sequence":3,"type":"assistant.block.preview","runId":"r1","payload":{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":100,"delta":"恶意复活预览"}}"""))
        conv.accept(event("""{"type":"stream.preview","payload":{"runId":"r1","historyRevision":1,"baseSequence":3,"previewId":"p1","previewOffset":1,"complete":true,"blocks":[{"blockId":"r1:0:0","ordinal":0,"kind":"text","revision":101,"settled":false,"text":"恶意复活快照"}]}}"""))

        assertTrue(conv.blocksForRun("r1").isEmpty())
        assertFalse(conv.snapshot().any { it.text.contains("恶意复活") })
    }

    @Test
    fun legacyDeltaEventIsIgnoredAndDoesNotDuplicateAssistantRow() {
        val conv = Conversation()
        conv.accept(event("""{"type":"stream.ready","payload":{"historyRevision":1}}"""))
        conv.accept(event("""{"sequence":1,"type":"run.started","runId":"r_ord","payload":{"input":"旧事件忽略"}}"""))
        conv.accept(event("""{"sequence":2,"type":"assistant.delta","runId":"r_ord","payload":{"text":"旧事件正文"}}"""))
        conv.accept(event("""{"sequence":3,"type":"assistant.block","runId":"r_ord","payload":{"blockId":"r_ord:0:0","ordinal":0,"kind":"text","revision":1,"text":"唯一结论","settled":true,"phase":"final"}}"""))

        val assistantRows = conv.snapshot().filter { it.role == "assistant" }
        assertEquals(1, assistantRows.size)
        assertEquals("r_ord:0:0", assistantRows.first().blockId)
        assertEquals("唯一结论", assistantRows.first().text)
    }

    @Test
    fun unknownFutureKindAndMalformedPayloadsAreIgnoredWithoutCorruptingTranscript() {
        val conv = Conversation()
        conv.accept(event("""{"type":"stream.ready","payload":{"historyRevision":1}}"""))
        conv.accept(event("""{"sequence":1,"type":"run.started","runId":"r_bad","payload":{"input":"畸形载荷"}}"""))
        conv.accept(event("""{"sequence":2,"type":"assistant.block","runId":"r_bad","payload":{"blockId":"r_bad:0:0","ordinal":0,"kind":"future_widget_v9","revision":1,"text":"不应冒充正文","settled":true}}"""))
        conv.accept(event("""{"sequence":3,"type":"assistant.block","runId":"r_bad","payload":{"blockId":"","ordinal":1,"kind":"text","revision":1,"text":"空id","settled":true}}"""))
        conv.accept(event("""{"sequence":4,"type":"assistant.block","runId":"r_bad","payload":{"blockId":"r_bad:0:badord","ordinal":"not_a_num","kind":"text","revision":1,"text":"坏序号","settled":true}}"""))
        conv.accept(event("""{"sequence":5,"type":"assistant.block","runId":"r_bad","payload":{"blockId":"r_bad:0:ok","ordinal":0,"kind":"text","revision":1,"text":"正常回复","settled":true,"phase":"final"}}"""))

        val assistantRows = conv.snapshot().filter { it.role == "assistant" }
        assertEquals(1, assistantRows.size)
        assertEquals("正常回复", assistantRows.first().text)
    }

    @Test
    fun unsettledPreviewTextSettlesOnRunCompletedAndAbortsOnRunCancelled() {
        val conv = Conversation()
        conv.accept(event("""{"type":"stream.ready","payload":{"historyRevision":1}}"""))
        conv.accept(event("""{"sequence":1,"type":"run.started","runId":"r_fin","payload":{"input":"异常结束"}}"""))
        conv.accept(event("""{"sequence":1,"type":"assistant.block.preview","runId":"r_fin","payload":{"blockId":"r_fin:0:0","ordinal":0,"kind":"text","revision":1,"delta":"流式已输出但缺定稿包"}}"""))
        conv.accept(event("""{"sequence":2,"type":"run.completed","runId":"r_fin","payload":{"summary":"done"}}"""))

        val rowsAfterComplete = conv.snapshot().filter { it.role == "assistant" }
        assertEquals(1, rowsAfterComplete.size, "run.completed 时残留未定稿正文应收敛入行而不是凭空消失")
        assertTrue(rowsAfterComplete.first().settled)
        assertEquals("流式已输出但缺定稿包", rowsAfterComplete.first().text)

        conv.accept(event("""{"sequence":3,"type":"run.started","runId":"r_can","payload":{"input":"取消测试"}}"""))
        conv.accept(event("""{"sequence":3,"type":"assistant.block.preview","runId":"r_can","payload":{"blockId":"r_can:0:0","ordinal":0,"kind":"text","revision":1,"delta":"半截取消草稿"}}"""))
        conv.accept(event("""{"sequence":4,"type":"run.cancelled","runId":"r_can","payload":{"reason":"user"}}"""))
        assertFalse(conv.snapshot().any { it.text.contains("半截取消草稿") })
    }

    @Test
    fun longSessionEvictsOldBlocksSoMemoryStaysBounded() {
        val conv = Conversation(maxRows = 20)
        conv.accept(event("""{"type":"stream.ready","payload":{"historyRevision":1}}"""))
        var seq = 1L
        for (i in 1..120) {
            val run = "run_$i"
            conv.accept(event("""{"sequence":${seq++},"type":"run.started","runId":"$run","payload":{"input":"q$i"}}"""))
            conv.accept(event("""{"sequence":${seq++},"type":"assistant.block","runId":"$run","payload":{"blockId":"$run:0:0","ordinal":0,"kind":"text","revision":1,"text":"answer-$i","settled":true,"phase":"final"}}"""))
            conv.accept(event("""{"sequence":${seq++},"type":"run.completed","runId":"$run","payload":{"summary":"ok"}}"""))
        }
        assertTrue(conv.snapshot().size <= 20, "rows 应被 maxRows=20 限制")
        assertTrue(conv.blocksForRun("run_1").isEmpty(), "最老已淘汰运行的块缓存应被回收，防止长会话内存泄漏")
        assertEquals(1, conv.blocksForRun("run_120").size)
    }
}
