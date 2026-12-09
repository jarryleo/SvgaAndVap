package com.anim.svgaandvap

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anim.base.AnimLibrary
import com.anim.base.cache.BitmapDiskCache
import com.anim.base.cache.DevicePerformance
import com.anim.base.download.BitmapDownloader
import com.anim.base.download.DefaultOkHttpClientFactory
import com.anim.base.download.DownloadState
import com.anim.base.download.DownloadStatus
import com.anim.base.download.FileDownloadInterface
import com.anim.base.download.FileDownloadManager
import com.opensource.svgaplayer.SVGAConfig
import com.opensource.svgaplayer.SVGAManager
import com.opensource.svgaplayer.SVGAParser
import com.opensource.svgaplayer.SVGAVideoEntity
import com.opensource.svgaplayer.cache.SVGAMemoryCache
import com.tencent.qgame.animplayer.VapManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 临时冒烟测试（验证后删除，不入库）：真机上不经 UI 直接验证
 * 文件下载器 / OkHttpClient / 缓存根目录 / 内存预算配置的实际行为
 */
@RunWith(AndroidJUnit4::class)
class LibraryConfigSmokeTest {

    private val context: Context =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private val events = Collections.synchronizedList(ArrayList<String>())

    /** 该机型 logcat 读不到应用日志, 事件同时落盘便于事后读取 */
    private val eventFile = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "smoke_events.txt"
    )

    private fun log(msg: String) {
        Log.i("SmokeTest", msg)
        events.add(msg)
        runCatching { eventFile.appendText("$msg\n") }
    }

    private val mb = 1024L * 1024

    @Test
    fun configPipelineWorks() {
        val customRoot = File(context.cacheDir, "smoke_root")
        try {
            // ---------- 0. 机型分档 ----------
            val level = DevicePerformance.level(context)
            val am = context.getSystemService(ActivityManager::class.java)
            val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            log(
                "level=$level lowRam=${am.isLowRamDevice} cores=${Runtime.getRuntime().availableProcessors()} " +
                        "memClass=${am.memoryClass} totalMem=${info.totalMem / mb}MB sdk=${android.os.Build.VERSION.SDK_INT}"
            )
            val expectedBudget = when (level) {
                DevicePerformance.Level.LOW -> 32L * mb
                DevicePerformance.Level.MEDIUM -> 64L * mb
                DevicePerformance.Level.HIGH -> 128L * mb
            }

            // ---------- 1. 首次 init 之前下发配置 ----------
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    chain.proceed(chain.request().newBuilder().header("X-Smoke", "1").build())
                }
                .build()
            val shared = FileDownloadManager.shared
            val wrapper = object : FileDownloadInterface {
                override fun download(
                    url: String,
                    saveFile: File,
                    headers: Map<String, String>
                ): Flow<DownloadStatus> = shared.download(url, saveFile, headers).onEach { status ->
                    if (status.state != DownloadState.QUEUED && status.state != DownloadState.DOWNLOADING) {
                        val cause = status.exception?.let { " ${it.javaClass.simpleName}: ${it.message}" } ?: ""
                        log("wrapper download ${saveFile.name} -> ${status.state}$cause")
                    }
                }
            }
            AnimLibrary.setCacheDir(customRoot)
            AnimLibrary.setOkHttpClient(client)
            AnimLibrary.setFileDownloader(wrapper)

            // ---------- 2. 内存预算：未手动指定 → 按机型分档 ----------
            SVGAManager.init(context, logEnabled = true)
            VapManager.init(context, logEnabled = true)
            log("svga memory budget=${SVGAMemoryCache.defaultMaxBytes / mb}MB")
            assertEquals(expectedBudget, SVGAMemoryCache.defaultMaxBytes)

            // ---------- 3. 缓存根目录对各模块生效 ----------
            assertEquals(customRoot, AnimLibrary.getCacheDir(context))
            assertEquals(File(customRoot, "bitmap"), BitmapDiskCache.cacheFile(context, "k").parentFile)
            assertTrue(File(customRoot, "bitmap_source").exists())
            //http 响应缓存目录由系统在首次写入时才创建, 这里只校验解析出的路径
            assertEquals(File(customRoot, "http"), AnimLibrary.getCacheDir(context, "http"))
            assertTrue("vap cache dir", awaitTrue(10_000) { File(customRoot, "vap").exists() })

            // ---------- 3.5 对照探测：全新默认 client 直接请求, 区分网络问题与配置问题 ----------
            probe("stock-default", DefaultOkHttpClientFactory.createOkHttpClient(), SVGA_URL_1)
            probe("custom", client, SVGA_URL_1)
            probe("in-use", AnimLibrary.okHttpClient, SVGA_URL_1)

            // ---------- 4. 下载链路：自定义 OkHttpClient + 包装型自定义下载器 ----------
            decodeSvga(SVGA_URL_1)
            assertTrue("svga cache in custom root", File(customRoot, "svga").listFiles()?.isNotEmpty() == true)

            val vapFile = File(customRoot, "vap-smoke/vap.mp4")
            assertEquals(DownloadState.COMPLETED, downloadTerminal(VapManager.downLoad(VAP_URL, vapFile)))
            assertTrue("vap file size", vapFile.length() > 0)

            val bitmap = runBlocking { BitmapDownloader.default.downloadBitmap(context, IMG_URL_1, 300, 300) }
            assertNotNull("bitmap via custom pipeline", bitmap)
            log("bitmap1 ${bitmap!!.width}x${bitmap!!.height} ${bitmap.config}")
            assertTrue(File(customRoot, "bitmap_source").listFiles()!!.isNotEmpty())
            assertTrue(File(customRoot, "bitmap").listFiles()!!.isNotEmpty())

            // ---------- 5. 完全自定义的下载器（不经 FileDownloadManager） ----------
            val custom = SimpleOkHttpDownloader(client) { log("custom downloader: $it") }
            AnimLibrary.setFileDownloader(custom)
            assertSame(custom, AnimLibrary.fileDownloader)
            decodeSvga(SVGA_URL_2)
            val bitmap2 = runBlocking { BitmapDownloader.default.downloadBitmap(context, IMG_URL_2, 200, 200) }
            assertNotNull("bitmap via fully custom downloader", bitmap2)
            assertEquals(
                DownloadState.COMPLETED,
                downloadTerminal(VapManager.downLoad(VAP_URL, File(customRoot, "vap-smoke/vap2.mp4")))
            )

            // ---------- 6. 手动预算优先 ----------
            SVGAManager.init(context, memoryCacheMaxBytes = 50L * mb)
            assertEquals(50L * mb, SVGAMemoryCache.defaultMaxBytes)

            // ---------- 7. 缓存已初始化后再改根目录：本次运行不生效 ----------
            AnimLibrary.setCacheDir(File(context.cacheDir, "another_root"))
            assertEquals(customRoot, AnimLibrary.getCacheDir(context))
        } finally {
            events.forEach { Log.i("SmokeTest", "event: $it") }
            runCatching { eventFile.appendText("DONE ok=${events.none { it.contains("error") || it.contains("FAILED") }}\n") }
            AnimLibrary.setFileDownloader(FileDownloadManager.shared)
            AnimLibrary.setOkHttpClient(null)
            customRoot.deleteRecursively()
        }
    }

    private fun decodeSvga(url: String) {
        val latch = CountDownLatch(1)
        var success = false
        SVGAParser.shareParser()?.decodeFromURL(
            URL(url),
            SVGAConfig(),
            object : SVGAParser.ParseCompletion {
                override fun onComplete(videoItem: SVGAVideoEntity) {
                    log("svga complete $url frames=${videoItem.frames}")
                    success = true
                    latch.countDown()
                }

                override fun onError() {
                    log("svga error $url")
                    success = false
                    latch.countDown()
                }
            }
        )
        assertTrue("decode timeout: $url", latch.await(120, TimeUnit.SECONDS))
        assertTrue("decode failed: $url", success)
    }

    /** 用指定 client 直接 GET 一次, 记录响应码或异常, 用于对照 */
    private fun probe(label: String, client: OkHttpClient, url: String) {
        val result = runCatching {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                "HTTP ${response.code} contentLength=${response.body?.contentLength()}"
            }
        }.onFailure {}.fold({ it }, { "${it.javaClass.simpleName}: ${it.message}" })
        log("probe[$label] $url -> $result")
    }

    private fun downloadTerminal(flow: Flow<DownloadStatus>): DownloadState = runBlocking {
        flow.first { it.state != DownloadState.QUEUED && it.state != DownloadState.DOWNLOADING }.state
    }

    private fun awaitTrue(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(100)
        }
        return predicate()
    }

    /**
     * 完全自定义的下载器参考实现：直接用宿主 client 下载，临时文件 + 重命名发布，一次性回调终态
     */
    private class SimpleOkHttpDownloader(
        private val client: OkHttpClient,
        private val onEvent: (String) -> Unit
    ) : FileDownloadInterface {

        override fun download(
            url: String,
            saveFile: File,
            headers: Map<String, String>
        ): Flow<DownloadStatus> {
            val flow = MutableStateFlow(DownloadStatus(url = url, headers = headers, file = saveFile))
            flow.value = flow.value.copy(state = DownloadState.DOWNLOADING)
            thread(name = "simple-downloader", isDaemon = true) {
                try {
                    val request = Request.Builder().url(url)
                        .apply { headers.forEach { (k, v) -> header(k, v) } }
                        .build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                        val body = response.body ?: throw IOException("empty body")
                        saveFile.parentFile?.takeIf { !it.exists() }?.mkdirs()
                        val shadow = File(saveFile.path + ".download_simple")
                        body.byteStream().use { input ->
                            shadow.outputStream().use { input.copyTo(it) }
                        }
                        if (!shadow.renameTo(saveFile)) {
                            shadow.copyTo(saveFile, overwrite = true)
                            shadow.delete()
                        }
                    }
                    onEvent("$url -> COMPLETED (${saveFile.length()} bytes)")
                    flow.value = flow.value.copy(
                        state = DownloadState.COMPLETED,
                        progress = 100,
                        downloadedBytes = saveFile.length()
                    )
                } catch (e: Exception) {
                    onEvent("$url -> FAILED (${e.message})")
                    flow.value = flow.value.copy(state = DownloadState.FAILED, exception = e)
                }
            }
            return flow
        }

        override fun cancelDownload(url: String, saveFile: File?, deleteFile: Boolean) {
            onEvent("cancel $url (deleteFile=$deleteFile)")
        }
    }

    private companion object {
        //res.fancyliveapp.com 在测试机上被解析到 127.0.0.2(本机做了域名屏蔽), 改用 GitHub 上的样例
        const val SVGA_URL_1 = "https://raw.githubusercontent.com/yyued/SVGA-Samples/master/posche.svga"
        const val SVGA_URL_2 = "https://raw.githubusercontent.com/yyued/SVGA-Samples/master/rose.svga"
        const val VAP_URL = "https://res.dawalive.com/gift/1767838791158?imageslim"
        const val IMG_URL_1 = "https://res.dawalive.com/FtRBVni0G0T7zcSWmShW-fnHwktQ?imageslim"
        //第二张图用不同 url: 源文件缓存按 url 命中, 同 url 不会再走文件下载器
        const val IMG_URL_2 = "https://picsum.photos/300/300?random=2"
    }
}
