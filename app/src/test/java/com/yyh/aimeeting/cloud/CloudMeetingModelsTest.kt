package com.yyh.aimeeting.cloud

import org.junit.Assert.assertEquals
import org.junit.Test

class CloudMeetingModelsTest {

    @Test
    fun `websocket url derives ws scheme from http base`() {
        assertEquals(
            "ws://192.168.1.23:20000/api/v1/meetings/abc/stream",
            CloudMeetingService.buildWebSocketUrl(
                "http://192.168.1.23:20000",
                "/api/v1/meetings/abc/stream",
            ),
        )
    }

    @Test
    fun `websocket url derives wss scheme from https base`() {
        assertEquals(
            "wss://cloud.example.com/api/v1/meetings/abc/stream",
            CloudMeetingService.buildWebSocketUrl(
                "https://cloud.example.com/",
                "api/v1/meetings/abc/stream",
            ),
        )
    }

    @Test
    fun `parses cloud websocket events with unknown fields ignored`() {
        val event = CloudJson.decodeFromString<CloudWsEvent>(
            """{"type":"segment","id":3,"start_ms":0,"end_ms":1200,"text":"你好","extra":"x"}""",
        )
        assertEquals("segment", event.type)
        assertEquals(3L, event.id)
        assertEquals(1200L, event.end_ms)
        assertEquals("你好", event.text)
    }
}
