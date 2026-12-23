package vn.motcham.dieukhien.livestream

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cổng xác thực dùng chung cho LAN và relay: PIN 6 số (sai 5 lần khóa
 * 60 giây, nhân đôi mỗi lần khóa tiếp, tối đa 15 phút) hoặc token một
 * lần trong link; đổi lấy session token ngẫu nhiên. Việc kiểm PIN luôn
 * diễn ra TRÊN ĐIỆN THOẠI kể cả khi xem qua relay — relay chỉ chuyển
 * tiếp, không tự cấp quyền xem.
 */
class LiveAuthGate(
    private val pin: String,
    private val oneTimeToken: String,
    private val sessionTtlMs: Long,
    private val maxSessions: Int,
    private val stats: LiveStats,
) {
    sealed class Result {
        class Ok(val session: String, val viaToken: Boolean) : Result()
        object Wrong : Result()
        class Locked(val retryAfterSeconds: Long) : Result()
        object TooManySessions : Result()
    }

    private val sessions = ConcurrentHashMap<String, Long>()
    private val tokenConsumed = AtomicBoolean(false)
    private val random = SecureRandom()
    private val lock = Any()
    private var failuresInRow = 0
    private var lockLevel = 0
    @Volatile private var lockedUntilMs = 0L

    fun tokenConsumed(): Boolean = tokenConsumed.get()

    fun tryAuth(offeredPin: String, offeredToken: String): Result {
        val now = System.currentTimeMillis()
        val lockedUntil = lockedUntilMs
        if (now < lockedUntil) {
            return Result.Locked((lockedUntil - now + 999) / 1000)
        }
        val pinOk = offeredPin.isNotEmpty() && constantTimeEquals(offeredPin, pin)
        val tokenOk = offeredToken.isNotEmpty() && !tokenConsumed.get() &&
            constantTimeEquals(offeredToken, oneTimeToken)
        if (!pinOk && !tokenOk) {
            registerFailure()
            return Result.Wrong
        }
        if (tokenOk) tokenConsumed.set(true)
        synchronized(lock) {
            failuresInRow = 0
            lockLevel = 0
        }
        pruneSessions()
        if (sessions.size >= maxSessions) return Result.TooManySessions
        val session = ByteArray(16).also { random.nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        sessions[session] = System.currentTimeMillis() + sessionTtlMs
        stats.log("auth ok via ${if (tokenOk) "token" else "pin"}")
        return Result.Ok(session, tokenOk)
    }

    fun validSession(session: String?): Boolean {
        if (session.isNullOrEmpty()) return false
        val expiry = sessions[session] ?: return false
        if (System.currentTimeMillis() > expiry) {
            sessions.remove(session)
            return false
        }
        return true
    }

    private fun registerFailure() {
        stats.authFailures.incrementAndGet()
        synchronized(lock) {
            failuresInRow++
            if (failuresInRow >= 5) {
                val lockMs = minOf(60_000L shl lockLevel, 15 * 60_000L)
                lockedUntilMs = System.currentTimeMillis() + lockMs
                lockLevel = minOf(lockLevel + 1, 4)
                failuresInRow = 0
                stats.log("auth locked ${lockMs / 1000}s after repeated wrong PIN")
            }
        }
    }

    private fun pruneSessions() {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { it.value < now }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
