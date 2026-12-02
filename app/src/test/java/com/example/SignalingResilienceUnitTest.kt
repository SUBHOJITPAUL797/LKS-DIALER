package com.example

import com.example.data.model.CallStatus
import com.example.data.model.CallType
import com.example.webrtc.CallFirestoreRestClient
import com.example.webrtc.ResilientDns
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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

    @Test
    fun iceTurnConfigManager_extractsIceUfragAndPreventsDuplicateReformattedSdpProcessing() {
        val rawOffer = """
            v=0
            o=- 12345 2 IN IP4 127.0.0.1
            s=-
            t=0 0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=ice-ufrag:X5Ow
            a=ice-pwd:secretPassword123456
            a=rtpmap:111 opus/48000/2
        """.trimIndent().replace("\n", "\r\n")

        val reformattedOfferByNativeWebRtc = """
            v=0
            o=- 12345 2 IN IP4 127.0.0.1
            s=-
            t=0 0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=ice-ufrag:X5Ow
            a=ice-pwd:secretPassword123456
            a=rtpmap:111 opus/48000/2
            a=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level
        """.trimIndent().replace("\n", "\r\n")

        assertEquals("X5Ow", com.example.webrtc.IceTurnConfigManager.extractIceUfrag(rawOffer))
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.isSameSdpIceSession(
                prevRawSdp = rawOffer,
                prevIceUfrag = "X5Ow",
                prevHasVideo = false,
                newRawSdp = reformattedOfferByNativeWebRtc
            )
        )
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.isIceRestartSdp("X5Ow", reformattedOfferByNativeWebRtc)
        )

        val videoUpgradeSameUfrag = reformattedOfferByNativeWebRtc + "\r\nm=video 9 UDP/TLS/RTP/SAVPF 96"
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.isSameSdpIceSession(
                prevRawSdp = rawOffer,
                prevIceUfrag = "X5Ow",
                prevHasVideo = false,
                newRawSdp = videoUpgradeSameUfrag
            )
        )
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.isIceRestartSdp("X5Ow", videoUpgradeSameUfrag)
        )

        val genuineIceRestart = rawOffer.replace("a=ice-ufrag:X5Ow", "a=ice-ufrag:N9Qp")
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.isIceRestartSdp("X5Ow", genuineIceRestart)
        )
    }

    @Test
    fun callPushSender_parsesHttp200WorkerResponsesCorrectly() {
        val successJson = """
            {
              "requestId": "req-1",
              "androidResult": { "name": "projects/lks-dialer/messages/msg-777" }
            }
        """.trimIndent()
        val okOutcome = com.example.webrtc.CallPushSender.parseWorkerPushResponse(200, successJson)
        assertTrue(okOutcome.httpOk)
        assertTrue(okOutcome.androidDelivered)
        org.junit.Assert.assertFalse(okOutcome.shouldEvictToken)
        assertEquals("projects/lks-dialer/messages/msg-777", okOutcome.androidMessageId)

        val fcmErrorInHttp200Json = """
            {
              "requestId": "req-2",
              "androidResult": {
                "error": {
                  "code": 404,
                  "message": "Requested entity was not found.",
                  "status": "NOT_FOUND",
                  "details": [
                    { "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError", "errorCode": "UNREGISTERED" }
                  ]
                }
              }
            }
        """.trimIndent()
        val errOutcome = com.example.webrtc.CallPushSender.parseWorkerPushResponse(200, fcmErrorInHttp200Json)
        assertTrue(errOutcome.httpOk)
        org.junit.Assert.assertFalse(errOutcome.androidDelivered)
        assertTrue(errOutcome.shouldEvictToken)
        assertEquals("NOT_FOUND", errOutcome.androidErrorStatus)
        assertEquals("UNREGISTERED", errOutcome.androidErrorCode)
    }

    @Test
    fun lksLogger_filtersNoiseAndTracksCallDiagnosticTimeline() {
        assertTrue(com.example.util.logging.LksLogger.shouldFilterNoiseLine("05-12 22:40:46.123  1234  1234 I LksBreadcrumb: hello"))
        assertTrue(com.example.util.logging.LksLogger.shouldFilterNoiseLine("05-12 22:40:46.123  1234  1234 I WebRtcEngine: a=rtpmap:111 opus/48000/2"))
        org.junit.Assert.assertFalse(com.example.util.logging.LksLogger.shouldFilterNoiseLine("05-12 22:40:46.123  1234  1234 I WebRtcEngine: ICE connection state: CONNECTED"))

        val cid = "unit-test-call-${System.nanoTime()}"
        com.example.util.logging.LksLogger.recordCallStart(cid, role = "CALLER", peer = "+918927408840", callType = "AUDIO")
        com.example.util.logging.LksLogger.recordCallPushOutcome(cid, "incoming_call", ok = false, errorSummary = "UNREGISTERED")
        com.example.util.logging.LksLogger.recordCallRestTimeout(cid)
        com.example.util.logging.LksLogger.mutateCallDiagnostic(cid) {
            it.startedAtMs = 1000L
            it.ringingAtMs = 1400L
            it.answeredAtMs = 3000L
            it.localAnswerSetAtMs = 3120L
            it.remoteAnswerSetAtMs = 3250L
            it.iceConnectedAtMs = 3480L
            it.duplicateOfferSkippedCount = 2
            it.finalStatus = "ENDED"
        }

        val summary = com.example.util.logging.LksLogger.getRecentCallSummaries().first { it["callId"] == cid }
        assertEquals("CALLER", summary["role"])
        assertEquals(1, summary["pushErr"])
        assertEquals(1, summary["restTimeouts"])
        assertEquals(2, summary["dupOffersSkipped"])
        assertEquals(400L, summary["ringDelayMs"])
        assertEquals(2000L, summary["answerDelayMs"])
        assertEquals(120L, summary["postAnswerLocalSdpMs"])
        assertEquals(250L, summary["postAnswerRemoteSdpMs"])
        assertEquals(480L, summary["iceConnectDelayMs"])
        assertEquals("incoming_call:UNREGISTERED", summary["lastPushError"])
        assertEquals("ENDED", summary["finalStatus"])
    }

    @Test
    fun raceWithGrace_returnsFastNonDesiredResultWithinGraceInsteadOfWaitingFullStalledTimeout() = runBlocking {
        // Simulate stalled gRPC taking 4000ms while fast REST returns a valid (non-desired) document in 20ms
        val stalledServer = async {
            delay(4000L)
            "STALLED_SERVER"
        }
        val fastRestNonDesired = async {
            delay(20L)
            "FAST_REST_INTERMEDIATE"
        }

        val startMs = System.currentTimeMillis()
        val winner = CallFirestoreRestClient.raceWithGrace(
            firstDeferred = stalledServer,
            secondDeferred = fastRestNonDesired,
            isDesired = { it == "DESIRED_FINAL" },
            nonDesiredGraceMs = 120L
        )
        val elapsedMs = System.currentTimeMillis() - startMs
        stalledServer.cancel()

        assertEquals("FAST_REST_INTERMEDIATE", winner)
        assertTrue("Expected raceWithGrace to return within ~140ms grace, but took ${elapsedMs}ms", elapsedMs < 800L)
    }

    @Test
    fun raceWithGrace_cancelsSlowLegImmediatelyWhenFastLegIsDesired() = runBlocking {
        val stalledServer = async {
            delay(4000L)
            "STALLED_SERVER"
        }
        val fastRestDesired = async {
            delay(15L)
            "DESIRED_ANSWER_SDP"
        }

        val startMs = System.currentTimeMillis()
        val winner = CallFirestoreRestClient.raceWithGrace(
            firstDeferred = stalledServer,
            secondDeferred = fastRestDesired,
            isDesired = { it == "DESIRED_ANSWER_SDP" },
            nonDesiredGraceMs = 250L
        )
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals("DESIRED_ANSWER_SDP", winner)
        assertTrue("Expected immediate return on desired result, took ${elapsedMs}ms", elapsedMs < 400L)
        assertTrue(stalledServer.isCancelled)
    }

    @Test
    fun iceTurnConfigManager_normalizesBloatedCloudflareTurnPortsToThreeCoreTransports() {
        val workerJsonWith6Ports = """
            {
              "iceServers": [
                {
                  "urls": [
                    "stun:stun.cloudflare.com:3478",
                    "turn:turn.cloudflare.com:3478?transport=udp",
                    "turn:turn.cloudflare.com:80?transport=udp",
                    "turn:turn.cloudflare.com:3478?transport=tcp",
                    "turn:turn.cloudflare.com:80?transport=tcp",
                    "turns:turn.cloudflare.com:5349?transport=tcp",
                    "turns:turn.cloudflare.com:443?transport=tcp"
                  ],
                  "username": "cf-user",
                  "credential": "cf-pass"
                }
              ]
            }
        """.trimIndent()

        val parsed = com.example.webrtc.IceTurnConfigManager.parseIceServersFromJson(workerJsonWith6Ports)
        org.junit.Assert.assertNotNull(parsed)
        val turnServer = parsed!!.first()
        val turnOnlyUrls = turnServer.urls.filter { it.startsWith("turn") }
        assertEquals(
            listOf(
                "turn:turn.cloudflare.com:3478?transport=udp",
                "turn:turn.cloudflare.com:3478?transport=tcp",
                "turns:turn.cloudflare.com:443?transport=tcp"
            ),
            turnOnlyUrls
        )
        val defaultServers = com.example.webrtc.IceTurnConfigManager.buildDefaultGlobalIceServers()
        assertEquals(3, defaultServers.size)
    }
}


