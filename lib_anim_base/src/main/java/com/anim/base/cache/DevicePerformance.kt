package com.anim.base.cache

import android.app.ActivityManager
import android.content.Context
import com.anim.base.AnimLibrary
import java.io.File

/**
 * 机型性能分档：供库内各内存缓存按机型分配默认预算（宿主手动指定的预算优先，不经此处）。
 *
 * 判定信号（满足任一条件即定档，多信号互为兜底，避免单一信号在部分机型上失真）：
 * - 低配 LOW：系统低内存设备（isLowRamDevice，如 Android Go）/ CPU 核心数 <= [LOW_END_CORES]
 *   / 物理内存 < [LOW_END_RAM_BYTES]（标称 3GB 及以下机型）；
 * - 高配 HIGH：物理内存 >= [HIGH_END_RAM_BYTES]（标称 8GB 及以上机型——系统上报的总内存通常比
 *   标称低 5%~8%，阈值按上报值取 7GB）且 CPU 核心数 >= [HIGH_END_CORES]；
 * - 其余为中配 MEDIUM
 *
 * 进程内只判定一次：首次拿到 Context 的精确判定结果会被缓存；
 * 无 Context 时退化为仅按物理内存（/proc/meminfo）与 CPU 核心数估算
 */
object DevicePerformance {

    /** 机型性能档位 */
    enum class Level {
        /** 低配：小内存 / 少核 / 系统低内存设备 */
        LOW,

        /** 中配：绝大多数主流机型 */
        MEDIUM,

        /** 高配：大内存 + 多核的旗舰机型 */
        HIGH
    }

    /** 物理内存低于此值视为低配（标称 3GB 及以下机型） */
    private const val LOW_END_RAM_BYTES = 7L * 512 * 1024 * 1024

    /** 物理内存达到此值（且核心数达标）视为高配（标称 8GB 及以上机型） */
    private const val HIGH_END_RAM_BYTES = 7L * 1024 * 1024 * 1024

    private const val LOW_END_CORES = 4

    private const val HIGH_END_CORES = 8

    /** 首次拿到 Context 的精确判定结果（进程内机型不变，只算一次） */
    @Volatile
    private var cachedLevel: Level? = null

    /**
     * 当前机型性能档位
     *
     * @param context 用于读取系统机型信息的 Context（applicationContext 即可）；
     * 传 null 时退回库上下文的 applicationContext，仍不可用则仅按物理内存与 CPU 核心数估算
     */
    @JvmStatic
    fun level(context: Context? = null): Level {
        cachedLevel?.let { return it }
        val appContext = context ?: AnimLibrary.appContext
        val level = classify(
            cores = Runtime.getRuntime().availableProcessors(),
            totalRamBytes = totalRamBytes(appContext),
            isLowRamDevice = appContext?.let { isLowRamDevice(it) } == true
        )
        //仅缓存精确判定结果：无 Context 的估算值不缓存，下次拿到 Context 重新精确判定
        if (appContext != null) cachedLevel = level
        return level
    }

    /**
     * 分档规则（纯函数）
     *
     * @param cores CPU 核心数
     * @param totalRamBytes 物理内存总字节数；<= 0 表示未知，不参与判定
     * @param isLowRamDevice 是否系统低内存设备
     */
    internal fun classify(cores: Int, totalRamBytes: Long, isLowRamDevice: Boolean): Level {
        return when {
            isLowRamDevice || cores <= LOW_END_CORES ||
                    (totalRamBytes > 0 && totalRamBytes < LOW_END_RAM_BYTES) -> Level.LOW
            totalRamBytes >= HIGH_END_RAM_BYTES && cores >= HIGH_END_CORES -> Level.HIGH
            else -> Level.MEDIUM
        }
    }

    private fun isLowRamDevice(context: Context): Boolean = runCatching {
        activityManager(context)?.isLowRamDevice == true
    }.getOrDefault(false)

    private fun activityManager(context: Context): ActivityManager? =
        context.getSystemService(ActivityManager::class.java)

    /**
     * 物理内存总字节数，读取失败返回 0。
     * 优先走系统 API；无 Context 时读 /proc/meminfo（系统 API 的同源数据，全局可读）
     */
    private fun totalRamBytes(context: Context?): Long {
        val fromSystem = context?.let { ctx ->
            runCatching {
                ActivityManager.MemoryInfo().also { info ->
                    activityManager(ctx)?.getMemoryInfo(info)
                }.totalMem
            }.getOrNull()
        }
        if (fromSystem != null && fromSystem > 0) return fromSystem
        return runCatching {
            File("/proc/meminfo").useLines { lines ->
                lines.firstOrNull { it.startsWith("MemTotal:") }
                    ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
                    ?.times(1024L)
            }
        }.getOrNull() ?: 0L
    }
}
