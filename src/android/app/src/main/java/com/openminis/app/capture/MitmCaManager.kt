package com.openminis.app.capture

import android.content.Context
import android.os.Build
import com.openminis.app.sandbox.root.RootSandboxManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Pure Kotlin X.509v3 Root CA & on-the-fly Leaf Certificate manager for
 * transparent HTTPS MITM interception.
 *
 * Uses only standard JDK/Android crypto APIs (`java.security.*`, `javax.net.ssl.*`)
 * with a clean self-contained DER/ASN.1 encoder — zero external dependencies.
 */
object MitmCaManager {

    private const val CA_CN = "OpenMinis Next Root CA"
    private const val CA_ORG = "OpenMinis Next"
    private const val LEAF_CACHE_MAX_SIZE = 128

    private const val APEX_CACERTS_DIR = "/apex/com.android.conscrypt/cacerts"
    private const val SYSTEM_CACERTS_DIR = "/system/etc/security/cacerts"

    private val secureRandom = SecureRandom()
    private val caLock = Any()

    @Volatile
    private var caKeyPair: KeyPair? = null

    @Volatile
    private var caCertificate: X509Certificate? = null

    @Volatile
    private var caCertHash: String = ""

    @Volatile
    private var caCertFile: File? = null

    private val leafSslCache = object : LinkedHashMap<String, SSLContext>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SSLContext>?): Boolean {
            return size > LEAF_CACHE_MAX_SIZE
        }
    }

    /**
     * Ensures the persistent Root CA exists under `<filesDir>/capture/ca/` and
     * loads it into memory.
     */
    fun ensureCaInitialized(context: Context): Pair<KeyPair, X509Certificate> {
        synchronized(caLock) {
            val existingPair = caKeyPair
            val existingCert = caCertificate
            if (existingPair != null && existingCert != null && caCertFile?.exists() == true) {
                return existingPair to existingCert
            }

            val caDir = File(context.filesDir, "capture/ca").apply { mkdirs() }
            val certFile = File(caDir, "openminis-ca.crt")
            val keyFile = File(caDir, "openminis-ca.key")

            if (certFile.exists() && keyFile.exists()) {
                val loaded = runCatching {
                    val cert = loadCertFromPem(certFile.readText(Charsets.UTF_8))
                    val privSpec = PKCS8EncodedKeySpec(keyFile.readBytes())
                    val privKey = KeyFactory.getInstance("RSA").generatePrivate(privSpec)
                    val pair = KeyPair(cert.publicKey, privKey)
                    pair to cert
                }.getOrNull()
                if (loaded != null) {
                    val hash = computeSubjectHashOld(loaded.second.subjectX500Principal.encoded)
                    val hashFile = File(caDir, "$hash.0")
                    if (!hashFile.exists()) {
                        hashFile.writeText(toPem(loaded.second), Charsets.UTF_8)
                    }
                    caKeyPair = loaded.first
                    caCertificate = loaded.second
                    caCertHash = hash
                    caCertFile = certFile
                    return loaded
                }
            }

            val generated = generateSelfSignedRootCa(CA_CN)
            val pem = toPem(generated.second)
            val hash = computeSubjectHashOld(generated.second.subjectX500Principal.encoded)

            certFile.writeText(pem, Charsets.UTF_8)
            keyFile.writeBytes(generated.first.private.encoded)
            File(caDir, "$hash.0").writeText(pem, Charsets.UTF_8)

            caKeyPair = generated.first
            caCertificate = generated.second
            caCertHash = hash
            caCertFile = certFile
            synchronized(leafSslCache) { leafSslCache.clear() }
            return generated
        }
    }

    /**
     * Returns an LRU-cached server [SSLContext] containing a dynamically signed
     * leaf certificate for [hostname] (supporting both DNS names and IPv4/IPv6 SANs).
     */
    fun getOrCreateLeafSslContext(hostname: String): SSLContext {
        val normalized = hostname.trim().lowercase(Locale.US).removeSurrounding("[", "]")
            .ifEmpty { "localhost" }

        synchronized(leafSslCache) {
            leafSslCache[normalized]?.let { return it }
        }

        val (rootPair, rootCert) = synchronized(caLock) {
            val pair = caKeyPair
            val cert = caCertificate
            if (pair != null && cert != null) {
                pair to cert
            } else {
                // Ephemeral in-memory fallback (e.g. JVM unit tests without Context).
                val gen = generateSelfSignedRootCa(CA_CN)
                caKeyPair = gen.first
                caCertificate = gen.second
                caCertHash = computeSubjectHashOld(gen.second.subjectX500Principal.encoded)
                gen
            }
        }

        val (leafPair, leafCert) = generateLeafCertificate(
            hostname = normalized,
            caKey = rootPair.private,
            caCert = rootCert,
        )

        val ctx = buildServerSslContext(leafPair.private, leafCert, rootCert)
        synchronized(leafSslCache) {
            leafSslCache[normalized] = ctx
        }
        return ctx
    }

    fun getCaStatus(context: Context): CaInstallStatus {
        val caDir = File(context.filesDir, "capture/ca")
        val certFile = File(caDir, "openminis-ca.crt")
        val keyFile = File(caDir, "openminis-ca.key")

        if (!certFile.exists() || !keyFile.exists()) {
            return CaInstallStatus(
                caGenerated = false,
                installedInSystem = false,
                certHash = "",
                certPath = certFile.absolutePath,
                installMethod = "",
                detail = "Root CA has not been generated yet.",
            )
        }

        val (_, cert) = runCatching { ensureCaInitialized(context) }.getOrElse { e ->
            return CaInstallStatus(
                caGenerated = false,
                installedInSystem = false,
                certPath = certFile.absolutePath,
                detail = "Failed to load CA: ${e.message}",
            )
        }

        val hash = computeSubjectHashOld(cert.subjectX500Principal.encoded)
        val fileName = "$hash.0"
        val apexTarget = File(APEX_CACERTS_DIR, fileName)
        val systemTarget = File(SYSTEM_CACERTS_DIR, fileName)

        var inApex = apexTarget.exists()
        var inSystem = systemTarget.exists()

        if (!inApex && !inSystem && RootSandboxManager.isRootActive) {
            val check = RootSandboxManager.execRoot(
                shellScript = "test -f '$APEX_CACERTS_DIR/$fileName' && echo APEX; test -f '$SYSTEM_CACERTS_DIR/$fileName' && echo SYS; exit 0",
                timeoutMs = 5_000L,
                globalMountNamespace = true,
            )
            inApex = check.stdout.contains("APEX")
            inSystem = check.stdout.contains("SYS")
        }

        val installed = inApex || inSystem
        val method = when {
            inApex && inSystem -> "apex-conscrypt-tmpfs+system-cacerts"
            inApex -> "apex-conscrypt-tmpfs"
            inSystem -> "system-cacerts-tmpfs"
            else -> ""
        }
        val detail = when {
            inApex -> "Installed in $APEX_CACERTS_DIR/$fileName"
            inSystem -> "Installed in $SYSTEM_CACERTS_DIR/$fileName"
            else -> "Root CA generated ($fileName) but not installed in system trust store."
        }

        return CaInstallStatus(
            caGenerated = true,
            installedInSystem = installed,
            certHash = hash,
            certPath = certFile.absolutePath,
            installMethod = method,
            detail = detail,
        )
    }

    /**
     * Installs the OpenMinis Root CA systemlessly via a root tmpfs overlay:
     * - Android 14+ (API 34+): `/apex/com.android.conscrypt/cacerts` + `nsenter`
     *   propagation to `zygote`, `zygote64`, and `system_server`.
     * - Android <14: `/system/etc/security/cacerts`.
     */
    fun installSystemCa(context: Context): CaInstallStatus {
        val (_, cert) = ensureCaInitialized(context)
        val hash = computeSubjectHashOld(cert.subjectX500Principal.encoded)
        val fileName = "$hash.0"
        val caDir = File(context.filesDir, "capture/ca")
        val sourceFile = File(caDir, fileName)
        if (!sourceFile.exists()) {
            sourceFile.writeText(toPem(cert), Charsets.UTF_8)
        }

        if (!RootSandboxManager.isRootActive) {
            return getCaStatus(context).copy(
                detail = "Root access is required to install the Root CA into the system trust store.",
            )
        }

        val isAndroid14Plus = Build.VERSION.SDK_INT >= 34
        val script = buildInstallCaScript(
            sourcePath = sourceFile.absolutePath,
            fileName = fileName,
            preferApex = isAndroid14Plus,
        )

        val exec = RootSandboxManager.execRoot(
            shellScript = script,
            timeoutMs = 20_000L,
            globalMountNamespace = true,
        )

        val status = getCaStatus(context)
        return if (exec.ok && status.installedInSystem) {
            status.copy(
                detail = status.detail + " (systemless tmpfs overlay active; restart target apps if already running)",
            )
        } else {
            status.copy(
                detail = "CA install finished with exit=${exec.exitCode}: ${exec.combinedOutput.trim().take(350)}",
            )
        }
    }

    /**
     * Cleanly removes the `<hash>.0` Root CA from system/APEX trust stores and
     * propagates removal to zygote/system_server mount namespaces.
     */
    fun uninstallSystemCa(context: Context): CaInstallStatus {
        val caDir = File(context.filesDir, "capture/ca")
        val certFile = File(caDir, "openminis-ca.crt")
        if (!certFile.exists()) {
            return getCaStatus(context)
        }

        val hash = caCertHash.ifEmpty {
            runCatching {
                val cert = loadCertFromPem(certFile.readText(Charsets.UTF_8))
                computeSubjectHashOld(cert.subjectX500Principal.encoded)
            }.getOrDefault("")
        }
        if (hash.isEmpty()) return getCaStatus(context)

        if (!RootSandboxManager.isRootActive) {
            return getCaStatus(context).copy(
                detail = "Root access is required to remove the system Root CA.",
            )
        }

        val fileName = "$hash.0"
        val script = buildUninstallCaScript(fileName)
        val exec = RootSandboxManager.execRoot(
            shellScript = script,
            timeoutMs = 15_000L,
            globalMountNamespace = true,
        )
        val status = getCaStatus(context)
        return if (exec.ok && !status.installedInSystem) {
            status.copy(detail = "Removed $fileName from system trust store.")
        } else {
            status.copy(
                detail = "CA uninstall exit=${exec.exitCode}: ${exec.combinedOutput.trim().take(350)}",
            )
        }
    }

    /**
     * Computes OpenSSL's legacy `X509_NAME_hash_old` (`subject_hash_old`):
     * `MD5(derSubject)` first 4 bytes interpreted as little-endian unsigned 32-bit hex.
     */
    internal fun computeSubjectHashOld(derSubject: ByteArray): String {
        val md5 = MessageDigest.getInstance("MD5").digest(derSubject)
        val value = (md5[0].toLong() and 0xFFL) or
            ((md5[1].toLong() and 0xFFL) shl 8) or
            ((md5[2].toLong() and 0xFFL) shl 16) or
            ((md5[3].toLong() and 0xFFL) shl 24)
        return String.format(Locale.US, "%08x", value)
    }

    /**
     * Generates a self-signed X.509v3 Root CA certificate (RSA-2048 + `SHA256withRSA`).
     */
    internal fun generateSelfSignedRootCa(cn: String): Pair<KeyPair, X509Certificate> {
        val keyPair = generateRsaKeyPair()
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 3600L * 1000L)
        val notAfter = Date(nowMs + 3650L * 24L * 3600L * 1000L) // 10 years

        val subjectDer = derName(listOf("2.5.4.10" to CA_ORG, "2.5.4.3" to cn))
        val skiBytes = sha1(keyPair.public.encoded)

        val extensions = derSequence(
            // BasicConstraints (2.5.29.19), critical=TRUE, CA=TRUE
            derExtension("2.5.29.19", critical = true, value = derSequence(derBoolean(true))),
            // KeyUsage (2.5.29.15), critical=TRUE, keyCertSign (bit 5) | cRLSign (bit 6) -> 0x06, unusedBits=1
            derExtension("2.5.29.15", critical = true, value = derBitString(byteArrayOf(0x06), unusedBits = 1)),
            // SubjectKeyIdentifier (2.5.29.14), critical=FALSE
            derExtension("2.5.29.14", critical = false, value = derOctetString(skiBytes)),
        )

        val cert = buildAndSignX509v3(
            serial = randomSerial(),
            issuerDer = subjectDer,
            subjectDer = subjectDer,
            notBefore = notBefore,
            notAfter = notAfter,
            subjectPublicKeyInfo = keyPair.public.encoded,
            extensionsDer = extensions,
            signingKey = keyPair.private,
        )
        return keyPair to cert
    }

    /**
     * Generates an X.509v3 server leaf certificate signed by [caKey]/[caCert]
     * with `SubjectAlternativeName` (DNSName or IPAddress), `BasicConstraints(CA:false)`,
     * `KeyUsage(digitalSignature, keyEncipherment)`, and `ExtendedKeyUsage(serverAuth)`.
     */
    internal fun generateLeafCertificate(
        hostname: String,
        caKey: PrivateKey,
        caCert: X509Certificate,
    ): Pair<KeyPair, X509Certificate> {
        val cleanHost = hostname.trim().removeSurrounding("[", "]").ifEmpty { "localhost" }
        val keyPair = generateRsaKeyPair()
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 3600L * 1000L)
        val notAfter = Date(nowMs + 365L * 24L * 3600L * 1000L) // 365 days (Android/Chrome limit <= 398d)

        val issuerDer = caCert.subjectX500Principal.encoded
        val subjectDer = derName(listOf("2.5.4.3" to cleanHost.take(64)))

        val sanEntry = buildSanGeneralName(cleanHost)
        val caSkiBytes = sha1(caCert.publicKey.encoded)

        val extensions = derSequence(
            // BasicConstraints (2.5.29.19), critical=TRUE, CA=FALSE (empty SEQUENCE)
            derExtension("2.5.29.19", critical = true, value = derSequence()),
            // KeyUsage (2.5.29.15), critical=TRUE, digitalSignature(0x80) | keyEncipherment(0x20) = 0xA0, unusedBits=5
            derExtension("2.5.29.15", critical = true, value = derBitString(byteArrayOf(0xA0.toByte()), unusedBits = 5)),
            // ExtendedKeyUsage (2.5.29.37), critical=FALSE, id-kp-serverAuth (1.3.6.1.5.5.7.3.1)
            derExtension("2.5.29.37", critical = false, value = derSequence(derOid("1.3.6.1.5.5.7.3.1"))),
            // SubjectAlternativeName (2.5.29.17), critical=FALSE
            derExtension("2.5.29.17", critical = false, value = derSequence(sanEntry)),
            // AuthorityKeyIdentifier (2.5.29.35), critical=FALSE, [0] keyIdentifier
            derExtension("2.5.29.35", critical = false, value = derSequence(derTlv(0x80, caSkiBytes))),
        )

        val cert = buildAndSignX509v3(
            serial = randomSerial(),
            issuerDer = issuerDer,
            subjectDer = subjectDer,
            notBefore = notBefore,
            notAfter = notAfter,
            subjectPublicKeyInfo = keyPair.public.encoded,
            extensionsDer = extensions,
            signingKey = caKey,
        )
        return keyPair to cert
    }

    internal fun toPem(cert: X509Certificate): String {
        val b64 = Base64.getMimeEncoder(64, byteArrayOf('\n'.code.toByte()))
            .encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }

    private fun loadCertFromPem(pem: String): X509Certificate {
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8))) as X509Certificate
    }

    private fun buildServerSslContext(
        leafKey: PrivateKey,
        leafCert: X509Certificate,
        caCert: X509Certificate,
    ): SSLContext {
        val password = CharArray(0)
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("leaf", leafKey, password, arrayOf(leafCert, caCert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, password)
        }
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, secureRandom)
        }
    }

    private fun generateRsaKeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048, secureRandom)
        return gen.generateKeyPair()
    }

    private fun randomSerial(): BigInteger {
        val s = BigInteger(63, secureRandom)
        return if (s <= BigInteger.ZERO) BigInteger.ONE else s
    }

    private fun sha1(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(data)

    private fun buildSanGeneralName(host: String): ByteArray {
        val ipBytes = parseIpLiteral(host)
        return if (ipBytes != null) {
            // [7] IMPLICIT OCTET STRING (iPAddress)
            derTlv(0x87, ipBytes)
        } else {
            // [2] IMPLICIT IA5String (dNSName)
            derTlv(0x82, host.toByteArray(Charsets.US_ASCII))
        }
    }

    internal fun parseIpLiteral(host: String): ByteArray? {
        val trimmed = host.trim().removeSurrounding("[", "]")
        if (trimmed.isEmpty()) return null

        // Strict IPv4 literal check (no DNS lookup).
        val parts = trimmed.split('.')
        if (parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) }) {
            val out = ByteArray(4)
            for (i in 0..3) {
                val v = parts[i].toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v.toByte()
            }
            return out
        }

        // Strict IPv6 literal check (only hex, ':', '.' — never triggers DNS).
        if (trimmed.contains(':') && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            val addr = runCatching { InetAddress.getByName(trimmed) }.getOrNull() ?: return null
            return addr.address
        }

        return null
    }

    private fun buildAndSignX509v3(
        serial: BigInteger,
        issuerDer: ByteArray,
        subjectDer: ByteArray,
        notBefore: Date,
        notAfter: Date,
        subjectPublicKeyInfo: ByteArray,
        extensionsDer: ByteArray,
        signingKey: PrivateKey,
    ): X509Certificate {
        val sigAlgId = derSequence(derOid("1.2.840.113549.1.1.11"), derNull()) // sha256WithRSAEncryption
        val version = derTlv(0xA0, derInteger(BigInteger.valueOf(2))) // v3 = 2
        val validity = derSequence(derTime(notBefore), derTime(notAfter))
        val explicitExtensions = derTlv(0xA3, extensionsDer)

        val tbsCertificate = derSequence(
            version,
            derInteger(serial),
            sigAlgId,
            issuerDer,
            validity,
            subjectDer,
            subjectPublicKeyInfo,
            explicitExtensions,
        )

        val signatureBytes = Signature.getInstance("SHA256withRSA").run {
            initSign(signingKey, secureRandom)
            update(tbsCertificate)
            sign()
        }

        val certDer = derSequence(
            tbsCertificate,
            sigAlgId,
            derBitString(signatureBytes, unusedBits = 0),
        )

        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    // -------------------------------------------------------------------------
    // Minimal RFC 5280 / X.690 DER encoder
    // -------------------------------------------------------------------------

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val lenBytes = derLength(content.size)
        val out = ByteArray(1 + lenBytes.size + content.size)
        out[0] = tag.toByte()
        System.arraycopy(lenBytes, 0, out, 1, lenBytes.size)
        System.arraycopy(content, 0, out, 1 + lenBytes.size, content.size)
        return out
    }

    private fun derLength(len: Int): ByteArray = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        len < 0x10000 -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
        len < 0x1000000 -> byteArrayOf(
            0x83.toByte(),
            (len shr 16).toByte(),
            (len shr 8).toByte(),
            len.toByte(),
        )
        else -> byteArrayOf(
            0x84.toByte(),
            (len shr 24).toByte(),
            (len shr 16).toByte(),
            (len shr 8).toByte(),
            len.toByte(),
        )
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        for (el in elements) baos.write(el)
        return derTlv(0x30, baos.toByteArray())
    }

    private fun derSet(vararg elements: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        for (el in elements) baos.write(el)
        return derTlv(0x31, baos.toByteArray())
    }

    private fun derBoolean(value: Boolean): ByteArray =
        derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

    private fun derInteger(value: BigInteger): ByteArray =
        derTlv(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val content = ByteArray(1 + bytes.size)
        content[0] = unusedBits.toByte()
        System.arraycopy(bytes, 0, content, 1, bytes.size)
        return derTlv(0x03, content)
    }

    private fun derOctetString(bytes: ByteArray): ByteArray =
        derTlv(0x04, bytes)

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derUtf8String(value: String): ByteArray =
        derTlv(0x0C, value.toByteArray(Charsets.UTF_8))

    private fun derOid(oid: String): ByteArray {
        val arcs = oid.split('.').map { it.toLong() }
        require(arcs.size >= 2) { "Invalid OID: $oid" }
        val baos = ByteArrayOutputStream()
        baos.write((arcs[0] * 40 + arcs[1]).toInt())
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            if (v == 0L) {
                baos.write(0)
            } else {
                val buf = ByteArray(10)
                var pos = buf.size
                buf[--pos] = (v and 0x7FL).toByte()
                v = v ushr 7
                while (v > 0L) {
                    buf[--pos] = ((v and 0x7FL) or 0x80L).toByte()
                    v = v ushr 7
                }
                baos.write(buf, pos, buf.size - pos)
            }
        }
        return derTlv(0x06, baos.toByteArray())
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val yearFmt = SimpleDateFormat("yyyy", Locale.US).apply { timeZone = utc }
        val year = yearFmt.format(date).toInt()
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun derName(rdns: List<Pair<String, String>>): ByteArray {
        val encodedRdns = rdns.map { (oid, value) ->
            derSet(derSequence(derOid(oid), derUtf8String(value)))
        }.toTypedArray()
        return derSequence(*encodedRdns)
    }

    private fun derExtension(oid: String, critical: Boolean, value: ByteArray): ByteArray {
        return if (critical) {
            derSequence(derOid(oid), derBoolean(true), derOctetString(value))
        } else {
            derSequence(derOid(oid), derOctetString(value))
        }
    }

    // -------------------------------------------------------------------------
    // Root systemless CA install / uninstall shell scripts
    // -------------------------------------------------------------------------

    private fun buildInstallCaScript(
        sourcePath: String,
        fileName: String,
        preferApex: Boolean,
    ): String {
        val qSrc = shellQuote(sourcePath)
        val qName = shellQuote(fileName)
        return """
            set -e
            SRC=$qSrc
            NAME=$qName
            if [ ! -f "${'$'}SRC" ]; then
              echo "Source CA file missing: ${'$'}SRC" >&2
              exit 1
            fi

            install_overlay() {
              TARGET_DIR="${'$'}1"
              STAGE_DIR="${'$'}2"
              if [ ! -d "${'$'}TARGET_DIR" ]; then
                return 1
              fi
              mkdir -p "${'$'}STAGE_DIR"
              rm -rf "${'$'}STAGE_DIR"/* 2>/dev/null || true
              cp -a "${'$'}TARGET_DIR"/. "${'$'}STAGE_DIR"/ 2>/dev/null || cp "${'$'}TARGET_DIR"/* "${'$'}STAGE_DIR"/ 2>/dev/null || true
              cp "${'$'}SRC" "${'$'}STAGE_DIR/${'$'}NAME"
              chown 0:0 "${'$'}STAGE_DIR/${'$'}NAME" 2>/dev/null || true
              chmod 644 "${'$'}STAGE_DIR/${'$'}NAME"
              chcon u:object_r:system_file:s0 "${'$'}STAGE_DIR/${'$'}NAME" 2>/dev/null || true

              if ! grep -q " ${'$'}TARGET_DIR tmpfs " /proc/mounts 2>/dev/null; then
                mount -t tmpfs -o mode=755,uid=0,gid=0 tmpfs "${'$'}TARGET_DIR"
              fi
              cp -a "${'$'}STAGE_DIR"/. "${'$'}TARGET_DIR"/ 2>/dev/null || cp "${'$'}STAGE_DIR"/* "${'$'}TARGET_DIR"/
              chown 0:0 "${'$'}TARGET_DIR/${'$'}NAME" 2>/dev/null || true
              chmod 644 "${'$'}TARGET_DIR/${'$'}NAME"
              chcon u:object_r:system_file:s0 "${'$'}TARGET_DIR/${'$'}NAME" 2>/dev/null || true
              chcon u:object_r:system_file:s0 "${'$'}TARGET_DIR" 2>/dev/null || true
              return 0
            }

            propagate_apex_ns() {
              STAGE_DIR="${'$'}1"
              NSENTER_BIN=""
              if command -v nsenter >/dev/null 2>&1; then
                NSENTER_BIN="nsenter"
              elif [ -x /system/bin/nsenter ]; then
                NSENTER_BIN="/system/bin/nsenter"
              elif command -v toybox >/dev/null 2>&1 && toybox nsenter --help >/dev/null 2>&1; then
                NSENTER_BIN="toybox nsenter"
              fi
              if [ -z "${'$'}NSENTER_BIN" ]; then
                return 0
              fi
              PIDS=""
              for PROC in zygote zygote64 system_server; do
                FOUND=${'$'}(pidof "${'$'}PROC" 2>/dev/null || true)
                if [ -n "${'$'}FOUND" ]; then
                  PIDS="${'$'}PIDS ${'$'}FOUND"
                fi
              done
              for PID in ${'$'}PIDS; do
                if [ -r "/proc/${'$'}PID/ns/mnt" ]; then
                  ${'$'}NSENTER_BIN --mount="/proc/${'$'}PID/ns/mnt" -- /system/bin/sh -c "
                    if [ -d '$APEX_CACERTS_DIR' ]; then
                      if ! grep -q ' $APEX_CACERTS_DIR tmpfs ' /proc/mounts 2>/dev/null; then
                        mount -t tmpfs -o mode=755,uid=0,gid=0 tmpfs '$APEX_CACERTS_DIR' 2>/dev/null || true
                      fi
                      cp -a '${'$'}STAGE_DIR'/. '$APEX_CACERTS_DIR'/ 2>/dev/null || cp '${'$'}STAGE_DIR'/* '$APEX_CACERTS_DIR'/ 2>/dev/null || true
                      chmod 644 '$APEX_CACERTS_DIR/${'$'}NAME' 2>/dev/null || true
                      chcon u:object_r:system_file:s0 '$APEX_CACERTS_DIR/${'$'}NAME' 2>/dev/null || true
                    fi
                  " 2>/dev/null || true
                fi
              done
            }

            INSTALLED=0
            if [ -d "$APEX_CACERTS_DIR" ] && [ "${if (preferApex) "1" else "0"}" = "1" -o -d "$APEX_CACERTS_DIR" ]; then
              if install_overlay "$APEX_CACERTS_DIR" "/data/local/tmp/openminis_apex_cacerts"; then
                propagate_apex_ns "/data/local/tmp/openminis_apex_cacerts"
                INSTALLED=1
              fi
            fi

            if [ -d "$SYSTEM_CACERTS_DIR" ]; then
              if install_overlay "$SYSTEM_CACERTS_DIR" "/data/local/tmp/openminis_sys_cacerts"; then
                INSTALLED=1
              fi
            fi

            if [ "${'$'}INSTALLED" != "1" ]; then
              echo "No writable system cacerts directory found." >&2
              exit 2
            fi
            echo "OK"
        """.trimIndent()
    }

    private fun buildUninstallCaScript(fileName: String): String {
        val qName = shellQuote(fileName)
        return """
            NAME=$qName
            rm -f "$APEX_CACERTS_DIR/${'$'}NAME" 2>/dev/null || true
            rm -f "$SYSTEM_CACERTS_DIR/${'$'}NAME" 2>/dev/null || true
            rm -f "/data/local/tmp/openminis_apex_cacerts/${'$'}NAME" 2>/dev/null || true
            rm -f "/data/local/tmp/openminis_sys_cacerts/${'$'}NAME" 2>/dev/null || true

            NSENTER_BIN=""
            if command -v nsenter >/dev/null 2>&1; then
              NSENTER_BIN="nsenter"
            elif [ -x /system/bin/nsenter ]; then
              NSENTER_BIN="/system/bin/nsenter"
            elif command -v toybox >/dev/null 2>&1 && toybox nsenter --help >/dev/null 2>&1; then
              NSENTER_BIN="toybox nsenter"
            fi
            if [ -n "${'$'}NSENTER_BIN" ]; then
              for PROC in zygote zygote64 system_server; do
                for PID in ${'$'}(pidof "${'$'}PROC" 2>/dev/null || true); do
                  if [ -r "/proc/${'$'}PID/ns/mnt" ]; then
                    ${'$'}NSENTER_BIN --mount="/proc/${'$'}PID/ns/mnt" -- rm -f "$APEX_CACERTS_DIR/${'$'}NAME" 2>/dev/null || true
                  fi
                done
              done
            fi
            exit 0
        """.trimIndent()
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
