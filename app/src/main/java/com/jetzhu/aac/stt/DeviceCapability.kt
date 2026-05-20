package com.jetzhu.aac.stt

import android.os.Build
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 设备能力检测 — 根据 SOC 自动推荐合适的主 STT 模型。
 *
 * 推荐规则:
 * - 高端 SOC(SD 8 Gen 2+ / Tensor G3+ / Dimensity 9300+)→ Qwen 主(直接吃质量)
 * - 中低端 → Whisper 主 + Qwen 离线重转(避免热限频)
 *
 * **不绝对** — 用户可在 Settings 手动覆盖,或跑 [BenchmarkRunner] 实测 RTF 再决定。
 *
 * SOC ID 参考:
 *   SD 8 Elite (Gen 4): SM8750
 *   SD 8 Gen 3:         SM8650 / SM8650-AB
 *   SD 8 Gen 2:         SM8550
 *   SD 8 Gen 1:         SM8450 / SM8475(Plus)
 *   SD 778G:            SM7325(Nova 9,边缘)
 *   Tensor G5:          ?(Pixel 10,尚未发布时未知)
 *   Tensor G4:          zumapro (Pixel 9 系列)
 *   Tensor G3:          zuma (Pixel 8 系列)
 *   Tensor G2:          gs201 (Pixel 7 系列,边缘)
 *   Tensor G1:          gs101 (Pixel 6/6a,实测 thermal 跟不上)
 *   Dimensity 9400:     MT6991
 *   Dimensity 9300:     MT6989
 *   Dimensity 9200:     MT6985(边缘)
 */
object DeviceCapability {
    private const val TAG = "DeviceCapability"

    /** 推荐 Qwen 主的 SOC/设备关键字(不区分大小写) — 实测或厂商规格够强的旗舰 */
    private val QWEN_PRIMARY_ALLOWLIST = listOf(
        // Qualcomm Snapdragon SOC_MODEL
        "SM8750",      // 8 Elite (Gen 4)
        "SM8650",      // 8 Gen 3
        "SM8550",      // 8 Gen 2
        "SM8475",      // 8+ Gen 1
        "SM8450",      // 8 Gen 1
        // MediaTek Dimensity SOC_MODEL
        "MT6991",      // 9400
        "MT6989",      // 9300
        // Samsung Exynos SOC_MODEL
        "S5E9945",     // Exynos 2400(Galaxy S24)
        // Google Pixel 设备代号(Build.HARDWARE)— Tensor SOC_MODEL 太通用("Tensor")
        // Pixel 8 / G3:
        "shiba", "husky", "akita",
        // Pixel 9 / G4:
        "tokay", "caiman", "komodo", "comet",
        // Pixel 10 / G5(占位,实际待发布后填):
        // "frankel", "blazer",  // TBC
    )

    enum class Recommendation(val model: ApiKeyStore.SttModel, val reason: String) {
        QWEN_PRIMARY(
            ApiKeyStore.SttModel.QWEN_06B_Q8,
            "高端 SOC 散热足,Qwen 实时跑得动,质量更好"
        ),
        WHISPER_PRIMARY(
            ApiKeyStore.SttModel.WHISPER_BASE_Q5,
            "中低端 SOC 长时 Qwen 会热限频,Whisper 主 + Qwen 离线重转更稳"
        ),
        UNKNOWN_FALLBACK_WHISPER(
            ApiKeyStore.SttModel.WHISPER_BASE_Q5,
            "无法读取 SOC 信息(老 Android),保守默认 Whisper"
        ),
    }

    /** 仅从 SOC 静态判断;未跑 benchmark 时用。 */
    fun recommendBySoc(): Recommendation {
        val soc = readSocModel()
        val hw = readHardware()
        Logger.i(TAG, "检测 SOC: $soc, HARDWARE: $hw (API ${Build.VERSION.SDK_INT})")
        if (soc == null && hw == null) return Recommendation.UNKNOWN_FALLBACK_WHISPER
        val matched = QWEN_PRIMARY_ALLOWLIST.any { tag ->
            (soc?.contains(tag, ignoreCase = true) == true) ||
                (hw?.contains(tag, ignoreCase = true) == true)
        }
        return if (matched) Recommendation.QWEN_PRIMARY else Recommendation.WHISPER_PRIMARY
    }

    /** UI 显示用 */
    fun deviceSummary(): String {
        val soc = readSocModel() ?: "?"
        val hw = readHardware() ?: "?"
        val cores = Runtime.getRuntime().availableProcessors()
        return "${Build.MANUFACTURER} ${Build.MODEL} · SOC=$soc · HW=$hw · $cores 核"
    }

    private fun readSocModel(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val m = Build.SOC_MODEL
            if (!m.isNullOrBlank() && m != Build.UNKNOWN) return m
        }
        return null
    }

    private fun readHardware(): String? {
        val hw = Build.HARDWARE
        return if (!hw.isNullOrBlank() && hw != Build.UNKNOWN) hw else null
    }
}
