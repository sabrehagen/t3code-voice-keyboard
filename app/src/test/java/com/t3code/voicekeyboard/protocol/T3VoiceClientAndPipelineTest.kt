package com.t3code.voicekeyboard.protocol

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class T3VoiceClientAndPipelineTest {
    private lateinit var server: MockWebServer
    private lateinit var dpopKey: DpopKeyMaterial

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dpopKey = DpopKeyMaterial.generate()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun pairsWithDpopAndAutomaticallyRenewsOn401() = runBlocking {
        val updatedCreds = AtomicReference<ServerCredentials?>(null)
        val client = T3VoiceClient(
            dpopKeyProvider = { dpopKey },
            onCredentialsUpdated = { _, creds -> updatedCreds.set(creds) },
        )

        // 1. Descriptor
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "environmentId": "env-123",
                  "label": "Erika Desktop",
                  "platform": {"os": "linux", "arch": "x64"},
                  "serverVersion": "1.2.3",
                  "capabilities": {
                    "accessTokenRenewal": true,
                    "voiceTranscription": true,
                    "voicePcm16": true
                  }
                }
                """.trimIndent(),
            ),
        )
        // 2. /oauth/token exchange
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "access_token": "tok-initial",
                  "issued_token_type": "urn:ietf:params:oauth:token-type:access_token",
                  "token_type": "DPoP",
                  "expires_in": 3600,
                  "scope": "orchestration:operate"
                }
                """.trimIndent(),
            ),
        )

        val baseUrl = server.url("/").toString().trimEnd('/')
        val target = PairingTargetResolver.resolve(host = baseUrl, pairingCode = "PAIR-CODE-1")
        val profile = client.pairServer(target)

        assertEquals("Erika Desktop", profile.label)
        assertEquals(ServerAuthMode.DPOP, profile.credentials.authMode)
        assertEquals("tok-initial", profile.credentials.accessToken)
        assertTrue(profile.voicePcm16)

        // Consume first 2 recorded requests
        server.takeRequest()
        val tokenReq = server.takeRequest()
        assertEquals("/oauth/token", tokenReq.path)
        assertNotNull(tokenReq.getHeader("DPoP"))

        // 3. First /api/voice/transcribe returns 401 -> triggers renewal -> retries with new token!
        server.enqueue(
            MockResponse().setResponseCode(401).setBody(
                """{"code":"auth_invalid","reason":"invalid_credential","credentialFailureReason":"session_expired"}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "access_token": "tok-renewed",
                  "issued_token_type": "urn:ietf:params:oauth:token-type:access_token",
                  "token_type": "DPoP",
                  "expires_in": 3600,
                  "scope": "orchestration:operate"
                }
                """.trimIndent(),
            ),
        )
        server.enqueue(
            MockResponse().setBody("""{"text":"hello from parakeet"}"""),
        )

        val pcm = ByteArray(640) { 0x11 }
        val text = client.transcribeLocal(profile, pcm, SpeechTranscriptionOptions())
        assertEquals("hello from parakeet", text)
        assertEquals("tok-renewed", updatedCreds.get()?.accessToken)

        val failedAttempt = server.takeRequest()
        assertEquals("/api/voice/transcribe", failedAttempt.path)
        assertEquals("DPoP tok-initial", failedAttempt.getHeader("Authorization"))

        val renewReq = server.takeRequest()
        assertEquals("/oauth/token", renewReq.path)
        assertTrue(renewReq.body.readUtf8().contains("tok-initial"))

        val retryAttempt = server.takeRequest()
        assertEquals("/api/voice/transcribe", retryAttempt.path)
        assertEquals("DPoP tok-renewed", retryAttempt.getHeader("Authorization"))
        val decoded = SpeechPcmCodec.decodePcmRequest(retryAttempt.body.readByteArray())
        assertEquals("pcm16", decoded.encoding)
        assertEquals(640, decoded.audioBytes.size)
    }

    @Test
    fun streamsLiveAudioOverVoiceWebSocketAndCommitsFinalText() = runBlocking {
        val client = T3VoiceClient(dpopKeyProvider = { dpopKey })

        // 1. Media WS ticket
        server.enqueue(
            MockResponse().setBody("""{"ticket":"ws-ticket-xyz","expiresAt":"2026-12-18T12:00:00Z"}"""),
        )
        // 2. WebSocket upgrade at /ws/voice?wsTicket=ws-ticket-xyz
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    private var rev = 0
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        when {
                            text.contains("\"type\":\"start\"") -> {
                                webSocket.send("""{"type":"ready"}""")
                            }
                            text.contains("\"type\":\"finish\"") -> {
                                webSocket.send("""{"type":"finished","text":"final streamed transcript"}""")
                                webSocket.close(1000, "done")
                            }
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        rev++
                        webSocket.send(
                            """{"type":"update","revision":$rev,"text":{"committed":"final","tentative":"streamed"}}""",
                        )
                    }
                },
            ),
        )

        val baseUrl = server.url("/").toString().trimEnd('/')
        val profile = ServerProfile(
            id = "test",
            environmentId = "env-1",
            label = "Local",
            httpBaseUrl = baseUrl,
            wsBaseUrl = baseUrl.replace("http://", "ws://"),
            credentials = ServerCredentials(ServerAuthMode.BEARER, "bearer-tok"),
        )

        val partials = mutableListOf<String>()
        val session = client.openSpeechStream(
            profile = profile,
            options = SpeechTranscriptionOptions(),
            supportsStreamPcm16 = true,
            onPartialText = { partials.add(it.combined) },
            onError = {},
        )
        session.feedPcm16(ByteArray(3200))
        val finalText = session.finish()

        assertEquals("final streamed transcript", finalText)
        assertTrue(partials.contains("final streamed"))
    }

    @Test
    fun postProcessingPipelineChainsLlmExternalHookAndLocalRulesWithFailOpen() = runBlocking {
        // External hook transforms Handy-style phrases
        server.enqueue(
            MockResponse()
                .addHeader("Content-Type", "application/json")
                .setBody("""{"text":"Ask Claude about ~/.config/hermes. Also check it."}"""),
        )
        // Second hook fails with 503, but failOpen=true preserves stage 1 output
        server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))

        val pipeline = PostProcessingPipeline()
        val hook1 = PostProcessHookConfig(
            id = "h1",
            name = "Handy Hook",
            url = server.url("/post-process").toString(),
            bearerToken = "bridge-secret",
            failOpen = false,
        )
        val hook2 = PostProcessHookConfig(
            id = "h2",
            name = "Optional Offline Hook",
            url = server.url("/post-process-2").toString(),
            failOpen = true,
        )
        val localRules = listOf(
            LocalTextRule(
                id = "r1",
                name = "Brand spelling",
                pattern = "hermes",
                replacement = "Hermes",
                isRegex = false,
                ignoreCase = true,
            ),
        )

        val outcome = pipeline.run(
            context = PostProcessContext(rawText = "ask clawd about tilde slash dot config slash hermes"),
            t3PostProcess = { input -> "$input." },
            externalHooks = listOf(hook1, hook2),
            localRules = localRules,
            lowercaseSentenceStarts = true,
        )

        assertEquals("ask Claude about ~/.config/Hermes. also check it.", outcome.text)
        assertEquals(1, outcome.warnings.size)
        assertTrue(outcome.warnings[0].contains("Optional Offline Hook"))

        val hookReq = server.takeRequest()
        assertEquals("Bearer bridge-secret", hookReq.getHeader("Authorization"))
        assertTrue(hookReq.body.readUtf8().contains("ask clawd"))
    }
}
