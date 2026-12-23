package vn.motcham.dieukhien.bgdisplay

/**
 * 6.18: timeout chờ main Looper của helper khi BgHelperBinder đẩy
 * engine.handle/attachSurface từ thread binder (không Looper) lên
 * main. Thuần JVM để unit test được không cần android.jar.
 * Deadline khai trong args được cộng 2s ân hạn rồi kẹp trần/sàn;
 * không khai thì theo bản chất lệnh.
 */
internal fun bgMainDispatchTimeoutMs(cmd: String, declaredDeadlineMs: Long): Long {
    if (declaredDeadlineMs > 0) {
        return (declaredDeadlineMs + 2_000).coerceIn(3_000, 65_000)
    }
    return when (cmd) {
        "open_app", "create_display" -> 25_000
        "screenshot", "attach_surface", "detach_surface",
        "release_display", "shutdown" -> 10_000
        else -> 5_000 // ping, status, lệnh lạ
    }
}
