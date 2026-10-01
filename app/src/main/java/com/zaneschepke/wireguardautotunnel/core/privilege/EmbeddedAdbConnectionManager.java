package com.zaneschepke.wireguardautotunnel.core.privilege;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;

import androidx.annotation.NonNull;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.security.auth.x500.X500Principal;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;

/**
 * ADB client owned by WG Tunnel itself.
 *
 * The key lives in AndroidKeyStore so a successful Wireless Debugging pairing survives app restarts.
 * No external Shizuku/LADB-style manager app is required. The Android system still owns the first
 * pairing confirmation/code, which cannot be bypassed by a normal non-root application.
 *
 * Conscrypt may authenticate a TLS client RSA key through a raw RSA private-key operation
 * ("RSA/ECB/NoPadding") after hashing the TLS transcript itself. AndroidKeyStore therefore needs
 * both NoPadding/private-key-decrypt authorization and DIGEST_NONE. Older embedded-ADB builds did
 * not authorize all of these parameters and failed with INCOMPATIBLE_PADDING_MODE or
 * INCOMPATIBLE_DIGEST. This class detects and migrates only incompatible keys.
 */
public final class EmbeddedAdbConnectionManager extends AbsAdbConnectionManager {
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "wgtunnel_embedded_adb";

    private final PrivateKey privateKey;
    private final Certificate certificate;
    private final String deviceName;

    public EmbeddedAdbConnectionManager(@NonNull Context context) throws Exception {
        setApi(Build.VERSION.SDK_INT);
        setHostAddress("127.0.0.1");
        setTimeout(5, TimeUnit.SECONDS);
        setThrowOnUnauthorised(true);
        deviceName = "WG Tunnel@" + Build.MODEL;

        KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
        keyStore.load(null);

        KeyStore.PrivateKeyEntry entry = getEntry(keyStore);
        if (entry == null || !supportsConscryptTlsClientAuth(entry.getPrivateKey())) {
            // Migration for the signing-only key created by the first embedded-ADB implementation.
            // Only an actually incompatible key is replaced, so already-working pairings are kept.
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS);
            }
            createKeyPair();
            keyStore.load(null);
            entry = getEntry(keyStore);
        }

        if (entry == null) {
            throw new IllegalStateException("Unable to load embedded ADB key");
        }
        privateKey = entry.getPrivateKey();
        certificate = entry.getCertificate();
    }

    private static KeyStore.PrivateKeyEntry getEntry(KeyStore keyStore) throws Exception {
        if (!keyStore.containsAlias(KEY_ALIAS)) return null;
        return (KeyStore.PrivateKeyEntry) keyStore.getEntry(KEY_ALIAS, null);
    }

    /**
     * Conscrypt's TLS client-auth bridge may pre-hash the TLS transcript itself and then ask the
     * AndroidKeyStore private key to operate on the raw digest. Android documents this as a TLS
     * use-case that normally requires DIGEST_NONE. Merely testing RSA/ECB/NoPadding is not enough:
     * a key can authorize NoPadding but still reject the TLS operation with INCOMPATIBLE_DIGEST.
     */
    private static boolean supportsConscryptTlsClientAuth(PrivateKey key) {
        try {
            KeyFactory keyFactory = KeyFactory.getInstance(key.getAlgorithm(), KEYSTORE);
            KeyInfo keyInfo = keyFactory.getKeySpec(key, KeyInfo.class);

            boolean hasNoDigest =
                    Arrays.asList(keyInfo.getDigests()).contains(KeyProperties.DIGEST_NONE);
            boolean hasDecryptPurpose =
                    (keyInfo.getPurposes() & KeyProperties.PURPOSE_DECRYPT) != 0;
            boolean hasNoPadding =
                    Arrays.asList(keyInfo.getEncryptionPaddings())
                            .contains(KeyProperties.ENCRYPTION_PADDING_NONE);
            if (!hasNoDigest || !hasDecryptPurpose || !hasNoPadding) {
                return false;
            }

            Cipher cipher = Cipher.getInstance("RSA/ECB/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void createKeyPair() throws Exception {
        Calendar calendar = Calendar.getInstance();
        Date notBefore = calendar.getTime();
        calendar.add(Calendar.YEAR, 25);
        Date notAfter = calendar.getTime();

        KeyPairGenerator generator =
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE);
        generator.initialize(
                new KeyGenParameterSpec.Builder(
                                KEY_ALIAS,
                                KeyProperties.PURPOSE_SIGN
                                        | KeyProperties.PURPOSE_VERIFY
                                        | KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(2048)
                        .setDigests(
                                KeyProperties.DIGEST_NONE,
                                KeyProperties.DIGEST_SHA1,
                                KeyProperties.DIGEST_SHA256,
                                KeyProperties.DIGEST_SHA384,
                                KeyProperties.DIGEST_SHA512)
                        .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                        .setEncryptionPaddings(
                                KeyProperties.ENCRYPTION_PADDING_NONE,
                                KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                        .setCertificateSubject(new X500Principal("CN=WG Tunnel Embedded ADB"))
                        .setCertificateSerialNumber(BigInteger.valueOf(0x574754L))
                        .setCertificateNotBefore(notBefore)
                        .setCertificateNotAfter(notAfter)
                        .build());
        generator.generateKeyPair();
    }

    @NonNull
    @Override
    protected PrivateKey getPrivateKey() {
        return privateKey;
    }

    @NonNull
    @Override
    protected Certificate getCertificate() {
        return certificate;
    }

    @NonNull
    @Override
    protected String getDeviceName() {
        return deviceName;
    }
}
