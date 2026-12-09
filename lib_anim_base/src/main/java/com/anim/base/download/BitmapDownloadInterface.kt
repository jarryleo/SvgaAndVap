package com.anim.base.download

import android.content.Context
import android.graphics.Bitmap

/**
 * bitmap下载接口
 * 可以自定义实现，用第三方图片框架，默认本库自带
 *
 * 默认实现为 [BitmapDownloader]（内存缓存 -> 磁盘缓存 -> 网络下载），
 * 经 [com.anim.base.AnimLibrary.setBitmapDownloader] 替换后作用于 svga 动态图的网络图片加载；
 * 替换后恢复默认可传入 [BitmapDownloader.default]
 */
/**
 * @Author     :Leo
 * Date        :2026/3/3
 * Description :
 */
interface BitmapDownloadInterface {
    /**
     * 下载（或按自身缓存获取）bitmap
     *
     * @param context 上下文
     * @param url 图片地址
     * @param reqWidth 期望宽度（<= 0 表示按原图尺寸）
     * @param reqHeight 期望高度
     * @return 解码后的 bitmap，失败返回 null
     */
    suspend fun downloadBitmap(
        context: Context,
        url: String,
        reqWidth: Int,
        reqHeight: Int
    ): Bitmap?
}
