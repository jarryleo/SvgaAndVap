package com.anim.base

import android.content.Context
import com.anim.base.cache.BitmapSourceCache
import com.anim.base.download.BitmapDownloadInterface
import com.anim.base.download.BitmapDownloader
import com.anim.base.download.DefaultOkHttpClientFactory
import com.anim.base.download.FileDownloadInterface
import com.anim.base.download.FileDownloadManager
import com.anim.base.download.OkHttpClientFactory
import com.anim.base.download.TrustAllCertificates
import com.anim.base.log.BaseLog
import com.anim.base.log.DefaultBaseLog
import com.anim.base.log.ILogger
import okhttp3.OkHttpClient
import java.io.File

/**
 * 库上下文：lib_base 全局依赖的唯一聚合入口。
 *
 * 背景：此前 lib_base 的全局配置散落在多个 object 的可变静态字段里
 * (BaseLog.log / BitmapDownloader.bitmapDownloader / FileDownloadManager 的 SSL 策略)，
 * svga 与 vap 各自的 Manager 又分别直接改这些字段——初始化入口分散、顺序敏感。
 * 现统一收敛到本上下文：
 * - 宿主可只调 [init] 一次性下发公共配置，svga/vap 的 Manager init 内部也会转投到这里；
 * - 各单例(下载器/日志)的既有字段与 API 保持不变，仅改为以这里为推荐写入口，
 *   避免破坏既有接入代码；
 * - 未 init 时各组件仍按各自默认值工作(渐进增强, 不强制初始化顺序)
 *
 * svga/vap 共用的可替换组件(均保留默认实现, 经各自的 setter 注入, 与既有 setter 风格一致；
 * 文件下载器 / OkHttpClient 随时生效，文件缓存根目录须在首次加载前设置)：
 * - 文件下载器 [FileDownloadInterface]：默认 [FileDownloadManager]，见 [setFileDownloader]；
 * - bitmap 下载器 [BitmapDownloadInterface]：默认 [BitmapDownloader]，见 [setBitmapDownloader]；
 * - OkHttpClient：默认 [DefaultOkHttpClientFactory]，见 [setOkHttpClient] / [setOkHttpClientFactory]；
 * - 文件缓存根目录：默认 context.cacheDir，见 [setCacheDir]
 */
object AnimLibrary {

    private const val TAG = "AnimLibrary"

    /** 进程级 applicationContext。只存 applicationContext, 不持有外部组件 Context */
    @Volatile
    var appContext: Context? = null
        private set

    /**
     * 初始化库上下文（幂等，可重复调用）。
     * 只记录引用与配置、触发 [BitmapSourceCache.init]（无磁盘 IO），不阻塞调用线程
     *
     * @param trustAllCertificates 是否信任所有下载证书(默认 null 表示不改变当前策略;
     * 详见 [setTrustAllCertificates])
     * @param bitmapDownloader 外部 bitmap 下载器(null 表示不改变; 默认 [BitmapDownloader])
     */
    @JvmOverloads
    @JvmStatic
    fun init(
        context: Context,
        logEnabled: Boolean = false,
        loggerProxy: ILogger? = null,
        trustAllCertificates: Boolean? = null,
        bitmapDownloader: BitmapDownloadInterface? = null
    ) {
        appContext = context.applicationContext
        applyLogConfig(logEnabled, loggerProxy)
        trustAllCertificates?.let { setTrustAllCertificates(it) }
        bitmapDownloader?.let { setBitmapDownloader(it) }
        // 初始化 bitmap 源文件缓存目录(幂等; 宿主未调用本方法时, BitmapDownloader.downloadBitmap 解码前会兜底初始化)
        BitmapSourceCache.init(context)
    }

    /** lib_base 内部日志开关与代理(默认关闭, 与 svga/vap 各自的日志开关互不影响) */
    @JvmStatic
    fun setLogEnabled(enabled: Boolean, loggerProxy: ILogger? = null) {
        applyLogConfig(enabled, loggerProxy)
    }

    /** 外部 bitmap 下载器注入(动态替换图的网络获取, svga/vap 共用) */
    @JvmStatic
    fun setBitmapDownloader(downloader: BitmapDownloadInterface) {
        BitmapDownloader.bitmapDownloader = downloader
    }

    // ------------------------------------------------------------------
    // 文件下载器

    /** 文件下载器：svga 动画 / vap 视频 / bitmap 源文件的下载共用，默认 [FileDownloadManager.shared] */
    @Volatile
    var fileDownloader: FileDownloadInterface = FileDownloadManager.shared
        private set

    /**
     * 外部文件下载器注入(替换后对 svga/vap/bitmap 全部文件下载生效, 立即作用于后续下载)。
     * 恢复默认传 [FileDownloadManager.shared]
     */
    @JvmStatic
    fun setFileDownloader(downloader: FileDownloadInterface) {
        fileDownloader = downloader
    }

    // ------------------------------------------------------------------
    // OkHttpClient

    @Volatile
    private var okHttpClientFactory: OkHttpClientFactory = DefaultOkHttpClientFactory

    @Volatile
    private var trustAllCertificatesEnabled = false

    /**
     * 实际用于下载的 OkHttpClient：首次使用时按当前工厂 + 证书策略惰性构建，配置变更后整体重建。
     * 惰性构建沿用旧行为——默认 client 的构建发生在首次下载所在的线程，不落在主线程 init 路径上
     */
    @Volatile
    private var okHttpClientLazy: Lazy<OkHttpClient> = lazy { buildOkHttpClient() }

    /**
     * 当前用于下载的 OkHttpClient(只读)：默认为内置实现(连接/读/写超时 20s, 整次调用 60s)，
     * 或宿主经 [setOkHttpClient] / [setOkHttpClientFactory] 传入的 client
     */
    val okHttpClient: OkHttpClient
        get() = okHttpClientLazy.value

    /**
     * 传入宿主自己的 OkHttpClient(如 App 全局共享的 client：统一的拦截器 / 日志 / 超时 / 代理配置)。
     * 传入后证书信任策略仍由 [setTrustAllCertificates] 统一控制：开启信任所有证书时，
     * 库会基于传入的 client 派生(newBuilder, 共享连接池与调度器)一个信任所有证书的副本用于下载
     *
     * @param client 宿主的 OkHttpClient；传 null 恢复内置默认实现
     */
    @JvmStatic
    fun setOkHttpClient(client: OkHttpClient?) {
        if (client == null) {
            setOkHttpClientFactory(DefaultOkHttpClientFactory)
        } else {
            setOkHttpClientFactory(OkHttpClientFactory { client })
        }
    }

    /**
     * 注入 OkHttpClient 工厂，接管 client 的创建过程(传 [DefaultOkHttpClientFactory] 恢复内置默认实现)
     */
    @JvmStatic
    fun setOkHttpClientFactory(factory: OkHttpClientFactory) {
        okHttpClientFactory = factory
        invalidateOkHttpClient()
    }

    /** 下载证书策略(默认安全校验; 自签证书等场景显式开启信任所有)，对内置与自定义 client 同样生效 */
    @JvmStatic
    fun setTrustAllCertificates(enabled: Boolean) {
        if (trustAllCertificatesEnabled == enabled) return
        trustAllCertificatesEnabled = enabled
        invalidateOkHttpClient()
    }

    /** 配置变更后调用：丢弃已构建的 client，下次使用时按新配置重建 */
    private fun invalidateOkHttpClient() {
        okHttpClientLazy = lazy { buildOkHttpClient() }
    }

    private fun buildOkHttpClient(): OkHttpClient {
        val client = okHttpClientFactory.createOkHttpClient()
        return if (trustAllCertificatesEnabled) TrustAllCertificates.applyTo(client) else client
    }

    // ------------------------------------------------------------------
    // 文件缓存目录

    /** 宿主设置的文件缓存根目录，null 表示使用系统默认(context.cacheDir) */
    @Volatile
    private var customCacheDir: File? = null

    /** 进程内首次解析后固定的根目录(保证各模块缓存始终位于同一根目录下)，null 表示尚未解析 */
    @Volatile
    private var frozenCacheDir: File? = null

    /**
     * 设置文件缓存根目录，默认使用系统缓存目录 context.cacheDir。
     * svga / vap / bitmap / bitmap_source / http 各文件缓存目录均为 <根目录>/<模块名>，
     * 更换根目录即可把库内全部文件缓存迁到自定义位置(如外部缓存目录 / 业务专属目录)，目录需可写。
     *
     * 根目录在进程内首次初始化缓存时确定并固定：请在 [init] / SVGAManager.init / VapManager.init
     * 及首次加载动画之前(建议 Application.onCreate)调用，之后再修改本次运行不生效(打警告日志)，
     * 下次启动生效。更换目录不会迁移旧目录已有缓存，旧缓存按原目录留存
     *
     * @param dir 自定义根目录；传 null 恢复默认
     */
    @JvmStatic
    fun setCacheDir(dir: File?) {
        if (frozenCacheDir != null && dir != customCacheDir) {
            BaseLog.w(TAG, "cache dir is already in use, new dir takes effect on next process launch: $dir")
        }
        customCacheDir = dir
    }

    /** 文件缓存根目录(默认 context.cacheDir；已经 [setCacheDir] 设置则为自定义目录) */
    @JvmStatic
    fun getCacheDir(context: Context): File {
        return frozenCacheDir ?: (customCacheDir ?: context.cacheDir).also { frozenCacheDir = it }
    }

    /** 某模块的文件缓存目录：<缓存根目录>/[subDir] */
    @JvmStatic
    fun getCacheDir(context: Context, subDir: String): File {
        return File(getCacheDir(context), subDir)
    }

    private fun applyLogConfig(enabled: Boolean, loggerProxy: ILogger?) {
        BaseLog.log = when {
            !enabled -> null
            else -> loggerProxy ?: DefaultBaseLog
        }
    }
}
