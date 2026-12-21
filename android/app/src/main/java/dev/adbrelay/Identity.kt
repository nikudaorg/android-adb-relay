package dev.adbrelay

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.Socket
import java.net.URI
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

class Identity(private val context: Context) {
    private val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)
    val enrolled get() = prefs.contains("certificate")
    val url get() = prefs.getString("url", "")!!
    val id get() = prefs.getString("id", "")!!
    val pairPort get() = prefs.getInt("pairPort", 37101)
    val connectPort get() = prefs.getInt("connectPort", 37102)
    private fun certificate(pem: String) = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(pem.toByteArray())) as X509Certificate

    private fun client(caPem: String, alias: String? = null, clientPem: String? = null): OkHttpClient {
        val ca = certificate(caPem).also { require(it.basicConstraints >= 0) { "Setup certificate is not a CA" }; it.checkValidity() }
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("relay-ca", ca) }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }
        val trust = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val managers: Array<KeyManager>? = if (alias != null && clientPem != null) {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = ks.getKey(alias, null) as PrivateKey
            val cert = certificate(clientPem).also { it.checkValidity(); it.verify(ca.publicKey) }
            arrayOf(object : X509KeyManager {
                override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = if (keyType == "EC") arrayOf(alias) else null
                override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = if (keyType?.contains("EC") == true) alias else null
                override fun getCertificateChain(a: String?) = if (a == alias) arrayOf(cert, ca) else null
                override fun getPrivateKey(a: String?) = if (a == alias) key else null
                override fun getServerAliases(k: String?, i: Array<out java.security.Principal>?) = null
                override fun chooseServerAlias(k: String?, i: Array<out java.security.Principal>?, s: Socket?) = null
            })
        } else null
        val tls = SSLContext.getInstance("TLSv1.3").apply { init(managers, arrayOf(trust), SecureRandom()) }
        return OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust)
            .connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
    }

    fun authenticatedClient(): OkHttpClient {
        check(enrolled) { "Import server setup first" }
        return client(prefs.getString("ca", "")!!, prefs.getString("alias", "")!!, prefs.getString("certificate", "")!!)
    }

    fun enroll(json: String) {
        require(json.length <= 32768) { "Setup file is too large" }
        val config = JSONObject(json)
        require(config.getInt("version") == 1) { "Unsupported setup version" }
        val uri = URI(config.getString("url"))
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null && (uri.path.isNullOrEmpty() || uri.path == "/")) { "Setup URL must be https://host[:port]" }
        val base = uri.toString().trimEnd('/')
        val token = config.getString("token")
        require(token.matches(Regex("[a-f0-9]{64}"))) { "Invalid enrollment token" }
        val ca = config.getString("ca")
        val http = client(ca)
        val alias = "adb-relay-${UUID.randomUUID()}"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // Conscrypt uses NONEwithECDSA for the TLS transcript digest. The key
                // stays non-exportable; permit that signing mode explicitly.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setUserAuthenticationRequired(false).build())
            val pair = generator.generateKeyPair()
            val body = JSONObject().put("token", token).put("publicKey", Base64.getEncoder().encodeToString(pair.public.encoded))
            val request = Request.Builder().url("$base/v1/enroll").post(body.toString().toRequestBody("application/json".toMediaType())).build()
            http.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Enrollment rejected (${response.code}). Ask the server agent for a new setup file." }
                val result = JSONObject(response.body!!.string())
                val certPem = result.getString("certificate")
                val cert = certificate(certPem)
                cert.verify(certificate(ca).publicKey)
                require(cert.publicKey.encoded.contentEquals(pair.public.encoded)) { "Server returned a different identity key" }
                val oldAlias = prefs.getString("alias", null)
                check(prefs.edit().putString("url", base).putString("ca", ca).putString("alias", alias)
                    .putString("certificate", certPem).putString("id", result.getString("id"))
                    .putInt("pairPort", result.getInt("pairPort")).putInt("connectPort", result.getInt("connectPort")).commit()) { "Could not save identity" }
                if (oldAlias != null) ks.deleteEntry(oldAlias)
            }
        } catch (e: Exception) { if (prefs.getString("alias", null) != alias) ks.deleteEntry(alias); throw e }
        finally { http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
    }
}
