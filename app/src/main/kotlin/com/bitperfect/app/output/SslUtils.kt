package com.bitperfect.app.output

import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Provides local-network HTTPS connection helpers for LinkPlay/WiiM devices
 * that use self-signed device certificates on ports 443 and 4443.
 */
internal object SslUtils {

    private val trustAllManagers: Array<TrustManager> by lazy {
        arrayOf(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
        )
    }

    private val trustAllSocketFactory by lazy {
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, trustAllManagers, SecureRandom())
        sslContext.socketFactory
    }

    fun openConnection(urlString: String, connectTimeoutMs: Int = 2500, readTimeoutMs: Int = 3000): HttpURLConnection {
        val connection = URL(urlString).openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        if (connection is HttpsURLConnection) {
            connection.sslSocketFactory = trustAllSocketFactory
            connection.setHostnameVerifier { _, _ -> true }
        }
        return connection
    }
}
