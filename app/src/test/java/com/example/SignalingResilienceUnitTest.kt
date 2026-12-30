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
            it.icePath = "relay/relay(udp)"
            it.lastAudioRoute = "EARPIECE"
            it.lastAudioMode = 3
            it.maxRttMs = 145
            it.maxJitterMs = 18
            it.maxLossPct = 2
            it.lastCodec = "Opus"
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
        assertEquals("relay/relay(udp)", summary["icePath"])
        assertEquals("route=EARPIECE mode=3", summary["audioState"])
        assertTrue(summary["quality"].toString().contains("maxRtt=145ms"))
        assertTrue(summary["quality"].toString().contains("codec=Opus"))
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
    fun iceTurnConfigManager_normalizesBloatedCloudflareTurnPortsToFourCoreTransports() {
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
                "turns:turn.cloudflare.com:443?transport=tcp",
                "turns:turn.cloudflare.com:5349?transport=tcp"
            ),
            turnOnlyUrls
        )
        val defaultServers = com.example.webrtc.IceTurnConfigManager.buildDefaultGlobalIceServers()
        assertEquals(2, defaultServers.size)
        org.junit.Assert.assertFalse(
            defaultServers.flatMap { it.urls }.any { it.contains("relay.metered.ca", ignoreCase = true) }
        )
    }

    @Test
    fun lksLogger_redactsSensitiveTokensCiphertextAndSecrets() {
        val raw = "Push failed: Authorization: Bearer eyJhbGciOiJSUzI1NiJ9.secretPayload.sig " +
            "X-Worker-Secret=LKS_DIALER_PROD_SECRET_999 " +
            "body=e2ee_v1:aXZiYXNlNjQ=:cHViS2V5:Y2lwaGVydGV4dA== " +
            "fcmToken=dG9rZW5fMTIzNDU2Nzg5MDEyMzQ1 " +
            "ciphertext=QUJDREVGR0hJSktMTU5PUA=="
        val sanitized = com.example.util.logging.LksLogger.redactSensitive(raw)

        org.junit.Assert.assertFalse(sanitized.contains("eyJhbGciOiJSUzI1NiJ9"))
        org.junit.Assert.assertFalse(sanitized.contains("LKS_DIALER_PROD_SECRET_999"))
        org.junit.Assert.assertFalse(sanitized.contains("Y2lwaGVydGV4dA=="))
        org.junit.Assert.assertFalse(sanitized.contains("dG9rZW5fMTIzNDU2Nzg5MDEyMzQ1"))
        org.junit.Assert.assertFalse(sanitized.contains("QUJDREVGR0hJSktMTU5PUA=="))
        assertTrue(sanitized.contains("Bearer [REDACTED]"))
        assertTrue(sanitized.contains("[REDACTED_SECRET]"))
        assertTrue(sanitized.contains("e2ee_v1:[REDACTED]"))
        assertTrue(sanitized.contains("fcmToken=[REDACTED]"))
        assertTrue(sanitized.contains("ciphertext=[REDACTED]"))
    }

    @Test
    fun chatCryptoManager_encryptsAndDecryptsPushEnvelopeAndRejectsMalformed() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val crypto = com.example.data.crypto.ChatCryptoManager.getInstance(context)
        val pubKey = crypto.getMyPublicKeyBase64()
        assertTrue(pubKey.isNotBlank())

        val secretPreview = "Meet me at gate 4 - PIN 8821"
        val envelope = crypto.encryptPushEnvelope(secretPreview, pubKey)
        assertTrue(envelope.startsWith(com.example.data.crypto.ChatCryptoManager.PUSH_ENVELOPE_PREFIX))
        org.junit.Assert.assertFalse(envelope.contains("Meet me"))
        org.junit.Assert.assertFalse(envelope.contains("8821"))

        val decrypted = crypto.decryptPushEnvelope(envelope)
        assertEquals(secretPreview, decrypted)

        // Plaintext non-envelope string returns null
        org.junit.Assert.assertNull(crypto.decryptPushEnvelope("plain text"))

        // Malformed envelope throws IllegalArgumentException
        var threwMalformed = false
        try {
            crypto.decryptPushEnvelope("e2ee_v1:onlyonepart")
        } catch (_: IllegalArgumentException) {
            threwMalformed = true
        }
        assertTrue(threwMalformed)
    }

    @Test
    fun p2pFileTransfer_usesHighThroughput64KbChunks() {
        assertEquals(64 * 1024, com.example.data.p2p.P2pFileTransfer.CHUNK_SIZE)
    }

    @Test
    fun iceTurnConfigManager_prioritizesOpusWithInBandFecOverRed() {
        val sampleSdp = """
            v=0
            o=- 12345 2 IN IP4 127.0.0.1
            s=-
            t=0 0
            m=audio 9 UDP/TLS/RTP/SAVPF 0 8 111 63 103
            a=rtpmap:111 opus/48000/2
            a=fmtp:111 minptime=10;useinbandfec=1
            a=rtpmap:63 red/48000/2
            a=fmtp:63 111/111
            a=rtpmap:0 PCMU/8000
        """.trimIndent().replace("\n", "\r\n")

        val tuned = com.example.webrtc.IceTurnConfigManager.preferOpusAndEnableFec(sampleSdp)
        assertTrue(tuned.contains("m=audio 9 UDP/TLS/RTP/SAVPF 111 63 0 8 103"))
        assertTrue(tuned.contains("useinbandfec=1"))
        assertTrue(tuned.contains("maxaveragebitrate=32000"))
        assertTrue(tuned.contains("maxptime=20"))
        assertTrue(tuned.contains("maxplaybackrate=48000"))
        assertTrue(tuned.contains("usedtx=1"))

        val lowData = com.example.webrtc.IceTurnConfigManager.preferOpusAndEnableFec(sampleSdp, maxAverageBitrateBps = 18_000)
        assertTrue(lowData.contains("maxaveragebitrate=18000"))
    }

    @Test
    fun iceTurnConfigManager_assessCallQualityAppliesHysteresisBeforeWeakNetwork() {
        // Normal Indian 4G/TURN link (190ms RTT, 3% loss, 25ms jitter) -> HD Audio (4 bars)
        val normal4g = com.example.webrtc.IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = 190.0,
            smoothedLossPercent = 3.0,
            smoothedJitterMs = 25.0,
            isVideoCall = false,
            previousConsecutiveWeakWindows = 0
        )
        assertEquals(4, normal4g.bars)
        assertTrue(normal4g.badge.startsWith("HD Audio"))

        // Single transient severe spike -> stays at Fair Connection (2 bars) until sustained
        val transientSpike = com.example.webrtc.IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = 780.0,
            smoothedLossPercent = 25.0,
            smoothedJitterMs = 80.0,
            isVideoCall = false,
            previousConsecutiveWeakWindows = 0
        )
        assertEquals(2, transientSpike.bars)
        assertEquals("Fair Connection", transientSpike.badge)
        assertEquals(1, transientSpike.nextConsecutiveWeakWindows)

        // Second consecutive severe window -> escalates to Weak Network (1 bar)
        val sustainedWeak = com.example.webrtc.IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = 780.0,
            smoothedLossPercent = 25.0,
            smoothedJitterMs = 80.0,
            isVideoCall = false,
            previousConsecutiveWeakWindows = transientSpike.nextConsecutiveWeakWindows
        )
        assertEquals(1, sustainedWeak.bars)
        assertEquals("Weak Network", sustainedWeak.badge)
    }

    @Test
    fun iceTurnConfigManager_autoInjectsBackupTurnRelaysWhenWorkerReturnsStunOnly() {
        val stunOnlyWorkerJson = """
            {
              "iceServers": [
                {
                  "urls": [
                    "stun:stun.l.google.com:19302",
                    "stun:stun1.l.google.com:19302"
                  ]
                },
                {
                  "urls": [
                    "stun:stun.cloudflare.com:3478",
                    "stun:stun.cloudflare.com:443"
                  ]
                }
              ],
              "expiresAt": 1796362835
            }
        """.trimIndent()

        val parsed = com.example.webrtc.IceTurnConfigManager.parseIceServersFromJson(stunOnlyWorkerJson)
        org.junit.Assert.assertNotNull(parsed)
        val turnServers = parsed!!.filter { server ->
            server.urls.any { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
        }
        assertTrue("Expected no dead openrelayproject TURN servers when worker returns STUN-only", turnServers.isEmpty())
        org.junit.Assert.assertFalse(
            parsed.flatMap { it.urls }.any { it.contains("relay.metered.ca", ignoreCase = true) }
        )
    }

    @Test
    fun iceTurnConfigManager_detectsStaleGhostCallPushesOver32SecondsOld() {
        val nowMs = 1_796_355_526_000L
        // Fresh call (3 seconds old) -> not stale
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.isIncomingCallPushStale(
                createdAtMs = nowMs - 3_000L,
                nowMs = nowMs
            )
        )
        // Missing timestamp (0L) -> not stale (delegates to live Firestore REST check)
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.isIncomingCallPushStale(
                createdAtMs = 0L,
                nowMs = nowMs
            )
        )
        // Delayed FCM push arriving 36 seconds after caller dialed (after 30s timeout) -> stale ghost call!
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.isIncomingCallPushStale(
                createdAtMs = nowMs - 36_000L,
                nowMs = nowMs
            )
        )
    }

    @Test
    fun iceTurnConfigManager_filtersDeprecatedOpenRelayProjectAndParsesDirectCloudflareTurnCreds() {
        val workerJsonWithDeprecatedOpenRelay = """
            {
              "iceServers": [
                {
                  "urls": ["stun:stun.l.google.com:19302"]
                },
                {
                  "urls": ["turn:a.relay.metered.ca:80", "turn:openrelay.metered.ca:80"],
                  "username": "openrelayproject",
                  "credential": "openrelayproject"
                }
              ]
            }
        """.trimIndent()

        val parsedFromWorker = com.example.webrtc.IceTurnConfigManager.parseIceServersFromJson(workerJsonWithDeprecatedOpenRelay)
        org.junit.Assert.assertNotNull(parsedFromWorker)
        org.junit.Assert.assertFalse(
            "Expected worker list with only openrelayproject not to count as active Cloudflare TURN",
            com.example.webrtc.IceTurnConfigManager.hasActiveCloudflareTurnServer(parsedFromWorker)
        )

        val directCfJson = """
            {
              "urls": [
                "stun:stun.cloudflare.com:3478",
                "turn:turn.cloudflare.com:3478?transport=udp",
                "turn:turn.cloudflare.com:3478?transport=tcp",
                "turns:turn.cloudflare.com:5349?transport=tcp"
              ],
              "username": "g0999279f66aa7faa4290b9220083b95e2f2dae0b24e3fb69766e4999057e6ac",
              "credential": "88e11b071894b815d120ced5268d7264d3490c0b1585214efdcf7bffeb2ada74"
            }
        """.trimIndent()

        val directParsed = com.example.webrtc.IceTurnConfigManager.parseDirectCloudflareTurnCredsJson(directCfJson)
        org.junit.Assert.assertNotNull(directParsed)
        assertTrue(com.example.webrtc.IceTurnConfigManager.hasActiveCloudflareTurnServer(directParsed))
        val cfTurnUrls = directParsed!!.flatMap { it.urls }.filter { it.startsWith("turn") }
        assertEquals(
            listOf(
                "turn:turn.cloudflare.com:3478?transport=udp",
                "turn:turn.cloudflare.com:3478?transport=tcp",
                "turns:turn.cloudflare.com:443?transport=tcp",
                "turns:turn.cloudflare.com:5349?transport=tcp"
            ),
            cfTurnUrls
        )
    }

    @Test
    fun restClient_serializesAndParsesUserDtoRoundTripWithUpdateMask() {
        val originalUser = com.example.data.model.UserDto(
            phoneNumber = "+919876543210",
            displayName = "Subhojit LKS",
            statusMessage = "Online • Ready for Calls",
            registeredDeviceId = "DEV-AND-a1b2c3d4e5f60718",
            hardwareFingerprint = "DEV-HW-9988776655443322",
            fcmToken = "fcm_token_sample_123",
            publicKey = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE123456",
            isOnline = true,
            online = true,
            lastSeen = 1796400000000L,
            createdAt = 1796300000000L,
            blockedNumbers = listOf("+911111222233"),
            isDndEnabled = false
        )

        val (bodyJson, maskKeys) = CallFirestoreRestClient.buildUserDocRestPayload(originalUser)
        assertTrue(maskKeys.contains("phoneNumber"))
        assertTrue(maskKeys.contains("displayName"))
        assertTrue(maskKeys.contains("registeredDeviceId"))
        assertTrue(maskKeys.contains("hardwareFingerprint"))
        assertTrue(maskKeys.contains("publicKey"))
        assertTrue(maskKeys.contains("fcmToken"))
        // Blank optional fields like webToken or profilePictureUrl should be omitted from mask so merge preserves existing values
        org.junit.Assert.assertFalse(maskKeys.contains("webToken"))
        org.junit.Assert.assertFalse(maskKeys.contains("profilePictureUrl"))

        val parsedUser = CallFirestoreRestClient.parseUserDtoFromDocJson(
            fallbackPhone = "+919876543210",
            docObj = org.json.JSONObject(bodyJson)
        )
        org.junit.Assert.assertNotNull(parsedUser)
        assertEquals("+919876543210", parsedUser!!.phoneNumber)
        assertEquals("Subhojit LKS", parsedUser.displayName)
        assertEquals("Online • Ready for Calls", parsedUser.statusMessage)
        assertEquals("DEV-AND-a1b2c3d4e5f60718", parsedUser.registeredDeviceId)
        assertEquals("DEV-HW-9988776655443322", parsedUser.hardwareFingerprint)
        assertEquals("fcm_token_sample_123", parsedUser.fcmToken)
        assertEquals("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE123456", parsedUser.publicKey)
        assertTrue(parsedUser.isOnline)
        assertEquals(listOf("+911111222233"), parsedUser.blockedNumbers)
    }

    @Test
    fun deviceUtils_allowsUninstallReinstallReloginOnSameDeviceAndBlocksDifferentPhone() {
        // 1. Exact ANDROID_ID match after uninstall & reinstall on the same phone -> ALLOWED
        assertTrue(
            com.example.util.DeviceUtils.isAuthorizedDeviceForReloginPure(
                remoteRegisteredDeviceId = "DEV-AND-8f9e1a2b3c4d5e6f",
                remoteHardwareFingerprint = "DEV-HW-1122334455667788",
                currentDeviceId = "DEV-AND-8f9e1a2b3c4d5e6f",
                currentHardwareFingerprint = "DEV-HW-1122334455667788",
                currentModelFingerprint = "DEV-MOD-aabbccddeeff",
                phoneNumber = "+919876543210",
                detectedSimNumber = null
            )
        )

        // 2. ANDROID_ID changed across debug/release APK signing key reinstall, OR legacy DEV-UUID-* record,
        //    but physical hardware fingerprint matches -> ALLOWED
        assertTrue(
            com.example.util.DeviceUtils.isAuthorizedDeviceForReloginPure(
                remoteRegisteredDeviceId = "DEV-UUID-7a8b9c0d",
                remoteHardwareFingerprint = "DEV-HW-1122334455667788",
                currentDeviceId = "DEV-AND-newsigningkey999",
                currentHardwareFingerprint = "DEV-HW-1122334455667788",
                currentModelFingerprint = "DEV-MOD-aabbccddeeff",
                phoneNumber = "+919876543210",
                detectedSimNumber = null
            )
        )

        // 3. Self-heal when remote registeredDeviceId was previously overwritten by Web companion login -> ALLOWED
        assertTrue(
            com.example.util.DeviceUtils.isAuthorizedDeviceForReloginPure(
                remoteRegisteredDeviceId = "web-device-1796001122",
                remoteHardwareFingerprint = "",
                currentDeviceId = "DEV-AND-8f9e1a2b3c4d5e6f",
                currentHardwareFingerprint = "DEV-HW-1122334455667788",
                currentModelFingerprint = "DEV-MOD-aabbccddeeff",
                phoneNumber = "+919876543210",
                detectedSimNumber = null
            )
        )

        // 4. Physical SIM card match on the device for the target phone number -> ALLOWED
        assertTrue(
            com.example.util.DeviceUtils.isAuthorizedDeviceForReloginPure(
                remoteRegisteredDeviceId = "DEV-UUID-oldrandom123",
                remoteHardwareFingerprint = "",
                currentDeviceId = "DEV-AND-8f9e1a2b3c4d5e6f",
                currentHardwareFingerprint = "DEV-HW-1122334455667788",
                currentModelFingerprint = "DEV-MOD-aabbccddeeff",
                phoneNumber = "+919876543210",
                detectedSimNumber = "9876543210"
            )
        )

        // 5. Completely different phone (different deviceId, different hardwareFingerprint, no matching SIM) -> BLOCKED
        org.junit.Assert.assertFalse(
            com.example.util.DeviceUtils.isAuthorizedDeviceForReloginPure(
                remoteRegisteredDeviceId = "DEV-AND-originalphone111",
                remoteHardwareFingerprint = "DEV-HW-originalhw111111",
                currentDeviceId = "DEV-AND-attackerphone999",
                currentHardwareFingerprint = "DEV-HW-attackerhw999999",
                currentModelFingerprint = "DEV-MOD-attackermod9",
                phoneNumber = "+919876543210",
                detectedSimNumber = "+919111222333"
            )
        )
    }

    @Test
    fun restClient_parsesPreAnswerSdpAndCallIdentitySanitizerPreservesIt() {
        val callDocJson = """
            {
              "name": "projects/lks-dialer/databases/(default)/documents/calls/call-0ms-test",
              "fields": {
                "callId": {"stringValue": "call-0ms-test"},
                "callerNumber": {"stringValue": "+918927408840"},
                "calleeNumber": {"stringValue": "+912631200445"},
                "callType": {"stringValue": "AUDIO"},
                "status": {"stringValue": "RINGING"},
                "offerSdp": {"stringValue": "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:off1"},
                "preAnswerSdp": {"stringValue": "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:preAns1"}
              }
            }
        """.trimIndent()

        val parsed = CallFirestoreRestClient.parseCallDtoFromDocJson("call-0ms-test", org.json.JSONObject(callDocJson))
        org.junit.Assert.assertNotNull(parsed)
        assertEquals("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:preAns1", parsed!!.preAnswerSdp)

        // Partial update arriving later without preAnswerSdp must preserve the existing preAnswerSdp
        val partialUpdate = parsed.copy(preAnswerSdp = null, status = CallStatus.ANSWERED)
        val merged = com.example.data.model.CallIdentitySanitizer.mergeCallPreservingIdentity(
            existing = parsed,
            incoming = partialUpdate
        )
        assertEquals("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:preAns1", merged.preAnswerSdp)
        assertEquals(CallStatus.ANSWERED, merged.status)
    }

    @Test
    fun videoFilterConfig_roundTripsCompactWireFormatAndLksFilterGlDrawerUpdatesConfig() {
        val drawer = com.example.ui.screens.call.LksFilterGlDrawer()
        for (preset in com.example.data.model.VideoFilterPreset.entries) {
            val cfg = com.example.data.model.VideoFilterConfig(
                preset = preset,
                brightness = 0.12f,
                contrast = 1.15f,
                warmth = -0.08f,
                vignette = 0.25f,
                studioRimLight = true
            )
            drawer.updateFilterConfig(cfg)
            val wire = cfg.toCompactString()
            val decoded = com.example.data.model.VideoFilterConfig.fromCompactString(wire)
            assertEquals(preset, decoded.preset)
            assertEquals(0.12f, decoded.brightness, 0.01f)
            assertEquals(1.15f, decoded.contrast, 0.01f)
            assertEquals(-0.08f, decoded.warmth, 0.01f)
            assertEquals(0.25f, decoded.vignette, 0.01f)
            assertTrue(decoded.studioRimLight)
        }
        drawer.release()
    }

    @Test
    fun studioVoiceIsolationProcessor_cancelsSurroundingNoiseAndPreservesHumanVoice() {
        val processor = com.example.webrtc.StudioVoiceIsolationProcessor()
        val sampleRate = 48000
        val frameSamples = 480 // 10ms frame at 48kHz

        fun computeRms(buf: java.nio.ByteBuffer, samples: Int): Double {
            var sumSq = 0.0
            for (i in 0 until samples) {
                val lo = buf.get(i * 2).toInt() and 0xFF
                val hi = buf.get(i * 2 + 1).toInt()
                val s = ((hi shl 8) or lo).toShort().toDouble()
                sumSq += s * s
            }
            return kotlin.math.sqrt(sumSq / samples)
        }

        // 1. Feed 35 frames (350ms) of steady surrounding background noise:
        //    60Hz fan/AC hum + low-level broadband room ambient noise
        var rawNoiseRms = 0.0
        var processedNoiseRms = 0.0
        val noiseBuf = java.nio.ByteBuffer.allocateDirect(frameSamples * 2)
        for (frame in 0 until 35) {
            noiseBuf.clear()
            for (i in 0 until frameSamples) {
                val t = (frame * frameSamples + i).toDouble() / sampleRate
                val hum60Hz = 950.0 * kotlin.math.sin(2.0 * Math.PI * 60.0 * t)
                val ambientHiss = 240.0 * kotlin.math.sin(2.0 * Math.PI * 6200.0 * t)
                val sample = (hum60Hz + ambientHiss).toInt().coerceIn(-32768, 32767).toShort()
                noiseBuf.put((sample.toInt() and 0xFF).toByte())
                noiseBuf.put(((sample.toInt() shr 8) and 0xFF).toByte())
            }
            noiseBuf.flip()
            rawNoiseRms = computeRms(noiseBuf, frameSamples)
            processor.processInPlace(sampleRate, 1, noiseBuf)
            processedNoiseRms = computeRms(noiseBuf, frameSamples)
        }
        // Surrounding fan hum + room noise should be attenuated by >85%
        assertTrue(
            "Expected surrounding noise RMS ($processedNoiseRms) to be < 15% of raw noise RMS ($rawNoiseRms)",
            processedNoiseRms < rawNoiseRms * 0.15
        )

        // 2. Now feed human voice-band speech + high-frequency vocal harmonics (fundamental 220Hz + formants at 660Hz, 1500Hz & 4200Hz sibilants)
        var rawVoiceRms = 0.0
        var processedVoiceRms = 0.0
        val voiceBuf = java.nio.ByteBuffer.allocateDirect(frameSamples * 2)
        for (frame in 0 until 10) {
            voiceBuf.clear()
            for (i in 0 until frameSamples) {
                val t = (frame * frameSamples + i).toDouble() / sampleRate
                val voice = 5500.0 * kotlin.math.sin(2.0 * Math.PI * 220.0 * t) +
                    4200.0 * kotlin.math.sin(2.0 * Math.PI * 660.0 * t) +
                    2400.0 * kotlin.math.sin(2.0 * Math.PI * 1500.0 * t) +
                    1800.0 * kotlin.math.sin(2.0 * Math.PI * 4200.0 * t)
                val sample = voice.toInt().coerceIn(-32768, 32767).toShort()
                voiceBuf.put((sample.toInt() and 0xFF).toByte())
                voiceBuf.put(((sample.toInt() shr 8) and 0xFF).toByte())
            }
            voiceBuf.flip()
            rawVoiceRms = computeRms(voiceBuf, frameSamples)
            processor.processInPlace(sampleRate, 1, voiceBuf)
            processedVoiceRms = computeRms(voiceBuf, frameSamples)
        }
        // Human voice speech + high-frequency consonants must pass through at ~100% unity gain (>95% of raw voice RMS preserved, zero muffling)
        assertTrue(
            "Expected human speech RMS ($processedVoiceRms) to preserve >95% of raw voice RMS ($rawVoiceRms)",
            processedVoiceRms > rawVoiceRms * 0.95
        )
    }

    @Test
    fun parseCallDtoFromDocJson_parsesInCallMuteCameraAndHoldOptionsAndVideoUpgradeRenegotiation() {
        val rawJson = """
            {
              "fields": {
                "callerNumber": { "stringValue": "+919800000001" },
                "calleeNumber": { "stringValue": "+919800000002" },
                "status": { "stringValue": "ANSWERED" },
                "callType": { "stringValue": "VIDEO" },
                "videoUpgradeStatus": { "stringValue": "ACCEPTED" },
                "videoUpgradeRequestedBy": { "stringValue": "+919800000001" },
                "callerMuted": { "booleanValue": true },
                "calleeMuted": { "booleanValue": false },
                "callerCameraOn": { "booleanValue": true },
                "calleeCameraOn": { "booleanValue": false },
                "isOnHold": { "booleanValue": true },
                "heldBy": { "stringValue": "+919800000002" }
              }
            }
        """.trimIndent()

        val dto = CallFirestoreRestClient.parseCallDtoFromDocJson("call-options-sync-1", org.json.JSONObject(rawJson))
        org.junit.Assert.assertNotNull(dto)
        assertEquals(CallStatus.ANSWERED, dto?.status)
        assertEquals(CallType.VIDEO, dto?.callType)
        assertEquals(com.example.data.model.VideoUpgradeStatus.ACCEPTED, dto?.videoUpgradeStatus)
        assertTrue(dto?.callerMuted == true)
        org.junit.Assert.assertFalse(dto?.calleeMuted == true)
        assertTrue(dto?.callerCameraOn == true)
        org.junit.Assert.assertFalse(dto?.calleeCameraOn == true)
        assertTrue(dto?.isOnHold == true)
        assertEquals("+919800000002", dto?.heldBy)

        // Verify audio-only SDP vs video-upgraded SDP with identical ice-ufrag is NEVER treated as duplicate
        val audioOfferSdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:ufragSame1\r\na=sendrecv\r\n"
        val videoUpgradeOfferSdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:ufragSame1\r\na=sendrecv\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=ice-ufrag:ufragSame1\r\na=sendrecv\r\n"
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.isSameSdpIceSession(
                prevRawSdp = audioOfferSdp,
                prevIceUfrag = "ufragSame1",
                prevHasVideo = false,
                newRawSdp = videoUpgradeOfferSdp
            )
        )
    }

    @Test
    fun iceTurnConfigManager_extractsExpiryFromG0G1G2CloudflareTurnUsernamesAndChecksFreshness() {
        // Live speed.cloudflare.com/turn-creds prefix rotated to g2<8-hex-epoch>... (e.g. g26b20ffa7...)
        val futureEpoch = 1_800_000_000L
        val g2Username = "g2" + futureEpoch.toString(16).padStart(8, '0') + "abcd1234ef"
        val g1Username = "g1" + futureEpoch.toString(16).padStart(8, '0') + "abcd1234ef"
        val g0Username = "g0" + futureEpoch.toString(16).padStart(8, '0') + "abcd1234ef"

        fun turnList(username: String) = listOf(
            org.webrtc.PeerConnection.IceServer.builder("turn:turn.cloudflare.com:3478?transport=udp")
                .setUsername(username)
                .setPassword("cred")
                .createIceServer()
        )

        val g2Servers = turnList(g2Username)
        val g1Servers = turnList(g1Username)
        val g0Servers = turnList(g0Username)

        assertEquals(futureEpoch, com.example.webrtc.IceTurnConfigManager.extractCloudflareTurnExpiryEpochSec(g2Servers))
        assertEquals(futureEpoch, com.example.webrtc.IceTurnConfigManager.extractCloudflareTurnExpiryEpochSec(g1Servers))
        assertEquals(futureEpoch, com.example.webrtc.IceTurnConfigManager.extractCloudflareTurnExpiryEpochSec(g0Servers))

        // Fresh when >= 60s remaining
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.areIceServersFresh(
                servers = g2Servers,
                minRemainingSec = 60L,
                nowSec = futureEpoch - 180L
            )
        )
        // Stale when < 60s remaining or already expired (must NOT return true just because prefix wasn't g1!)
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.areIceServersFresh(
                servers = g2Servers,
                minRemainingSec = 60L,
                nowSec = futureEpoch - 20L
            )
        )
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.areIceServersFresh(
                servers = g2Servers,
                minRemainingSec = 60L,
                nowSec = futureEpoch + 30L
            )
        )
    }

    @Test
    fun resilientDns_demotesUnhealthyIpAddressesAndRecoversAfterCooldown() {
        ResilientDns.clearHealthStateForTest()
        val host = "lks-dialer-call-notifier.subhojit.workers.dev"
        val blackholedIp = java.net.InetAddress.getByName("104.21.16.1")
        val healthyIp = java.net.InetAddress.getByName("104.21.32.1")

        // Before any failure, original order is preserved
        assertEquals(
            listOf(blackholedIp, healthyIp),
            ResilientDns.sortHealthyFirst(host, listOf(blackholedIp, healthyIp))
        )

        // After TCP connect timeout/failure on 104.21.16.1, 104.21.32.1 moves to front immediately
        ResilientDns.markAddressUnhealthy(host, blackholedIp)
        val now = System.currentTimeMillis()
        assertEquals(
            listOf(healthyIp, blackholedIp),
            ResilientDns.sortHealthyFirst(host, listOf(blackholedIp, healthyIp), nowMs = now + 5_000L)
        )

        // After 120s cooldown expires, original IP recovers gracefully
        assertEquals(
            listOf(blackholedIp, healthyIp),
            ResilientDns.sortHealthyFirst(host, listOf(blackholedIp, healthyIp), nowMs = now + 130_000L)
        )
        ResilientDns.clearHealthStateForTest()
    }

    @Test
    fun iceTurnConfigManager_toleratesLowLossCellularLatencySpikesWithoutFalseWeakNetwork() {
        // High TURN latency on 4G/5G bridge (920ms RTT, 3% loss, 35ms jitter) should stay Fair Connection (2 bars)
        val first = com.example.webrtc.IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = 920.0,
            smoothedLossPercent = 3.0,
            smoothedJitterMs = 35.0,
            isVideoCall = false,
            previousConsecutiveWeakWindows = 0
        )
        val second = com.example.webrtc.IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = 920.0,
            smoothedLossPercent = 3.0,
            smoothedJitterMs = 35.0,
            isVideoCall = false,
            previousConsecutiveWeakWindows = first.nextConsecutiveWeakWindows
        )
        assertEquals(2, second.bars)
        assertEquals("Fair Connection", second.badge)
        assertEquals(0, second.nextConsecutiveWeakWindows)
    }

    @Test
    fun iceTurnConfigManager_evaluateQualityIceRestartPreventsRestartStorms() {
        // 1. Warmup grace (< 6s after ICE connected) must never restart
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.NONE,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = false,
                isIceConnected = true,
                iceConnectedAgeMs = 4_000L,
                iceRestartInFlight = false,
                msSinceLastIceRestart = -1L,
                iceRestartCountThisCall = 0,
                consecutiveZeroInboundWindows = 10,
                consecutiveSevereLossWindows = 12,
                smoothedRttMs = 250.0,
                smoothedLossPercent = 30.0
            )
        )

        // 2. While another ICE restart is in flight or within 22s cooldown, never stack restarts
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.NONE,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = false,
                isIceConnected = true,
                iceConnectedAgeMs = 15_000L,
                iceRestartInFlight = true,
                msSinceLastIceRestart = 25_000L,
                iceRestartCountThisCall = 1,
                consecutiveZeroInboundWindows = 8,
                consecutiveSevereLossWindows = 12,
                smoothedRttMs = 250.0,
                smoothedLossPercent = 30.0
            )
        )
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.NONE,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = false,
                isIceConnected = true,
                iceConnectedAgeMs = 15_000L,
                iceRestartInFlight = false,
                msSinceLastIceRestart = 10_000L,
                iceRestartCountThisCall = 1,
                consecutiveZeroInboundWindows = 8,
                consecutiveSevereLossWindows = 12,
                smoothedRttMs = 250.0,
                smoothedLossPercent = 30.0
            )
        )

        // 3. Remote mute must never falsely trigger ZERO_INBOUND_RTP restart
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.NONE,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = true,
                isIceConnected = true,
                iceConnectedAgeMs = 20_000L,
                iceRestartInFlight = false,
                msSinceLastIceRestart = -1L,
                iceRestartCountThisCall = 0,
                consecutiveZeroInboundWindows = 8,
                consecutiveSevereLossWindows = 0,
                smoothedRttMs = 180.0,
                smoothedLossPercent = 0.0
            )
        )

        // 4. Cellular 990ms RTT with only 3% loss must NEVER trigger sustained-loss restart
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.NONE,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = false,
                isIceConnected = true,
                iceConnectedAgeMs = 40_000L,
                iceRestartInFlight = false,
                msSinceLastIceRestart = 40_000L,
                iceRestartCountThisCall = 0,
                consecutiveZeroInboundWindows = 0,
                consecutiveSevereLossWindows = 15,
                smoothedRttMs = 990.0,
                smoothedLossPercent = 3.0
            )
        )

        // 5. Legitimate sustained 6s unmuted zero-inbound CGNAT drop after warmup & cooldown triggers ZERO_INBOUND_RTP
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.ZERO_INBOUND_RTP,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = false,
                isIceConnected = true,
                iceConnectedAgeMs = 12_000L,
                iceRestartInFlight = false,
                msSinceLastIceRestart = 26_000L,
                iceRestartCountThisCall = 1,
                consecutiveZeroInboundWindows = 6,
                consecutiveSevereLossWindows = 0,
                smoothedRttMs = 220.0,
                smoothedLossPercent = 1.0
            )
        )

        // 6. Long calls (15-60 min) still allow recovery after 4 restarts, capped at 8
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.ZERO_INBOUND_RTP,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = false,
                isIceConnected = true,
                iceConnectedAgeMs = 60_000L,
                iceRestartInFlight = false,
                msSinceLastIceRestart = 40_000L,
                iceRestartCountThisCall = 4,
                consecutiveZeroInboundWindows = 10,
                consecutiveSevereLossWindows = 12,
                smoothedRttMs = 2000.0,
                smoothedLossPercent = 35.0
            )
        )
        assertEquals(
            com.example.webrtc.IceTurnConfigManager.QualityIceRestartReason.NONE,
            com.example.webrtc.IceTurnConfigManager.evaluateQualityIceRestart(
                isAnswered = true,
                isOnHold = false,
                isRemoteMuted = false,
                isIceConnected = true,
                iceConnectedAgeMs = 60_000L,
                iceRestartInFlight = false,
                msSinceLastIceRestart = 40_000L,
                iceRestartCountThisCall = 8,
                consecutiveZeroInboundWindows = 10,
                consecutiveSevereLossWindows = 12,
                smoothedRttMs = 2000.0,
                smoothedLossPercent = 35.0
            )
        )
    }

    @Test
    fun resilientDns_hostCircuitBreakerOpensAfterRepeatedFailuresAndResetsOnSuccess() {
        ResilientDns.clearHealthStateForTest()
        val workerHost = "lks-dialer-call-notifier.subhojit.workers.dev"
        val now = 1_000_000L

        org.junit.Assert.assertFalse(ResilientDns.isHostCircuitOpen(workerHost, now))

        // First 3 failures keep circuit closed (avoids tripping on a brief 2-request handover burst)
        ResilientDns.markHostConnectFailure(workerHost, now)
        ResilientDns.markHostConnectFailure(workerHost, now + 500L)
        ResilientDns.markHostConnectFailure(workerHost, now + 900L)
        org.junit.Assert.assertFalse(ResilientDns.isHostCircuitOpen(workerHost, now + 1_000L))

        // Fourth failure opens circuit for 20s
        ResilientDns.markHostConnectFailure(workerHost, now + 1_200L)
        assertTrue(ResilientDns.isHostCircuitOpen(workerHost, now + 10_000L))

        // Additional failures while already open do not endlessly extend the open window
        ResilientDns.markHostConnectFailure(workerHost, now + 15_000L)
        org.junit.Assert.assertFalse(ResilientDns.isHostCircuitOpen(workerHost, now + 22_000L))

        // Re-open and verify immediate close on HTTP success
        ResilientDns.markHostConnectFailure(workerHost, now + 30_000L)
        ResilientDns.markHostConnectFailure(workerHost, now + 31_000L)
        ResilientDns.markHostConnectFailure(workerHost, now + 32_000L)
        ResilientDns.markHostConnectFailure(workerHost, now + 33_000L)
        assertTrue(ResilientDns.isHostCircuitOpen(workerHost, now + 34_000L))
        ResilientDns.recordHostSuccess(workerHost)
        org.junit.Assert.assertFalse(ResilientDns.isHostCircuitOpen(workerHost, now + 35_000L))

        ResilientDns.clearHealthStateForTest()
    }

    @Test
    fun iceTurnConfigManager_buildRtcConfigurationUsesDirectP2pFirstLowLatencyDefaults() {
        val defaultServers = com.example.webrtc.IceTurnConfigManager.buildDefaultGlobalIceServers()
        org.junit.Assert.assertFalse(
            "Default ICE servers must never include deprecated openrelayproject",
            defaultServers.any { it.username.equals("openrelayproject", ignoreCase = true) }
        )
        val rtcConfig = com.example.webrtc.IceTurnConfigManager.buildRtcConfiguration(defaultServers)
        assertEquals(50, rtcConfig.audioJitterBufferMaxPackets)
        assertTrue(rtcConfig.audioJitterBufferFastAccelerate)
        assertEquals(5_000, rtcConfig.iceUnwritableTimeMs)
        assertEquals(3, rtcConfig.iceUnwritableMinChecks)
        assertEquals(25_000, rtcConfig.iceBackupCandidatePairPingInterval)
        assertEquals(2, rtcConfig.iceCandidatePoolSize)
        assertTrue(rtcConfig.pruneTurnPorts)
        org.junit.Assert.assertFalse(rtcConfig.presumeWritableWhenFullyRelayed)
        org.junit.Assert.assertFalse(rtcConfig.suspendBelowMinBitrate)
    }

    @Test
    fun iceTurnConfigManager_candidatePriorityRankPrefersDirectP2pOverRelayAndClassifiesPath() {
        val hostCand = "0|0|candidate:1 1 udp 2122260223 192.168.1.5 50000 typ host"
        val srflxCand = "0|0|candidate:2 1 udp 1686052607 103.1.2.3 50001 typ srflx raddr 192.168.1.5"
        val prflxCand = "0|0|candidate:3 1 udp 1853824767 103.1.2.4 50002 typ prflx raddr 192.168.1.5"
        val relayCand = "0|0|candidate:4 1 udp 41885439 104.20.0.1 3478 typ relay raddr 103.1.2.3"

        val sorted = listOf(relayCand, prflxCand, srflxCand, hostCand)
            .sortedBy { com.example.webrtc.IceTurnConfigManager.candidatePriorityRank(it) }
        assertEquals(listOf(hostCand, srflxCand, prflxCand, relayCand), sorted)

        assertEquals("DIRECT_LAN", com.example.webrtc.IceTurnConfigManager.classifyIcePath("host", "host"))
        assertEquals("DIRECT_P2P", com.example.webrtc.IceTurnConfigManager.classifyIcePath("srflx", "prflx"))
        assertEquals("DIRECT_P2P", com.example.webrtc.IceTurnConfigManager.classifyIcePath("host", "srflx"))
        assertEquals("RELAY_BACKUP", com.example.webrtc.IceTurnConfigManager.classifyIcePath("relay", "srflx"))
        assertEquals("RELAY_BACKUP", com.example.webrtc.IceTurnConfigManager.classifyIcePath("srflx", "relay"))
    }

    @Test
    fun iceTurnConfigManager_shouldTriggerAudioFocusHoldPreventsSpuriousBluetoothAndStartupHolds() {
        val audioFocusLoss = -1
        val audioFocusLossTransient = -2

        // 1. Within 5s startup grace, neither LOSS nor LOSS_TRANSIENT triggers hold without an active GSM call
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldTriggerAudioFocusHold(
                focusChange = audioFocusLoss,
                msSinceFocusGrant = 1_200L,
                isCellularCallActive = false,
                telephonyCheckAvailable = false
            )
        )
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldTriggerAudioFocusHold(
                focusChange = audioFocusLossTransient,
                msSinceFocusGrant = 2_500L,
                isCellularCallActive = false,
                telephonyCheckAvailable = true
            )
        )

        // 2. When telephony state confirms NO GSM call is active, BT/system focus blips never silence VoIP
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldTriggerAudioFocusHold(
                focusChange = audioFocusLossTransient,
                msSinceFocusGrant = 20_000L,
                isCellularCallActive = false,
                telephonyCheckAvailable = true
            )
        )
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldTriggerAudioFocusHold(
                focusChange = audioFocusLoss,
                msSinceFocusGrant = 20_000L,
                isCellularCallActive = false,
                telephonyCheckAvailable = true
            )
        )

        // 3. Real GSM call active always triggers hold immediately (even right after VoIP focus grant)
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.shouldTriggerAudioFocusHold(
                focusChange = audioFocusLossTransient,
                msSinceFocusGrant = 400L,
                isCellularCallActive = true,
                telephonyCheckAvailable = true
            )
        )
    }

    @Test
    fun studioVoiceIsolationProcessor_preservesSoftAndBluetoothSpeechWithoutChoppyGating() {
        val processor = com.example.webrtc.StudioVoiceIsolationProcessor()
        val sampleRate = 16000 // Common Bluetooth SCO wideband rate
        val frameSamples = 160 // 10ms at 16kHz

        fun computeRms(buf: java.nio.ByteBuffer, samples: Int): Double {
            var sumSq = 0.0
            for (i in 0 until samples) {
                val lo = buf.get(i * 2).toInt() and 0xFF
                val hi = buf.get(i * 2 + 1).toInt()
                val s = ((hi shl 8) or lo).toShort().toDouble()
                sumSq += s * s
            }
            return kotlin.math.sqrt(sumSq / samples)
        }

        // Warm up with ambient room background noise (~180 RMS)
        val noiseBuf = java.nio.ByteBuffer.allocateDirect(frameSamples * 2)
        for (frame in 0 until 25) {
            noiseBuf.clear()
            for (i in 0 until frameSamples) {
                val t = (frame * frameSamples + i).toDouble() / sampleRate
                val s = (250.0 * kotlin.math.sin(2.0 * Math.PI * 190.0 * t)).toInt().toShort()
                noiseBuf.put((s.toInt() and 0xFF).toByte())
                noiseBuf.put(((s.toInt() shr 8) and 0xFF).toByte())
            }
            noiseBuf.flip()
            processor.processInPlace(sampleRate, 1, noiseBuf)
        }

        // Now speak softly (~280 RMS soft voice / BT SCO input) — must stay cleanly open (>92% RMS)
        var rawSoftRms = 0.0
        var processedSoftRms = 0.0
        val voiceBuf = java.nio.ByteBuffer.allocateDirect(frameSamples * 2)
        for (frame in 0 until 10) {
            voiceBuf.clear()
            for (i in 0 until frameSamples) {
                val t = (frame * frameSamples + i).toDouble() / sampleRate
                val v = 300.0 * kotlin.math.sin(2.0 * Math.PI * 240.0 * t) +
                    220.0 * kotlin.math.sin(2.0 * Math.PI * 720.0 * t)
                val s = v.toInt().coerceIn(-32768, 32767).toShort()
                voiceBuf.put((s.toInt() and 0xFF).toByte())
                voiceBuf.put(((s.toInt() shr 8) and 0xFF).toByte())
            }
            voiceBuf.flip()
            rawSoftRms = computeRms(voiceBuf, frameSamples)
            processor.processInPlace(sampleRate, 1, voiceBuf)
            processedSoftRms = computeRms(voiceBuf, frameSamples)
        }
        assertTrue(
            "Expected soft BT/voice speech RMS ($processedSoftRms) to preserve >92% of raw RMS ($rawSoftRms)",
            processedSoftRms > rawSoftRms * 0.92
        )
    }

    @Test
    fun iceTurnConfigManager_assessCallQualityToleratesCellularRttUpTo1450MsWithModerateLoss() {
        val first = com.example.webrtc.IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = 1420.0,
            smoothedLossPercent = 14.5,
            smoothedJitterMs = 65.0,
            isVideoCall = false,
            previousConsecutiveWeakWindows = 0
        )
        val second = com.example.webrtc.IceTurnConfigManager.assessCallQuality(
            smoothedRttMs = 1420.0,
            smoothedLossPercent = 14.5,
            smoothedJitterMs = 65.0,
            isVideoCall = false,
            previousConsecutiveWeakWindows = first.nextConsecutiveWeakWindows
        )
        assertEquals(2, second.bars)
        assertEquals("Fair Connection", second.badge)
    }

    @Test
    fun iceTurnConfigManager_hasRealActiveTurnServerIgnoresDeprecatedOpenRelayFallback() {
        val defaultsOnly = com.example.webrtc.IceTurnConfigManager.buildDefaultGlobalIceServers()
        org.junit.Assert.assertFalse(com.example.webrtc.IceTurnConfigManager.hasRealActiveTurnServer(defaultsOnly))

        val cfServers = com.example.webrtc.IceTurnConfigManager.parseDirectCloudflareTurnCredsJson(
            """{"urls":["turn:turn.cloudflare.com:3478?transport=udp"],"username":"g16b1bb92cabc","credential":"secret123"}"""
        )
        assertTrue(com.example.webrtc.IceTurnConfigManager.hasRealActiveTurnServer(cfServers))
    }

    @Test
    fun iceTurnConfigManager_shouldSupersedeActiveCallForSamePeerRedialAndRejectThirdParty() {
        // Same peer redialing while old call transport is disconnected -> supersede!
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.shouldSupersedeActiveCallForRedial(
                activeCallId = "old-call",
                incomingCallId = "new-redial",
                isSamePeer = true,
                isSimultaneousGlare = false,
                isActiveStatusBusy = true,
                activeCreatedAtMs = 1_000L,
                incomingCreatedAtMs = 10_000L,
                isTransportConnected = false
            )
        )
        // Same peer redialing while old call appears connected (half-open CGNAT drop) with newer invite -> supersede!
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.shouldSupersedeActiveCallForRedial(
                activeCallId = "old-call",
                incomingCallId = "new-redial",
                isSamePeer = true,
                isSimultaneousGlare = false,
                isActiveStatusBusy = true,
                activeCreatedAtMs = 1_000L,
                incomingCreatedAtMs = 1_800_000L,
                isTransportConnected = true
            )
        )
        // Different peer -> NEVER supersede (preserve normal busy guard)
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldSupersedeActiveCallForRedial(
                activeCallId = "old-call",
                incomingCallId = "third-party-call",
                isSamePeer = false,
                isSimultaneousGlare = false,
                isActiveStatusBusy = true,
                activeCreatedAtMs = 1_000L,
                incomingCreatedAtMs = 10_000L,
                isTransportConnected = true
            )
        )
        // Simultaneous glare is handled by RFC 3261 tie-breaker -> false here
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldSupersedeActiveCallForRedial(
                activeCallId = "old-call",
                incomingCallId = "glare-call",
                isSamePeer = true,
                isSimultaneousGlare = true,
                isActiveStatusBusy = true,
                activeCreatedAtMs = 1_000L,
                incomingCreatedAtMs = 2_000L,
                isTransportConnected = false
            )
        )
        // Duplicate push for the same callId -> false
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldSupersedeActiveCallForRedial(
                activeCallId = "same-call",
                incomingCallId = "same-call",
                isSamePeer = true,
                isSimultaneousGlare = false,
                isActiveStatusBusy = true,
                activeCreatedAtMs = 1_000L,
                incomingCreatedAtMs = 2_000L,
                isTransportConnected = false
            )
        )
    }

    @Test
    fun iceTurnConfigManager_shouldApplyTurnCredentialsOnRestartWhenBackgroundRefreshed() {
        val nowSec = 1_797_000_000L
        val freshExpiryHex = (nowSec + 280L).toString(16)
        val freshUsername = "g1${freshExpiryHex}fresh"
        val oldUsername = "g1${(nowSec - 1200L).toString(16)}expired"
        val freshServers = com.example.webrtc.IceTurnConfigManager.parseDirectCloudflareTurnCredsJson(
            """{"urls":["turn:turn.cloudflare.com:3478?transport=udp"],"username":"$freshUsername","credential":"secret"}"""
        )

        // Live PeerConnection still holds old expired username while cache was pre-refreshed -> MUST apply!
        assertTrue(
            com.example.webrtc.IceTurnConfigManager.shouldApplyTurnCredentialsOnRestart(
                appliedTurnUsername = oldUsername,
                currentServers = freshServers,
                minRemainingSec = 45L,
                nowSec = nowSec
            )
        )
        // Already applied the exact same fresh username -> skip redundant setConfiguration
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldApplyTurnCredentialsOnRestart(
                appliedTurnUsername = freshUsername,
                currentServers = freshServers,
                minRemainingSec = 45L,
                nowSec = nowSec
            )
        )
        // Expired candidate list -> never apply
        val expiredServers = com.example.webrtc.IceTurnConfigManager.parseDirectCloudflareTurnCredsJson(
            """{"urls":["turn:turn.cloudflare.com:3478?transport=udp"],"username":"$oldUsername","credential":"secret"}"""
        )
        org.junit.Assert.assertFalse(
            com.example.webrtc.IceTurnConfigManager.shouldApplyTurnCredentialsOnRestart(
                appliedTurnUsername = "g100000000other",
                currentServers = expiredServers,
                minRemainingSec = 45L,
                nowSec = nowSec
            )
        )
    }

    @Test
    fun iceTurnConfigManager_resolveRemoteHoldPhaseProtectsLocalAndCellularHold() {
        val localHold = com.example.webrtc.CallHoldPhase.LOCAL_HOLD
        val cellularHold = com.example.webrtc.CallHoldPhase.CELLULAR_HOLD
        val remoteHold = com.example.webrtc.CallHoldPhase.REMOTE_HOLD
        val active = com.example.webrtc.CallHoldPhase.ACTIVE

        // LOCAL_HOLD must never be cleared or replaced by remote signals
        assertEquals(
            localHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(localHold, remoteHold = false, isHeldByMe = false)
        )
        assertEquals(
            localHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(localHold, remoteHold = true, isHeldByMe = false)
        )
        assertEquals(
            localHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(localHold, remoteHold = true, isHeldByMe = true)
        )

        // CELLULAR_HOLD must never be cleared or replaced by remote signals
        assertEquals(
            cellularHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(cellularHold, remoteHold = false, isHeldByMe = false)
        )
        assertEquals(
            cellularHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(cellularHold, remoteHold = true, isHeldByMe = false)
        )
        assertEquals(
            cellularHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(cellularHold, remoteHold = true, isHeldByMe = true)
        )

        // ACTIVE transitions properly based on peer hold vs stale self-echo
        assertEquals(
            remoteHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(active, remoteHold = true, isHeldByMe = false)
        )
        assertEquals(
            active,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(active, remoteHold = true, isHeldByMe = true)
        )
        assertEquals(
            active,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(active, remoteHold = false, isHeldByMe = false)
        )

        // REMOTE_HOLD clears cleanly when remote unholds
        assertEquals(
            active,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(remoteHold, remoteHold = false, isHeldByMe = false)
        )
        assertEquals(
            remoteHold,
            com.example.webrtc.IceTurnConfigManager.resolveRemoteHoldPhase(remoteHold, remoteHold = true, isHeldByMe = false)
        )
    }

    @Test
    fun audioRouteManager_classifyCellularCallStateSuppressesSelfManagedVoipOffhook() {
        val modeInComm = android.media.AudioManager.MODE_IN_COMMUNICATION
        val modeInCall = android.media.AudioManager.MODE_IN_CALL
        val stateIdle = android.telephony.TelephonyManager.CALL_STATE_IDLE
        val stateRinging = android.telephony.TelephonyManager.CALL_STATE_RINGING
        val stateOffhook = android.telephony.TelephonyManager.CALL_STATE_OFFHOOK

        // Self-managed VoIP echo: state=OFFHOOK while mode=MODE_IN_COMMUNICATION and no prior cellular ringing
        org.junit.Assert.assertFalse(
            com.example.webrtc.AudioRouteManager.classifyCellularCallState(
                telephonyState = stateOffhook,
                audioMode = modeInComm,
                sawCellularRinging = false,
                hasActiveSelfManagedVoip = true
            )
        )
        // Incoming carrier call ringing always interrupts
        assertTrue(
            com.example.webrtc.AudioRouteManager.classifyCellularCallState(
                telephonyState = stateRinging,
                audioMode = modeInComm,
                sawCellularRinging = true,
                hasActiveSelfManagedVoip = true
            )
        )
        // Answering a real carrier call (sawCellularRinging=true) stays classified as cellular even before mode flips
        assertTrue(
            com.example.webrtc.AudioRouteManager.classifyCellularCallState(
                telephonyState = stateOffhook,
                audioMode = modeInComm,
                sawCellularRinging = true,
                hasActiveSelfManagedVoip = true
            )
        )
        // MODE_IN_CALL always interrupts (real outgoing or incoming SIM call)
        assertTrue(
            com.example.webrtc.AudioRouteManager.classifyCellularCallState(
                telephonyState = stateOffhook,
                audioMode = modeInCall,
                sawCellularRinging = false,
                hasActiveSelfManagedVoip = true
            )
        )
        // OFFHOOK without an active self-managed VoIP connection is treated as cellular
        assertTrue(
            com.example.webrtc.AudioRouteManager.classifyCellularCallState(
                telephonyState = stateOffhook,
                audioMode = modeInComm,
                sawCellularRinging = false,
                hasActiveSelfManagedVoip = false
            )
        )
        // IDLE with MODE_IN_COMMUNICATION is never cellular
        org.junit.Assert.assertFalse(
            com.example.webrtc.AudioRouteManager.classifyCellularCallState(
                telephonyState = stateIdle,
                audioMode = modeInComm,
                sawCellularRinging = false,
                hasActiveSelfManagedVoip = true
            )
        )
    }

    @Test
    fun incomingRingtonePlayer_ignoresRestartForAlreadyHandledCallId() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val callId = "answered-call-unit-test"
        com.example.util.LksIncomingRingtonePlayer.resetHandledCallIdsForTest()

        org.junit.Assert.assertFalse(com.example.util.LksIncomingRingtonePlayer.isCallHandled(callId))
        com.example.util.LksIncomingRingtonePlayer.stop(callId)
        assertTrue(com.example.util.LksIncomingRingtonePlayer.isCallHandled(callId))

        // Late restart after answer/stop must remain Idle and never begin ringing again
        com.example.util.LksIncomingRingtonePlayer.start(ctx, "+918927408840", callId)
        assertEquals(com.example.util.RingtoneState.Idle, com.example.util.LksIncomingRingtonePlayer.state)
        org.junit.Assert.assertFalse(com.example.util.LksIncomingRingtonePlayer.isRinging)

        com.example.util.LksIncomingRingtonePlayer.resetHandledCallIdsForTest()
    }
}

