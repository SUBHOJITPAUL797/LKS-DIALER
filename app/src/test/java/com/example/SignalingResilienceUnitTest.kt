package com.example

import com.example.data.model.CallStatus
import com.example.data.model.CallType
import com.example.webrtc.CallFirestoreRestClient
import com.example.webrtc.ResilientDns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SignalingResilienceUnitTest {

    @Test
    fun parseDohAnswerIps_extractsOnlyIpRecordsAndIgnoresCnames() {
        val json = """
            {
              "Status": 0,
              "Answer": [
                {"name": "firestore.googleapis.com.", "type": 5, "data": "googleapis.l.google.com."},
                {"name": "googleapis.l.google.com.", "type": 1, "data": "142.250.193.106"},
                {"name": "googleapis.l.google.com.", "type": 28, "data": "2404:6800:4009:826::200a"}
              ]
            }
        """.trimIndent()

        val ips = ResilientDns.parseDohAnswerIps(json)
        assertEquals(listOf("142.250.193.106", "2404:6800:4009:826::200a"), ips)
    }

    @Test
    fun parseDohAnswerIps_returnsEmptyOnNonZeroDnsStatus() {
        val json = """{"Status": 3, "Answer": [{"type": 1, "data": "1.2.3.4"}]}"""
        assertTrue(ResilientDns.parseDohAnswerIps(json).isEmpty())
    }

    @Test
    fun restClient_parsesRunQueryIncomingCallWithCreatedAtAndDocName() {
        val runQueryJson = """
            [
              {
                "document": {
                  "name": "projects/lks-dialer/databases/(default)/documents/calls/call-abc-123",
                  "fields": {
                    "callerNumber": {"stringValue": "+918927408840"},
                    "calleeNumber": {"stringValue": "+912631200445"},
                    "callerName": {"stringValue": "Babai"},
                    "callType": {"stringValue": "AUDIO"},
                    "status": {"stringValue": "CALLING"},
                    "createdAt": {"integerValue": "1796057200000"}
                  }
                }
              }
            ]
        """.trimIndent()

        val calls = CallFirestoreRestClient.parseRunQueryCallDocs(runQueryJson)
        assertEquals(1, calls.size)
        val dto = calls.first()
        assertEquals("call-abc-123", dto.callId)
        assertEquals("+918927408840", dto.callerNumber)
        assertEquals("+912631200445", dto.calleeNumber)
        assertEquals(CallType.AUDIO, dto.callType)
        assertEquals(CallStatus.CALLING, dto.status)
        assertEquals(1796057200000L, dto.createdAt)
    }

    @Test
    fun restClient_buildsValidStructuredRunQueryPayload() {
        val payload = CallFirestoreRestClient.buildIncomingCallRunQueryBody(listOf("+912631200445", "2631200445"))
        assertTrue(payload.contains("\"collectionId\":\"calls\""))
        assertTrue(payload.contains("\"fieldPath\":\"calleeNumber\""))
        assertTrue(payload.contains("\"op\":\"IN\""))
        assertTrue(payload.contains("+912631200445"))
        assertTrue(payload.contains("2631200445"))
    }
}
