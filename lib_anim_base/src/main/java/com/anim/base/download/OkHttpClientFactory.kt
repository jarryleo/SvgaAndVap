package com.anim.base.download

import okhttp3.OkHttpClient
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * OkHttpClient 工厂接口
 * 可以自定义实现，接管库内下载所用 OkHttpClient 的创建过程。
 *
 * 默认实现为 [DefaultOkHttpClientFactory]（连接 / 读 / 写超时 20s，整次调用 60s）。
 * 宿主注入自己的 OkHttpClient 有两种方式：
 * - 已有实例：[com.anim.base.AnimLibrary.setOkHttpClient]；
 * - 需要接管创建过程（延迟构建、按环境切换等）：实现本接口，经 [com.anim.base.AnimLibrary.setOkHttpClientFactory] 注入
 *
 * 证书信任策略（[com.anim.base.AnimLibrary.setTrustAllCertificates]）由库在工厂产出 client 之后统一叠加，
 * 对自定义 client 同样生效，实现本接口时无需关心
 */
fun interface OkHttpClientFactory {

    /**
     * 创建 OkHttpClient。仅在首次下载及下载配置变更后重建 client 时调用，
     * 产出的实例会被库内复用，无需做额外的实例缓存
     */
    fun createOkHttpClient(): OkHttpClient
}

/**
 * 默认工厂：构建库内置的 OkHttpClient
 */
object DefaultOkHttpClientFactory : OkHttpClientFactory {

    override fun createOkHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * 信任所有证书的 SSL 配置: 仅在宿主显式开启后叠加到下载用 OkHttpClient 上
 * (自签证书 CDN 等场景的逃生口; 默认走系统校验, 防止动画 URL 被劫持后投毒缓存)
 */
internal object TrustAllCertificates {

    // 信任所有证书的 TrustManager
    private val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    })

    // 创建 SSL Context
    private val sslContext = SSLContext.getInstance("TLS").apply {
        init(null, trustAllCerts, SecureRandom())
    }

    // 创建 HostnameVerifier
    private val hostnameVerifier = HostnameVerifier { _, _ -> true }

    /**
     * 基于 [client] 派生一个信任所有证书的新 client
     * (newBuilder 共享连接池 / 调度器，不会为库单独再养一套线程与连接)
     */
    fun applyTo(client: OkHttpClient): OkHttpClient {
        return client.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
            .hostnameVerifier(hostnameVerifier)
            .build()
    }
}
