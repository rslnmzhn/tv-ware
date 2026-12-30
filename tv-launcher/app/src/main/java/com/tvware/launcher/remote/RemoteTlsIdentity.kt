package com.tvware.launcher.remote

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import java.security.KeyStore

/**
 * Persistent self-signed TLS identity for the LAN remote server. The certificate is never
 * regenerated on normal restart; clients pin SHA-256 of its DER encoding.
 */
class RemoteTlsIdentity private constructor(
    val certificateDer: ByteArray,
    private val privateKey: PrivateKey,
) {
    val fingerprintHex: String = sha256Hex(certificateDer)
    val fingerprintShort: String = fingerprintHex.take(FINGERPRINT_SHORT_LENGTH)

    fun sslContext(): SSLContext {
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(certificateDer.inputStream()) as X509Certificate
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
        keyStore.load(null, null)
        keyStore.setKeyEntry(ALIAS, privateKey, PASSWORD, arrayOf(certificate))
        val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagerFactory.init(keyStore, PASSWORD)
        return SSLContext.getInstance("TLS").apply {
            init(keyManagerFactory.keyManagers, null, SecureRandom())
        }
    }

    companion object {
        const val FINGERPRINT_SHORT_LENGTH = 12
        private const val ALIAS = "tv-ware-remote"
        private val PASSWORD = "tvware".toCharArray()
        private const val KEY_FILE = "identity.key"
        private const val CERT_FILE = "identity.crt"

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }

        fun loadOrCreate(directory: File): RemoteTlsIdentity = synchronized(LOCK) {
            runCatching { readExisting(directory) }.getOrNull()?.let { return it }
            val (privateKey, certDer) = createSelfSigned()
            directory.mkdirs()
            writeFile(File(directory, KEY_FILE), privateKey.encoded)
            writeFile(File(directory, CERT_FILE), certDer)
            RemoteTlsIdentity(certDer, privateKey)
        }

        private fun readExisting(directory: File): RemoteTlsIdentity? {
            val keyFile = File(directory, KEY_FILE)
            val certFile = File(directory, CERT_FILE)
            if (!keyFile.isFile || !certFile.isFile) return null
            val certDer = certFile.readBytes()
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(certDer.inputStream()) as X509Certificate
            val notAfter = certificate.notAfter.time
            if (notAfter - System.currentTimeMillis() < TimeUnit.DAYS.toMillis(1)) return null
            val privateKey = KeyFactory.getInstance("EC")
                .generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val probe = Signature.getInstance("SHA256withECDSA")
            probe.initSign(privateKey)
            probe.update(byteArrayOf(1))
            val signature = probe.sign()
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(certificate.publicKey)
            verifier.update(byteArrayOf(1))
            if (!verifier.verify(signature)) return null
            return RemoteTlsIdentity(certDer, privateKey)
        }

        private fun writeFile(file: File, bytes: ByteArray) {
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeBytes(bytes)
            runCatching { temp.setReadable(false, false); temp.setWritable(false, false) }
            runCatching { temp.setReadable(true, true); temp.setWritable(true, true) }
            if (!temp.renameTo(file)) {
                file.writeBytes(bytes)
                temp.delete()
            }
        }

        private fun createSelfSigned(): Pair<PrivateKey, ByteArray> {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
            val keyPair = generator.generateKeyPair()
            val now = System.currentTimeMillis()
            val notBefore = Date(now - TimeUnit.DAYS.toMillis(1))
            val notAfter = Date(now + TimeUnit.DAYS.toMillis(3650))
            val tbs = buildTbsCertificate(
                serialNumber = randomSerial(),
                notBefore = notBefore,
                notAfter = notAfter,
                publicKeyDer = keyPair.public.encoded,
            )
            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(keyPair.private)
            signer.update(tbs)
            val signature = signer.sign()
            val certificate = derSequence(
                tbs,
                derSequence(OID_ECDSA_WITH_SHA256),
                derBitString(signature, unusedBits = 0),
            )
            return keyPair.private to certificate
        }

        private fun randomSerial(): ByteArray {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            bytes[0] = (bytes[0].toInt() and 0x7F).toByte()
            if (bytes[0].toInt() == 0) bytes[0] = 1
            return bytes
        }

        private fun buildTbsCertificate(
            serialNumber: ByteArray,
            notBefore: Date,
            notAfter: Date,
            publicKeyDer: ByteArray,
        ): ByteArray {
            val name = derSequence(
                derSet(
                    derSequence(
                        OID_COMMON_NAME,
                        derTlv(0x0C, "tv-ware".toByteArray(Charsets.UTF_8)),
                    ),
                ),
            )
            val validity = derSequence(
                derUtcTime(notBefore),
                derUtcTime(notAfter),
            )
            val basicConstraints = derSequence(
                OID_BASIC_CONSTRAINTS,
                derBoolean(true),
                derOctetString(derSequence()),
            )
            // digitalSignature (bit 0)
            val keyUsage = derSequence(
                OID_KEY_USAGE,
                derBoolean(true),
                derOctetString(derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7)),
            )
            val extKeyUsage = derSequence(
                OID_EXT_KEY_USAGE,
                derOctetString(derSequence(OID_SERVER_AUTH)),
            )
            val subjectAltName = derSequence(
                OID_SUBJECT_ALT_NAME,
                derOctetString(
                    derSequence(
                        derTlv(0x82, "localhost".toByteArray(Charsets.US_ASCII)),
                        derTlv(0x87, byteArrayOf(127, 0, 0, 1)),
                    ),
                ),
            )
            val extensions = derTlv(
                0xA3,
                derSequence(basicConstraints, keyUsage, extKeyUsage, subjectAltName),
            )
            return derSequence(
                derTlv(0xA0, derInteger(byteArrayOf(2))),
                derInteger(serialNumber),
                derSequence(OID_ECDSA_WITH_SHA256),
                name,
                validity,
                name,
                publicKeyDer,
                extensions,
            )
        }

        private fun derUtcTime(date: Date): ByteArray {
            val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return derTlv(0x17, format.format(date).toByteArray(Charsets.US_ASCII))
        }

        private val OID_ECDSA_WITH_SHA256 = derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02))
        private val OID_COMMON_NAME = derTlv(0x06, byteArrayOf(0x55, 0x04, 0x03))
        private val OID_BASIC_CONSTRAINTS = derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x13))
        private val OID_KEY_USAGE = derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x0F))
        private val OID_EXT_KEY_USAGE = derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x25))
        private val OID_SERVER_AUTH = derTlv(0x06, byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01))
        private val OID_SUBJECT_ALT_NAME = derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x11))

        private val LOCK = Any()

        private fun derTlv(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val length = content.size
            if (length < 0x80) {
                out.write(length)
            } else {
                var value = length
                val lengthBytes = ArrayList<Byte>()
                while (value > 0) {
                    lengthBytes.add(0, (value and 0xFF).toByte())
                    value = value ushr 8
                }
                out.write(0x80 or lengthBytes.size)
                for (b in lengthBytes) out.write(b.toInt())
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun derSequence(vararg items: ByteArray): ByteArray = derTlv(0x30, concat(items))
        private fun derSet(vararg items: ByteArray): ByteArray = derTlv(0x31, concat(items))

        private fun derInteger(value: ByteArray): ByteArray {
            var start = 0
            while (start < value.size - 1 && value[start].toInt() == 0) start++
            var trimmed = value.copyOfRange(start, value.size)
            if (trimmed.isNotEmpty() && (trimmed[0].toInt() and 0x80) != 0) {
                trimmed = byteArrayOf(0) + trimmed
            }
            return derTlv(0x02, trimmed)
        }

        private fun derBoolean(value: Boolean): ByteArray =
            derTlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0))

        private fun derOctetString(value: ByteArray): ByteArray = derTlv(0x04, value)

        private fun derBitString(value: ByteArray, unusedBits: Int): ByteArray =
            derTlv(0x03, byteArrayOf(unusedBits.toByte()) + value)

        private fun concat(items: Array<out ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            for (item in items) out.write(item)
            return out.toByteArray()
        }
    }
}
