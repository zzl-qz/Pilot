package com.pilot.mobile.transport

import com.pilot.mobile.transport.generated.WireAssistantBlockValues
import com.pilot.mobile.transport.generated.WireEventTypes
import com.pilot.mobile.transport.generated.WireRpcRequest
import com.pilot.mobile.transport.generated.WireRpcResponse
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WireTypesGeneratedTest {
    @Test
    fun generatedEventAndBlockConstantsMatchProtocol() {
        assertEquals("assistant.block", WireEventTypes.ASSISTANT_BLOCK)
        assertEquals("assistant.block.preview", WireEventTypes.ASSISTANT_BLOCK_PREVIEW)
        assertTrue(WireEventTypes.EPHEMERAL.contains(WireEventTypes.ASSISTANT_BLOCK_PREVIEW))
        assertTrue(WireAssistantBlockValues.SUPPORTED_KINDS.containsAll(setOf("text", "reasoning", "tool")))
    }

    @Test
    fun generatedRpcEnvelopesRoundTripThroughProtocolJson() {
        val req = WireRpcRequest(
            id = "req-1",
            method = "sessions.list",
            params = buildJsonObject { put("limit", JsonPrimitive(20)) }
        )
        val encoded = Protocol.json.encodeToString(WireRpcRequest.serializer(), req)
        val decoded = Protocol.json.decodeFromString(WireRpcRequest.serializer(), encoded)
        assertEquals(req, decoded)

        val res = Protocol.json.decodeFromString(
            WireRpcResponse.serializer(),
            """{"jsonrpc":"2.0","id":"req-1","result":{"total":1}}"""
        )
        assertEquals("2.0", res.jsonrpc)
        assertTrue(res.error == null)
    }
}
