package vn.motcham.dieukhien

/**
 * Thuật toán tìm mục Gỡ lỗi Wi-Fi trong Tùy chọn nhà phát triển.
 *
 * Lỗi 6.2 (00:00 18/12/2026): trang mở ở vị trí cuộn cũ gần cuối,
 * navigator chỉ cuộn xuống từng nhãn tối đa 12 lần/nhãn nên lướt
 * tới cuối trang mãi không thấy mục nằm phía trên.
 *
 * Cách đúng: kiểm tra tại chỗ -> cuộn LÊN đầu trang trước (dừng khi
 * vân tay màn hình không đổi = đã tới đầu) -> cuộn xuống tìm, tổng
 * số lần cuộn có trần cứng hai chiều, hết trang (vân tay không đổi)
 * thì dừng ngay báo không thấy, không cuộn vô hạn.
 */
object WirelessNavigator {
    enum class Outcome { FOUND, NOT_FOUND, CANCELLED }

    data class Result(
        val outcome: Outcome,
        val scrollsUp: Int,
        val scrollsDown: Int
    )

    const val MAX_SCROLLS_UP = 20
    const val MAX_SCROLLS_DOWN = 24

    fun search(
        maxUp: Int = MAX_SCROLLS_UP,
        maxDown: Int = MAX_SCROLLS_DOWN,
        isPresent: () -> Boolean,
        fingerprint: () -> Int,
        scroll: (String) -> Boolean,
        tap: () -> Boolean,
        cancelled: () -> Boolean = { false }
    ): Result {
        var up = 0
        var down = 0
        if (cancelled()) return Result(Outcome.CANCELLED, up, down)
        if (isPresent() && tap()) return Result(Outcome.FOUND, up, down)

        // 1) Về đầu trang trước: mục có thể nằm phía trên vị trí mở.
        while (up < maxUp) {
            if (cancelled()) return Result(Outcome.CANCELLED, up, down)
            val before = fingerprint()
            if (!scroll("up")) break
            up++
            if (isPresent() && tap()) return Result(Outcome.FOUND, up, down)
            if (fingerprint() == before) break // đã tới đầu trang
        }

        // 2) Cuộn xuống tìm, trần cứng + dừng khi hết trang.
        while (down < maxDown) {
            if (cancelled()) return Result(Outcome.CANCELLED, up, down)
            val before = fingerprint()
            if (!scroll("down")) break
            down++
            if (isPresent() && tap()) return Result(Outcome.FOUND, up, down)
            if (fingerprint() == before) break // hết trang
        }
        return Result(Outcome.NOT_FOUND, up, down)
    }
}
