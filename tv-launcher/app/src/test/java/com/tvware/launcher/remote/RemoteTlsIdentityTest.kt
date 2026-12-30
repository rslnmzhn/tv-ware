package com.tvware.launcher.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class RemoteTlsIdentityTest {

    @Test
    fun createsPersistentSelfSignedCertificateWithSha256Pin() {
        val dir = Files.createTempDirectory("tvware-identity").toFile()
        try {
            val first = RemoteTlsIdentity.loadOrCreate(dir)
            assertEquals(64, first.fingerprintHex.length)
            assertEquals(12, first.fingerprintShort.length)
            assertTrue(first.fingerprintHex.matches(Regex("[0-9a-f]{64}")))
            assertEquals(first.fingerprintHex.take(12), first.fingerprintShort)
            assertTrue(first.fingerprintHex == RemoteTlsIdentity.sha256Hex(first.certificateDer))

            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(first.certificateDer.inputStream()) as X509Certificate
            certificate.checkValidity()
            certificate.verify(certificate.publicKey)
            assertTrue(certificate.subjectX500Principal.name.contains("CN=tv-ware"))
            assertEquals(certificate.subjectX500Principal, certificate.issuerX500Principal)
            val sans = certificate.subjectAlternativeNames.flatten().joinToString(" ")
            assertTrue(sans.contains("localhost"))
            assertTrue(sans.contains("127.0.0.1"))

            val reloaded = RemoteTlsIdentity.loadOrCreate(dir)
            assertEquals(first.fingerprintHex, reloaded.fingerprintHex)
            assertTrue(first.certificateDer.contentEquals(reloaded.certificateDer))

            // Corrupting the certificate forces a fresh identity instead of crashing startup.
            java.io.File(dir, "identity.crt").writeText("broken")
            val regenerated = RemoteTlsIdentity.loadOrCreate(dir)
            assertNotEquals(first.fingerprintHex, regenerated.fingerprintHex)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun storePersistsOnlyTokenHashesAndRevokes() {
        val dir = Files.createTempDirectory("tvware-store").toFile()
        try {
            val file = java.io.File(dir, "devices.json")
            val store = RemoteDeviceStore(file, clock = { 1234L }, maxDevices = 2)
            assertTrue(store.isEnabled())
            store.setEnabled(false)
            assertFalse(store.isEnabled())
            store.setEnabled(true)

            val token = store.newToken()
            assertTrue(token.length >= 40)
            val device = store.addDevice("Phone", token)!!
            assertEquals("Phone", device.name)
            assertTrue(store.findByToken(token)?.id == device.id)
            assertTrue(store.findByToken("wrong").let { it == null })
            val raw = file.readText()
            assertFalse(raw.contains(token))
            assertTrue(raw.contains(device.tokenHash))

            val second = store.addDevice("Tablet", store.newToken())!!
            assertTrue(store.addDevice("Third", store.newToken()) == null)
            assertTrue(store.revoke(second.id))
            assertFalse(store.revoke(second.id))
            assertEquals(1, RemoteDeviceStore(file).devices().size)
        } finally {
            dir.deleteRecursively()
        }
    }
}
