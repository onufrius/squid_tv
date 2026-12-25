package ru.local.shmel_tv

import org.conscrypt.Conscrypt
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

internal object TlsSupport {
    private val sslContext by lazy {
        SSLContext.getInstance("TLS", Conscrypt.newProvider()).apply {
            init(null, null, null)
        }
    }

    val socketFactory: SSLSocketFactory
        get() = sslContext.socketFactory
}
