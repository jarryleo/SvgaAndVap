/*
 * Tencent is pleased to support the open source community by making vap available.
 *
 * Copyright (C) 2020 THL A29 Limited, a Tencent company.  All rights reserved.
 *
 * Licensed under the MIT License (the "License"); you may not use this file except in
 * compliance with the License. You may obtain a copy of the License at
 *
 * http://opensource.org/licenses/MIT
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.tencent.qgame.animplayer

import android.annotation.SuppressLint
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.tencent.qgame.animplayer.file.IFileContainer
import com.tencent.qgame.animplayer.inter.IAnimListener
import com.tencent.qgame.animplayer.util.ALog
import com.tencent.qgame.animplayer.util.SpeedControlUtil


abstract class Decoder(val player: AnimPlayer) : IAnimListener {

    companion object {
        private const val TAG = "${Constant.TAG}.Decoder"

        fun createThread(handlerHolder: HandlerHolder, name: String): Boolean {
            try {
                // 与 destroyThread 共用 holder 锁, 避免并发创建/退出导致 holder 状态错乱
                synchronized(handlerHolder) {
                    if (handlerHolder.thread == null || handlerHolder.thread?.isAlive == false) {
                        handlerHolder.thread = HandlerThread(name).apply {
                            start()
                            handlerHolder.handler = Handler(looper)
                        }
                    }
                }
                return true
            } catch (e: OutOfMemoryError) {
                ALog.e(TAG, "createThread OOM", e)
            }
            return false
        }

        @SuppressLint("ObsoleteSdkInt")
        fun quitSafely(thread: HandlerThread?): HandlerThread? {
            thread?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                    thread.quitSafely()
                } else {
                    thread.quit()
                }
            }
            return null
        }
    }

    var render: IRenderListener? = null
    val renderThread = HandlerHolder(null, null)
    val decodeThread = HandlerHolder(null, null)
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    var fps: Int = 0
        set(value) {
            speedControlUtil.setFixedPlaybackRate(value)
            field = value
        }

    // 循环播放次数: 主线程 setter 与解码线程 EOS 消耗(player.playLoop = playLoop)并发读写
    @Volatile
    var playLoop = 0
    @Volatile
    var isRunning = false // 是否正在运行

    // 解码线程循环热读、主线程 stop() 写, 必须保证可见性
    @Volatile
    var isStopReq = false // 是否需要停止
    val speedControlUtil by lazy { SpeedControlUtil() }

    abstract fun start(fileContainer: IFileContainer)

    fun stop() {
        isStopReq = true
    }

    abstract fun destroy()

    fun prepareThread(): Boolean {
        return createThread(renderThread, "anim_render_thread") && createThread(decodeThread, "anim_decode_thread")
    }

    fun prepareRender(needYUV: Boolean): Boolean {
        if (render == null) {
            ALog.i(TAG, "prepareRender")
            player.animView.getSurfaceTexture()?.apply {
                if (needYUV) {
                    ALog.i(TAG, "use yuv render")
                    render = YUVRender(this)
                } else {
                    render = Render(this).apply {
                        updateViewPort(surfaceWidth, surfaceHeight)
                    }
                }
            }
        }
        return render != null
    }

    fun preparePlay(videoWidth: Int, videoHeight: Int) {
        player.configManager.defaultConfig(videoWidth, videoHeight)
        player.configManager.config?.apply {
            render?.setAnimConfig(this)
        }
        player.pluginManager.onRenderCreate()
    }

    /**
     * decode过程中视频尺寸变化
     * 主要是没有16进制对齐的老视频
     */
    fun videoSizeChange(newWidth: Int, newHeight: Int) {
        if (newWidth <= 0 || newHeight <= 0) return
        val config = player.configManager.config ?: return
        if (config.videoWidth != newWidth || config.videoHeight != newHeight) {
            ALog.i(
                TAG,
                "videoSizeChange old=(${config.videoWidth},${config.videoHeight}), new=($newWidth,$newHeight)"
            )
            config.videoWidth = newWidth
            config.videoHeight = newHeight
            render?.setAnimConfig(config)
        }
    }


    fun destroyThread() {
        quitThreadIfDetached(renderThread)
        quitThreadIfDetached(decodeThread)
    }

    /**
     * 在 holder 锁内二次校验 detached 后再退出线程:
     * 避免主线程刚重新 attach 并复用旧线程(createThread)时被旧的清理流程误杀。
     */
    private fun quitThreadIfDetached(holder: HandlerHolder) {
        synchronized(holder) {
            if (!player.isDetachedFromWindow) return
            ALog.i(TAG, "destroyThread ${holder.thread?.name}")
            holder.handler?.removeCallbacksAndMessages(null)
            holder.thread = quitSafely(holder.thread)
            holder.handler = null
        }
    }

    /**
     * 仅回收已空闲的解码/渲染线程(不重复执行 render/plugin 清理, 不触发 onVideoDestroy 回调)。
     * 正常播完时 destroyInner 已清理过一轮, 但 destroyThread 因视图仍 attach 而保留了线程;
     * release/detach 时需要补这一次纯线程回收, 否则这些线程会随 AnimView 永久泄漏。
     * 投递到渲染线程并按会话代际校验, 避免误杀重新 attach 后启动的新会话。
     */
    fun quitThreadsIfDetached() {
        if (!player.isDetachedFromWindow) return
        val epoch = player.startEpochSnapshot
        val quit = Runnable {
            if (!player.isDetachedFromWindow) return@Runnable
            if (epoch != player.startEpochSnapshot) {
                ALog.i(TAG, "quitThreads abandoned, stale epoch=$epoch current=${player.startEpochSnapshot}")
                return@Runnable
            }
            destroyThread()
        }
        val handler = renderThread.handler
        if (handler != null && handler.post(quit)) return
        // 渲染线程尚未创建或已退出: 直接尝试回收(holder 为空时内部 no-op)
        destroyThread()
    }

    fun onSurfaceSizeChanged(width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        render?.updateViewPort(width, height)
    }

    override fun onVideoStart() {
        ALog.i(TAG, "onVideoStart")
        player.animListener?.onVideoStart()
    }

    override fun onVideoRender(frameIndex: Int, config: AnimConfig?) {
        ALog.d(TAG, "onVideoRender")
        player.animListener?.onVideoRender(frameIndex, config)
    }

    override fun onVideoComplete() {
        ALog.i(TAG, "onVideoComplete")
        player.animListener?.onVideoComplete()
    }

    override fun onVideoDestroy() {
        ALog.i(TAG, "onVideoDestroy")
        player.animListener?.onVideoDestroy()
    }

    override fun onFailed(errorType: Int, errorMsg: String?) {
        ALog.e(TAG, "onFailed errorType=$errorType, errorMsg=$errorMsg")
        player.animListener?.onFailed(errorType, errorMsg)
    }
}

data class HandlerHolder(var thread: HandlerThread?, var handler: Handler?)