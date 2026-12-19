package build.amphora.sdk.internal.session

import build.amphora.core.verifyEd25519
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import kotlin.random.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ed25519VerifierTest {
    private class Vector(val publicKey: String, val message: String, val signature: String)

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) {
        s.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    private fun ByteArray.flip(index: Int, bit: Int = 0): ByteArray =
        copyOf().also { it[index] = (it[index].toInt() xor (1 shl bit)).toByte() }

    /** RFC 8032 §7.1 TEST 1, 2 and 3. */
    private val rfcVectors =
        listOf(
            Vector(
                "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
                "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                    "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ),
            Vector(
                "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
                "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                    "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ),
            Vector(
                "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
                "af82",
                "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                    "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
        )

    /**
     * `openssl genpkey -algorithm ed25519` + `openssl pkeyutl -sign -rawin` (OpenSSL 4.1.1) over a
     * canonical `amphora-foz-v1` payload; independently confirmed with `openssl pkeyutl -verify`.
     */
    private val opensslPublicKey = "facced66a5d3675ee87445e7d6d3a985bb11f40234fd5ea1e736732e0a2831a2"
    private val opensslMessage =
        "amphora-foz-v1\ndxvk3-vkd3d3\n20b0a083a72444ac3d5b55216b21ac83ea4e3837860b87d988859dc4a3d224aa\n" +
            "6b86b273ff34fce19d6b804eff5a3f5747ada4eaa22f1d49c01e52ddb7875b4b\n1107222\n2026-12-05T08:00:00.000Z"
    private val opensslSignature =
        "fac7498cf747ba61f23b2932a748f1b144e634330786638f1532f3348245ddec" +
            "c2167fd19099ca6fb0bdb34e6417f45a2e98a36be2232dc101abf6d0a8a71100"

    @Test
    fun `accepts RFC 8032 section 7_1 test vectors 1 to 3`() {
        for (v in rfcVectors) {
            assertTrue(v.publicKey, verifyEd25519(hex(v.publicKey), hex(v.message), hex(v.signature)))
        }
    }

    @Test
    fun `accepts openssl generated signature over canonical foz payload`() {
        assertTrue(
            verifyEd25519(hex(opensslPublicKey), opensslMessage.toByteArray(), hex(opensslSignature)),
        )
        val trailingNewline = (opensslMessage + "\n").toByteArray()
        assertFalse(verifyEd25519(hex(opensslPublicKey), trailingNewline, hex(opensslSignature)))
    }

    @Test
    fun `rejects tampered message, signature and public key`() {
        for (v in rfcVectors) {
            val pk = hex(v.publicKey)
            val msg = hex(v.message)
            val sig = hex(v.signature)
            val tamperedMsg = if (msg.isEmpty()) byteArrayOf(0) else msg.flip(0)
            assertFalse(verifyEd25519(pk, tamperedMsg, sig))
            assertFalse(verifyEd25519(pk, msg, sig.flip(0)))
            assertFalse(verifyEd25519(pk, msg, sig.flip(40)))
            assertFalse(verifyEd25519(pk.flip(0), msg, sig))
        }
        val other = rfcVectors[1]
        assertFalse(
            verifyEd25519(hex(other.publicKey), hex(rfcVectors[0].message), hex(rfcVectors[0].signature)),
        )
    }

    @Test
    fun `rejects wrong lengths, non-canonical S, small-order and non-canonical points`() {
        val v = rfcVectors[0]
        val pk = hex(v.publicKey)
        val sig = hex(v.signature)
        assertFalse(verifyEd25519(pk.copyOf(31), ByteArray(0), sig))
        assertFalse(verifyEd25519(pk, ByteArray(0), sig.copyOf(63)))
        assertFalse(verifyEd25519(pk, ByteArray(0), sig + 0))

        // S + L passes the group equation in a lax verifier; strict S < L must reject it.
        val l = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        val s = BigInteger(1, sig.copyOfRange(32, 64).reversedArray())
        val sPlusL = s.add(l).toByteArray().reversedArray().copyOf(32)
        assertFalse(verifyEd25519(pk, ByteArray(0), sig.copyOfRange(0, 32) + sPlusL))

        // Identity (y = 1) public key and R: small order.
        val identity = ByteArray(32).also { it[0] = 1 }
        assertFalse(verifyEd25519(identity, ByteArray(0), sig))
        assertFalse(verifyEd25519(pk, ByteArray(0), identity + sig.copyOfRange(32, 64)))
        // Order-2 point (0, -1).
        val minusOne = hex("ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")
        assertFalse(verifyEd25519(minusOne, ByteArray(0), sig))
        // Non-canonical y = p + 1 (encodes the identity) and "-0" (x = 0 with sign bit set).
        val nonCanonical = hex("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")
        assertFalse(verifyEd25519(nonCanonical, ByteArray(0), sig))
        val negativeZero = ByteArray(32).also {
            it[0] = 1
            it[31] = 0x80.toByte()
        }
        assertFalse(verifyEd25519(negativeZero, ByteArray(0), sig))
        // y = 2 is not on the curve.
        assertFalse(verifyEd25519(ByteArray(32).also { it[0] = 2 }, ByteArray(0), sig))
    }

    @Test
    fun `agrees with JDK Ed25519 signer on random messages`() {
        val seed = hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val pk = hex(rfcVectors[0].publicKey)
        val key = KeyFactory.getInstance(
            "Ed25519",
        ).generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, seed))
        val random = Random(8032)
        repeat(16) {
            val msg = random.nextBytes(random.nextInt(0, 512))
            val sig = Signature.getInstance("Ed25519").run {
                initSign(key)
                update(msg)
                sign()
            }
            assertTrue(verifyEd25519(pk, msg, sig))
            if (msg.isNotEmpty()) assertFalse(verifyEd25519(pk, msg.flip(msg.size - 1, 7), sig))
        }
    }

    @Test
    fun `verifies cross-repo golden amphora-channel-v1 vectors`() {
        // Shared golden vectors asserted identically in amphora-cache (Py/TS), Rust, Kotlin, and Swift.
        val goldenPk = hex("fafec48f84e32f7bb99ca13cfc136b7faa6b0543977d7752820e58246dffcd74")
        val androidMsg =
            "amphora-channel-v1\nruntime\nandroid-arm64-bionic\np1\n${"12".repeat(
                32,
            )}\n789\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z"
                .toByteArray(Charsets.UTF_8)
        val androidSig =
            hex(
                "8124a3df6924cf0c97847b9cb3b7a145887f0f89d893b375cdf78ccb3c115c60" +
                    "82d91f8acca69087a17bd66553a67ef50a2a1c6d63d9916df4ee65fbf0094a00",
            )
        assertTrue(verifyEd25519(goldenPk, androidMsg, androidSig))

        val macosMsg =
            "amphora-channel-v1\nruntime\nmacos-arm64-darwin\np1\n${"34".repeat(
                32,
            )}\n1024\n2026-12-10T07:00:00Z\n2027-01-09T07:00:00Z"
                .toByteArray(Charsets.UTF_8)
        val macosSig =
            hex(
                "544013d4e5cd9be7ec52fb93f55c75aec1cc17f3b6bb7089b886fbad6dd9f07a" +
                    "98135ef9ea67ebeddba394040e125a5f9a38a15ff6ac45376c34b6beb016f800",
            )
        assertTrue(verifyEd25519(goldenPk, macosMsg, macosSig))
    }
}
