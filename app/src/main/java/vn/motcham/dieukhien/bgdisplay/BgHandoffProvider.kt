package vn.motcham.dieukhien.bgdisplay

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.content.pm.ProviderInfo
import android.util.Log
import android.view.Surface
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Đường dự phòng khi bootstrap không giữ được pipe stdin/stdout:
 * helper shell trao Binder của nó về app qua ContentProvider
 * (cơ chế Shizuku đã chứng minh), app gọi lệnh qua Binder transact.
 *
 * Coordinator phải khai báo trong AndroidManifest (module này không tự
 * sửa manifest):
 *   <provider
 *       android:name=".bgdisplay.BgHandoffProvider"
 *       android:authorities="com.wangzan101.mika.bgdisplay"
 *       android:exported="true" />
 * Exported là bắt buộc để tiến trình shell gọi tới, nhưng call() chỉ
 * chấp nhận khi ĐỦ ba điều kiện: uid gọi = 2000 (shell), có phiên đang
 * chờ trao tay, và proof HMAC khớp bí mật một lần của phiên đó.
 * App khác gọi vào chỉ nhận null.
 */
class BgHandoffProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (extras == null) return null
        if (method == METHOD_LIVE_SURFACE) {
            // Helper (uid shell) kéo Surface encoder khi transport stdio
            // không parcel được: proof HMAC một lần như handoff.
            // Mika không có đường kéo này (app đẩy Surface qua Binder
            // helper); đây là dự phòng stdio, giữ cùng cổng uid+HMAC.
            val uid = Binder.getCallingUid()
            if (uid != SHELL_UID) {
                Log.w(BG_TAG, "live surface từ chối uid=$uid (không phải shell)")
                return null
            }
            val proof = extras.getString(EXTRA_PROOF)
            val nonce = extras.getString(EXTRA_NONCE)
            if (proof == null || nonce == null) {
                Log.w(BG_TAG, "live surface thiếu proof/nonce")
                return null
            }
            val surface = LiveSurfaceRegistry.take(nonce, proof)
            if (surface == null) {
                Log.w(BG_TAG, "live surface từ chối: ${LiveSurfaceRegistry.lastReject}")
                return null
            }
            if (!surface.isValid) {
                Log.w(BG_TAG, "live surface đã hết hạn (isValid=false)")
                return null
            }
            Log.i(BG_TAG, "live surface trao cho helper shell uid=$uid")
            return Bundle().apply { putParcelable(EXTRA_SURFACE, surface) }
        }
        if (method != METHOD_HANDOFF) return null
        val callingUid = Binder.getCallingUid()
        if (callingUid != SHELL_UID) {
            Log.w(BG_TAG, "handoff từ chối uid=$callingUid (không phải shell)")
            return null
        }
        val proof = extras.getString(EXTRA_PROOF) ?: return null
        val nonce = extras.getString(EXTRA_NONCE) ?: return null
        // Bundle.putBinder/getBinder như Mika HelperProcess: Binder đi
        // thẳng trong Bundle, không bọc Parcelable tự chế (classloader
        // phía helper app_process không nạp được lớp của app khi
        // unparcel Bundle trả về -> BadParcelable, handoff chết lặng).
        val binder = extras.getBinder(EXTRA_BINDER) ?: run {
            Log.w(BG_TAG, "handoff thiếu binder trong extras")
            return null
        }
        val helloJson = extras.getString(EXTRA_HELLO)
        val accepted = BgHandoffRegistry.accept(nonce, proof, binder, helloJson)
        if (!accepted) {
            Log.w(BG_TAG, "handoff từ chối: không có phiên chờ hoặc proof sai")
            return null
        }
        // Trả Binder "app còn sống": helper linkToDeath vào đây, app chết
        // là helper tự release display rồi thoát, không mồ côi.
        return Bundle().apply {
            putBinder(EXTRA_APP_BINDER, BgHandoffRegistry.appAliveBinder)
        }
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY = "com.wangzan101.mika.bgdisplay"
        const val METHOD_HANDOFF = "motcham_bg_handoff"
        const val METHOD_LIVE_SURFACE = "motcham_live_surface"
        const val EXTRA_SURFACE = "surface"
        const val EXTRA_BINDER = "binder"
        const val EXTRA_APP_BINDER = "app_binder"
        const val EXTRA_PROOF = "proof"
        const val EXTRA_NONCE = "nonce"
        const val EXTRA_HELLO = "hello"
        const val SHELL_UID = 2000
    }
}

/** Phiên chờ trao tay phía app: một phiên tại một thời điểm, proof dùng một lần. */
object BgHandoffRegistry {
    private data class Expectation(val nonce: String, val secret: ByteArray)
    data class Received(val binder: IBinder, val hello: JSONObject?)

    @Volatile private var expectation: Expectation? = null
    private val receivedQueue = LinkedBlockingQueue<Received>()

    /** Binder rỗng đại diện tiến trình app; chết theo app. */
    val appAliveBinder: IBinder = Binder()

    fun expect(nonce: String, secret: ByteArray) {
        receivedQueue.clear()
        expectation = Expectation(nonce, secret)
    }

    fun cancel() {
        expectation = null
    }

    fun accept(nonce: String, proof: String, binder: IBinder, helloJson: String?): Boolean {
        val exp = expectation ?: return false
        if (exp.nonce != nonce) return false
        val expectedProof = BgProtocol.handoffProof(exp.secret, exp.nonce)
        if (!BgProtocol.constantTimeEquals(proof, expectedProof)) return false
        expectation = null // proof một lần: dùng xong là hủy
        val hello = helloJson?.let { runCatching { JSONObject(it) }.getOrNull() }
        receivedQueue.put(Received(binder, hello))
        return true
    }

    fun awaitReceived(deadlineMs: Long): Received? =
        receivedQueue.poll(deadlineMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
}

/** Surface encoder chờ helper kéo qua provider (đường stdio), proof một lần. */
object LiveSurfaceRegistry {
    private var nonce: String? = null
    private var secret: ByteArray? = null
    private var surface: Surface? = null
    private var expectAtMs: Long = 0L

    /** Lý do từ chối lần kéo gần nhất, để log/báo lỗi không còn chết lặng. */
    @Volatile var lastReject: String = "chưa có phiên chờ"
        private set

    @Synchronized fun expect(nonce: String, secret: ByteArray, surface: Surface) {
        this.nonce = nonce; this.secret = secret; this.surface = surface
        expectAtMs = android.os.SystemClock.elapsedRealtime()
        lastReject = "đang chờ helper kéo"
    }
    @Synchronized fun take(nonce: String, proof: String): Surface? {
        val sec = secret ?: run { lastReject = "không có phiên chờ (expect chưa gọi/đã bị clear)"; return null }
        if (android.os.SystemClock.elapsedRealtime() - expectAtMs > EXPECT_TTL_MS) {
            lastReject = "phiên chờ quá hạn ${EXPECT_TTL_MS}ms"
            clearLocked()
            return null
        }
        if (this.nonce != nonce) { lastReject = "nonce không khớp phiên chờ"; return null }
        if (!BgProtocol.constantTimeEquals(proof, BgProtocol.handoffProof(sec, nonce))) {
            lastReject = "proof HMAC không khớp"
            return null
        }
        val out = surface
        clearLocked()
        lastReject = "đã trao"
        return out
    }
    @Synchronized fun clear() = clearLocked()
    private fun clearLocked() { nonce = null; secret = null; surface = null; expectAtMs = 0L }
    private const val EXPECT_TTL_MS = 15_000L
}

/**
 * Launcher cho bootstrap một lần + trao Binder: coordinator cấp hàm chạy
 * lệnh shell một lần (ghi secretWire vào stdin của helper rồi đóng),
 * launcher này chờ Binder trao về và trả transport.
 */
class BinderHandoffLauncher(
    private val oneShotShell: (spec: BgBootstrapSpec, secretWire: String) -> Unit
) : BgShellLauncher {
    override val launcherName = "binder_handoff"

    override fun launch(spec: BgBootstrapSpec, secretWire: String): BgHelperTransport {
        val secret = BgProtocol.secretFromWire(secretWire)
            ?: throw BgException("BAD_SECRET", "Bí mật bootstrap không hợp lệ")
        BgHandoffRegistry.expect(spec.nonce, secret)
        try {
            oneShotShell(spec, secretWire)
        } catch (e: Exception) {
            BgHandoffRegistry.cancel()
            if (e is BgException) throw e
            throw BgException(
                "BOOTSTRAP_FAILED",
                "Chạy lệnh bootstrap shell một lần thất bại: ${e.message}",
                "Kiểm tra kênh shell của coordinator còn sống không"
            )
        }
        val received = BgHandoffRegistry.awaitReceived(HANDOFF_DEADLINE_MS)
            ?: run {
                BgHandoffRegistry.cancel()
                throw BgException(
                    "HANDOFF_TIMEOUT",
                    "Helper không trao Binder về trong ${HANDOFF_DEADLINE_MS}ms",
                    "Kiểm tra AndroidManifest đã khai báo BgHandoffProvider với " +
                        "authority ${BgHandoffProvider.AUTHORITY} chưa, và helper có uid shell không"
                )
            }
        return BinderBgHelperTransport(received.binder, received.hello)
    }

    private companion object {
        const val HANDOFF_DEADLINE_MS = 15_000L
    }
}

/** Transport Binder: mỗi request một transact đồng bộ, vẫn phong bì MAC như stdio. */
class BinderBgHelperTransport(
    private val binder: IBinder,
    private val hello: JSONObject?
) : BgHelperTransport {

    override val transportName = "binder"
    @Volatile private var closed = false
    @Volatile private var dead = false

    private val deathRecipient = IBinder.DeathRecipient { dead = true }

    init {
        runCatching { binder.linkToDeath(deathRecipient, 0) }
            .onFailure { dead = true }
    }

    override fun awaitHello(secret: ByteArray, nonce: String, deadlineMs: Long): JSONObject {
        val h = hello ?: throw BgException(
            "HELPER_NO_HELLO", "Trao tay Binder không kèm hello của helper",
            "Bootstrap lại; nếu lặp lại, helper và app lệch phiên bản"
        )
        val proof = h.optString("proof", "")
        if (!BgProtocol.constantTimeEquals(proof, BgProtocol.helloProof(secret, nonce))) {
            throw BgException(
                "HELPER_PROOF_MISMATCH",
                "Hello qua Binder không chứng minh được bí mật một lần",
                "Bootstrap lại phiên mới"
            )
        }
        if (h.optInt("protocol", -1) != BgProtocol.VERSION) {
            throw BgException(
                "HELPER_PROTOCOL_MISMATCH",
                "Helper protocol=${h.optInt("protocol", -1)}, app cần ${BgProtocol.VERSION}",
                "Cài đè APK mới rồi bootstrap lại"
            )
        }
        return h
    }

    override fun request(secret: ByteArray, payload: JSONObject, deadlineMs: Long): JSONObject =
        transactEnvelope(BgHelperBinder.TRANSACTION_REQUEST, secret, payload, deadlineMs) { }

    override fun attachSurface(
        secret: ByteArray, payload: JSONObject, surface: Surface?, deadlineMs: Long
    ): JSONObject = transactEnvelope(
        BgHelperBinder.TRANSACTION_SURFACE, secret, payload, deadlineMs
    ) { data ->
        // Surface là Parcelable chứa BufferQueue: parcel qua Binder là
        // đường chuẩn (scrcpy/Shizuku), helper nhận đúng surface encoder.
        data.writeInt(if (surface != null) 1 else 0)
        if (surface != null) data.writeParcelable(surface, 0)
    }

    private fun transactEnvelope(
        code: Int, secret: ByteArray, payload: JSONObject, deadlineMs: Long,
        writeExtra: (Parcel) -> Unit
    ): JSONObject {
        if (closed || dead || !binder.isBinderAlive) {
            throw BgException(
                "HELPER_DEAD", "Binder helper đã chết",
                "bg_open_app để bootstrap lại; display cũ đã bị gỡ cùng helper"
            )
        }
        // Binder transact không có timeout thật: chạy trên luồng phụ và
        // chờ có deadline. Transact treo quá deadline thì đánh dấu kênh
        // hỏng (không dùng lại), luồng phụ là daemon nên không giữ app.
        val resultQueue = LinkedBlockingQueue<Pair<JSONObject?, Exception?>>()
        Thread({
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(BgHelperBinder.DESCRIPTOR)
                data.writeString(BgProtocol.seal(secret, payload))
                writeExtra(data)
                val ok = binder.transact(code, data, reply, 0)
                if (!ok) throw IllegalStateException("transact trả false")
                reply.readException()
                val line = reply.readString()
                    ?: throw IllegalStateException("reply rỗng")
                val resp = BgProtocol.open(secret, line)
                    ?: throw BgException(
                        "HELPER_BAD_MAC", "Phản hồi helper sai MAC",
                        "bg_release {stop_helper:true} rồi bootstrap lại"
                    )
                resultQueue.put(resp to null)
            } catch (e: Exception) {
                resultQueue.put(null to e)
            } finally {
                data.recycle()
                reply.recycle()
            }
        }, "motcham-bg-binder-request").apply { isDaemon = true; start() }

        val result = resultQueue.poll(deadlineMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            ?: run {
                dead = true
                throw BgException(
                    "HELPER_TIMEOUT",
                    "Helper không trả lời lệnh ${payload.optString("cmd")} trong ${deadlineMs}ms qua Binder",
                    "Kênh đã bị đánh dấu hỏng; bg_release {stop_helper:true} rồi bootstrap lại"
                )
            }
        val (resp, failure) = result
        if (resp != null) return resp
        val e = failure ?: IllegalStateException("không rõ")
        if (e is BgException) throw e
        dead = true
        throw BgException(
            "HELPER_DEAD",
            "Gọi Binder helper thất bại: ${e.javaClass.simpleName}: ${e.message}",
            "bg_open_app để bootstrap lại"
        )
    }

    override fun isAlive(): Boolean = !closed && !dead && binder.isBinderAlive

    override fun close() {
        closed = true
        runCatching { binder.unlinkToDeath(deathRecipient, 0) }
    }
}

/**
 * Binder phía helper. Chỉ chấp nhận uid của chính app Một Chạm
 * (kiểm bằng Binder.getCallingUid, không tin lời khai trong payload)
 * và phong bì MAC đúng bí mật phiên.
 *
 * 6.18: onTransact chạy trên thread binder KHÔNG có Looper, mà
 * createVirtualDisplay (và shellContext/systemMain) tự tạo Handler
 * theo thread gọi -> "Can't create handler inside thread binder:...
 * that has not called Looper.prepare()" ở mọi mức cờ (máy thật
 * 11:20 18/12). Nên engine.handle/attachSurface được đẩy lên main
 * Looper của helper (BgHelperMain đã prepareMainLooper + Looper.loop,
 * đúng cơ chế Mika HelperProcess chạy trên main thread), thread
 * binder chờ latch có timeout rõ theo từng lệnh. Parcel (Surface)
 * vẫn đọc ngay trên thread binder trước khi đẩy.
 */
class BgHelperBinder(
    private val engine: BgHelperEngine,
    private val secret: ByteArray,
    private val ownerUid: Int
) : Binder() {

    private val seqGuard = SeqGuard()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Chạy [block] trên main Looper helper, chờ kết quả có timeout. */
    private fun runOnMain(cmd: String, args: JSONObject, block: () -> JSONObject): JSONObject {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<JSONObject?>()
        val errorRef = AtomicReference<Throwable?>()
        val posted = mainHandler.post {
            try {
                resultRef.set(block())
            } catch (t: Throwable) {
                errorRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        val timeoutMs = bgMainDispatchTimeoutMs(cmd, args.optLong("deadline_ms", 0))
        if (!posted) throw BgException(
            "HELPER_MAIN_POST_FAILED",
            "Không đẩy được lệnh $cmd lên main Looper của helper (Looper đã thoát?)",
            "bg_release {stop_helper:true} rồi bg_open_app bootstrap lại"
        )
        val finished = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw BgException(
                "HELPER_MAIN_INTERRUPTED",
                "Thread binder bị ngắt khi chờ main Looper xử lý lệnh $cmd",
                "bg_status kiểm tra helper; lặp lại thì bg_release {stop_helper:true} rồi mở lại"
            )
        }
        if (!finished) throw BgException(
            "HELPER_MAIN_TIMEOUT",
            "Main Looper của helper không xử lý xong lệnh $cmd trong ${timeoutMs}ms " +
                "(thread binder chờ latch; lệnh có thể vẫn đang chạy trên main)",
            "bg_status xem last_error; nếu lặp lại, bg_release {stop_helper:true} rồi bootstrap lại"
        )
        errorRef.get()?.let { throw it }
        return resultRef.get()
            ?: throw BgException("HELPER_INTERNAL", "Helper main Looper trả kết quả rỗng cho lệnh $cmd")
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != TRANSACTION_REQUEST && code != TRANSACTION_SURFACE) {
            return super.onTransact(code, data, reply, flags)
        }
        if (Binder.getCallingUid() != ownerUid) {
            Log.w(BG_TAG, "binder request từ chối uid=${Binder.getCallingUid()}")
            return false
        }
        data.enforceInterface(DESCRIPTOR)
        val line = data.readString() ?: return false
        val payload = BgProtocol.open(secret, line) ?: run {
            Log.w(BG_TAG, "binder request sai MAC")
            return false
        }
        val seq = payload.optLong("seq", -1)
        val response: JSONObject = if (!seqGuard.accept(seq)) {
            JSONObject().apply {
                put("seq", seq); put("ok", false)
                put("error_code", "SEQ_REPLAY")
                put("error", "seq $seq lặp/lùi, từ chối phát lại")
            }
        } else {
            try {
                val args = payload.optJSONObject("args") ?: JSONObject()
                val cmd = payload.optString("cmd", "")
                val result = if (code == TRANSACTION_SURFACE) {
                    // Đọc Parcel ngay trên thread binder (Parcel không
                    // chuyển thread được), chỉ engine mới đẩy lên main.
                    val hasSurface = data.readInt() != 0
                    val surface: Surface? = if (!hasSurface) null
                    else if (android.os.Build.VERSION.SDK_INT >= 33) {
                        data.readParcelable(Surface::class.java.classLoader, Surface::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        data.readParcelable(Surface::class.java.classLoader)
                    }
                    runOnMain(cmd.ifEmpty { "attach_surface" }, args) {
                        engine.attachSurface(args, surface)
                    }
                } else {
                    runOnMain(cmd, args) { engine.handle(cmd, args) }
                }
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
            } catch (e: Exception) {
                // Không để lỗi lạ giết thread binder im lặng: trả mã rõ.
                Log.w(BG_TAG, "binder request lỗi lạ", e)
                JSONObject().apply {
                    put("seq", seq); put("ok", false)
                    put("error_code", "HELPER_INTERNAL")
                    put("error", "Helper lỗi ${e.javaClass.simpleName}: ${e.message}")
                    put("suggestion", "bg_status xem last_error; nếu lặp lại, bg_release {stop_helper:true} rồi mở lại")
                }
            }
        }
        reply?.writeNoException()
        reply?.writeString(BgProtocol.seal(secret, response))
        return true
    }

    companion object {
        const val DESCRIPTOR = "vn.motcham.dieukhien.bgdisplay.IBgHelper"
        const val TRANSACTION_REQUEST = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TRANSACTION_SURFACE = IBinder.FIRST_CALL_TRANSACTION + 2

    }
}

/**
 * Helper gọi ContentProvider của app, sao chép nguyên cơ chế Mika
 * (wangzan101/Mika, Apache-2.0, HelperProcess.deliver): ActivityManager
 * .getService() -> getContentProviderExternal(authority, userId,
 * token=Binder(), tag) -> kiểm holder.info đúng package/uid chủ ->
 * IContentProvider.call(AttributionSource(shell), authority, method,
 * null, extras) đúng chữ ký 5 tham số API 31+ -> cuối cùng
 * removeContentProviderExternalAsUser(authority, token, userId).
 * Bản cũ lệch Mika ở 4 chỗ làm handoff/kéo Surface chết lặng trên máy
 * thật: token=null, chọn method call() theo kiểu tham số mơ hồ,
 * removeContentProviderExternal sai tên/chữ ký, và mọi nhánh null đều
 * không ghi lastError nên SURFACE_PULL_FAILED không có lý do.
 * Mika chỉ dùng provider để trao Binder một lần; Surface sau đó app
 * đẩy thẳng qua Binder helper (createDisplay/resizeDisplay) — Một Chạm
 * tương đương là BinderBgHelperTransport.attachSurface. Đường kéo
 * Surface qua provider ở đây chỉ là dự phòng khi transport stdio.
 */
internal object BgHandoffSender {

    @Volatile var lastError: String? = null
        private set

    private const val PER_USER_RANGE = 100_000

    fun send(authority: String, ownerPackage: String, ownerUid: Int, extras: Bundle): IBinder? {
        val reply = callRemote(authority, ownerPackage, ownerUid, BgHandoffProvider.METHOD_HANDOFF, extras)
            ?: return null
        val binder = reply.getBinder(BgHandoffProvider.EXTRA_APP_BINDER)
        if (binder == null) lastError = "provider trả Bundle không có app_binder (handoff bị từ chối)"
        return binder
    }

    /** Helper kéo Surface encoder từ app qua provider, proof HMAC một lần. */
    fun fetchLiveSurface(
        authority: String, ownerPackage: String, ownerUid: Int, proof: String, nonce: String
    ): Surface? {
        val extras = Bundle().apply {
            putString(BgHandoffProvider.EXTRA_PROOF, proof)
            putString(BgHandoffProvider.EXTRA_NONCE, nonce)
        }
        val reply = callRemote(authority, ownerPackage, ownerUid, BgHandoffProvider.METHOD_LIVE_SURFACE, extras)
            ?: return null
        val surface = if (android.os.Build.VERSION.SDK_INT >= 33) {
            reply.getParcelable(BgHandoffProvider.EXTRA_SURFACE, Surface::class.java)
        } else {
            @Suppress("DEPRECATION")
            reply.getParcelable(BgHandoffProvider.EXTRA_SURFACE)
        }
        if (surface == null) {
            lastError = "provider trả Bundle không có surface (uid/proof/nonce/phiên chờ bị từ chối, xem log MotChamBg phía app)"
        } else if (!surface.isValid) {
            lastError = "surface nhận được đã hết hạn (isValid=false)"
            return null
        }
        return surface
    }

    private fun callRemote(
        authority: String, ownerPackage: String, ownerUid: Int, method: String, extras: Bundle
    ): Bundle? {
        lastError = null
        val userId = ownerUid / PER_USER_RANGE
        val token = Binder()
        var am: Any? = null
        try {
            am = Class.forName("android.app.ActivityManager")
                .getMethod("getService").invoke(null)
                ?: run { lastError = "ActivityManager.getService() trả null"; return null }
            val holder = am.javaClass.getMethod(
                "getContentProviderExternal", String::class.java,
                Int::class.javaPrimitiveType, IBinder::class.java, String::class.java
            ).invoke(am, authority, userId, token, BG_TAG)
                ?: run { lastError = "getContentProviderExternal trả null (provider $authority không tồn tại/không exported?)"; return null }
            val info = holder.javaClass.getField("info").get(holder) as? ProviderInfo
            if (info == null || info.packageName != ownerPackage ||
                info.applicationInfo?.uid != ownerUid
            ) {
                lastError = "provider $authority không thuộc $ownerPackage/$ownerUid " +
                    "(thật: ${info?.packageName}/${info?.applicationInfo?.uid})"
                return null
            }
            val provider = holder.javaClass.getField("provider").get(holder)
                ?: run { lastError = "holder.provider null"; return null }
            if (android.os.Build.VERSION.SDK_INT < 31) {
                lastError = "provider call kèm AttributionSource cần Android 12+"
                return null
            }
            val call = provider.javaClass.methods.firstOrNull {
                it.name == "call" && it.parameterCount == 5 &&
                    it.parameterTypes[0].name == "android.content.AttributionSource"
            } ?: run { lastError = "không tìm thấy IContentProvider.call(AttributionSource,...) 5 tham số"; return null }
            val caller = buildAttributionSource()
                ?: run { lastError = "dựng AttributionSource shell thất bại"; return null }
            val reply = call.invoke(provider, caller, authority, method, null, extras) as? Bundle
            if (reply == null) {
                lastError = "provider call($method) trả null (bị từ chối phía app, xem log MotChamBg)"
            }
            return reply
        } catch (e: Exception) {
            val cause = BgHelperEngine.unwrap(e)
            lastError = "${cause.javaClass.simpleName}: ${cause.message}"
            Log.w(BG_TAG, "gọi provider lỗi", cause)
            return null
        } finally {
            if (am != null) {
                runCatching {
                    am.javaClass.getMethod(
                        "removeContentProviderExternalAsUser", String::class.java,
                        IBinder::class.java, Int::class.javaPrimitiveType
                    ).invoke(am, authority, token, userId)
                }.onFailure { Log.w(BG_TAG, "removeContentProviderExternalAsUser lỗi", BgHelperEngine.unwrap(it)) }
            }
        }
    }

    private fun buildAttributionSource(): Any? = try {
        val builderClass = Class.forName("android.content.AttributionSource\$Builder")
        val builder = builderClass
            .getConstructor(Int::class.javaPrimitiveType)
            .newInstance(android.os.Process.myUid())
        builderClass.getMethod("setPackageName", String::class.java)
            .invoke(builder, "com.android.shell")
        builderClass.getMethod("build").invoke(builder)
    } catch (e: Exception) {
        Log.w(BG_TAG, "dựng AttributionSource lỗi", BgHelperEngine.unwrap(e))
        null
    }
}
