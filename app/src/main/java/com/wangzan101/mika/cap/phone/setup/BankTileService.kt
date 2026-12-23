package com.wangzan101.mika.cap.phone.setup

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.wangzan101.mika.cap.phone.PhoneServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Ô Cài đặt nhanh «Phòng AI: Trợ năng» (anh chốt 23/12/2026): một chạm tắt hết
 * Trợ năng Phòng AI + Một Chạm + Tùy chọn nhà phát triển để vào ngân hàng,
 * chạm lại bật khôi phục cả hai. Trạng thái ô đọc thật từ hệ thống mỗi lần mở
 * bảng Cài đặt nhanh, không nhớ trạng thái cũ.
 */
class BankTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun bankMode(): BankMode? = runCatching { PhoneServices.of(this).bankMode }.getOrNull()

    private fun refresh() {
        val tile = qsTile ?: return
        val on = bankMode()?.allAccessibilityEnabled() == true
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Phòng AI: Trợ năng"
        tile.contentDescription =
            if (on) "Trợ năng Phòng AI và Một Chạm đang bật. Chạm để tắt hết đi ngân hàng."
            else "Trợ năng đang tắt. Chạm để bật lại Phòng AI và Một Chạm."
        tile.updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val bank = bankMode() ?: return
        scope.launch {
            // Đủ cả hai đang bật -> tắt hết đi ngân hàng; thiếu một bên -> bật khôi phục đủ.
            if (bank.allAccessibilityEnabled()) bank.turnOff() else bank.restore()
            refresh()
        }
    }
}
