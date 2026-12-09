package com.tencent.qgame.animplayer

import android.content.Context
import com.anim.base.AnimLibrary
import com.anim.base.cache.BitmapCache
import com.anim.base.cache.BitmapDiskCache
import com.anim.base.download.BitmapDownloadInterface
import com.anim.base.download.DownloadStatus
import com.anim.base.download.FileDownloadInterface
import com.anim.base.log.BaseLog
import com.anim.base.log.ILogger
import com.tencent.qgame.animplayer.cache.VapFileCache
import com.tencent.qgame.animplayer.util.ALog
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * @Author     :Leo
 * Date        :2026/2/3
 * Description : 初始化vap
 */
object VapManager {

    /** init 时记录，供 clearCache 清理共享 bitmap 磁盘缓存使用（避免持有外部 Context） */
    private var appContext: Context? = null

    /**
     * 下载器：统一走库上下文配置的文件下载器（默认 FileDownloadManager.shared，
     * 与 svga/bitmap 共享并发额度并按 url+file 做在途去重），
     * 可经 [AnimLibrary.setFileDownloader] 替换
     */
    val downloader: FileDownloadInterface
        get() = AnimLibrary.fileDownloader


    /**
     * 初始化，不初始也能用，就是第一个vap没有缓存
     */
    fun init(
        context: Context,
        logEnabled: Boolean = false,
        loggerProxy: ILogger? = BaseLog,
    ) {
        appContext = context.applicationContext
        //公共依赖(appContext/lib_base 日志与下载器)统一转投库上下文聚合
        AnimLibrary.init(context)
        VapFileCache.init(context)
        ALog.isLogEnable = logEnabled
        if (loggerProxy != null) {
            ALog.log = loggerProxy
        }
    }

    /**
     * 设置bitmap下载器（转投 [AnimLibrary] 库上下文, svga/vap 共用）
     */
    fun setBitmapDownload(bitmapDownloadInterface: BitmapDownloadInterface) {
        AnimLibrary.setBitmapDownloader(bitmapDownloadInterface)
    }

    fun clearCache() {
        VapFileCache.clearCache()
        BitmapCache.INSTANCE.clear()
        appContext?.let { BitmapDiskCache.clear(it) }
    }

    /**
     * 下载文件
     */
    fun downLoad(url: String, file: File): Flow<DownloadStatus> {
        return downloader.download(url, file)
    }

}