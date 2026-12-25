package com.wangzan101.mika.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.ui.theme.MikaShapes
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType

/**
 * Đề xuất bấm một chạm sau mỗi câu trả lời (anh chốt 25/12/2026): anh lười viết tay,
 * nên cuối mỗi lượt hiện khoảng 3 lựa chọn ngắn, khác nhau thật, bám đúng ngữ cảnh
 * vừa xong; bấm một cái là gửi luôn như anh tự nhắn, không phải điền vào ô nhập.
 *
 * Model được dặn (principles.md) kết thúc câu trả lời bằng khối [[DE_XUAT]] gồm 3 dòng.
 * Khối đó bị gỡ khỏi chữ hiển thị và biến thành nút. Model quên khối thì app tự sinh
 * 3 đề xuất dự phòng theo chủ đề của lượt vừa xong, để anh lúc nào cũng có cái bấm.
 */
object OneTapSuggestions {
    private val block = Regex("""\[\[DE_XUAT]](.*?)\[\[/DE_XUAT]]""", RegexOption.DOT_MATCHES_ALL)
    private val inline = Regex("""(?im)^\s*DE_XUAT\s*:\s*(.+)$""")
    private val banned = listOf("để mai", "thôi bỏ", "dừng lại", "không làm nữa", "để sau", "bỏ qua đi")

    /** Tách khối đề xuất khỏi câu trả lời: chữ sạch để hiển thị + tối đa 3 đề xuất. */
    fun parse(answer: String): Pair<String, List<String>> {
        var found: List<String> = emptyList()
        var clean = block.replace(answer) { m ->
            found = m.groupValues[1].lines().map(::tidy).filter { it.isNotEmpty() }
            ""
        }
        if (found.isEmpty()) {
            inline.find(clean)?.let { m ->
                found = m.groupValues[1].split('|').map(::tidy).filter { it.isNotEmpty() }
                clean = inline.replace(clean, "")
            }
        }
        // Khối đang stream dở (chưa có thẻ đóng) cũng không được lộ ra màn hình.
        val open = clean.indexOf("[[DE_XUAT]]")
        if (open >= 0) clean = clean.substring(0, open)
        return clean.trimEnd() to cleanSuggestions(found)
    }

    fun clean(answer: String): String = parse(answer).first

    private fun tidy(line: String): String = line.trim()
        .removePrefix("-").removePrefix("•").removePrefix("*").trim()
        .replace(Regex("""^\d+[.)]\s*"""), "")
        .trim('"', '“', '”', '\'', ' ')
        .trimEnd('.')

    private fun cleanSuggestions(raw: List<String>): List<String> = raw
        .map { it.replace(Regex("""\s+"""), " ").take(90).trim() }
        .filter { it.length in 3..90 }
        .filter { s -> banned.none { s.lowercase().contains(it) } }
        .distinctBy { it.lowercase() }
        .take(3)

    /**
     * Đề xuất dự phòng khi model không kèm khối: bám chủ đề lượt vừa xong,
     * 3 hướng khác nhau thật, không có lựa chọn dừng/để mai.
     */
    fun fallback(goal: String, answer: String, failed: Boolean): List<String> {
        val topic = ChatCopy.plainTitle(goal).trim().trimEnd('.', '?', '!')
            .let { if (it.length > 34) it.take(34).trimEnd() + "…" else it }
            .ifBlank { "việc vừa rồi" }
        val hay = (goal + " " + answer).lowercase()
        val picks = when {
            failed || listOf("chưa đạt", "kẹt", "thất bại", "không làm được").any { hay.contains(it) } -> listOf(
                "Đổi cách khác làm tới xong",
                "Kiểm chứng lại chỗ vừa kẹt",
                "Làm phần còn lại: $topic",
            )
            listOf("key", "api", "model", "token harbor", "deepseek", "astra").any { hay.contains(it) } -> listOf(
                "Lấy thêm key nhà reset bền",
                "Test key vừa gắn rep thật",
                "Xoay nhà khi key này hết lượt",
            )
            listOf("cờ", "cotuong", "chesszing", "ziga").any { hay.contains(it) } -> listOf(
                "Test tiếp ván cờ tới xong",
                "Quét bàn nhanh dưới 5 giây",
                "Sửa chạm quân không ăn",
            )
            listOf("khách", "bán", "tiền", "hoa hồng", "đơn").any { hay.contains(it) } -> listOf(
                "Tìm khách chốt tiếp luôn",
                "Đăng tiếp nơi chưa trùng",
                "Kiểm tiền thật vừa về",
            )
            listOf("điện thoại", "app", "màn hình", "trợ năng").any { hay.contains(it) } -> listOf(
                "Test ẩn trên máy thật luôn",
                "Sửa tiếp lỗi vừa gặp",
                "Xong thoát đóng tab thừa",
            )
            else -> listOf(
                "Làm tiếp bước kế: $topic",
                "Kiểm chứng thật kết quả vừa xong",
                "Tối ưu thêm: $topic",
            )
        }
        return cleanSuggestions(picks)
    }

    /** Đề xuất cuối cùng cho một lượt đã xong: ưu tiên khối model viết, thiếu thì bù dự phòng. */
    fun forExchange(goal: String, answer: String, failed: Boolean): List<String> {
        val fromModel = parse(answer).second
        if (fromModel.size >= 3) return fromModel
        return cleanSuggestions(fromModel + fallback(goal, answer, failed))
    }
}

/** Ba nút đề xuất xếp dọc ngay trên ô nhập, bấm là gửi luôn. */
@Composable
fun OneTapSuggestionBar(suggestions: List<String>, onPick: (String) -> Unit) {
    if (suggestions.isEmpty()) return
    val c = MikaTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        suggestions.forEachIndexed { i, s ->
            Row(
                Modifier.fillMaxWidth()
                    .clip(MikaShapes.Card)
                    .background(c.surface)
                    .border(1.dp, c.hair, MikaShapes.Card)
                    .clickable(role = Role.Button) { onPick(s) }
                    .heightIn(min = 44.dp)
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .testTag("one-tap-suggestion-$i"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    s, Modifier.weight(1f), style = MikaType.Body, color = c.ink,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text("›", style = MikaType.Body, color = c.accent)
            }
        }
    }
}
