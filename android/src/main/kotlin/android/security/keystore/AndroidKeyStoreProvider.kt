package android.security.keystore

import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.sandbox.SandboxGate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.InvalidAlgorithmParameterException
import java.security.Key
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyPairGeneratorSpi
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.PrivateKey
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.AlgorithmParameterSpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Enumeration
import java.util.Locale
import java.util.TimeZone
import java.util.function.Supplier
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.security.auth.x500.X500Principal

/**
 * Desktop JCA [Provider] implementing `"AndroidKeyStore"` backed by a persistent PKCS#12 file
 * strictly inside [AndroidRuntime.dataDir] (`android-keystore.p12`).
 *
 * Software keys (EC, RSA, AES, HmacSHA256, HmacSHA512) are generated via the standard JDK
 * providers and persisted atomically so both the main desktop process and AppContainer
 * `ExtensionWorker` processes retain keys across restarts without extra filesystem grants.
 */
class AndroidKeyStoreProvider : Provider(PROVIDER_NAME, "1.0", "Desktop AndroidKeyStore JCA Provider") {
    init {
        put("KeyStore.$PROVIDER_NAME", AndroidKeyStoreSpi::class.java.name)
        put("KeyPairGenerator.EC", EcKeyPairGeneratorSpi::class.java.name)
        put("KeyPairGenerator.RSA", RsaKeyPairGeneratorSpi::class.java.name)
        put("KeyGenerator.AES", AesKeyGeneratorSpi::class.java.name)
        put("KeyGenerator.HmacSHA256", HmacSha256KeyGeneratorSpi::class.java.name)
        put("KeyGenerator.HmacSHA512", HmacSha512KeyGeneratorSpi::class.java.name)
    }

    companion object {
        const val PROVIDER_NAME = "AndroidKeyStore"
        internal const val STORE_FILE_NAME = "android-keystore.p12"

        @JvmStatic
        fun install() {
            if (Security.getProvider(PROVIDER_NAME) == null) {
                Security.addProvider(AndroidKeyStoreProvider())
            }
        }
    }
}

internal object AndroidKeyStoreBackend {
    private val INTERNAL_PASSWORD = "android-keystore".toCharArray()
    private val lock = Any()
    private var cachedFile: File? = null
    private var cachedStore: KeyStore? = null

    fun internalPassword(): CharArray = INTERNAL_PASSWORD.clone()

    fun storeFile(): File? =
        if (AndroidRuntime.isInitialized) File(AndroidRuntime.dataDir, AndroidKeyStoreProvider.STORE_FILE_NAME)
        else null

    fun resetCacheForTest() {
        synchronized(lock) {
            cachedFile = null
            cachedStore = null
        }
    }

    fun <T> withStore(forceReload: Boolean = false, mutate: Boolean = false, block: (KeyStore) -> T): T = synchronized(lock) {
        val ks = ensureLoadedLocked(forceReload)
        val result = block(ks)
        if (mutate) saveLocked(ks)
        result
    }

    fun loadFromStream(stream: InputStream, password: CharArray?) {
        synchronized(lock) {
            val ks = KeyStore.getInstance("PKCS12")
            ks.load(stream, effectivePassword(password))
            cachedFile = storeFile()
            cachedStore = ks
        }
    }

    fun storePrivateKey(alias: String, key: PrivateKey, cert: X509Certificate) {
        withStore(mutate = true) { ks ->
            ks.setKeyEntry(alias, key, INTERNAL_PASSWORD, arrayOf(cert))
        }
    }

    fun storeSecretKey(alias: String, key: SecretKey) {
        withStore(mutate = true) { ks ->
            ks.setEntry(alias, KeyStore.SecretKeyEntry(key), KeyStore.PasswordProtection(INTERNAL_PASSWORD))
        }
    }

    fun effectivePassword(password: CharArray?): CharArray =
        if (password == null || password.isEmpty()) INTERNAL_PASSWORD else password

    private fun ensureLoadedLocked(forceReload: Boolean): KeyStore {
        val target = storeFile()
        val current = cachedStore
        if (current != null && !forceReload && cachedFile == target) {
            return current
        }
        val ks = KeyStore.getInstance("PKCS12")
        if (target != null) {
            SandboxGate.run(Supplier {
                if (target.isFile && target.length() > 0L) {
                    target.inputStream().use { ks.load(it, INTERNAL_PASSWORD) }
                } else {
                    ks.load(null, INTERNAL_PASSWORD)
                }
            })
        } else {
            ks.load(null, INTERNAL_PASSWORD)
        }
        cachedFile = target
        cachedStore = ks
        return ks
    }

    private fun saveLocked(ks: KeyStore) {
        val target = storeFile() ?: return
        SandboxGate.run(Supplier {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.outputStream().use { ks.store(it, INTERNAL_PASSWORD) }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        })
    }
}

class AndroidKeyStoreSpi : KeyStoreSpi() {
    override fun engineGetKey(alias: String, password: CharArray?): Key? =
        AndroidKeyStoreBackend.withStore { ks ->
            if (!ks.containsAlias(alias) || !ks.isKeyEntry(alias)) null
            else ks.getKey(alias, AndroidKeyStoreBackend.effectivePassword(password))
        }

    override fun engineGetCertificateChain(alias: String): Array<Certificate>? =
        AndroidKeyStoreBackend.withStore { ks -> ks.getCertificateChain(alias) }

    override fun engineGetCertificate(alias: String): Certificate? =
        AndroidKeyStoreBackend.withStore { ks -> ks.getCertificate(alias) }

    override fun engineGetCreationDate(alias: String): Date? =
        AndroidKeyStoreBackend.withStore { ks -> ks.getCreationDate(alias) }

    override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) {
        AndroidKeyStoreBackend.withStore(mutate = true) { ks ->
            val pw = AndroidKeyStoreBackend.effectivePassword(password)
            if (key is SecretKey) {
                ks.setEntry(alias, KeyStore.SecretKeyEntry(key), KeyStore.PasswordProtection(pw))
            } else {
                ks.setKeyEntry(alias, key, pw, chain)
            }
        }
    }

    override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) {
        AndroidKeyStoreBackend.withStore(mutate = true) { ks ->
            ks.setKeyEntry(alias, key, chain)
        }
    }

    override fun engineSetCertificateEntry(alias: String, cert: Certificate) {
        AndroidKeyStoreBackend.withStore(mutate = true) { ks ->
            ks.setCertificateEntry(alias, cert)
        }
    }

    override fun engineDeleteEntry(alias: String) {
        AndroidKeyStoreBackend.withStore(mutate = true) { ks ->
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    override fun engineAliases(): Enumeration<String> =
        AndroidKeyStoreBackend.withStore { ks -> ks.aliases() }

    override fun engineContainsAlias(alias: String): Boolean =
        AndroidKeyStoreBackend.withStore { ks -> ks.containsAlias(alias) }

    override fun engineSize(): Int =
        AndroidKeyStoreBackend.withStore { ks -> ks.size() }

    override fun engineIsKeyEntry(alias: String): Boolean =
        AndroidKeyStoreBackend.withStore { ks -> ks.isKeyEntry(alias) }

    override fun engineIsCertificateEntry(alias: String): Boolean =
        AndroidKeyStoreBackend.withStore { ks -> ks.isCertificateEntry(alias) }

    override fun engineGetCertificateAlias(cert: Certificate): String? =
        AndroidKeyStoreBackend.withStore { ks -> ks.getCertificateAlias(cert) }

    override fun engineGetEntry(alias: String, protParam: KeyStore.ProtectionParameter?): KeyStore.Entry? =
        AndroidKeyStoreBackend.withStore { ks ->
            if (!ks.containsAlias(alias)) return@withStore null
            val effectiveProt = protParam ?: if (ks.isKeyEntry(alias)) {
                KeyStore.PasswordProtection(AndroidKeyStoreBackend.internalPassword())
            } else {
                null
            }
            ks.getEntry(alias, effectiveProt)
        }

    override fun engineSetEntry(alias: String, entry: KeyStore.Entry, protParam: KeyStore.ProtectionParameter?) {
        AndroidKeyStoreBackend.withStore(mutate = true) { ks ->
            val effectiveProt = protParam ?: if (entry is KeyStore.PrivateKeyEntry || entry is KeyStore.SecretKeyEntry) {
                KeyStore.PasswordProtection(AndroidKeyStoreBackend.internalPassword())
            } else {
                null
            }
            ks.setEntry(alias, entry, effectiveProt)
        }
    }

    override fun engineStore(stream: OutputStream?, password: CharArray?) {
        if (stream != null) {
            AndroidKeyStoreBackend.withStore { ks ->
                ks.store(stream, AndroidKeyStoreBackend.effectivePassword(password))
            }
        } else {
            AndroidKeyStoreBackend.withStore(mutate = true) { /* persisted by withStore */ }
        }
    }

    override fun engineLoad(stream: InputStream?, password: CharArray?) {
        if (stream != null) {
            AndroidKeyStoreBackend.loadFromStream(stream, password)
        } else {
            AndroidKeyStoreBackend.withStore(forceReload = true) { /* loaded from disk */ }
        }
    }
}

abstract class BaseKeyPairGeneratorSpi(
    private val algorithm: String,
    private val defaultKeySize: Int,
) : KeyPairGeneratorSpi() {
    private var spec: KeyGenParameterSpec? = null
    private var keySize: Int = defaultKeySize
    private var algSpec: AlgorithmParameterSpec? = null
    private var random: SecureRandom = SecureRandom()

    override fun initialize(keysize: Int, random: SecureRandom?) {
        this.keySize = keysize
        this.algSpec = null
        this.random = random ?: SecureRandom()
    }

    override fun initialize(params: AlgorithmParameterSpec, random: SecureRandom?) {
        this.random = random ?: SecureRandom()
        when (params) {
            is KeyGenParameterSpec -> {
                this.spec = params
                this.algSpec = params.algorithmParameterSpec
                this.keySize = if (params.keySize > 0) params.keySize else defaultKeySize
            }
            else -> {
                this.algSpec = params
            }
        }
    }

    override fun generateKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance(algorithm)
        val innerSpec = algSpec
        if (innerSpec != null) {
            kpg.initialize(innerSpec, random)
        } else {
            kpg.initialize(keySize, random)
        }
        val pair = kpg.generateKeyPair()
        val keySpec = spec
        if (keySpec != null) {
            val cert = SelfSignedX509.generate(
                pair = pair,
                algorithm = algorithm,
                subject = keySpec.certificateSubject,
                serial = keySpec.certificateSerialNumber,
                notBefore = keySpec.certificateNotBefore,
                notAfter = keySpec.certificateNotAfter,
            )
            AndroidKeyStoreBackend.storePrivateKey(keySpec.keystoreAlias, pair.private, cert)
        }
        return pair
    }
}

class EcKeyPairGeneratorSpi : BaseKeyPairGeneratorSpi("EC", 256)
class RsaKeyPairGeneratorSpi : BaseKeyPairGeneratorSpi("RSA", 2048)

abstract class BaseKeyGeneratorSpi(
    private val algorithm: String,
    private val defaultKeySize: Int,
) : KeyGeneratorSpi() {
    private var spec: KeyGenParameterSpec? = null
    private var keySize: Int = defaultKeySize
    private var random: SecureRandom = SecureRandom()

    override fun engineInit(random: SecureRandom?) {
        this.random = random ?: SecureRandom()
    }

    override fun engineInit(params: AlgorithmParameterSpec, random: SecureRandom?) {
        if (params !is KeyGenParameterSpec) {
            throw InvalidAlgorithmParameterException("Expected KeyGenParameterSpec, got ${params.javaClass.name}")
        }
        this.spec = params
        this.keySize = if (params.keySize > 0) params.keySize else defaultKeySize
        this.random = random ?: SecureRandom()
    }

    override fun engineInit(keysize: Int, random: SecureRandom?) {
        this.keySize = keysize
        this.random = random ?: SecureRandom()
    }

    override fun engineGenerateKey(): SecretKey {
        val kg = KeyGenerator.getInstance(algorithm)
        kg.init(keySize, random)
        val secret = kg.generateKey()
        spec?.let { AndroidKeyStoreBackend.storeSecretKey(it.keystoreAlias, secret) }
        return secret
    }
}

class AesKeyGeneratorSpi : BaseKeyGeneratorSpi("AES", 256)
class HmacSha256KeyGeneratorSpi : BaseKeyGeneratorSpi("HmacSHA256", 256)
class HmacSha512KeyGeneratorSpi : BaseKeyGeneratorSpi("HmacSHA512", 512)

/** Minimal pure-JDK-21 DER X.509 v3 self-signed certificate builder for EC and RSA keys. */
internal object SelfSignedX509 {
    // 1.2.840.113549.1.1.11 (sha256WithRSAEncryption)
    private val OID_SHA256_WITH_RSA = byteArrayOf(
        0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B,
    )
    // 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
    private val OID_SHA256_WITH_ECDSA = byteArrayOf(
        0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02,
    )
    private val DER_NULL = byteArrayOf(0x05, 0x00)
    private val DER_V3 = byteArrayOf(0xA0.toByte(), 0x03, 0x02, 0x01, 0x02)

    fun generate(
        pair: KeyPair,
        algorithm: String,
        subject: X500Principal,
        serial: BigInteger,
        notBefore: Date,
        notAfter: Date,
    ): X509Certificate {
        val isEc = algorithm.equals("EC", ignoreCase = true)
        val sigAlgName = if (isEc) "SHA256withECDSA" else "SHA256withRSA"
        val algId = if (isEc) {
            sequence(OID_SHA256_WITH_ECDSA)
        } else {
            sequence(OID_SHA256_WITH_RSA, DER_NULL)
        }
        val positiveSerial = if (serial.signum() <= 0) BigInteger.ONE else serial
        val nameDer = subject.encoded
        val validity = sequence(encodeTime(notBefore), encodeTime(notAfter))
        val tbs = sequence(
            DER_V3,
            tlv(0x02, positiveSerial.toByteArray()),
            algId,
            nameDer,
            validity,
            nameDer,
            pair.public.encoded,
        )
        val sig = Signature.getInstance(sigAlgName)
        sig.initSign(pair.private)
        sig.update(tbs)
        val sigBytes = sig.sign()
        val bitString = ByteArray(sigBytes.size + 1)
        bitString[0] = 0x00
        System.arraycopy(sigBytes, 0, bitString, 1, sigBytes.size)
        val certDer = sequence(tbs, algId, tlv(0x03, bitString))
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun encodeTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc, Locale.US).apply { time = date }
        val year = cal.get(Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            tlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            tlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun sequence(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (p in parts) body.write(p)
        return tlv(0x30, body.toByteArray())
    }

    private fun tlv(tag: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = value.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(value)
        return out.toByteArray()
    }
}
