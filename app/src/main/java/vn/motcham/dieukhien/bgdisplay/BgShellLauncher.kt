package vn.motcham.dieukhien.bgdisplay

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.view.Surface
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Bootstrap tiến trình phụ shell.
 *
 * App thường KHÔNG tự sinh được tiến trình uid shell — đó là ranh giới
 * bảo mật của Android, không phải thiếu code. Coordinator phải cấp một
 * [BgShellLauncher] chạy lệnh bootstrap bằng danh tính shell, theo một
 * trong hai đường đã có cơ chế chứng minh:
 *  1. Gỡ lỗi không dây (wireless debugging) đã ghép nối: app nói chuyện
 *     với adbd qua kênh exec: và GIỮ pipe stdin/stdout hai chiều
 *     (đường Mika dùng). Transport = stdio.
 *  2. Lệnh shell một lần (vd qua máy chủ Một Chạm/ADB): helper tự trao
 *     Binder về app qua ContentProvider rồi sống độc lập với pipe.
 *     Transport = binder, coordinator phải khai báo [BgHandoffProvider]
 *     trong AndroidManifest.
 * [ProcessBgShellLauncher] chỉ dùng khi chính tiến trình gọi đã là shell
 * (máy giả lập/dev); chạy trong app thường sẽ bị helper từ chối vì
 * uid != 2000 — đó là hành vi đúng, không phải lỗi.
 */
interface BgShellLauncher {
    /**
     * Khởi động helper, ghi [secretWire] thành dòng đầu tiên của stdin
     * của nó (không kèm gì khác), rồi trả transport đã sẵn sàng bắt tay.
     * Ném [BgException] nếu không khởi động được.
     */
    fun launch(spec: BgBootstrapSpec, secretWire: String): BgHelperTransport

    /** Tên đường bootstrap để báo trong status (vd "wireless_adb", "binder_handoff"). */
    val launcherName: String
}

/** Kênh lệnh tới helper sau bootstrap. Mọi request đều có deadline cứng. */
interface BgHelperTransport {
    /** Đọc/kiểm chứng hello của helper; trả JSON hello (uid, pid, sdk...). */
    fun awaitHello(secret: ByteArray, nonce: String, deadlineMs: Long): JSONObject

    /** Gửi một payload lệnh, chờ phản hồi cùng seq tới deadline. */
    fun request(secret: ByteArray, payload: JSONObject, deadlineMs: Long): JSONObject

    /**
     * Trao Surface encoder H.264 (tiến trình app) cho helper gắn vào
     * VirtualDisplay của nó; surface=null là gỡ, trả VD về ImageReader.
     * Chỉ transport Binder parcel được Surface — stdio JSON không có
     * đường này, báo rõ thay vì giả vờ stream được.
     */
    fun attachSurface(
        secret: ByteArray, payload: JSONObject, surface: Surface?, deadlineMs: Long
    ): JSONObject = throw BgException(
        "SURFACE_TRANSPORT_UNSUPPORTED",
        "Transport $transportName không trao được Surface encoder cho helper",
        "Xem trực tiếp màn hình ảo cần transport binder; bg_release {stop_helper:true} " +
            "rồi bg_open_app lại để bootstrap qua Binder"
    )

    fun isAlive(): Boolean
    fun close()
    val transportName: String
}

/** Thông số bootstrap không nhạy cảm (đi trên argv được). Bí mật không nằm ở đây. */
data class BgBootstrapSpec(
    val packageName: String,
    val uid: Int,
    val certSha256Hex: String,
    val nonce: String,
    val apkPath: String,
    val transport: String, // "stdio" | "binder"
    val handoffAuthority: String? = null,
    val allowNonShell: Boolean = false
) {
    /** Dòng lệnh shell chạy helper bằng app_process từ chính APK. */
    fun shellCommand(): String {
        val args = ArrayList<String>()
        args.add("CLASSPATH=" + shellQuote(apkPath))
        args.add("app_process")
        args.add("/system/bin")
        args.add("--nice-name=" + shellQuote("$packageName:bgdisplay"))
        args.add(HELPER_MAIN_CLASS)
        args.add("--package=" + shellQuote(packageName))
        args.add("--uid=$uid")
        args.add("--cert=" + shellQuote(certSha256Hex))
        args.add("--nonce=" + shellQuote(nonce))
        args.add("--transport=" + shellQuote(transport))
        handoffAuthority?.let { args.add("--handoff=" + shellQuote(it)) }
        if (allowNonShell) args.add("--allow-non-shell")
        return args.joinToString(" ")
    }

    companion object {
        const val HELPER_MAIN_CLASS =
            "vn.motcham.dieukhien.bgdisplay.BgHelperMain"

        fun shellQuote(s: String): String =
            "'" + s.replace("'", "'\\''") + "'"

        /** Dựng spec từ context app: package/uid/chứng chỉ/APK của chính Một Chạm. */
        fun fromContext(
            context: Context,
            nonce: String,
            transport: String,
            handoffAuthority: String? = null,
            allowNonShell: Boolean = false
        ): BgBootstrapSpec {
            val pkg = context.packageName
            return BgBootstrapSpec(
                packageName = pkg,
                uid = Process.myUid(),
                certSha256Hex = signingCertSha256Hex(context, pkg)
                    ?: throw BgException(
                        "CERT_UNAVAILABLE",
                        "Không đọc được chứng chỉ ký của chính app để helper kiểm chứng",
                        "Kiểm tra bản APK đã ký chưa; helper sẽ từ chối chạy nếu thiếu dấu vân chứng chỉ"
                    ),
                nonce = nonce,
                apkPath = context.applicationInfo.sourceDir,
                transport = transport,
                handoffAuthority = handoffAuthority,
                allowNonShell = allowNonShell
            )
        }

        /** SHA-256 hex của chứng chỉ ký đầu tiên của package, null nếu không đọc được. */
        fun signingCertSha256Hex(context: Context, pkg: String): String? {
            return try {
                val pm = context.packageManager
                val info = if (Build.VERSION.SDK_INT >= 28) {
                    pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                }
                val certBytes: ByteArray? = if (Build.VERSION.SDK_INT >= 28) {
                    val signing = info.signingInfo
                    val signers = if (signing?.hasMultipleSigners() == true) {
                        signing.apkContentsSigners
                    } else {
                        signing?.signingCertificateHistory
                    }
                    signers?.firstOrNull()?.toByteArray()
                } else {
                    @Suppress("DEPRECATION")
                    info.signatures?.firstOrNull()?.toByteArray()
                }
                certBytes?.let {
                    MessageDigest.getInstance("SHA-256").digest(it)
                        .joinToString("") { b -> "%02x".format(b) }
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}

/**
 * Transport stdio: JSON từng dòng trên stdin/stdout của helper.
 * Luồng đọc riêng đẩy dòng vào hàng đợi để request có deadline thật
 * (pipe không có socket timeout) và phát hiện EOF = helper đã chết.
 */
class StdioBgHelperTransport(
    private val writer: BufferedWriter,
    reader: BufferedReader,
    private val onClose: () -> Unit = {}
) : BgHelperTransport {

    override val transportName = "stdio"

    private val lines = LinkedBlockingQueue<String>()
    @Volatile private var eof = false
    @Volatile private var closed = false
    private val seqGuard = SeqGuard()

    private val readerThread = Thread({
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isNotBlank()) lines.put(line)
            }
        } catch (e: Exception) {
            // Pipe vỡ = helper chết; EOF ở dưới xử lý thống nhất.
        } finally {
            eof = true
            lines.put(EOF_SENTINEL)
        }
    }, "motcham-bg-stdio-reader").apply { isDaemon = true; start() }

    override fun awaitHello(secret: ByteArray, nonce: String, deadlineMs: Long): JSONObject {
        val line = nextLine(deadlineMs)
            ?: throw BgException(
                "HELPER_NO_HELLO",
                "Helper shell không gửi hello trong ${deadlineMs}ms",
                "Kiểm tra bootstrap: lệnh app_process có chạy bằng uid shell không, " +
                    "CLASSPATH có trỏ đúng base.apk không"
            )
        val hello = try {
            JSONObject(line)
        } catch (e: Exception) {
            throw BgException("HELPER_BAD_HELLO", "Hello của helper không phải JSON: ${line.take(120)}")
        }
        val proof = hello.optString("proof", "")
        if (!BgProtocol.constantTimeEquals(proof, BgProtocol.helloProof(secret, nonce))) {
            throw BgException(
                "HELPER_PROOF_MISMATCH",
                "Hello không chứng minh được bí mật một lần — từ chối tin kênh này",
                "Có thể helper cũ/phiên khác đang giữ pipe; release rồi bootstrap lại"
            )
        }
        if (hello.optInt("protocol", -1) != BgProtocol.VERSION) {
            throw BgException(
                "HELPER_PROTOCOL_MISMATCH",
                "Helper protocol=${hello.optInt("protocol", -1)}, app cần ${BgProtocol.VERSION}",
                "Helper chạy từ APK cũ; cài đè bản mới rồi bootstrap lại"
            )
        }
        return hello
    }

    override fun request(secret: ByteArray, payload: JSONObject, deadlineMs: Long): JSONObject {
        if (closed || eof) throw helperDead()
        val wantSeq = payload.optLong("seq", -1)
        synchronized(writer) {
            try {
                writer.write(BgProtocol.seal(secret, payload))
                writer.newLine()
                writer.flush()
            } catch (e: Exception) {
                throw helperDead(e)
            }
        }
        val deadline = System.currentTimeMillis() + deadlineMs
        while (true) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) {
                throw BgException(
                    "HELPER_TIMEOUT",
                    "Helper không trả lời lệnh ${payload.optString("cmd")} trong ${deadlineMs}ms",
                    "bg_status để xem health; nếu helper treo, bg_release {stop_helper:true} rồi mở lại"
                )
            }
            val line = nextLine(remain) ?: throw BgException(
                "HELPER_TIMEOUT",
                "Helper không trả lời lệnh ${payload.optString("cmd")} trong ${deadlineMs}ms",
                "bg_status để xem health; nếu helper treo, bg_release {stop_helper:true} rồi mở lại"
            )
            val resp = BgProtocol.open(secret, line)
                ?: throw BgException(
                    "HELPER_BAD_MAC",
                    "Phản hồi helper sai MAC — kênh có thể bị chèn dòng, đã hủy phiên",
                    "bg_release {stop_helper:true} rồi bootstrap lại phiên mới"
                )
            val seq = resp.optLong("seq", -1)
            if (seq != wantSeq) {
                // Phản hồi lệch seq (đến muộn của lệnh trước đã timeout): bỏ, chờ tiếp.
                if (!seqGuard.accept(seq)) continue
                continue
            }
            seqGuard.accept(seq)
            return resp
        }
    }

    private fun nextLine(timeoutMs: Long): String? {
        val line = lines.poll(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            ?: return null
        if (line === EOF_SENTINEL) throw helperDead()
        return line
    }

    private fun helperDead(cause: Exception? = null): BgException = BgException(
        "HELPER_DEAD",
        "Tiến trình helper shell đã chết/đóng pipe" +
            (cause?.message?.let { ": $it" } ?: ""),
        "bg_status xem trạng thái, rồi bg_open_app để bootstrap lại; " +
            "display cũ đã bị hệ thống gỡ cùng helper"
    )

    override fun attachSurface(
        secret: ByteArray, payload: JSONObject, surface: Surface?, deadlineMs: Long
    ): JSONObject {
        if (surface == null) return request(secret, payload, deadlineMs)
        // Stdio JSON không parcel được Surface: để Surface ở registry,
        // helper kéo qua ContentProvider bằng proof một lần (nonce
        // trong args đã đi qua phong bì MAC).
        val nonce = payload.optJSONObject("args")?.optString("surface_nonce").orEmpty()
        if (nonce.isEmpty()) throw BgException(
            "SURFACE_NONCE_MISSING", "Thiếu surface_nonce để helper kéo Surface",
            "live_stop rồi live_start lại"
        )
        LiveSurfaceRegistry.expect(nonce, secret, surface)
        try {
            return request(secret, payload, deadlineMs)
        } finally {
            LiveSurfaceRegistry.clear()
        }
    }

    override fun isAlive(): Boolean = !closed && !eof

    override fun close() {
        if (closed) return
        closed = true
        // Đóng stdin là tín hiệu dọn dẹp chính: helper thấy EOF sẽ
        // release display rồi thoát, kể cả khi app bị giết ngay sau đó.
        runCatching { synchronized(writer) { writer.close() } }
        runCatching { onClose() }
    }

    private companion object {
        const val EOF_SENTINEL = "\u0000EOF"
    }
}

/**
 * Launcher bằng Process cục bộ. CHỈ đúng khi tiến trình gọi đã mang
 * danh tính shell (dev/emulator). Trong app thường helper sẽ tự từ chối
 * vì uid != 2000 — coordinator không được dùng đường này làm bootstrap
 * sản xuất và tưởng là đã có shell.
 */
class ProcessBgShellLauncher : BgShellLauncher {
    override val launcherName = "process_local"

    override fun launch(spec: BgBootstrapSpec, secretWire: String): BgHelperTransport {
        val process = try {
            Runtime.getRuntime().exec(arrayOf("sh", "-c", spec.shellCommand()))
        } catch (e: Exception) {
            throw BgException(
                "BOOTSTRAP_FAILED",
                "Không chạy được lệnh bootstrap helper: ${e.message}",
                "Kiểm tra app_process có trên máy và CLASSPATH trỏ đúng APK"
            )
        }
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        // stderr của helper: nuốt vào log để không đầy pipe làm helper treo.
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8))
                    .forEachLine { android.util.Log.w(BG_TAG, "helper-stderr: $it") }
            }
        }, "motcham-bg-stderr").apply { isDaemon = true; start() }

        synchronized(writer) {
            writer.write(secretWire)
            writer.newLine()
            writer.flush()
        }
        return StdioBgHelperTransport(writer, reader) {
            runCatching { process.destroy() }
        }
    }
}
