package com.opensource.svgaplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.text.BoringLayout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import com.anim.base.bitmap.BitmapFileDecoder
import com.anim.base.bitmap.BitmapInputStreamDecoder
import com.anim.base.bitmap.BitmapResDecoder
import com.anim.base.download.BitmapDownloader
import com.opensource.svgaplayer.SVGADynamicEntity.Companion.MAX_LOAD_ATTEMPTS
import com.opensource.svgaplayer.coroutine.SvgaCoroutineManager
import com.opensource.svgaplayer.entities.SVGATextEntity
import com.opensource.svgaplayer.url.UrlDecoderManager
import com.opensource.svgaplayer.utils.BitmapTransformation
import com.opensource.svgaplayer.utils.SourceUtil
import com.opensource.svgaplayer.utils.log.LogUtils
import com.opensource.svgaplayer.utils.roundToIntSafe
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * Created by cuiminghui on 2017/3/30.
 */
class SVGADynamicEntity(val context: Context) {
    internal var invalidateCallback: () -> Unit = {}

    internal var dynamicHidden: ConcurrentHashMap<String, Boolean> = ConcurrentHashMap()

    private var dynamicImage: ConcurrentHashMap<String, Bitmap> = ConcurrentHashMap()

    private var dynamicImageUrl: ConcurrentHashMap<String, String> = ConcurrentHashMap()

    private var dynamicImageResId: ConcurrentHashMap<String, Int> = ConcurrentHashMap()

    private var dynamicBitmapTransformation: ConcurrentHashMap<String, BitmapTransformation> =
        ConcurrentHashMap()

    private var dynamicImageJob: ConcurrentHashMap<String, Job> = ConcurrentHashMap()

    /**
     * 动态图加载失败记录（key -> 失败信息），用于退避重试：
     * [requestImage] 每帧都会调用，失败后若不拦截会每帧重新发起加载；
     * 失败后需等到 [ImageLoadFailure.nextRetryTime] 才允许重试，连续失败达 [MAX_LOAD_ATTEMPTS] 次后不再自动重试，
     * 直到重新 [setDynamicImage]
     */
    private var dynamicImageFailure: ConcurrentHashMap<String, ImageLoadFailure> =
        ConcurrentHashMap()

    internal var dynamicText: ConcurrentHashMap<String, String> = ConcurrentHashMap()

    internal var dynamicTextScale: ConcurrentHashMap<String, Float> = ConcurrentHashMap()

    internal var dynamicTextPaint: ConcurrentHashMap<String, TextPaint> = ConcurrentHashMap()

    internal var dynamicStaticLayoutText: ConcurrentHashMap<String, StaticLayout> =
        ConcurrentHashMap()

    internal var dynamicBoringLayoutText: ConcurrentHashMap<String, BoringLayout> =
        ConcurrentHashMap()

    internal var dynamicDrawer: ConcurrentHashMap<String, (canvas: Canvas, frameIndex: Int) -> Boolean> =
        ConcurrentHashMap()

    //点击事件回调map
    internal var mClickMap: ConcurrentHashMap<String, IntArray> = ConcurrentHashMap()
    internal var dynamicIClickArea: ConcurrentHashMap<String, IClickAreaListener> =
        ConcurrentHashMap()

    internal var dynamicDrawerSized: ConcurrentHashMap<String, (canvas: Canvas, frameIndex: Int, width: Int, height: Int) -> Boolean> =
        ConcurrentHashMap()

    internal var isTextDirty = false

    /**
     * 标记 dynamicImage 中各 key 的 bitmap 是否可由库内回收（per-key 精准分流）
     * false：外部持有的 bitmap（[setDynamicImage] 直接传入，或外部下载器返回，可能被外部 view 共享，
     * 如 Glide 缓存），库内 recycle 会导致外部绘制崩溃
     * true：库内解码/派生的 bitmap（默认下载器、文件、asset、resId，或 transform 产生的新对象）
     */
    private var dynamicImageRecyclable: ConcurrentHashMap<String, Boolean> = ConcurrentHashMap()

    fun setHidden(value: Boolean, forKey: String) {
        this.dynamicHidden[forKey] = value
    }

    fun setDynamicImage(bitmap: Bitmap, forKey: String) {
        //外部设置的bitmap不自动释放（可能被外部view共享）
        this.dynamicImageRecyclable[forKey] = false
        this.dynamicImage[forKey] = bitmap
        //重新设置了图源，清除失败状态
        this.dynamicImageFailure.remove(forKey)
    }

    /**
     * 判断key是否是动态图
     */
    fun isDynamicImage(forKey: String): Boolean {
        return dynamicImageUrl.containsKey(forKey)
                || dynamicImageResId.containsKey(forKey)
                || dynamicImage.containsKey(forKey)
    }

    /**
     * 判断是否是动态文本
     */
    fun isDynamicText(forKey: String): Boolean {
        return dynamicText.containsKey(forKey)
                || dynamicStaticLayoutText.containsKey(forKey)
                || dynamicBoringLayoutText.containsKey(forKey)
    }

    /**
     * 判断图片是否已经加载完成
     */
    fun hasValidBitmap(key: String): Boolean {
        return dynamicImage[key]?.isRecycled == false
    }

    /**
     * 从网络加载图片
     */
    @JvmOverloads
    fun setDynamicImage(
        url: String,
        forKey: String,
        bitmapTransformation: BitmapTransformation? = null
    ) {
        dynamicImageUrl[forKey] = url
        //重新设置了图源，清除失败状态
        dynamicImageFailure.remove(forKey)
        bitmapTransformation?.let {
            dynamicBitmapTransformation[forKey] = bitmapTransformation
        }
    }

    /**
     * 从资源id加载图片
     */
    @JvmOverloads
    fun setDynamicImage(
        resId: Int,
        forKey: String,
        bitmapTransformation: BitmapTransformation? = null
    ) {
        dynamicImageResId[forKey] = resId
        //重新设置了图源，清除失败状态
        dynamicImageFailure.remove(forKey)
        bitmapTransformation?.let {
            dynamicBitmapTransformation[forKey] = bitmapTransformation
        }
    }

    fun requestImage(forKey: String, width: Int, height: Int): Bitmap? {
        val value = dynamicImage[forKey]
        if (value != null) {
            if (!value.isRecycled) {
                return value
            } else {
                dynamicImage.remove(forKey)
                dynamicImageRecyclable.remove(forKey)
            }
        }
        val url = dynamicImageUrl[forKey]
        val resId = dynamicImageResId[forKey]
        if (url != null || resId != null) {
            dynamicImageJob[forKey]?.let {
                if (it.isActive) {
                    return null
                } else {
                    dynamicImageJob.remove(forKey)
                }
            }
            //上次加载失败：退避时间内或尝试次数已用尽则不再发起
            dynamicImageFailure[forKey]?.let {
                if (it.failedCount >= MAX_LOAD_ATTEMPTS ||
                    SystemClock.elapsedRealtime() < it.nextRetryTime
                ) {
                    return null
                }
            }
            val job = SvgaCoroutineManager.launchIo {
                var bitmap: Bitmap? = null
                //bitmap是否可由库内回收：文件/asset/resId均为库内解码，默认可回收
                var recyclable = true
                //日志用的来源描述：app 传入的原始url与解码结果不同时一并给出（带引号以暴露首尾空白）
                var source = url ?: "resId = $resId"
                var error: Throwable? = null
                //来源非法（空地址），重试不会有结果
                var invalidSource = false
                val success = try {
                    if (url != null) {
                        val realUrl = UrlDecoderManager.getUrlDecoder()
                            .decodeImageUrl(url.trim(), width, height).trim()
                        source = if (realUrl == url) "\"$url\"" else "\"$url\" -> \"$realUrl\""
                        if (realUrl.isEmpty()) {
                            //空地址既不是网络地址也不是文件/asset，直接判定失败，
                            //不再交给 AssetManager.open（只会抛出难以理解的 FileNotFoundException）
                            invalidSource = true
                        } else if (SourceUtil.isUrl(realUrl)) {
                            bitmap = BitmapDownloader.bitmapDownloader.downloadBitmap(
                                context,
                                realUrl,
                                width,
                                height
                            )
                            //外部下载器返回的bitmap所有权归调用方（可能被外部view共享，如Glide缓存），
                            //仅默认内置下载器解码的bitmap归库内管理
                            recyclable = BitmapDownloader.bitmapDownloader is BitmapDownloader
                        } else if (SourceUtil.isFilePath(realUrl)) {
                            bitmap = BitmapFileDecoder.decodeBitmapFrom(realUrl, width, height)
                        } else {
                            val inputStream =
                                runCatching { context.assets.open(realUrl) }.getOrNull()
                            if (inputStream != null) {
                                bitmap = BitmapInputStreamDecoder.decodeBitmapFrom(
                                    inputStream,
                                    width,
                                    height
                                )
                            } else if (realUrl.startsWith("http")) {
                                //SourceUtil.isUrl 有可能判断失败，这里兜底一下
                                bitmap = BitmapDownloader.bitmapDownloader.downloadBitmap(
                                    context,
                                    realUrl,
                                    width,
                                    height
                                )
                                //外部下载器返回的bitmap所有权归调用方（可能被外部view共享，如Glide缓存），
                                //仅默认内置下载器解码的bitmap归库内管理
                                recyclable = BitmapDownloader.bitmapDownloader is BitmapDownloader
                            }
                        }
                    } else if (resId != null) {
                        bitmap = BitmapResDecoder(context).decodeBitmapFrom(resId, width, height)
                    }

                    if (bitmap != null && isActive) {
                        val bitmapTransformation = dynamicBitmapTransformation[forKey]
                        if (bitmapTransformation != null) {
                            val transformationBitmap =
                                bitmapTransformation.transform(bitmap, width, height)
                            dynamicImage[forKey] = transformationBitmap ?: bitmap
                            //transform返回新对象时视为移交库管理（源bitmap从不由库回收，维持原行为）；
                            //返回null或原对象时沿用来源的可回收性（外部共享对象不被回收）
                            recyclable =
                                (transformationBitmap !== null && transformationBitmap !== bitmap) || recyclable
                        } else {
                            dynamicImage[forKey] = bitmap
                        }
                        dynamicImageRecyclable[forKey] = recyclable
                        dynamicImageJob.remove(forKey)
                        dynamicImageFailure.remove(forKey)
                        invalidateCallback.invoke()
                        true
                    } else {
                        false
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    error = e
                    false
                }
                //抛异常或结果为null都算一次失败：记录并进入退避，避免下一帧立即重新发起。
                //协程已取消（如clearDynamicObjects）不算失败
                if (!success && isActive) {
                    onImageLoadFailed(forKey, source, error, invalidSource)
                }
            }
            dynamicImageJob[forKey] = job
        }
        return null
    }

    /**
     * 记录一次动态图加载失败：累计失败次数并安排退避重试，同时输出日志
     *
     * @param source 实际加载的资源描述，仅用于日志
     * @param error 加载过程抛出的异常；解码/下载结果为 null 时为 null
     * @param noRetry 重试也不会有结果（如空地址），记满次数不再重试
     */
    private fun onImageLoadFailed(
        forKey: String,
        source: String,
        error: Throwable?,
        noRetry: Boolean
    ) {
        //同一 key 同时只有一个加载协程，失败次数不存在并发修改
        val failedCount = (dynamicImageFailure[forKey]?.failedCount ?: 0) + 1
        dynamicImageFailure[forKey] = if (noRetry) {
            ImageLoadFailure(MAX_LOAD_ATTEMPTS, 0L)
        } else {
            //逐次翻倍：1s、2s、4s...
            ImageLoadFailure(
                failedCount,
                SystemClock.elapsedRealtime() + (FIRST_RETRY_DELAY_MS shl (failedCount - 1))
            )
        }
        if (noRetry) {
            LogUtils.warn(TAG, "dynamic image source is blank, key = $forKey, url = $source")
            return
        }
        val msg =
            "dynamic image load fail (attempt $failedCount/$MAX_LOAD_ATTEMPTS), key = $forKey, source = $source"
        if (error != null) {
            LogUtils.error(TAG, msg, error)
        } else {
            LogUtils.error(TAG, msg)
        }
    }

    fun setDynamicText(text: String, textPaint: TextPaint, forKey: String) {
        this.isTextDirty = true
        this.dynamicText[forKey] = text
        this.dynamicTextPaint[forKey] = textPaint
    }

    fun setDynamicText(layoutText: StaticLayout, forKey: String) {
        this.isTextDirty = true
        this.dynamicStaticLayoutText[forKey] = layoutText
    }

    fun setDynamicText(layoutText: BoringLayout, forKey: String) {
        this.isTextDirty = true
        BoringLayout.isBoring(layoutText.text, layoutText.paint)?.let {
            this.dynamicBoringLayoutText[forKey] = layoutText
        }
    }

    fun setDynamicText(forKey: String, textEntity: SVGATextEntity) {
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        textPaint.color = textEntity.textColor
        textPaint.textSize = textEntity.textSize
        runCatching { textPaint.typeface = textEntity.typeface }
        dynamicTextScale[forKey] = textEntity.scale
        val text = textEntity.text
        val width = if (textEntity.ellipsize == TextUtils.TruncateAt.MARQUEE) {
            textPaint.measureText(text, 0, text.length).roundToIntSafe()
        } else {
            Int.MAX_VALUE
        }
        val layout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            StaticLayout.Builder.obtain(
                text,
                0,
                text.length,
                textPaint,
                width
            )
                .setAlignment(textEntity.alignment)
                .setMaxLines(textEntity.maxLines)
                .setEllipsize(textEntity.ellipsize)
                .build()
        } else {
            StaticLayout(
                text,
                0,
                text.length,
                textPaint,
                width,
                textEntity.alignment,
                textEntity.spacingMultiplier,
                textEntity.spacingAdd,
                false,
                textEntity.ellipsize,
                width
            )
        }
        setDynamicText(layout, forKey)
    }

    fun setDynamicDrawer(drawer: (canvas: Canvas, frameIndex: Int) -> Boolean, forKey: String) {
        this.dynamicDrawer[forKey] = drawer
    }

    fun setClickArea(clickKey: List<String>) {
        for (itemKey in clickKey) {
            dynamicIClickArea[itemKey] = object : IClickAreaListener {
                override fun onResponseArea(key: String, x0: Int, y0: Int, x1: Int, y1: Int) {
                    mClickMap.let {
                        if (it[key] == null) {
                            it[key] = intArrayOf(x0, y0, x1, y1)
                        } else {
                            it[key]?.let { arr ->
                                arr[0] = x0
                                arr[1] = y0
                                arr[2] = x1
                                arr[3] = y1
                            }
                        }
                    }
                }
            }
        }
    }

    fun setClickArea(clickKey: String) {
        dynamicIClickArea[clickKey] = object : IClickAreaListener {
            override fun onResponseArea(key: String, x0: Int, y0: Int, x1: Int, y1: Int) {
                mClickMap.let { clickKey ->
                    if (clickKey[key] == null) {
                        clickKey[key] = intArrayOf(x0, y0, x1, y1)
                    } else {
                        clickKey[key]?.let {
                            it[0] = x0
                            it[1] = y0
                            it[2] = x1
                            it[3] = y1
                        }
                    }
                }
            }
        }
    }

    fun setDynamicDrawerSized(
        drawer: (canvas: Canvas, frameIndex: Int, width: Int, height: Int) -> Boolean,
        forKey: String
    ) {
        this.dynamicDrawerSized[forKey] = drawer
    }

    fun clearDynamicObjects() {
        this.dynamicImageJob.forEach {
            if (it.value.isActive) {
                it.value.cancel()
            }
        }
        this.isTextDirty = true
        this.dynamicHidden.clear()
        //仅回收标记为库内所有的bitmap；外部传入/外部下载器返回的bitmap可能被外部view共享，不可回收
        this.dynamicImage.filter {
            dynamicImageRecyclable[it.key] == true && !it.value.isRecycled
        }.forEach {
            it.value.recycle()
        }
        this.dynamicImage.clear()
        this.dynamicImageRecyclable.clear()
        this.dynamicImageUrl.clear()
        this.dynamicImageResId.clear()
        this.dynamicImageJob.clear()
        this.dynamicImageFailure.clear()
        this.dynamicText.clear()
        this.dynamicTextScale.clear()
        this.dynamicTextPaint.clear()
        this.dynamicStaticLayoutText.clear()
        this.dynamicBoringLayoutText.clear()
        this.dynamicDrawer.clear()
        this.dynamicIClickArea.clear()
        this.mClickMap.clear()
        this.dynamicDrawerSized.clear()
    }

    /**
     * 获取svga动态图占用内存大小
     */
    fun getMemorySize(): Long {
        return dynamicImage.values.sumOf {
            it.width * it.height * 4
        }.toLong()
    }

    companion object {
        private const val TAG = "SVGADynamicEntity"

        /** 动态图加载最多尝试次数（含首次），用尽后不再自动重试，重新 [setDynamicImage] 可恢复 */
        private const val MAX_LOAD_ATTEMPTS = 4

        /** 首次重试的延迟(ms)，之后逐次翻倍 */
        private const val FIRST_RETRY_DELAY_MS = 1000L
    }
}

/**
 * 动态图加载失败记录。不可变，每次失败整体替换，经 ConcurrentHashMap 发布保证跨线程可见
 * @param failedCount 已连续失败的次数（含首次）
 * @param nextRetryTime 下次允许重试的时刻（[SystemClock.elapsedRealtime]）
 */
private class ImageLoadFailure(val failedCount: Int, val nextRetryTime: Long)