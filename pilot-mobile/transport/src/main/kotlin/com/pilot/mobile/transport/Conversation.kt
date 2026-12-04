package com.pilot.mobile.transport

import com.pilot.mobile.transport.generated.WireAssistantBlockValues
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream

fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull ?: ""
fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
fun JsonObject.long(key: String): Long? = text(key).toLongOrNull()
fun JsonObject.int(key: String): Int? = text(key).toIntOrNull()
fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

data class TranscriptRow(
    val key: String,
    val role: String,
    val text: String,
    val blockId: String = "",
    val phase: String = "",
    val settled: Boolean = true
)

data class AssistantBlockToolCall(
    val callId: String,
    val name: String,
    val args: String,
    val status: String,
    val body: String = "",
    val meta: String = "",
    val agentId: String = ""
)

data class AssistantBlock(
    val blockId: String,
    val ordinal: Int,
    val kind: String,
    val revision: Int,
    val settled: Boolean,
    val phase: String = "",
    val text: String = "",
    val toolCall: AssistantBlockToolCall? = null,
    val runId: String = ""
)

/** 持久事件去重；支持协议 v2/v3 助手消息块与旧会话 v1 预览兼容，续接不会重复拼接。 */
class Conversation(private val maxRows: Int = 300) {
    private data class MutableBlock(
        val blockId: String,
        val ordinal: Int,
        val kind: String,
        var revision: Int,
        var settled: Boolean,
        var aborted: Boolean = false,
        var phase: String = "",
        val text: StringBuilder = StringBuilder(),
        var toolCall: AssistantBlockToolCall? = null,
        val runId: String = ""
    ) {
        fun immutable(): AssistantBlock = AssistantBlock(
            blockId = blockId,
            ordinal = ordinal,
            kind = kind,
            revision = revision,
            settled = settled,
            phase = phase,
            text = if (kind == "tool") "" else text.toString(),
            toolCall = toolCall,
            runId = runId
        )
    }

    var cursor: Long = 0; private set
    var historyRevision: Long? = null; private set
    var needsReplay = false; private set
    private val rows = mutableListOf<TranscriptRow>()
    private val blocksById = linkedMapOf<String, MutableBlock>()
    private val abortedBlockIds = linkedSetOf<String>()
    private val nativeBlockRuns = linkedSetOf<String>()
    private val legacyDeltaKeysByRun = mutableMapOf<String, MutableList<String>>()
    private val supportedKinds = WireAssistantBlockValues.SUPPORTED_KINDS
    private var preview = ""
    private var thinking = ""
    private var previewId = ""
    private var previewOffset = 0L
    private var rowChars = 0
    var runId = ""; private set
    var phase = ""; private set

    fun snapshot(): List<TranscriptRow> {
        val live = buildList {
            if (runId.isNotBlank() && runId in nativeBlockRuns) {
                for (block in liveBlocksFor(runId)) {
                    toTranscriptRow(block)?.let(::add)
                }
            } else {
                if (thinking.isNotBlank()) add(TranscriptRow("thinking", "thinking", thinking, settled = false))
                if (preview.isNotEmpty()) add(TranscriptRow("preview", "assistant", preview, phase = "final", settled = false))
            }
        }
        return rows + live
    }

    fun blocksForRun(targetRunId: String): List<AssistantBlock> =
        blocksById.values
            .filter { !it.aborted && it.runId == targetRunId && (if (it.kind == "tool") it.toolCall != null else it.settled || it.text.isNotEmpty()) }
            .sortedWith(compareBy<MutableBlock> { it.ordinal }.thenBy { it.blockId })
            .map { it.immutable() }

    fun reconnect() {
        preview = ""
        thinking = ""
        needsReplay = false
        blocksById.entries.removeIf { !it.value.settled && !it.value.aborted }
    }

    fun historyVersion(revision: Long) { historyRevision = revision }

    fun accept(event: JsonObject) {
        val type = event.text("type")
        val payload = event["payload"] as? JsonObject ?: return
        if (type == "stream.ready" || type == "stream.reset") {
            val revision = payload.long("historyRevision") ?: error("历史版本无效")
            if (type == "stream.reset" || historyRevision != null && historyRevision != revision) {
                rows.clear(); blocksById.clear(); abortedBlockIds.clear(); nativeBlockRuns.clear(); legacyDeltaKeysByRun.clear()
                rowChars = 0; preview = ""; thinking = ""; cursor = 0; runId = ""; phase = "重新加载历史"
                needsReplay = true
            }
            historyRevision = revision
            return
        }
        if (needsReplay) return
        if (type == "stream.preview") {
            require(payload.long("historyRevision") == historyRevision && payload.long("baseSequence") == cursor) { "临时输出历史边界不匹配" }
            require(payload.text("runId").isBlank() || runId.isBlank() || payload.text("runId") == runId) { "临时输出运行不匹配" }
            val snapRunId = payload.text("runId").ifBlank { runId }
            val snapBlocks = payload.objects("blocks")
            if (snapBlocks.isNotEmpty()) {
                if (snapRunId.isNotBlank()) nativeBlockRuns.add(snapRunId)
                for (blockObj in snapBlocks) applyBlockSnapshot(snapRunId, blockObj)
            } else if (snapRunId !in nativeBlockRuns) {
                preview = payload.text("text").take(128_000)
                val reasoning = payload.text("reasoning")
                if (reasoning.isNotBlank()) thinking = reasoning.take(4_000)
            }
            previewId = payload.text("previewId"); previewOffset = payload.long("previewOffset") ?: error("临时输出偏移无效")
            if (!payload.bool("complete")) phase = "临时输出未完整保留，等待正式结果"
            return
        }
        if (type.startsWith("stream.")) return
        val id = event.text("runId")
        if (type == "assistant.reasoning") {
            if (id in nativeBlockRuns) return
            val reset = payload.bool("reset")
            thinking = ((if (reset) "" else thinking) + payload.text("text")).takeLast(4_000)
            if (thinking.isNotBlank()) phase = "正在思考"
            return
        }
        val ephemeral = type == "assistant.preview" || type == "assistant.block.preview"
        val sequence = event.long("sequence") ?: return
        if (!ephemeral && sequence <= cursor) return
        if (ephemeral && event.text("previewId").isNotBlank()) {
            val offset = event.long("previewOffset") ?: error("临时增量偏移无效")
            if (previewId == event.text("previewId") && offset <= previewOffset) return
            previewId = event.text("previewId"); previewOffset = offset
        }
        when (type) {
            "run.started" -> {
                runId = id; phase = "正在执行"; preview = ""; thinking = ""
                val input = payload.text("input")
                if (rows.lastOrNull()?.let { it.role == "user" && it.text == input } != true) add(sequence, "user", input)
            }
            "user.message" -> add(sequence, "user", payload.text("input").ifBlank { payload.text("text") })
            "assistant.block.preview" -> applyBlockPreview(id.ifBlank { runId }, payload)
            "assistant.block" -> applyBlockEvent(id.ifBlank { runId }, sequence, payload)
            "assistant.preview" -> {
                if (id in nativeBlockRuns) return
                // reset：请求重试或输出被判为复读，上一次尝试的片段作废。
                if (payload.bool("reset")) preview = ""
                else if (id == runId || runId.isBlank()) preview = (preview + payload.text("text")).takeLast(128_000)
            }
            "assistant.delta" -> {
                preview = ""; thinking = ""
                if (id !in nativeBlockRuns) {
                    val key = add(sequence, "assistant", payload.text("text"))
                    if (key != null && id.isNotBlank()) legacyDeltaKeysByRun.getOrPut(id) { mutableListOf() }.add(key)
                }
            }
            "tool.started" -> {
                phase = "正在调用 ${payload.text("name")}"
                if (id !in nativeBlockRuns) add(sequence, "activity", phase + "\n" + payload.text("summary"))
            }
            "tool.completed" -> {
                val summary = payload.text("resultSummary").take(160)
                phase = "工具已返回"
                if (id !in nativeBlockRuns) add(sequence, "activity", if (summary.isBlank()) "工具已返回" else "完成 · $summary")
            }
            "approval.required" -> phase = "等待你的确认"
            "run.steered" -> add(sequence, "user", payload.text("content").ifBlank { payload.text("input") })
            "run.continued" -> { runId = id; phase = "正在继续" }
            "run.failed" -> { settleRunBlocks(id, false); preview = ""; thinking = ""; runId = ""; phase = "执行失败"; add(sequence, "activity", payload.text("message")) }
            "run.completed" -> { settleRunBlocks(id, false); preview = ""; thinking = ""; runId = ""; phase = "已完成" }
            "run.cancelled" -> { settleRunBlocks(id, true); preview = ""; thinking = ""; runId = ""; phase = if (payload.text("reason") == "paused") "已暂停" else "已停止" }
        }
        if (!ephemeral) cursor = sequence
    }

    private fun applyBlockPreview(targetRunId: String, payload: JsonObject) {
        val blockId = payload.text("blockId")
        if (blockId.isBlank() || blockId in abortedBlockIds) return
        val ordinal = payload.int("ordinal") ?: return
        val kind = payload.text("kind").ifBlank { "text" }
        if (kind !in supportedKinds) return
        val revision = payload.int("revision") ?: 1
        markNativeRun(targetRunId)
        val existing = blocksById[blockId]
        if (existing != null && (existing.settled || existing.revision >= revision)) return
        if (payload.bool("reset")) {
            if (existing != null) {
                existing.revision = revision
                existing.text.clear()
                existing.toolCall = null
            }
            return
        }
        val target = existing ?: MutableBlock(blockId, ordinal, kind, revision, false, runId = targetRunId).also { blocksById[blockId] = it }
        target.revision = revision
        val blockPhase = payload.text("phase")
        if (blockPhase.isNotBlank()) target.phase = blockPhase
        if (kind == "tool") {
            val call = parseToolCall(payload["toolCall"] as? JsonObject) ?: return
            target.toolCall = call
            phase = if (call.status == "wait") "等待你的确认" else "正在调用 ${call.name}"
        } else {
            val delta = payload.text("delta")
            if (delta.isNotEmpty()) {
                val limit = if (kind == "reasoning") 4_000 else 128_000
                val combined = (target.text.toString() + delta).takeLast(limit)
                target.text.clear()
                target.text.append(combined)
                if (kind == "reasoning") phase = "正在思考"
            }
        }
        evictBlocksIfNeeded()
    }

    private fun applyBlockEvent(targetRunId: String, sequence: Long, payload: JsonObject) {
        val blockId = payload.text("blockId")
        if (blockId.isBlank() || blockId in abortedBlockIds) return
        val ordinal = payload.int("ordinal") ?: return
        val kind = payload.text("kind").ifBlank { "text" }
        if (kind !in supportedKinds) return
        val revision = payload.int("revision") ?: 1
        val settled = payload.bool("settled")
        val aborted = payload.bool("aborted")
        markNativeRun(targetRunId)
        val existing = blocksById[blockId]
        if (existing != null && existing.revision >= revision) return
        if (existing != null && existing.settled && !settled && !aborted) return

        val target = existing ?: MutableBlock(blockId, ordinal, kind, revision, settled, runId = targetRunId).also { blocksById[blockId] = it }
        target.revision = revision
        val blockPhase = payload.text("phase")
        if (blockPhase.isNotBlank()) target.phase = blockPhase
        if (aborted) {
            target.aborted = true
            target.settled = false
            abortedBlockIds.add(blockId)
            removeBlockRow(blockId)
            evictBlocksIfNeeded()
            return
        }
        if (kind == "tool") {
            parseToolCall(payload["toolCall"] as? JsonObject)?.let { target.toolCall = it }
            if (settled) phase = "工具已返回"
        } else {
            val fullText = payload["text"]?.let { payload.text("text") }
            if (settled || fullText != null) {
                target.text.clear()
                target.text.append((fullText ?: "").take(128_000))
            } else {
                val delta = payload.text("delta")
                if (delta.isNotEmpty()) target.text.append(delta)
            }
        }
        target.settled = settled
        if (settled) {
            preview = ""
            if (kind == "text") thinking = ""
            upsertBlockRow(target.immutable(), sequence)
        }
        evictBlocksIfNeeded()
    }

    private fun applyBlockSnapshot(targetRunId: String, obj: JsonObject) {
        val blockId = obj.text("blockId")
        if (blockId.isBlank() || blockId in abortedBlockIds || obj.bool("aborted")) return
        val ordinal = obj.int("ordinal") ?: return
        val kind = obj.text("kind").ifBlank { "text" }
        if (kind !in supportedKinds) return
        val revision = obj.int("revision") ?: 1
        val settled = obj.bool("settled")
        markNativeRun(targetRunId)
        val existing = blocksById[blockId]
        if (existing != null && (existing.settled || existing.revision >= revision)) return
        val target = existing ?: MutableBlock(blockId, ordinal, kind, revision, settled, runId = targetRunId).also { blocksById[blockId] = it }
        target.revision = revision
        target.settled = settled
        val blockPhase = obj.text("phase")
        if (blockPhase.isNotBlank()) target.phase = blockPhase
        if (kind == "tool") {
            target.toolCall = parseToolCall(obj["toolCall"] as? JsonObject)
        } else {
            target.text.clear()
            target.text.append(obj.text("text").take(if (kind == "reasoning") 4_000 else 128_000))
        }
        evictBlocksIfNeeded()
    }

    private fun settleRunBlocks(targetRunId: String, cancelled: Boolean) {
        val effectiveRun = targetRunId.ifBlank { runId }
        if (effectiveRun.isBlank()) return
        val pending = blocksById.values
            .filter { it.runId == effectiveRun && !it.settled && !it.aborted }
            .sortedWith(compareBy<MutableBlock> { it.ordinal }.thenBy { it.blockId })
        for (block in pending) {
            if (cancelled) {
                block.aborted = true
                abortedBlockIds.add(block.blockId)
                removeBlockRow(block.blockId)
            } else if (block.kind == "tool" && block.toolCall != null) {
                block.toolCall = block.toolCall!!.copy(status = "interrupted")
                block.settled = true
                upsertBlockRow(block.immutable(), cursor)
            } else if ((block.kind == "text" || block.kind == "reasoning") && block.text.isNotBlank()) {
                block.settled = true
                upsertBlockRow(block.immutable(), cursor)
            } else {
                block.aborted = true
                abortedBlockIds.add(block.blockId)
            }
        }
        evictBlocksIfNeeded()
    }

    private fun markNativeRun(targetRunId: String) {
        if (targetRunId.isBlank()) return
        if (nativeBlockRuns.add(targetRunId)) {
            val legacyKeys = legacyDeltaKeysByRun.remove(targetRunId) ?: return
            for (key in legacyKeys) removeRowByKey(key)
        }
    }

    private fun removeRowByKey(key: String) {
        val idx = rows.indexOfFirst { it.key == key }
        if (idx >= 0) rowChars -= rows.removeAt(idx).text.length
    }

    private fun evictBlocksIfNeeded() {
        val maxBlocks = maxOf(maxRows * 3, 60)
        if (blocksById.size > maxBlocks) {
            val iter = blocksById.entries.iterator()
            while (blocksById.size > maxBlocks && iter.hasNext()) {
                val entry = iter.next()
                if (entry.value.runId != runId || entry.value.settled || entry.value.aborted) {
                    iter.remove()
                }
            }
        }
        val maxMeta = maxOf(maxRows * 2, 100)
        while (abortedBlockIds.size > maxMeta) abortedBlockIds.remove(abortedBlockIds.first())
        while (nativeBlockRuns.size > maxMeta) {
            val oldest = nativeBlockRuns.first()
            if (oldest == runId) break
            nativeBlockRuns.remove(oldest)
            legacyDeltaKeysByRun.remove(oldest)
        }
    }

    private fun liveBlocksFor(targetRunId: String): List<AssistantBlock> =
        blocksById.values
            .filter { !it.aborted && !it.settled && it.runId == targetRunId && (if (it.kind == "tool") it.toolCall != null else it.text.isNotEmpty()) }
            .sortedWith(compareBy<MutableBlock> { it.ordinal }.thenBy { it.blockId })
            .map { it.immutable() }

    private fun parseToolCall(obj: JsonObject?): AssistantBlockToolCall? {
        if (obj == null) return null
        val callId = obj.text("callId")
        val name = obj.text("name")
        if (callId.isBlank() || name.isBlank()) return null
        return AssistantBlockToolCall(
            callId = callId,
            name = name,
            args = obj.text("args"),
            status = obj.text("status").ifBlank { "run" },
            body = obj.text("body"),
            meta = obj.text("meta"),
            agentId = obj.text("agentId")
        )
    }

    private fun toTranscriptRow(block: AssistantBlock): TranscriptRow? {
        return when (block.kind) {
            "reasoning" -> if (block.text.isBlank()) null else TranscriptRow("block:${block.blockId}", "thinking", clipText(block.text), block.blockId, "", block.settled)
            "tool" -> {
                val call = block.toolCall ?: return null
                val detail = when (call.status) {
                    "ok" -> if (call.body.isBlank()) "完成 · ${call.name}" else "完成 · ${call.name} · ${call.body.take(160)}"
                    "error" -> "失败 · ${call.name} · ${call.body.take(160)}"
                    "wait" -> "等待确认 · ${call.name}\n${call.args}"
                    "interrupted" -> "已中断 · ${call.name}"
                    else -> "正在调用 ${call.name}\n${call.args}"
                }
                TranscriptRow("block:${block.blockId}", "activity", detail.trim(), block.blockId, "", block.settled)
            }
            "text" -> if (block.text.isBlank()) null else TranscriptRow(
                "block:${block.blockId}",
                "assistant",
                clipText(block.text),
                block.blockId,
                block.phase.ifBlank { "final" },
                block.settled
            )
            else -> null
        }
    }

    private fun upsertBlockRow(block: AssistantBlock, sequence: Long) {
        val row = toTranscriptRow(block) ?: return
        val existingIndex = rows.indexOfFirst { it.blockId == block.blockId }
        if (existingIndex >= 0) {
            rowChars -= rows[existingIndex].text.length
            rows[existingIndex] = row
            rowChars += row.text.length
            return
        }
        rows.add(row)
        rowChars += row.text.length
        evictIfNeeded()
    }

    private fun removeBlockRow(blockId: String) {
        val idx = rows.indexOfFirst { it.blockId == blockId }
        if (idx >= 0) {
            rowChars -= rows.removeAt(idx).text.length
        }
    }

    private fun add(sequence: Long, role: String, text: String): String? {
        if (text.isBlank()) return null
        val key = sequence.toString()
        rows.add(TranscriptRow(key, role, clipText(text)))
        rowChars += rows.last().text.length
        evictIfNeeded()
        return key
    }

    private fun clipText(text: String): String =
        if (text.length > 128_000) text.take(128_000) + "\n\n（内容较长，当前显示前 128,000 字符；完整内容请在电脑端查看。）" else text

    private fun evictIfNeeded() {
        while (rows.size > maxRows || rowChars > 4_000_000) rowChars -= rows.removeAt(0).text.length
    }
}

/** 按字节积累到换行再解码，覆盖 UTF-8 字符跨网络分片和 CRLF。 */
class SseDecoder(private val emit: (JsonObject) -> Unit) {
    private val line = ByteArrayOutputStream()
    private val data = StringBuilder()
    fun feed(bytes: ByteArray) {
        for (byte in bytes) {
            if (byte == 10.toByte()) {
                val value = line.toString("UTF-8").removeSuffix("\r"); line.reset()
                if (value.isEmpty()) {
                    if (data.isNotEmpty()) {
                        emit(Protocol.json.parseToJsonElement(data.toString().trimEnd('\n')).jsonObject)
                        data.clear()
                    }
                } else if (value.startsWith("data:")) {
                    data.append(value.removePrefix("data:").removePrefix(" ")).append('\n')
                    require(data.length <= Protocol.MAX_FRAME) { "事件过大" }
                }
            } else {
                require(line.size() < Protocol.MAX_FRAME) { "事件行过大" }; line.write(byte.toInt())
            }
        }
    }
}
