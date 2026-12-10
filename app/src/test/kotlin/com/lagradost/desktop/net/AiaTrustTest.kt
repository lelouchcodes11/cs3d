package com.lagradost.desktop.net

import com.sun.net.httpserver.HttpServer
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AccessDescription
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.AuthorityInformationAccess
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtensionsGenerator
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLServerSocket
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AiaTrustTest {
    @BeforeTest
    fun resetCache() {
        AiaTrust.clearCacheForTest()
    }

    private fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun generateCert(
        subject: String,
        issuer: String,
        subjectKeyPair: KeyPair,
        issuerKeyPair: KeyPair,
        aiaUrls: List<Pair<ASN1ObjectIdentifier, String>> = emptyList(),
    ): X509Certificate {
        val sha256WithRsaOid = ASN1ObjectIdentifier("1.2.840.113549.1.1.11")
        val sigAlg = AlgorithmIdentifier(sha256WithRsaOid, DERNull.INSTANCE)
        val now = System.currentTimeMillis()

        val tbsGen = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(BigInteger.valueOf(now)))
            setSignature(sigAlg)
            setIssuer(X500Name(issuer))
            setStartDate(Time(Date(now - 60_000L)))
            setEndDate(Time(Date(now + 86_400_000L)))
            setSubject(X500Name(subject))
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(subjectKeyPair.public.encoded))
        }

        if (aiaUrls.isNotEmpty()) {
            val descriptions = aiaUrls.map { (oid, url) ->
                AccessDescription(oid, GeneralName(GeneralName.uniformResourceIdentifier, url))
            }.toTypedArray()
            val extGen = ExtensionsGenerator()
            extGen.addExtension(Extension.authorityInfoAccess, false, AuthorityInformationAccess(descriptions))
            tbsGen.setExtensions(extGen.generate())
        }

        val tbs = tbsGen.generateTBSCertificate()
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(issuerKeyPair.private)
        signer.update(tbs.encoded)
        val signature = signer.sign()

        val certSeq = ASN1EncodableVector().apply {
            add(tbs)
            add(sigAlg)
            add(DERBitString(signature))
        }
        val der = DERSequence(certSeq).encoded
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    }

    @Test
    fun tlsHandshakeDoesNotFetchLoopbackAiaCanary() {
        val canaryHits = AtomicInteger(0)
        val canaryServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/aia-marker") { exchange ->
                canaryHits.incrementAndGet()
                val body = "canary".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

        val caKeys = generateKeyPair()
        val leafKeys = generateKeyPair()
        val canaryUrl = "http://127.0.0.1:${canaryServer.address.port}/aia-marker"
        val leafCert = generateCert(
            subject = "CN=127.0.0.1",
            issuer = "CN=Untrusted Test CA",
            subjectKeyPair = leafKeys,
            issuerKeyPair = caKeys,
            aiaUrls = listOf(AccessDescription.id_ad_caIssuers to canaryUrl),
        )

        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("leaf", leafKeys.private, "changeit".toCharArray(), arrayOf(leafCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, "changeit".toCharArray())
        }
        val serverSslContext = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
        val tlsServer = serverSslContext.serverSocketFactory
            .createServerSocket(0, 0, InetAddress.getByName("127.0.0.1")) as SSLServerSocket

        val serverThread = Thread {
            runCatching {
                tlsServer.accept().use { socket ->
                    socket.soTimeout = 3_000
                    runCatching { socket.inputStream.read() }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val builder = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
            AiaTrust.install(builder)
            val client = builder.build()

            assertFailsWith<SSLException> {
                client.newCall(
                    Request.Builder().url("https://127.0.0.1:${tlsServer.localPort}/probe").build(),
                ).execute().use { }
            }
            assertEquals(0, canaryHits.get(), "Loopback AIA canary must never be contacted")
        } finally {
            runCatching { tlsServer.close() }
            runCatching { canaryServer.stop(0) }
            serverThread.join(1_000)
        }
    }

    @Test
    fun aiaUrlValidationRejectsPrivateAndUnsupportedSchemes() {
        val blocked = listOf(
            "http://127.0.0.1/ca.crt",
            "http://localhost/ca.crt",
            "http://foo.localhost/ca.crt",
            "http://[::1]/ca.crt",
            "http://169.254.169.254/latest/meta-data/",
            "http://10.0.0.1/ca.crt",
            "http://172.16.0.1/ca.crt",
            "http://192.168.1.1/ca.crt",
            "http://100.64.0.1/ca.crt",
            "http://2130706433/ca.crt",
            "http://0x7f000001/ca.crt",
            "http://printer.local/ca.crt",
            "file:///etc/passwd",
            "ftp://8.8.8.8/ca.crt",
            "ws://8.8.8.8/ca.crt",
            "data:application/pkix-cert,AAAA",
            "about:blank",
        )
        for (url in blocked) {
            assertFalse(AiaTrust.isAllowedAiaUrl(url), "$url must be blocked for AIA")
        }

        val allowed = listOf(
            "http://8.8.8.8/ca.crt",
            "https://93.184.216.34/ca.crt",
            "HTTP://8.8.8.8/ca.crt",
            "HTTPS://93.184.216.34/ca.crt",
        )
        for (url in allowed) {
            assertTrue(AiaTrust.isAllowedAiaUrl(url), "$url must be allowed for AIA")
        }
    }

    @Test
    fun redirectToPrivateTargetOrUnsupportedSchemeIsBlocked() {
        val canaryHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/redirect-loopback") { exchange ->
                exchange.responseHeaders.add("Location", "http://127.0.0.1:${address.port}/canary")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/redirect-file") { exchange ->
                exchange.responseHeaders.add("Location", "file:///etc/passwd")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/canary") { exchange ->
                canaryHits.incrementAndGet()
                exchange.sendResponseHeaders(200, 0)
                exchange.close()
            }
            start()
        }

        val testClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        try {
            val redirectLoopbackUrl = "http://127.0.0.1:${server.address.port}/redirect-loopback"
            val result1 = AiaTrust.downloadLocked(
                url = redirectLoopbackUrl,
                client = testClient,
                // Allow only the initial URL to simulate a public CA redirecting to loopback
                urlValidator = { it == redirectLoopbackUrl || AiaTrust.isAllowedAiaUrl(it) },
            )
            assertTrue(result1.isEmpty())
            assertEquals(0, canaryHits.get(), "Redirect to loopback canary must be blocked")

            val redirectFileUrl = "http://127.0.0.1:${server.address.port}/redirect-file"
            val result2 = AiaTrust.downloadLocked(
                url = redirectFileUrl,
                client = testClient,
                urlValidator = { it == redirectFileUrl || AiaTrust.isAllowedAiaUrl(it) },
            )
            assertTrue(result2.isEmpty())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun relativeRedirectsWorkUpToTwoHopsAndStopAfterLimit() {
        val caKeys = generateKeyPair()
        val caCert = generateCert("CN=Test CA", "CN=Test CA", caKeys, caKeys)
        val caDer = caCert.encoded
        val thirdHopHits = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/hop0") { exchange ->
                exchange.responseHeaders.add("Location", "/hop1")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/hop1") { exchange ->
                exchange.responseHeaders.add("Location", "/ca.der")
                exchange.sendResponseHeaders(301, -1)
                exchange.close()
            }
            createContext("/ca.der") { exchange ->
                exchange.sendResponseHeaders(200, caDer.size.toLong())
                exchange.responseBody.use { it.write(caDer) }
            }
            createContext("/too-many-0") { exchange ->
                exchange.responseHeaders.add("Location", "/too-many-1")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/too-many-1") { exchange ->
                exchange.responseHeaders.add("Location", "/too-many-2")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/too-many-2") { exchange ->
                exchange.responseHeaders.add("Location", "/too-many-3")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            createContext("/too-many-3") { exchange ->
                thirdHopHits.incrementAndGet()
                exchange.sendResponseHeaders(200, caDer.size.toLong())
                exchange.responseBody.use { it.write(caDer) }
            }
            start()
        }

        val testClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val fetched = AiaTrust.downloadLocked(
                url = "$base/hop0",
                client = testClient,
                urlValidator = { true },
            )
            assertEquals(1, fetched.size)
            assertEquals(caCert.subjectX500Principal, fetched.first().subjectX500Principal)

            val tooMany = AiaTrust.downloadLocked(
                url = "$base/too-many-0",
                client = testClient,
                urlValidator = { true },
            )
            assertTrue(tooMany.isEmpty(), "More than 2 redirects must fail closed")
            assertEquals(0, thirdHopHits.get(), "3rd redirect target must not be fetched")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun safeDnsRejectsPrivateResolvedAddressesAndDoesNotRetry() {
        val rebindingDns = AiaTrust.createSafeDns(
            delegate = Dns { listOf(InetAddress.getByName("127.0.0.1")) },
        )
        assertFailsWith<UnknownHostException> {
            rebindingDns.lookup("8.8.8.8")
        }

        val mixedDns = AiaTrust.createSafeDns(
            delegate = Dns {
                listOf(
                    InetAddress.getByName("8.8.8.8"),
                    InetAddress.getByName("169.254.169.254"),
                )
            },
        )
        assertFailsWith<UnknownHostException> {
            mixedDns.lookup("8.8.8.8")
        }

        val lookupCount = AtomicInteger(0)
        val failingDns = AiaTrust.createSafeDns(
            delegate = Dns {
                lookupCount.incrementAndGet()
                throw UnknownHostException("simulated DNS failure")
            },
        )
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .dns(failingDns)
            .build()

        val certs = AiaTrust.downloadLocked(
            url = "http://aia-dns-fail.example.com/ca.crt",
            client = client,
            urlValidator = { true },
        )
        assertTrue(certs.isEmpty())
        assertEquals(1, lookupCount.get(), "DNS resolution failures must fail closed without retrying")
    }

    @Test
    fun caIssuerUrlsAreCappedAndDeduplicated() {
        val keys = generateKeyPair()
        val cert = generateCert(
            subject = "CN=Many AIA",
            issuer = "CN=Test CA",
            subjectKeyPair = keys,
            issuerKeyPair = keys,
            aiaUrls = listOf(
                AccessDescription.id_ad_ocsp to "http://ocsp.example.com/",
                AccessDescription.id_ad_caIssuers to "http://ca1.example.com/a.crt",
                AccessDescription.id_ad_caIssuers to "http://ca1.example.com/a.crt",
                AccessDescription.id_ad_caIssuers to "http://ca2.example.com/b.crt",
                AccessDescription.id_ad_caIssuers to "http://ca3.example.com/c.crt",
                AccessDescription.id_ad_caIssuers to "http://ca4.example.com/d.crt",
                AccessDescription.id_ad_caIssuers to "http://ca5.example.com/e.crt",
            ),
        )
        assertEquals(
            listOf(
                "http://ca1.example.com/a.crt",
                "http://ca2.example.com/b.crt",
                "http://ca3.example.com/c.crt",
            ),
            AiaTrust.caIssuerUrls(cert),
        )
    }
}
