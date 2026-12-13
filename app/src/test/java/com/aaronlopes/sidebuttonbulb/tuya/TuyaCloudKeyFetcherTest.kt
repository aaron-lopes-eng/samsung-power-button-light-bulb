package com.aaronlopes.sidebuttonbulb.tuya

import org.junit.Assert.assertEquals
import org.junit.Test

class TuyaCloudKeyFetcherTest {

    @Test
    fun matchesPythonTuyaSharingSdkCryptoVectorsExactly() {
        val rid = "12345678-1234-5678-1234-567812345678"
        val refresh = "my_refresh_token_123"

        val hashKey = TuyaCloudKeyFetcher.computeHashKey(rid, refresh)
        assertEquals("ec6de55921246acd95bc169124dcbe41", hashKey)

        val secret = TuyaCloudKeyFetcher.generateSecret(rid, "", hashKey)
        assertEquals("15c1b16870276fdc", secret)

        val headers = mapOf(
            "X-appKey" to "HA_3y9q4ak7g4ephrvke",
            "X-requestId" to rid,
            "X-sid" to "",
            "X-time" to "1700000000000",
            "X-token" to "tok_abc"
        )

        val signEmpty = TuyaCloudKeyFetcher.computeSign(hashKey, "", "", headers)
        assertEquals(
            "4db3819d003e571f3cdcb8e0d253475398f58d4e1543a0c93da392ccc0b37e7d",
            signEmpty
        )

        val encSample = "aWg0N0Fwd3BFRHpaWHBla6e3sOaywH/Pw+W6E3O7sU87FPtWtI10tR/5UGlfHA=="
        val signQ = TuyaCloudKeyFetcher.computeSign(hashKey, encSample, "", headers)
        assertEquals(
            "def87c040c9c3986e1d72bd3718960123305682e3eecff0ca35e45e162b1e610",
            signQ
        )

        val respB64 = "QUJDREVGR0hJSktMfb/GMEZSzh3GSkq8ER0fuS2ayGdQCpeps2BHxc7dn93zmWwVhJoGoQfa8TOja3Iz3QtaF+j/tAmi8WjbPA=="
        val decrypted = TuyaCloudKeyFetcher.decryptResult(respB64, secret)
        assertEquals("""[{"id":"eb1","local_key":"0123456789abcdef"}]""", decrypted)

        // Verify encryptParam produces two concatenated Base64 blocks (16-char nonce b64 + ct b64)
        val enc = TuyaCloudKeyFetcher.encryptParam("""{"homeId":"12345"}""", secret, fixedNonce = "ABCDEFGHIJKL")
        assertEquals("QUJDREVGR0hJSktM", enc.substring(0, 16))
    }
}
