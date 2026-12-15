package org.thoughtcrime.securesms.pro

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import network.loki.messenger.libsession_util.MutableUserProfile
import network.loki.messenger.libsession_util.pro.ProConfig
import network.loki.messenger.libsession_util.pro.ProProof
import network.loki.messenger.libsession_util.protocol.ProProfileFeature
import network.loki.messenger.libsession_util.util.toBitSet
import org.junit.Test
import org.thoughtcrime.securesms.pro.ProProofGenerationWorker.Companion.storeProof

/**
 * The upgrade guard in [storeProof] when the held proof is on the revocation list. A replacement that
 * expires sooner is accepted only when the proof it replaces is listed and it is not, because the
 * backend reissues with less coverage when it revokes.
 */
class ProListedProofReplacementTest {

    private val rotatingPrivateKey = ByteArray(64) { 1 }
    private val listedTag = "aa".repeat(32)
    private val replacementTag = "dd".repeat(32)

    @Test
    fun `a sooner-expiring replacement for a listed proof is stored`() {
        val userProfile = holding(proof(listedTag, expirySeconds = 3_000))

        storeProof(userProfile, proof(replacementTag, expirySeconds = 2_000), rotatingPrivateKey) {
            it == listedTag
        }

        verify(exactly = 1) { userProfile.setProConfig(match { it.proProof.revocationTagHex == replacementTag }) }
    }

    @Test
    fun `a sooner-expiring proof is refused when the held proof is not listed`() {
        val userProfile = holding(proof(listedTag, expirySeconds = 3_000))

        storeProof(userProfile, proof(replacementTag, expirySeconds = 2_000), rotatingPrivateKey) { false }

        verify(exactly = 0) { userProfile.setProConfig(any()) }
    }

    @Test
    fun `a sooner-expiring proof that is itself listed does not replace a listed proof`() {
        val userProfile = holding(proof(listedTag, expirySeconds = 3_000))

        storeProof(userProfile, proof(replacementTag, expirySeconds = 2_000), rotatingPrivateKey) { true }

        verify(exactly = 0) { userProfile.setProConfig(any()) }
    }

    @Test
    fun `a later-expiring replacement for a listed proof is stored`() {
        val userProfile = holding(proof(listedTag, expirySeconds = 3_000))

        storeProof(userProfile, proof(replacementTag, expirySeconds = 4_000), rotatingPrivateKey) {
            it == listedTag
        }

        verify(exactly = 1) { userProfile.setProConfig(any()) }
    }

    @Test
    fun `replacing a listed proof does not turn the badge back on`() {
        val userProfile = holding(proof(listedTag, expirySeconds = 3_000))

        storeProof(userProfile, proof(replacementTag, expirySeconds = 2_000), rotatingPrivateKey) {
            it == listedTag
        }

        verify(exactly = 0) { userProfile.setProBadge(any()) }
    }

    private fun holding(proof: ProProof): MutableUserProfile = mockk(relaxed = true) {
        every { getProConfig() } returns ProConfig(proof, rotatingPrivateKey)
        every { getProAccessExpiry() } returns 3_500L
        every { getProFeatures() } returns emptyList<ProProfileFeature>().toBitSet()
    }

    private fun proof(revocationTagHex: String, expirySeconds: Long): ProProof = ProProof(
        revocationTagHex = revocationTagHex,
        rotatingPubKeyHex = "bb".repeat(32),
        expirySeconds = expirySeconds,
        signatureHex = "cc".repeat(64),
    )
}
