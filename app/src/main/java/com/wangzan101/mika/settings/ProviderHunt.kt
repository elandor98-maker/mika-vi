package com.wangzan101.mika.settings

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 3.75 san nha AI free ngay trong app, khong can model: go /models song song cac preset
 * elite (Astra 6.2+/Claude/DeepSeek V4+/Groq nhanh), do trang thai + do tre, liet ke
 * model xin neu nha cong khai danh sach. Khong tao tai khoan, khong lay key ho:
 * key san co dan vao preset tuong ung, moi nha mot key chinh.
 */
object ProviderHunt {
    private val huntLabels = listOf(
        "FreeModel Astra", "SandBase DeepSeek", "Aether Astra", "dl.new DeepSeek",
        "Token Harbor DeepSeek", "Vaaya DeepSeek", "Inferaft DeepSeek", "OrcaRouter DeepSeek",
        "UnoRouter DeepSeek", "Pollinations Astra", "BazaarLink DeepSeek",
        "ElectronHub DeepSeek", "1min.AI Astra", "Groq",
    )

    private val freeNote = mapOf(
        "FreeModel Astra" to "1M token/30 ngay, xac minh Telegram 1 lan, khong the",
        "SandBase DeepSeek" to "200 luot/ngay reset 00:00 UTC, khong the",
        "Aether Astra" to "50M token/thang (5M/ngay nhan tay), khong the",
        "dl.new DeepSeek" to "10M token/tuan reset thu Hai, GitHub, khong the",
        "Token Harbor DeepSeek" to "allowance 7 ngay cuon, khong the",
        "Vaaya DeepSeek" to "200k token/ngay, GitHub 90 ngay, khong the",
        "Inferaft DeepSeek" to "free hang ngay, khong the",
        "OrcaRouter DeepSeek" to "50 luot/ngay reset 00:00 UTC, GitHub",
        "UnoRouter DeepSeek" to "model :free 1 luot/phut",
        "Pollinations Astra" to "grant Pollen hang tuan",
        "BazaarLink DeepSeek" to "60 don vi/ngay reset 00:00 UTC",
        "ElectronHub DeepSeek" to "0,25 USD/tuan reset Chu Nhat",
        "1min.AI Astra" to "credit free hang ngay",
        "Groq" to "gpt-oss-120b free, rat nhanh, tran token/ngay",
    )

    fun isHuntRequest(words: String): Boolean {
        val t = words.lowercase()
        val act = listOf("tìm", "tim", "săn", "san", "gắn", "gan", "kiếm", "kiem").any { it in t }
        val obj = listOf("key", "api", "nhà ai", "nha ai", "astra", "claude", "deepseek").any { it in t }
        return act && obj
    }

    private data class Probe(val label: String, val status: Int, val ms: Long, val elite: List<String>)

    private fun probe(preset: ProviderPreset): Probe {
        val started = System.currentTimeMillis()
        return try {
            val conn = URL(preset.baseUrl.trimEnd('/') + "/models").openConnection() as HttpURLConnection
            conn.connectTimeout = 3_500
            conn.readTimeout = 3_500
            conn.setRequestProperty("User-Agent", "PhongAI")
            val status = conn.responseCode
            val body = runCatching {
                (if (status in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText().take(300_000) } ?: ""
            }.getOrDefault("")
            conn.disconnect()
            val ids = Regex("\"id\"\\s*:\\s*\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()
            val elite = ids.filter { id ->
                val s = id.lowercase()
                "astra" in s || "deepseek-v4" in s || "claude" in s || "gpt-oss-120b" in s
            }.distinct().take(3)
            Probe(preset.label, status, System.currentTimeMillis() - started, elite)
        } catch (e: Exception) {
            Probe(preset.label, -1, System.currentTimeMillis() - started, emptyList())
        }
    }

    suspend fun hunt(): String {
        val presets = huntLabels.mapNotNull { label -> ProviderPresets.all.firstOrNull { it.label == label } }
        val started = System.currentTimeMillis()
        val probes = withTimeoutOrNull(9_000) {
            coroutineScope { presets.map { p -> async(kotlinx.coroutines.Dispatchers.IO) { probe(p) } }.awaitAll() }
        } ?: emptyList()
        val secs = "%.1f".format(java.util.Locale.US, (System.currentTimeMillis() - started) / 1000.0).replace('.', ',')
        if (probes.isEmpty()) return "Dạ anh, em săn nhà AI quá 9 giây chưa xong, mạng/nhà chậm; anh gửi lại em đo tiếp."
        val ranked = probes.sortedWith(
            compareByDescending<Probe> { it.elite.isNotEmpty() }
                .thenByDescending { it.status == 401 || it.status == 403 }
                .thenBy { it.ms },
        )
        val lines = ranked.take(10).map { p ->
            val state = when {
                p.elite.isNotEmpty() -> "sống, model xịn: ${p.elite.joinToString(", ")}"
                p.status == 401 || p.status == 403 -> "sống, cần key"
                p.status in 200..299 -> "sống, danh sách model chưa rõ"
                p.status == -1 -> "không nối được"
                else -> "HTTP ${p.status}"
            }
            "• ${p.label}: $state · ${p.ms}ms · ${freeNote[p.label] ?: "free cấp lại"}"
        }
        return "Dạ anh, em tự săn ${probes.size} nhà AI trong $secs giây, không cần model:\n" +
            lines.joinToString("\n") +
            "\nPreset đã sẵn trong Cài đặt > Mô hình, dán key sẵn có mỗi nhà một key chính là chạy; em không tạo tài khoản tên anh, không gom Gmail lách hạn mức. Nhà chậm/hết lượt app tự cắt xoay nhà kế."
    }
}
