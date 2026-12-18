package com.t3code.voicekeyboard.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingTargetResolverTest {
    @Test
    fun resolvesT3CodeAppLinkWithEncodedPairingUrl() {
        val inner = "https://t3.example.com:3773/pair#token=ABC123XYZ"
        val appLink = "t3code://pair?pairingUrl=https%3A%2F%2Ft3.example.com%3A3773%2Fpair%23token%3DABC123XYZ"
        val target = PairingTargetResolver.resolve(pairingUrl = appLink)
        assertEquals("https://t3.example.com:3773", target.httpBaseUrl)
        assertEquals("wss://t3.example.com:3773", target.wsBaseUrl)
        assertEquals("ABC123XYZ", target.credential)
    }

    @Test
    fun resolvesDirectLanHttpPairingUrlWithFragmentToken() {
        val target = PairingTargetResolver.resolve(
            pairingUrl = "http://100.64.1.10:3773/pair#token=PAIR-CODE-99",
        )
        assertEquals("http://100.64.1.10:3773", target.httpBaseUrl)
        assertEquals("ws://100.64.1.10:3773", target.wsBaseUrl)
        assertEquals("PAIR-CODE-99", target.credential)
    }

    @Test
    fun resolvesHostedPairingUrlWithHostAndTokenQuery() {
        val target = PairingTargetResolver.resolve(
            pairingUrl = "https://app.t3code.dev/pair?host=http%3A%2F%2F192.168.1.5%3A3773&token=SECRET42&label=Desk",
        )
        assertEquals("http://192.168.1.5:3773", target.httpBaseUrl)
        assertEquals("ws://192.168.1.5:3773", target.wsBaseUrl)
        assertEquals("SECRET42", target.credential)
    }

    @Test
    fun resolvesManualHostWithoutSchemeAndNoAuthWhenOptional() {
        val target = PairingTargetResolver.resolve(
            host = "my-server.ts.net:3773",
            pairingCode = "",
            requireCredential = false,
        )
        assertEquals("https://my-server.ts.net:3773", target.httpBaseUrl)
        assertEquals("wss://my-server.ts.net:3773", target.wsBaseUrl)
        assertNull(target.credential)
    }

    @Test(expected = PairingTargetException::class)
    fun rejectsMissingTokenWhenCredentialRequired() {
        PairingTargetResolver.resolve(
            pairingUrl = "https://t3.example.com/pair",
            requireCredential = true,
        )
    }
}
