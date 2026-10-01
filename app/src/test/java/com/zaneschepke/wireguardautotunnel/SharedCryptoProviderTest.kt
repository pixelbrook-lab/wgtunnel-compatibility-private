package com.zaneschepke.wireguardautotunnel

import java.security.KeyPairGenerator
import java.security.Signature
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.crypto.params.RSAPrivateCrtKeyParameters
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ADB and tunnel libraries share one provider after dependency deduplication. */
class SharedCryptoProviderTest {
    @Test
    fun rsaKeyEncodingAndSigningRemainAvailable() {
        val provider = BouncyCastleProvider()
        val generator = KeyPairGenerator.getInstance("RSA", provider)
        generator.initialize(2048)
        val pair = generator.generateKeyPair()
        val privateKey = PrivateKeyFactory.createKey(PrivateKeyInfo.getInstance(pair.private.encoded))
            as RSAPrivateCrtKeyParameters
        assertEquals(2048, privateKey.modulus.bitLength())
        val message = "WG Tunnel shared provider regression".toByteArray()
        val signer = Signature.getInstance("SHA256withRSA", provider)
        signer.initSign(pair.private)
        signer.update(message)
        val signature = signer.sign()
        signer.initVerify(pair.public)
        signer.update(message)
        assertTrue(signer.verify(signature))
    }
}
