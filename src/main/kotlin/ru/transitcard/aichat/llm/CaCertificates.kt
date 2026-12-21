package ru.transitcard.aichat.llm

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

data class TlsMaterial(
    val socketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
)

object CaCertificates {
    fun loadPem(pemPathOrContent: String): TlsMaterial {
        val source = pemPathOrContent.trim()
        require(source.isNotEmpty()) { "CA-сертификат пуст" }

        val certificates = openPemStream(source).use { input ->
            CertificateFactory.getInstance("X.509").generateCertificates(input)
        }
        require(certificates.isNotEmpty()) {
            if (looksLikePem(source)) {
                "В PEM нет X.509 сертификатов"
            } else {
                "В файле нет X.509 сертификатов: $source"
            }
        }

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
        keyStore.load(null, null)
        certificates.forEachIndexed { index, certificate ->
            keyStore.setCertificateEntry("transitcard-ca-$index", certificate as X509Certificate)
        }

        val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trustManagerFactory.init(keyStore)
        val trustManager = trustManagerFactory.trustManagers
            .filterIsInstance<X509TrustManager>()
            .firstOrNull()
            ?: error("Не удалось создать X509TrustManager")

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)
        return TlsMaterial(sslContext.socketFactory, trustManager)
    }

    private fun openPemStream(source: String): InputStream {
        if (looksLikePem(source)) {
            return ByteArrayInputStream(source.toByteArray(Charsets.UTF_8))
        }
        val file = File(source)
        require(file.isFile) { "CA-сертификат не найден: $source" }
        return FileInputStream(file)
    }

    private fun looksLikePem(value: String): Boolean =
        value.contains("-----BEGIN") && value.contains("CERTIFICATE")
}
