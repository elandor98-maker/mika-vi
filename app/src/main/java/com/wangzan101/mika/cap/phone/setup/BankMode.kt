package com.wangzan101.mika.cap.phone.setup

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import com.wangzan101.mika.core.shell.AccessibilityList
import com.wangzan101.mika.core.shell.BuiltinShellControl
import com.wangzan101.mika.core.shell.BuiltinShellStatus
import com.wangzan101.mika.core.shell.PermissionCommands
import com.wangzan101.mika.core.shell.ShellCommandRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Kết quả một bước trong chuỗi tắt/bật quyền. */
enum class BankStep { Done, NotNeeded, Failed }

data class BankStepResult(val step: BankStep, val detail: String? = null)

/**
 * Kết quả tắt quyền đi ngân hàng: [developerOptions] = null nghĩa là chưa chạy tới bước đó
 * vì bước Trợ năng đã hỏng (dừng sớm cho an toàn, xem [BankMode.turnOff]).
 */
data class BankOffResult(
    val accessibility: BankStepResult,
    val developerOptions: BankStepResult?,
    /** Trợ năng của Một Chạm (vn.motcham.dieukhien) — nút tổng tắt/bật cùng lúc, anh chốt 23/12/2026. */
    val motCham: BankStepResult = BankStepResult(BankStep.NotNeeded),
    /** Nút tổng tắt TẤT CẢ Trợ năng (anh chốt 15:25 23/12/2026): số dịch vụ đã tắt trong lần này, kể cả CoTuongBot. */
    val turnedOffCount: Int = 0,
) {
    /** Có ít nhất một thứ THẬT SỰ vừa bị tắt bởi lần này — chỉ khi đó mới hẹn "mở app thì bật lại". */
    val changedSomething: Boolean get() =
        accessibility.step == BankStep.Done || motCham.step == BankStep.Done ||
            developerOptions?.step == BankStep.Done
}

/** Kết quả một lần thử bật lại quyền khi mở app. */
sealed interface BankRestoreResult {
    /** Không có gì đang chờ bật lại. */
    data object AlreadyOn : BankRestoreResult
    /** Đã bật lại đủ (Trợ năng + Tùy chọn nhà phát triển). */
    data object Restored : BankRestoreResult
    /** App không tự bật lại hết được; [detail] nói rõ phần nào còn thiếu để người dùng bật tay (thẻ trên màn hình trò chuyện). */
    data class NeedsManual(val detail: String) : BankRestoreResult
    /** Có kênh ghi mà ghi không thành. */
    data class Failed(val detail: String) : BankRestoreResult
}

/**
 * «Đi ngân hàng» (Phòng AI v3.4, theo yêu cầu của người dùng 2026-11-11 23:56): app ngân hàng ở Việt Nam
 * chặn khi (a) Tùy chọn nhà phát triển đang bật và (b) dịch vụ Trợ năng của Phòng AI đang bật, nên người dùng
 * phải tắt tay cả hai mỗi lần vào ngân hàng rồi bật lại. Tính năng này tự làm thay:
 *
 * - TẮT (nút bấm trong Cài đặt / nút khiên trên màn hình trò chuyện / vuốt app khỏi danh sách gần đây):
 *   (i) gỡ CHÍNH thành phần trợ năng của app này khỏi `enabled_accessibility_services` (đọc–sửa–ghi,
 *   giữ nguyên mọi dịch vụ khác), rồi mới (ii) ghi `development_settings_enabled 0` SAU CÙNG
 *   (ghi xong là kênh shell không khởi động thêm được nữa). Mỗi bước ghi xong đều ĐỌC LẠI kiểm chứng;
 *   bước (i) hỏng thì dừng, không đụng bước (ii).
 * - BẬT LẠI (khi mở app / vào màn hình trò chuyện, nếu lần tắt trước có tắt thật thứ gì): làm ngược lại.
 *
 * Hai đường ghi, theo thứ tự: (1) app tự ghi nếu đang giữ quyền WRITE_SECURE_SETTINGS (trợ lý nền từng cấp);
 * (2) qua trợ lý shell thường trú. Về trợ lý: nó được khởi động bằng `setsid app_process` (xem HelperHandoff)
 * nên tách hẳn khỏi phiên adb — tắt gỡ lỗi không dây / tắt Tùy chọn nhà phát triển KHÔNG giết nó, nó vẫn
 * nhận app khi app mở lại và giao lại Binder (giống Shizuku). Nhờ vậy sau khi tắt hết, mở lại app vẫn còn
 * đường ghi để tự bật lại Trợ năng. Chỉ khi trợ lý đã chết hẳn (khởi động lại máy, bị hệ thống giết) và app
 * cũng không có quyền tự ghi thì mới phải nhờ người dùng bật tay Tùy chọn nhà phát triển (thẻ trên màn hình chat).
 *
 * Ranh giới an toàn: chỉ chạm (a) thành phần trợ năng của CHÍNH app này trong danh sách, và (b) ba cài đặt
 * toàn cục `development_settings_enabled` / `adb_enabled` / `adb_wifi_enabled`. Không đụng danh sách chặn ngân hàng hay app khác.
 */
class BankMode(
    context: Context,
    private val shellManager: BuiltinShellManager,
    private val control: BuiltinShellControl,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    private val _pendingRestore = MutableStateFlow(prefs.getBoolean(KEY_OFF, false))
    /** Lần tắt trước có tắt thật thứ gì và chưa bật lại xong: mở app phải thử bật lại, không được thì hiện thẻ nhắc. */
    val pendingRestore: StateFlow<Boolean> = _pendingRestore.asStateFlow()

    private val _lastRestore = MutableStateFlow<BankRestoreResult?>(null)
    /** Kết quả lần thử bật lại gần nhất (cho thẻ trên màn hình trò chuyện và mục trong Cài đặt). */
    val lastRestore: StateFlow<BankRestoreResult?> = _lastRestore.asStateFlow()

    @Volatile private var lastRestoreAttemptMs = 0L

    private fun canWriteSecureDirectly(): Boolean =
        app.checkSelfPermission(PermissionCommands.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Kênh shell: trợ lý đang chạy, hoặc đã ghép nối (commandRunner tự mở kết nối adb khi trợ lý chưa lên). Như [BuiltinShellRecovery.permissions]. */
    private fun shell(): ShellCommandRunner? =
        shellManager.commandRunner.takeIf { control.status.value == BuiltinShellStatus.Running || control.paired }

    private suspend fun runShellCommands(commands: List<String>): Boolean {
        val shell = shell() ?: return false
        for (cmd in commands) {
            val out = runCatching { shell.exec(PermissionCommands.checked(cmd)) }.getOrNull() ?: return false
            if (PermissionCommands.exitCode(out) != 0) return false
        }
        return true
    }

    /** Ghi lại toàn bộ danh sách trợ năng (đã đọc–sửa ở ngoài): app tự ghi nếu có quyền, không thì qua shell. */
    private suspend fun writeAccessibilityList(list: String): Boolean {
        if (canWriteSecureDirectly()) {
            val cr = app.contentResolver
            val okList = runCatching {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list.ifEmpty { null })
            }.getOrDefault(false)
            val okFlag = runCatching {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, if (list.isEmpty()) 0 else 1)
            }.getOrDefault(false)
            if (okList && okFlag) return true
        }
        return runShellCommands(PermissionCommands.writeAccessibility(list))
    }

    private fun accessibilityEnabled(component: String): Boolean {
        val current = Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return AccessibilityList.contains(current, component)
    }

    private fun ownAccessibilityEnabled(): Boolean =
        accessibilityEnabled(PermissionCommands.accessibilityService(app.packageName))

    /** Trợ năng Một Chạm đang bật thật theo hệ thống (cho nút tổng/tile hiện đúng trạng thái). */
    fun motChamAccessibilityEnabled(): Boolean = accessibilityEnabled(MOT_CHAM_ACCESSIBILITY)

    /** Một Chạm (app riêng, anh chốt 15:33 23/12/2026 KHÔNG gộp) có đang cài trên máy không. */
    fun motChamInstalled(): Boolean =
        runCatching { app.packageManager.getPackageInfo(MOT_CHAM_PACKAGE, 0) }.isSuccess

    /** Phòng AI hoặc Một Chạm còn bật Trợ năng. */
    fun anyAccessibilityEnabled(): Boolean = ownAccessibilityEnabled() || motChamAccessibilityEnabled()

    /** Mọi dịch vụ Trợ năng đang bật thật theo hệ thống (nút tổng tắt hết, kể cả CoTuongBot). */
    fun enabledAccessibilityServices(): List<String> =
        AccessibilityList.entries(
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        )

    /** Còn bất kỳ dịch vụ Trợ năng nào đang bật — trạng thái ACTIVE của ô nút tổng. */
    fun anyServiceEnabled(): Boolean = enabledAccessibilityServices().isNotEmpty()

    /** Cả hai cùng bật (Một Chạm không cài thì chỉ tính Phòng AI) — trạng thái ACTIVE của tile. */
    fun allAccessibilityEnabled(): Boolean {
        val motChamInstalled =
            runCatching { app.packageManager.getPackageInfo(MOT_CHAM_PACKAGE, 0) }.isSuccess
        return ownAccessibilityEnabled() && (!motChamInstalled || motChamAccessibilityEnabled())
    }

    /** Gỡ một thành phần trợ năng khỏi danh sách, giữ nguyên mọi dịch vụ khác, đọc lại kiểm chứng. */
    private suspend fun removeAccessibility(component: String, label: String): BankStepResult {
        val cr = app.contentResolver
        val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        if (!AccessibilityList.contains(current, component)) return BankStepResult(BankStep.NotNeeded)
        if (!writeAccessibilityList(AccessibilityList.without(current, component))) {
            return BankStepResult(BankStep.Failed, "không ghi được danh sách trợ năng")
        }
        return if (!accessibilityEnabled(component)) BankStepResult(BankStep.Done)
        else BankStepResult(BankStep.Failed, "đã ghi nhưng hệ thống chưa gỡ Trợ năng của $label")
    }

    /** Bước (i) của chiều tắt: gỡ thành phần trợ năng của app này khỏi danh sách, giữ nguyên các dịch vụ khác. */
    private suspend fun removeOwnAccessibility(): BankStepResult =
        removeAccessibility(PermissionCommands.accessibilityService(app.packageName), "Phòng AI")

    /**
     * Bước (ii) của chiều tắt — luôn chạy SAU CÙNG vì ghi xong là kênh shell không khởi động thêm được nữa.
     * Tắt đủ ba cờ bank hay kiểm: gỡ lỗi không dây (adb_wifi_enabled) và gỡ lỗi USB (adb_enabled)
     * TRƯỚC, Tùy chọn nhà phát triển (development_settings_enabled) SAU CÙNG. Lỗi cũ 3.22: chỉ ghi
     * development_settings_enabled=0 nên adb_wifi_enabled vẫn =1, bank vẫn báo tắt gỡ lỗi không dây.
     * Ghi xong đọc lại cả ba cờ mới kết luận Done.
     */
    private suspend fun turnOffDeveloperOptions(): BankStepResult {
        val cr = app.contentResolver
        fun anyOn() = DeveloperSettings.developerOptions(cr) ||
            DeveloperSettings.usbDebugging(cr) || DeveloperSettings.wirelessDebugging(cr)
        if (!anyOn()) return BankStepResult(BankStep.NotNeeded)
        var wrote = canWriteSecureDirectly() && runCatching {
            Settings.Global.putInt(cr, DeveloperSettings.ADB_WIFI_ENABLED, 0) &&
                Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 0) &&
                Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0)
        }.getOrDefault(false)
        if (!wrote) wrote = runShellCommands(listOf(
            "settings put global ${DeveloperSettings.ADB_WIFI_ENABLED} 0",
            "settings put global adb_enabled 0",
            "settings put global development_settings_enabled 0",
        ))
        if (!wrote) return BankStepResult(BankStep.Failed, "không ghi được cài đặt nhà phát triển/gỡ lỗi")
        if (!anyOn()) return BankStepResult(BankStep.Done)
        val still = listOfNotNull(
            if (DeveloperSettings.wirelessDebugging(cr)) "gỡ lỗi không dây" else null,
            if (DeveloperSettings.usbDebugging(cr)) "gỡ lỗi USB" else null,
            if (DeveloperSettings.developerOptions(cr)) "Tùy chọn nhà phát triển" else null,
        ).joinToString(", ")
        return BankStepResult(BankStep.Failed, "đã ghi nhưng vẫn đang bật: $still")
    }

    /**
     * Tắt hết quyền để đi ngân hàng, theo đúng thứ tự: Trợ năng trước, Tùy chọn nhà phát triển sau cùng.
     * Chỉ khi có thứ thật sự bị tắt thì mới hẹn bật lại ở lần mở app sau (tránh bật thừa những thứ người dùng tự tắt).
     */
    suspend fun turnOff(): BankOffResult = mutex.withLock {
        // Nút tổng tắt TẤT CẢ Trợ năng một phát (anh chốt 15:25 23/12/2026): Phòng AI,
        // Một Chạm, CoTuongBot và mọi dịch vụ khác — vào ngân hàng khỏi tìm gạt từng cái.
        // Chụp danh sách đang bật TRƯỚC khi tắt để bật lại khôi phục đúng các dịch vụ đã tắt;
        // tắt tiếp lần hai khi danh sách đã rỗng thì giữ nguyên ảnh chụp cũ, không ghi đè mất.
        // Chặn tự bật lại gỡ lỗi không dây (WirelessDebuggingAutoOn) + AccessibilityRepair
        // NGAY từ đầu: đang đi ngân hàng thì không ai được tự bật lại quyền, kể cả khi
        // danh sách Trợ năng đã rỗng sẵn. Chỉ restore() mới xoá cờ này.
        setPending(true)
        val current = enabledAccessibilityServices()
        val ownWas = current.any {
            AccessibilityList.contains(it, PermissionCommands.accessibilityService(app.packageName))
        }
        val motChamWas = current.any { AccessibilityList.contains(it, MOT_CHAM_ACCESSIBILITY) }
        if (current.isNotEmpty()) {
            val saved = AccessibilityList.union(prefs.getString(KEY_SAVED_SERVICES, null), current.joinToString(":"))
            prefs.edit().putString(KEY_SAVED_SERVICES, saved).apply()
            // Chặn AccessibilityRepair TRƯỚC khi gỡ danh sách: repair thấy dịch vụ rớt là
            // tự bật lại Phòng AI sau ~4 giây nếu cờ pending chưa kịp ghi (lỗi 3.9).
            // Chỉ restore() (nút tổng/tile/công tắc) mới được bật lại.
            setPending(true)
            if (!writeAccessibilityList("") || enabledAccessibilityServices().isNotEmpty()) {
                val fail = BankStepResult(BankStep.Failed, "không tắt hết được danh sách trợ năng")
                return@withLock BankOffResult(fail, null, fail)
            }
        }
        val a11y = BankStepResult(if (ownWas) BankStep.Done else BankStep.NotNeeded)
        val motCham = BankStepResult(if (motChamWas) BankStep.Done else BankStep.NotNeeded)
        val dev = turnOffDeveloperOptions()
        val result = BankOffResult(a11y, dev, motCham, turnedOffCount = current.size)
        if (result.changedSomething || current.isNotEmpty()) setPending(true)
        result
    }

    /** Vuốt app khỏi danh sách gần đây cũng tắt quyền: chạy nền, không chờ, lỗi thì thôi (đường chính vẫn là nút bấm). */
    fun turnOffInBackground() {
        scope.launch(NonCancellable) { runCatching { turnOff() } }
    }

    /**
     * Vào app là tự bật lại FULL quyền (anh chốt 25/12/2026), kể cả khi anh tắt tay
     * trong Cài đặt hệ thống chứ không qua nút ngân hàng (không có hẹn pending).
     * Đã bật đủ thì restore() tự nhận AlreadyOn, không ghi thừa. Gọi dồn dập thì
     * cách nhau tối thiểu vài giây.
     */
    suspend fun restoreOnLaunch() {
        val now = System.currentTimeMillis()
        if (now - lastRestoreAttemptMs < RESTORE_THROTTLE_MS) return
        lastRestoreAttemptMs = now
        restore()
    }

    /** Bật lại ngay (nút bấm trong Cài đặt / trên thẻ nhắc): Trợ năng + Tùy chọn nhà phát triển + gỡ lỗi không dây (best-effort). */
    suspend fun restore(): BankRestoreResult = mutex.withLock {
        // Vào app/tự bật full là tắt luôn hạn thu hồi ủy quyền adb (0 = không hết hạn),
        // kể cả khi mọi quyền đã bật đủ: đây là gốc phone_unavailable do ghép đôi hết hạn.
        // Best-effort: chưa ghi được thì phần bật lại còn lại vẫn chạy, lần vào app sau thử tiếp.
        if (canWriteSecureDirectly()) {
            DeveloperSettings.disableAdbAuthorizationTimeout(app.contentResolver)
        } else if (control.status.value == BuiltinShellStatus.Running) {
            runShellCommands(listOf("settings put global ${DeveloperSettings.ADB_ALLOWED_CONNECTION_TIME} 0"))
        }
        // Nút tổng/tile bấm bật lại phải ăn cả khi tắt tay trước đó (không có hẹn pending):
        // chỉ coi là đã bật khi hệ thống thật sự đang bật đủ.
        val motChamInstalled =
            runCatching { app.packageManager.getPackageInfo(MOT_CHAM_PACKAGE, 0) }.isSuccess
        val savedServices = prefs.getString(KEY_SAVED_SERVICES, null)
        if (!pendingRestore.value && savedServices.isNullOrEmpty() && ownAccessibilityEnabled() &&
            (!motChamInstalled || motChamAccessibilityEnabled()) &&
            DeveloperSettings.developerOptions(app.contentResolver)
        ) return@withLock BankRestoreResult.AlreadyOn
        val cr = app.contentResolver
        if (!canWriteSecureDirectly() && shell() == null) {
            return@withLock BankRestoreResult.NeedsManual(
                "Trợ lý nền đã dừng và app chưa có quyền tự ghi cài đặt, nên chưa tự bật lại được. " +
                    "Anh bật Tùy chọn nhà phát triển bằng tay, app sẽ tự lo phần còn lại.",
            ).also { _lastRestore.value = it }
        }
        // Bật lại một phát khôi phục ĐÚNG các dịch vụ nút tổng đã tắt (ảnh chụp lúc tắt,
        // kể cả CoTuongBot) hợp với danh sách đang bật; chưa từng tắt tổng thì khôi phục
        // Phòng AI + Một Chạm như cũ. Không short-circuit: một bên hỏng vẫn thử bên kia.
        val savedOk = if (savedServices.isNullOrEmpty()) true else {
            val merged = AccessibilityList.union(
                Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                savedServices,
            )
            writeAccessibilityList(merged) &&
                AccessibilityList.entries(savedServices).all { accessibilityEnabled(it) }
        }
        val ownOk = ensureOwnAccessibility()
        val motChamOk = ensureMotChamAccessibility()
        val a11y = savedOk && ownOk && motChamOk
        if (a11y) prefs.edit().remove(KEY_SAVED_SERVICES).remove(KEY_OWN_OFF).apply()
        val dev = ensureDeveloperOptions()
        if (dev) ensureWirelessDebugging()
        val result = when {
            a11y && dev -> BankRestoreResult.Restored.also { setPending(false) }
            !a11y && !dev -> BankRestoreResult.Failed("Chưa bật lại được cả Trợ năng lẫn Tùy chọn nhà phát triển — anh thử lại, hoặc bật tay theo hai nút dưới đây.")
            !a11y -> BankRestoreResult.NeedsManual("Đã bật lại Tùy chọn nhà phát triển, nhưng chưa ghi được Trợ năng của Phòng AI — anh bật tay trong trang Trợ năng giúp em.")
            else -> BankRestoreResult.NeedsManual("Đã bật lại Trợ năng, nhưng Tùy chọn nhà phát triển vẫn đang tắt — anh bật tay để app điều khiển điện thoại tiếp được.")
        }
        _lastRestore.value = result
        result
    }

    /**
     * Bật/tắt RIÊNG Trợ năng của Phòng AI theo nút bấm trong Cài đặt (v3.7 Astra), không đụng Tùy chọn
     * nhà phát triển. Android không cho app thường tự bật accessibility service: đường tự bật ở đây chỉ
     * chạy khi app đã có quyền ghi cài đặt bảo mật hoặc trợ lý shell còn sống (cùng hai kênh với
     * [restore]); không có kênh thì trả Failed để giao diện dẫn người dùng sang trang Trợ năng bấm tay.
     * Tắt tay bằng nút này là quyết định của người dùng nên huỷ luôn hẹn tự bật lại của «Đi ngân hàng».
     */
    suspend fun setAccessibilityOnly(on: Boolean): BankStepResult = mutex.withLock {
        if (!on) {
            // Ghi cờ tắt tay TRƯỚC khi gỡ, không thì AccessibilityRepair tự bật lại sau ~4 giây
            // và công tắc riêng thành vô nghĩa. Chỉ bật tay/restore mới xoá cờ này.
            prefs.edit().putBoolean(KEY_OWN_OFF, true).apply()
            val r = removeOwnAccessibility()
            if (r.step == BankStep.Failed) prefs.edit().remove(KEY_OWN_OFF).apply()
            else setPending(false)
            return@withLock r
        }
        prefs.edit().remove(KEY_OWN_OFF).apply()
        if (ownAccessibilityEnabled()) return@withLock BankStepResult(BankStep.NotNeeded)
        if (!canWriteSecureDirectly() && shell() == null) {
            return@withLock BankStepResult(
                BankStep.Failed,
                "Android không cho app tự bật Trợ năng khi chưa có quyền ghi cài đặt/trợ lý nền — " +
                    "bấm nút «Mở cài đặt Trợ năng» rồi bật Phòng AI bằng tay giúp em.",
            )
        }
        if (ensureOwnAccessibility()) BankStepResult(BankStep.Done)
        else BankStepResult(BankStep.Failed, "chưa ghi được Trợ năng của Phòng AI — bấm nút «Mở cài đặt Trợ năng» bật tay giúp em")
    }

    /**
     * Bật/tắt RIÊNG Trợ năng của Một Chạm (app riêng) theo công tắc riêng trong Cài đặt, không đụng
     * Phòng AI, bot cờ hay Tùy chọn nhà phát triển. Cùng hai kênh ghi với [setAccessibilityOnly];
     * không có kênh thì trả Failed để giao diện nói rõ. Không huỷ hẹn bật lại của nút tổng: tắt/bật
     * riêng một bên không được làm mất ảnh chụp khôi phục của các dịch vụ còn lại.
     */
    suspend fun setMotChamAccessibilityOnly(on: Boolean): BankStepResult = mutex.withLock {
        if (!motChamInstalled()) {
            return@withLock BankStepResult(BankStep.Failed, "Một Chạm chưa cài trên máy này.")
        }
        if (!on) return@withLock removeAccessibility(MOT_CHAM_ACCESSIBILITY, "Một Chạm")
        if (motChamAccessibilityEnabled()) return@withLock BankStepResult(BankStep.NotNeeded)
        if (!canWriteSecureDirectly() && shell() == null) {
            return@withLock BankStepResult(
                BankStep.Failed,
                "Android không cho app tự bật Trợ năng khi chưa có quyền ghi cài đặt/trợ lý nền — " +
                    "anh bật Một Chạm bằng tay trong trang Trợ năng giúp em.",
            )
        }
        if (ensureMotChamAccessibility()) BankStepResult(BankStep.Done)
        else BankStepResult(BankStep.Failed, "chưa ghi được Trợ năng của Một Chạm — anh bật tay trong trang Trợ năng giúp em")
    }

    /** Thêm lại một thành phần trợ năng vào danh sách (đọc–sửa–ghi, giữ các dịch vụ khác), đọc lại kiểm chứng. */
    private suspend fun ensureAccessibility(component: String): Boolean {
        if (accessibilityEnabled(component)) return true
        val cr = app.contentResolver
        val current = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        if (!writeAccessibilityList(AccessibilityList.with(current, component))) return false
        return accessibilityEnabled(component)
    }

    private suspend fun ensureOwnAccessibility(): Boolean =
        ensureAccessibility(PermissionCommands.accessibilityService(app.packageName))

    /** Một Chạm không còn cài trên máy thì coi như xong, không chặn bật lại Phòng AI. */
    private suspend fun ensureMotChamAccessibility(): Boolean {
        val installed = runCatching { app.packageManager.getPackageInfo(MOT_CHAM_PACKAGE, 0) }.isSuccess
        if (!installed) return true
        return ensureAccessibility(MOT_CHAM_ACCESSIBILITY)
    }

    private suspend fun ensureDeveloperOptions(): Boolean {
        val cr = app.contentResolver
        if (DeveloperSettings.developerOptions(cr)) return true
        var wrote = canWriteSecureDirectly() && runCatching {
            Settings.Global.putInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)
        }.getOrDefault(false)
        if (!wrote) wrote = runShellCommands(listOf("settings put global development_settings_enabled 1"))
        return wrote && DeveloperSettings.developerOptions(cr)
    }

    /** Gỡ lỗi không dây: có thì thôi, chưa có thì thử bật (hệ thống có thể tự tắt lại trên Wi-Fi lạ — chấp nhận, trợ lý còn sống là đủ chạy). */
    private suspend fun ensureWirelessDebugging() {
        val cr = app.contentResolver
        if (DeveloperSettings.wirelessDebugging(cr)) return
        if (canWriteSecureDirectly() && DeveloperSettings.turnOnWirelessDebugging(cr)) return
        runShellCommands(listOf("settings put global ${DeveloperSettings.ADB_WIFI_ENABLED} 1"))
    }

    private fun setPending(on: Boolean) {
        prefs.edit().putBoolean(KEY_OFF, on).apply()
        _pendingRestore.value = on
        if (!on) _lastRestore.value = null
    }

    companion object {
        /** Một Chạm của anh: nút tổng tắt/bật Trợ năng của nó cùng Phòng AI. */
        const val MOT_CHAM_PACKAGE = "vn.motcham.dieukhien"
        const val MOT_CHAM_ACCESSIBILITY = "vn.motcham.dieukhien/.ControlAccessibilityService"
        private const val PREFS = "bank_mode"
        const val KEY_OFF = "permissions_off"
        /** Ảnh chụp mọi dịch vụ Trợ năng đang bật lúc bấm nút tổng tắt hết, để bật lại khôi phục đúng. */
        const val KEY_SAVED_SERVICES = "saved_accessibility_services"
        /** Anh tự tắt riêng Trợ năng Phòng AI bằng công tắc: repair không được tự bật lại. */
        const val KEY_OWN_OFF = "own_accessibility_off_by_user"
        const val PREFS_NAME = PREFS

        /**
         * Đang ở trạng thái tắt chủ đích (nút tổng bank-off chờ restore, hoặc công tắc riêng
         * đang tắt): AccessibilityRepair phải đứng yên, chỉ restore/bật tay mới bật lại.
         * Đọc thẳng prefs mỗi lần hỏi nên đúng cả sau khi tiến trình khởi động lại.
         */
        fun repairBlocked(context: Context): Boolean {
            val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return p.getBoolean(KEY_OFF, false) || p.getBoolean(KEY_OWN_OFF, false)
        }
        /** Hai lần thử bật lại tự động cách nhau tối thiểu chừng này, tránh dội liên tục mỗi lần quay lại app. */
        const val RESTORE_THROTTLE_MS = 5_000L
    }
}
