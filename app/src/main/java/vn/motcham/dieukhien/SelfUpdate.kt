package vn.motcham.dieukhien

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tự cài bản mới (2.5): lệnh relay update_app {url, sha256, version_code}.
 *
 * Đây là đường thực thi mã từ xa nên kiểm chặt, lệch bất kỳ điểm nào là
 * hủy, không cài:
 * - Chỉ tải HTTPS (không hạ xuống HTTP qua redirect).
 * - SHA-256 file tải về phải khớp đúng giá trị máy chủ gửi.
 * - Package phải đúng của chính app, versionCode phải đúng giá trị gửi
 *   và lớn hơn bản đang chạy.
 * - Chứng chỉ ký của APK phải khớp chứng chỉ của chính app đang chạy
 *   (cùng khóa ký thì cài đè mới giữ khóa ghép nối + mọi quyền).
 * - Máy phải đã cho phép Một Chạm cài ứng dụng không rõ nguồn gốc
 *   (anh gạt một lần trong ⚙); chưa cho thì báo rõ, không tự mở màn cấp.
 *
 * Cài bằng PackageInstaller session, xin USER_ACTION_NOT_REQUIRED để tự
 * cập nhật im lặng; hệ thống vẫn đòi xác nhận (lần đầu installer-of-record
 * chưa phải Một Chạm, HyperOS có thể quét thêm) thì
 * InstallResultReceiver mở màn xác nhận. Cài đè xong MY_PACKAGE_REPLACED
 * (BootReceiver) tự nối lại relay; ping thấy version mới là bằng chứng.
 * Lệnh chỉ chạy sau hello_ok như mọi lệnh (cổng ở WsClient).
 */
object SelfUpdate {

    private const val PREFS = "self_update"
    private const val MAX_APK_BYTES = 150L * 1024 * 1024
    private val updating = AtomicBoolean(false)

    fun update(context: Context, url: String, sha256: String, versionCode: Long): JSONObject {
        val expectedSha = sha256.trim().lowercase()
        if (!url.startsWith("https://")) throw CommandException(
            "update_app chỉ nhận link https://",
            "Gửi link tải trực tiếp https của APK bản mới"
        )
        if (!expectedSha.matches(Regex("[0-9a-f]{64}"))) throw CommandException(
            "update_app thiếu sha256 đúng dạng (64 ký tự hex)",
            "Gửi sha256 của file APK đã ký, tính trên VM trước khi gửi lệnh"
        )
        val (_, currentCode) = AppVersion.get(context)
        if (versionCode <= currentCode) throw CommandException(
            "version_code $versionCode không lớn hơn bản đang chạy ($currentCode)",
            "Chỉ tự cài bản mới hơn; bản cũ/bằng thì không cài đè"
        )
        if (!context.packageManager.canRequestPackageInstalls()) throw CommandException(
            "Một Chạm chưa được cho phép cài ứng dụng không rõ nguồn gốc",
            "Anh mở app Một Chạm → ⚙ → \"Cài bản mới\" → gạt Cho phép một lần, rồi gửi lại lệnh"
        )
        if (!updating.compareAndSet(false, true)) throw CommandException(
            "Đang có một lượt tự cập nhật chạy dở",
            "Chờ lượt đó xong (ping xem version) rồi gửi lại"
        )
        try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            // Dọn APK cũ trong cache trước khi tải bản mới.
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            val part = File(dir, "update-$versionCode.apk.part")
            val apk = File(dir, "update-$versionCode.apk")
            val (bytes, actualSha) = download(url, part)
            if (actualSha != expectedSha) {
                part.delete()
                throw CommandException(
                    "SHA-256 không khớp (tải về $actualSha)",
                    "File trên link không đúng bản đã chốt — kiểm tra lại link/sha256, không cài"
                )
            }
            if (!part.renameTo(apk)) {
                part.copyTo(apk, overwrite = true); part.delete()
            }
            verifyArchive(context, apk, versionCode, currentCode)
            val sessionId = install(context, apk)
            // Session đã nhận đủ dữ liệu; file cache không còn cần nữa.
            runCatching { apk.delete() }
            return JSONObject().apply {
                put("status", "install_committed")
                put("version_code", versionCode)
                put("sha256", actualSha)
                put("bytes", bytes)
                put("session_id", sessionId)
                put(
                    "note",
                    "Đã gửi cài đặt cho hệ thống. Nếu máy hiện màn xác nhận thì cần " +
                        "bấm Cài đặt; xong app tự nối lại, ping version mới là bằng chứng."
                )
            }
        } finally {
            updating.set(false)
        }
    }

    /** Tải HTTPS vào file, vừa tải vừa tính SHA-256. Trả (số byte, sha256 hex). */
    private fun download(url: String, dest: File): Pair<Long, String> {
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            // Không cho redirect hạ HTTPS xuống HTTP.
            .followSslRedirects(false)
            .build()
        val request = Request.Builder().url(url)
            .header("User-Agent", "MotCham-SelfUpdate")
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw CommandException(
                    "Tải bản mới lỗi HTTP ${response.code}",
                    "Kiểm tra link còn hạn không (link tải trực tiếp có hạn), gửi link mới"
                )
                val body = response.body ?: throw CommandException(
                    "Link tải về rỗng", "Kiểm tra lại link APK"
                )
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                body.byteStream().use { input ->
                    dest.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_APK_BYTES) throw CommandException(
                                "File tải về quá lớn, không giống APK Một Chạm",
                                "Kiểm tra lại link — đã hủy, không cài"
                            )
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (total == 0L) throw CommandException(
                    "File tải về rỗng", "Kiểm tra lại link APK"
                )
                return total to digest.digest().joinToString("") { "%02x".format(it) }
            }
        } catch (e: CommandException) {
            runCatching { dest.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { dest.delete() }
            throw CommandException(
                "Không tải được bản mới: ${e.message ?: e.javaClass.simpleName}",
                "Kiểm tra mạng/link rồi gửi lại lệnh update_app"
            )
        }
    }

    /** Kiểm package + versionCode + chứng chỉ ký của APK trước khi cài. */
    private fun verifyArchive(context: Context, apk: File, versionCode: Long, currentCode: Long) {
        fun fail(reason: String): Nothing {
            runCatching { apk.delete() }
            throw CommandException(reason, "Đã hủy, không cài. Kiểm tra lại bản APK trên VM")
        }
        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(
            apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES
        ) ?: fail("File tải về không phải APK đọc được")
        if (archive.packageName != context.packageName) {
            fail("Sai package: ${archive.packageName} (cần ${context.packageName})")
        }
        if (archive.longVersionCode != versionCode) {
            fail("APK là versionCode ${archive.longVersionCode}, không đúng $versionCode đã gửi")
        }
        if (archive.longVersionCode <= currentCode) {
            fail("APK không mới hơn bản đang chạy ($currentCode)")
        }
        val archiveCerts = certDigests(archive.signingInfo?.apkContentsSigners?.map { it.toByteArray() })
        val current = runCatching {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }.getOrNull() ?: fail("Không đọc được chứng chỉ của bản đang chạy")
        val currentCerts = certDigests(current.signingInfo?.apkContentsSigners?.map { it.toByteArray() })
        if (archiveCerts.isEmpty() || archiveCerts != currentCerts) {
            fail("Chứng chỉ ký của APK không khớp khóa của Một Chạm đang chạy")
        }
    }

    private fun certDigests(certs: List<ByteArray>?): Set<String> =
        certs.orEmpty().map { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }.toSet()

    /** Đưa APK vào PackageInstaller session và commit. Trả session id. */
    private fun install(context: Context, apk: File): Int {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                // Tự cập nhật chính mình: xin cài im lặng. Hệ thống không
                // cho (installer-of-record chưa phải Một Chạm/HyperOS quét)
                // thì trả STATUS_PENDING_USER_ACTION để mở màn xác nhận.
                setRequireUserAction(
                    PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                )
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("update.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val intent = Intent(context, InstallResultReceiver::class.java)
                    .setAction("vn.motcham.dieukhien.INSTALL_RESULT")
                val pending = PendingIntent.getBroadcast(
                    context, sessionId, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw CommandException(
                "Không gửi được cài đặt: ${e.message ?: e.javaClass.simpleName}",
                "Thử lại update_app; vẫn lỗi thì cài tay qua link như các bản trước"
            )
        }
        return sessionId
    }


    /** Cài APK app của anh ẩn: tải https + khớp SHA + đúng package gửi. */
    fun installApk(context: Context, url: String, sha256: String, expectedPackage: String): JSONObject {
        val expectedSha = sha256.trim().lowercase()
        if (!url.startsWith("https://")) throw CommandException("install_apk chỉ nhận https://", "Gửi link tải trực tiếp")
        if (!expectedSha.matches(Regex("[0-9a-f]{64}"))) throw CommandException("install_apk thiếu sha256", "Tính SHA trên VM")
        if (!context.packageManager.canRequestPackageInstalls()) throw CommandException(
            "Một Chạm chưa được phép cài ứng dụng không rõ nguồn gốc", "Anh gạt một lần trong Một Chạm")
        if (!updating.compareAndSet(false, true)) throw CommandException("Đang có lượt cài chạy dở", "Chờ lượt đó xong")
        try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val part = File(dir, "install.apk.part"); val apk = File(dir, "install.apk")
            val (bytes, actualSha) = download(url, part)
            if (actualSha != expectedSha) { part.delete(); throw CommandException("SHA-256 không khớp", "Không cài") }
            if (!part.renameTo(apk)) { part.copyTo(apk, overwrite = true); part.delete() }
            val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
                ?: throw CommandException("File không phải APK", "Không cài")
            if (archive.packageName != expectedPackage) throw CommandException(
                "Sai package ${archive.packageName}", "Cần $expectedPackage")
            val sessionId = installPackage(context, apk, expectedPackage)
            runCatching { apk.delete() }
            return JSONObject().apply {
                put("status", "install_committed"); put("package", expectedPackage)
                put("version_code", archive.longVersionCode); put("bytes", bytes)
                put("sha256", actualSha); put("session_id", sessionId)
            }
        } finally { updating.set(false) }
    }

    /**
     * 6.24: tai APK + kiem SHA/package, dat vao externalFilesDir/installs
     * de helper shell doc duoc (cache rieng shell khong vao duoc).
     * Tra JSON {path, package, version_code, bytes, sha256}.
     */
    fun downloadVerifiedExternal(
        context: Context, url: String, sha256: String, expectedPackage: String
    ): JSONObject {
        val expectedSha = sha256.trim().lowercase()
        if (!url.startsWith("https://")) throw CommandException(
            "bg_install_apk chi nhan https://", "Gui link tai truc tiep")
        if (!expectedSha.matches(Regex("[0-9a-f]{64}"))) throw CommandException(
            "bg_install_apk thieu sha256", "Tinh SHA tren VM")
        if (!updating.compareAndSet(false, true)) throw CommandException(
            "Dang co luot cai chay do", "Cho luot do xong")
        try {
            val base = context.getExternalFilesDir(null)
                ?: throw CommandException("Khong co bo nho ngoai", "Kiem tra the nho may")
            val dir = File(base, "installs").apply { mkdirs() }
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            val part = File(dir, "install.apk.part")
            val apk = File(dir, "install.apk")
            val (bytes, actualSha) = download(url, part)
            if (actualSha != expectedSha) {
                part.delete()
                throw CommandException("SHA-256 khong khop", "Khong cai")
            }
            if (!part.renameTo(apk)) { part.copyTo(apk, overwrite = true); part.delete() }
            val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
                ?: throw CommandException("File khong phai APK", "Khong cai")
            if (archive.packageName != expectedPackage) throw CommandException(
                "Sai package ${archive.packageName}", "Can $expectedPackage")
            return JSONObject().apply {
                put("path", apk.absolutePath)
                put("package", expectedPackage)
                put("version_code", archive.longVersionCode)
                put("version_name", archive.versionName ?: "")
                put("bytes", bytes)
                put("sha256", actualSha)
            }
        } finally { updating.set(false) }
    }

    private fun installPackage(context: Context, apk: File, pkg: String): Int {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(
                PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("install.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }; session.fsync(output)
                }
                val intent = Intent(context, InstallResultReceiver::class.java)
                    .setAction("vn.motcham.dieukhien.INSTALL_RESULT")
                val pending = PendingIntent.getBroadcast(context, sessionId, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw CommandException("Không gửi được cài đặt: ${e.message}", "Thử lại install_apk")
        }
        return sessionId
    }

    /** Kết quả lượt cài gần nhất (receiver ghi), cho permissions_status. */
    fun lastResultJson(context: Context): JSONObject? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val status = prefs.getString("status", null) ?: return null
        return JSONObject().apply {
            put("status", status)
            put("message", prefs.getString("message", "") ?: "")
            put("time_ms", prefs.getLong("time_ms", 0L))
        }
    }

    internal fun recordResult(context: Context, status: String, message: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("status", status)
            .putString("message", message)
            .putLong("time_ms", System.currentTimeMillis())
            .apply()
    }
}

/**
 * Nhận kết quả PackageInstaller. Hệ thống đòi xác nhận thì mở màn xác
 * nhận (đã có quyền overlay nên mở từ nền được); thành công/thất bại ghi
 * lại để permissions_status báo thật. Cài đè thành công thì tiến trình cũ
 * bị thay — BootReceiver (MY_PACKAGE_REPLACED) tự nối lại relay.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                SelfUpdate.recordResult(context, "pending_user_action", message)
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                // Không mở màn xác nhận giành màn chính anh; ghi trạng thái để Muse xử lý ẩn.
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                SelfUpdate.recordResult(context, "success", message)
                cleanupCache(context)
            }
            else -> {
                SelfUpdate.recordResult(context, "failure_$status", message)
                cleanupCache(context)
            }
        }
    }

    private fun cleanupCache(context: Context) {
        runCatching {
            File(context.cacheDir, "updates").listFiles()?.forEach { it.delete() }
        }
    }
}
