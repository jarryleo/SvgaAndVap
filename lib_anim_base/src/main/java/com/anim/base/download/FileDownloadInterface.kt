package com.anim.base.download

import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * 文件下载接口
 * 可以自定义实现，接入宿主已有的下载能力（自有协议 / 鉴权签名 / 断点续传等）。
 *
 * svga 动画 / vap 视频 / bitmap 源文件的下载统一经由本接口，默认实现为 [FileDownloadManager]
 * （OkHttp + 协程：Flow 状态、并发额度、同 url+file 在途去重、取消中断网络读），
 * 经 [com.anim.base.AnimLibrary.setFileDownloader] 替换后对三条下载链路同时生效
 */
interface FileDownloadInterface {

    /**
     * 下载文件
     *
     * 自定义实现须满足以下契约（库内消费方依赖，不满足会导致加载悬挂或读到残缺文件）：
     * 1. 返回的 Flow 依次发射 QUEUED / DOWNLOADING（含进度）状态，并以一个终态收尾
     *    （COMPLETED / FAILED / CANCELLED / PAUSED）——库内以 `first { 终态 }` 消费，缺终态则永久等待；
     * 2. COMPLETED 时 [DownloadStatus.file] 非空，且完整内容已落盘到 [saveFile]
     *    （vap 取 status.file 播放，svga / bitmap 直接读 [saveFile]）；
     * 3. 下载过程中不要向 [saveFile] 写入半成品（先写临时文件、完成后再重命名），
     *    库内各磁盘缓存以 [saveFile] 是否存在判定缓存命中；
     * 4. 失败时发射 FAILED 并携带 exception，不要向 Flow 抛异常或静默结束
     *
     * @param url 下载地址
     * @param saveFile 目标文件（父目录不存在时实现需自行创建；[saveFile] 已存在且完整时可直接回调 COMPLETED，参考默认实现）
     * @param headers 请求头
     * @return 下载状态 Flow
     */
    fun download(
        url: String,
        saveFile: File,
        headers: Map<String, String> = emptyMap()
    ): Flow<DownloadStatus>

    /**
     * 取消下载（可选实现，默认不处理）
     * svga 加载任务被取消（view 回收等）时会以 deleteFile = false 调用，用于中断阻塞中的网络读
     *
     * @param url 下载地址
     * @param saveFile 目标文件；null 表示匹配该 url 的全部在途下载
     * @param deleteFile 是否删除目标文件
     */
    fun cancelDownload(url: String, saveFile: File? = null, deleteFile: Boolean = true) {
    }
}
