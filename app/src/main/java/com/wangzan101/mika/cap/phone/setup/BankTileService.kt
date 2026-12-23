package com.wangzan101.mika.cap.phone.setup

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.wangzan101.mika.cap.phone.PhoneServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Ô Cài đặt nhanh «Phòng AI: Trợ năng» (anh chốt 23/12/2026): một chạm tắt TẤT CẢ
 * Trợ năng (Phòng AI, Một Chạm, CoTuongBot, mọi dịch vụ khác) + Tùy chọn nhà phát triển
 * để vào ngân hàng, chạm lại bật khôi phục đúng các dịch vụ đã tắt. Trạng thái ô đọc thật từ hệ thống mỗi lần mở
 * bảng Cài đặt nhanh, không nhớ trạng thái cũ.
 */
class BankTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun bankMode(): BankMode? = runCatching { PhoneServices.of(this).bankMode }.getOrNull()

    private fun refresh() {
        val tile = qsTile ?: return
        val on = bankMode()?.anyServiceEnabled() == true
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Tắt hết Trợ năng"
        tile.contentDescription =
            if (on) "Đang có dịch vụ Trợ năng bật. Chạm để tắt TẤT CẢ đi ngân hàng."
            else "Mọi Trợ năng đang tắt. Chạm để bật lại đúng các dịch vụ đã tắt."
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
            if (bank.anyServiceEnabled()) bank.turnOff() else bank.restore()
            refresh()
        }
    }
}
