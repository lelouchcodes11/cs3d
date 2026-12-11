package android.security.keystore

import com.lagradost.desktop.runtime.AndroidRuntime
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.security.auth.x500.X500Principal
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidKeyStoreProviderTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = File.createTempFile("android-keystore-test", "").apply {
            delete()
            mkdirs()
        }
        AndroidRuntime.init(tempDir)
        AndroidKeyStoreBackend.resetCacheForTest()
        AndroidKeyStoreProvider.install()
    }

    @AfterTest
    fun tearDown() {
        AndroidKeyStoreBackend.resetCacheForTest()
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    @Test
    fun keyGenParameterSpecRetainsAllConfiguredProperties() {
        val ecSpec = ECGenParameterSpec("secp256r1")
        val challenge = byteArrayOf(1, 2, 3, 4)
        val start = Date(1_700_000_000_000L)
        val end = Date(1_800_000_000_000L)
        val certNotBefore = Date(1_700_000_000_000L)
        val certNotAfter = Date(1_900_000_000_000L)
        val subject = X500Principal("CN=AniVortex, O=CS3D")

        val spec = KeyGenParameterSpec.Builder(
            "device-key",
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setKeySize(256)
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .setAlgorithmParameterSpec(ecSpec)
            .setAttestationChallenge(challenge)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationValidityDurationSeconds(30)
            .setRandomizedEncryptionRequired(false)
            .setInvalidatedByBiometricEnrollment(false)
            .setUnlockedDeviceRequired(true)
            .setIsStrongBoxBacked(true)
            .setKeyValidityStart(start)
            .setKeyValidityEnd(end)
            .setCertificateSubject(subject)
            .setCertificateSerialNumber(BigInteger.valueOf(42))
            .setCertificateNotBefore(certNotBefore)
            .setCertificateNotAfter(certNotAfter)
            .build()

        assertEquals("device-key", spec.keystoreAlias)
        assertEquals(KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY, spec.purposes)
        assertEquals(256, spec.keySize)
        assertTrue(spec.isDigestsSpecified)
        assertContentEquals(arrayOf(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512), spec.digests)
        assertContentEquals(arrayOf(KeyProperties.BLOCK_MODE_GCM), spec.blockModes)
        assertContentEquals(arrayOf(KeyProperties.ENCRYPTION_PADDING_NONE), spec.encryptionPaddings)
        assertContentEquals(arrayOf(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1), spec.signaturePaddings)
        assertEquals(ecSpec, spec.algorithmParameterSpec)
        assertContentEquals(challenge, spec.attestationChallenge)
        assertTrue(spec.isUserAuthenticationRequired)
        assertEquals(30, spec.userAuthenticationValidityDurationSeconds)
        assertFalse(spec.isRandomizedEncryptionRequired)
        assertFalse(spec.isInvalidatedByBiometricEnrollment)
        assertTrue(spec.isUnlockedDeviceRequired)
        assertTrue(spec.isStrongBoxBacked)
        assertEquals(start, spec.keyValidityStart)
        assertEquals(end, spec.keyValidityEnd)
        assertEquals(subject, spec.certificateSubject)
        assertEquals(BigInteger.valueOf(42), spec.certificateSerialNumber)
        assertEquals(certNotBefore, spec.certificateNotBefore)
        assertEquals(certNotAfter, spec.certificateNotAfter)
    }

    @Test
    fun androidKeyStorePersistsEcRsaAndAesKeysAcrossRestarts() {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        assertEquals(0, ks.size())

        // 1. Generate EC key pair (e.g. AniVortex device identity)
        val ecKpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        ecKpg.initialize(
            KeyGenParameterSpec.Builder("ec-alias", KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setIsStrongBoxBacked(true)
                .build(),
        )
        val ecPair = ecKpg.generateKeyPair()
        assertNotNull(ecPair.private)
        assertNotNull(ecPair.public)

        // 2. Generate RSA key pair
        val rsaKpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
        rsaKpg.initialize(
            KeyGenParameterSpec.Builder("rsa-alias", KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .build(),
        )
        rsaKpg.generateKeyPair()

        // 3. Generate AES secret key
        val aesKg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        aesKg.init(
            KeyGenParameterSpec.Builder("aes-alias", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        aesKg.generateKey()

        // Existing KeyStore instance immediately sees generated keys
        assertTrue(ks.containsAlias("ec-alias"))
        assertTrue(ks.containsAlias("rsa-alias"))
        assertTrue(ks.containsAlias("aes-alias"))

        // Persistent file lives strictly inside AndroidRuntime.dataDir
        val storeFile = File(tempDir, AndroidKeyStoreProvider.STORE_FILE_NAME)
        assertTrue(storeFile.isFile && storeFile.length() > 0L, "PKCS#12 keystore file must be persisted in AndroidRuntime.dataDir")

        // Simulate JVM restart by clearing in-memory cache and opening a fresh KeyStore instance
        AndroidKeyStoreBackend.resetCacheForTest()
        val reloaded = KeyStore.getInstance("AndroidKeyStore")
        reloaded.load(null)

        // Verify EC key pair works for signing/verifying and self-signed cert verifies
        val ecEntry = assertIs<KeyStore.PrivateKeyEntry>(reloaded.getEntry("ec-alias", null))
        val ecCert = assertIs<X509Certificate>(ecEntry.certificate)
        ecCert.verify(ecCert.publicKey)
        val payload = "anivortex-challenge".toByteArray()
        val ecSig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(ecEntry.privateKey)
            update(payload)
        }.sign()
        assertTrue(
            Signature.getInstance("SHA256withECDSA").apply {
                initVerify(ecCert.publicKey)
                update(payload)
            }.verify(ecSig),
        )

        // Verify RSA key pair works for signing/verifying
        val rsaKey = assertIs<PrivateKey>(reloaded.getKey("rsa-alias", null))
        val rsaCert = assertIs<X509Certificate>(reloaded.getCertificate("rsa-alias"))
        rsaCert.verify(rsaCert.publicKey)
        val rsaSig = Signature.getInstance("SHA256withRSA").apply {
            initSign(rsaKey)
            update(payload)
        }.sign()
        assertTrue(
            Signature.getInstance("SHA256withRSA").apply {
                initVerify(rsaCert.publicKey)
                update(payload)
            }.verify(rsaSig),
        )

        // Verify AES key works for GCM encrypt/decrypt
        val aesKey = assertIs<SecretKey>(reloaded.getKey("aes-alias", null))
        val iv = ByteArray(12) { it.toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(payload)
        cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        assertContentEquals(payload, cipher.doFinal(ciphertext))

        // Verify deleteEntry persists across restart
        reloaded.deleteEntry("rsa-alias")
        AndroidKeyStoreBackend.resetCacheForTest()
        val afterDelete = KeyStore.getInstance("AndroidKeyStore")
        afterDelete.load(null)
        assertFalse(afterDelete.containsAlias("rsa-alias"))
        assertNull(afterDelete.getKey("rsa-alias", null))
        assertTrue(afterDelete.containsAlias("ec-alias"))
        assertTrue(afterDelete.containsAlias("aes-alias"))
    }
}
