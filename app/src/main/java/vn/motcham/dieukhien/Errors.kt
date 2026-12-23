package vn.motcham.dieukhien

/**
 * Lỗi lệnh kèm gợi ý cách sửa (học từ adb-claw): phía Muse đọc "suggestion"
 * để tự đổi cách làm thay vì thử lại mù.
 */
open class CommandException(
    message: String,
    val suggestion: String? = null
) : Exception(message)
