package vn.motcham.dieukhien.bgdisplay

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Điểm vào tiến trình phụ shell, chạy bằng:
 *   CLASSPATH=<base.apk> app_process /system/bin \
 *     --nice-name=<pkg>:bgdisplay vn.motcham.dieukhien.bgdisplay.BgHelperMain \
 *     --package=<pkg> --uid=<uid app> --cert=<sha256 hex> --nonce=<nonce> \
 *     --transport=stdio|binder [--handoff=<authority>] [--allow-non-shell]
 * Dòng đầu tiên của stdin là bí mật một lần (base64). Bí mật không bao
 * giờ nằm trên argv và không bao giờ được ghi log.
 *
 * Mã thoát: 0 sạch (EOF/watchdog/shutdown), 2 tham số/danh tính sai,
 * 3 kiểm chứng app chủ thất bại, 4 trao Binder thất bại.
 */
object BgHelperMain {

    @JvmStatic
    fun main(args: Array<String>) {
        val opts = parseArgs(args)
        val ownerPackage = opts["package"] ?: fail(2, "thiếu --package")
        val ownerUid = opts["uid"]?.toIntOrNull() ?: fail(2, "thiếu/sai --uid")
        val expectedCert = opts["cert"]?.lowercase() ?: fail(2, "thiếu --cert")
        val nonce = opts["nonce"] ?: fail(2, "thiếu --nonce")
        val transport = opts["transport"] ?: "stdio"
        val allowNonShell = opts.containsKey("allow-non-shell")

        // Danh tính shell là điều kiện của ADD_TRUSTED_DISPLAY. Root (uid 0)
        // cũng bị từ chối: Binder nhận diện theo uid lúc mở /dev/binder,
        // DisplayManager kiểm packageName khớp uid chủ — root không có
        // package khớp nên tạo display tin cậy sẽ vỡ khó hiểu (bài học Mika).
        val myUid = Process.myUid()
        if (myUid != BgHandoffProvider.SHELL_UID && !allowNonShell) {
            fail(
                2,
                "helper phải chạy uid shell 2000, hiện tại uid=$myUid. " +
                    "Bootstrap phải qua ADB/gỡ lỗi không dây, không phải từ app thường"
            )
        }

        if (Looper.myLooper() == null) Looper.prepareMainLooper()

        val secret = readSecretFromStdin()
            ?: fail(3, "không nhận được bí mật một lần qua stdin trong 15 giây")

        verifyOwner(ownerPackage, ownerUid, expectedCert)

        val engine = BgHelperEngine(ownerPackage, ownerUid).apply {
            livePullSecret = secret
            livePullAuthority = opts["handoff"] ?: BgHandoffProvider.AUTHORITY
        }
        startWatchdog(engine)

        val hello = JSONObject().apply {
            put("hello", true)
            put("protocol", BgProtocol.VERSION)
            put("proof", BgProtocol.helloProof(secret, nonce))
            put("uid", myUid)
            put("pid", Process.myPid())
            put("sdk", Build.VERSION.SDK_INT)
            put("transport", transport)
            put("owner_package", ownerPackage)
        }

        when (transport) {
            "stdio" -> runStdio(engine, secret, hello)
            "binder" -> runBinder(engine, secret, nonce, hello, opts["handoff"])
            else -> fail(2, "transport \"$transport\" không hợp lệ (stdio|binder)")
        }
    }

    /** Vòng stdio: hello một dòng, rồi request/response phong bì MAC từng dòng tới EOF. */
    private fun runStdio(engine: BgHelperEngine, secret: ByteArray, hello: JSONObject) {
        val out = System.out.bufferedWriter(Charsets.UTF_8)
        synchronized(out) {
            out.write(hello.toString())
            out.newLine()
            out.flush()
        }
        val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        val seqGuard = SeqGuard()
        try {
            while (true) {
                val line = reader.readLine() ?: break // EOF: app/launcher đã đóng -> tự dọn
                if (line.isBlank()) continue
                val payload = BgProtocol.open(secret, line)
                if (payload == null) {
                    Log.w(BG_TAG, "stdio request sai MAC, bỏ dòng")
                    continue
                }
                val seq = payload.optLong("seq", -1)
                val response = if (!seqGuard.accept(seq)) {
                    JSONObject().apply {
                        put("seq", seq); put("ok", false)
                        put("error_code", "SEQ_REPLAY")
                        put("error", "seq $seq lặp/lùi, từ chối phát lại")
                    }
                } else {
                    try {
                        val result = engine.handle(
                            payload.optString("cmd", ""),
                            payload.optJSONObject("args") ?: JSONObject()
                        )
                        JSONObject().apply {
                            put("seq", seq); put("ok", true); put("result", result)
                        }
                    } catch (e: BgException) {
                        JSONObject().apply {
                            put("seq", seq); put("ok", false)
                            put("error_code", e.errorCode)
                            put("error", e.message)
                            e.suggestion?.let { put("suggestion", it) }
                        }
                    }
                }
                synchronized(out) {
                    out.write(BgProtocol.seal(secret, response))
                    out.newLine()
                    out.flush()
                }
                if (engine.shutdownRequested) break
            }
        } catch (e: Exception) {
            Log.w(BG_TAG, "vòng stdio kết thúc vì lỗi", e)
        } finally {
            engine.cleanup()
        }
        exitProcess(0)
    }

    /** Vòng Binder: trao Binder về app, linkToDeath app, rồi sống theo Looper + watchdog. */
    private fun runBinder(
        engine: BgHelperEngine,
        secret: ByteArray,
        nonce: String,
        hello: JSONObject,
        authority: String?
    ) {
        val auth = authority ?: BgHandoffProvider.AUTHORITY
        val binder = BgHelperBinder(engine, secret, engine.ownerUid)
        val extras = Bundle().apply {
            putBinder(BgHandoffProvider.EXTRA_BINDER, binder)
            putString(BgHandoffProvider.EXTRA_PROOF, BgProtocol.handoffProof(secret, nonce))
            putString(BgHandoffProvider.EXTRA_NONCE, nonce)
            putString(BgHandoffProvider.EXTRA_HELLO, hello.toString())
        }
        val appBinder = BgHandoffSender.send(auth, engine.ownerPackage, engine.ownerUid, extras)
            ?: fail(
                4,
                "trao Binder qua ContentProvider $auth thất bại — kiểm tra " +
                    "manifest đã khai báo BgHandoffProvider exported chưa"
            )
        // App chết -> dọn display + thoát. Đây là đường tự dọn của kênh
        // Binder, tương đương EOF của kênh stdio.
        runCatching {
            appBinder.linkToDeath(object : IBinder.DeathRecipient {
                override fun binderDied() {
                    Log.w(BG_TAG, "app chủ đã chết, helper tự dọn")
                    engine.cleanup()
                    exitProcess(0)
                }
            }, 0)
        }.onFailure {
            Log.w(BG_TAG, "linkToDeath app binder lỗi, chỉ còn watchdog idle", it)
        }
        Log.i(BG_TAG, "helper binder sẵn sàng, authority=$auth")
        Looper.loop()
        engine.cleanup()
        exitProcess(0)
    }

    /**
     * Watchdog: app không heartbeat/lệnh quá idle timeout, hoặc display
     * quá tuổi thọ, thì release + thoát. Chạy cả khi vòng chính đang
     * chặn ở readLine/Looper.
     */
    private fun startWatchdog(engine: BgHelperEngine) {
        Thread({
            while (true) {
                Thread.sleep(5_000)
                val reason = engine.expiredReason()
                if (reason != null) {
                    Log.w(BG_TAG, "watchdog dọn helper: $reason")
                    engine.cleanup()
                    exitProcess(0)
                }
                if (engine.shutdownRequested) {
                    engine.cleanup()
                    exitProcess(0)
                }
            }
        }, "motcham-bg-watchdog").apply { isDaemon = true; start() }
    }

    /** Đọc bí mật dòng đầu stdin, có deadline 15s để helper không treo mồ côi. */
    private fun readSecretFromStdin(): ByteArray? {
        val queue = LinkedBlockingQueue<String>()
        Thread({
            runCatching {
                // Đọc từng byte, không đệm: BufferedReader có thể nuốt
                // luôn dòng lệnh đầu tiên vào bộ đệm của nó và vòng stdio
                // sau đó không bao giờ thấy dòng đó.
                val bytes = java.io.ByteArrayOutputStream()
                while (true) {
                    val b = System.`in`.read()
                    if (b < 0 || b == '\n'.code) break
                    if (b != '\r'.code) bytes.write(b)
                    if (bytes.size() > 4096) break
                }
                queue.put(bytes.toString(Charsets.UTF_8.name()))
            }.onFailure { queue.put("") }
        }, "motcham-bg-secret-reader").apply { isDaemon = true; start() }
        val line = queue.poll(15, TimeUnit.SECONDS) ?: return null
        return BgProtocol.secretFromWire(line)
    }

    /**
     * Kiểm chứng app chủ: package tồn tại, uid khớp, chứng chỉ ký khớp
     * dấu vân app tự khai. Helper chỉ phục vụ đúng bản Một Chạm đã
     * bootstrap nó, không phục vụ app khác mượn danh.
     */
    private fun verifyOwner(pkg: String, expectedUid: Int, expectedCertHex: String) {
        val context: Context = try {
            HiddenApi.shellContext()
        } catch (e: Exception) {
            fail(3, "không lấy được system context để kiểm chứng: ${e.message}")
        }
        val pm = context.packageManager
        val info = try {
            if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
            }
        } catch (e: PackageManager.NameNotFoundException) {
            fail(3, "package chủ $pkg không tồn tại trên máy")
        }
        val actualUid = info.applicationInfo?.uid ?: -1
        if (actualUid != expectedUid) {
            fail(3, "uid chủ không khớp: khai $expectedUid, thật $actualUid")
        }
        val certs: List<ByteArray> = if (Build.VERSION.SDK_INT >= 28) {
            val signing = info.signingInfo
            val signers = if (signing?.hasMultipleSigners() == true) {
                signing.apkContentsSigners
            } else {
                signing?.signingCertificateHistory
            }
            signers?.map { it.toByteArray() }.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }.orEmpty()
        }
        val digests = certs.map {
            MessageDigest.getInstance("SHA-256").digest(it)
                .joinToString("") { b -> "%02x".format(b) }
        }
        if (digests.none { BgProtocol.constantTimeEquals(it, expectedCertHex) }) {
            fail(3, "chứng chỉ ký của $pkg không khớp dấu vân bootstrap")
        }
        Log.i(BG_TAG, "kiểm chứng app chủ đạt: $pkg uid=$actualUid")
    }

    private fun parseArgs(args: Array<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (arg in args) {
            if (!arg.startsWith("--")) continue
            val body = arg.removePrefix("--")
            val eq = body.indexOf('=')
            if (eq >= 0) out[body.substring(0, eq)] = body.substring(eq + 1)
            else out[body] = "true"
        }
        return out
    }

    private fun fail(code: Int, message: String): Nothing {
        System.err.println("MotChamBg helper: $message")
        Log.e(BG_TAG, "helper thoát mã $code: $message")
        exitProcess(code)
    }
}
