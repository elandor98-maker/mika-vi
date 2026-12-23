package vn.motcham.dieukhien.jobqueue

import java.io.File
import java.io.FileOutputStream

/**
 * Lưu bền nguyên tử trong thư mục nội bộ app (coordinator truyền filesDir).
 * Ghi: file.tmp -> fsync -> đổi tên đè file chính, giữ bản .bak trước đó.
 * Đọc: file chính hỏng -> .bak -> rỗng (kèm cờ recoveredFromBackup để báo).
 * Sống qua app/process chết và reboot vì chỉ dựa file nội bộ; BootReceiver
 * chỉ cần khởi động ConnectionService, engine tự khôi phục khi tạo.
 */
class AtomicJsonFile(private val file: File) {
    private val tmp = File(file.parentFile, file.name + ".tmp")
    private val bak = File(file.parentFile, file.name + ".bak")
    var recoveredFromBackup: Boolean = false
        private set

    @Synchronized
    fun read(): String? {
        for ((i, f) in listOf(file, bak).withIndex()) {
            if (!f.isFile) continue
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            // Chỉ nhận nếu parse được: file ghi dở do mất điện bị loại tại đây.
            if (runCatching { MiniJson.parse(text) }.isSuccess) {
                recoveredFromBackup = i == 1
                return text
            }
        }
        return null
    }

    @Synchronized
    fun write(text: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (file.isFile) {
            bak.delete()
            file.renameTo(bak)
        }
        if (!tmp.renameTo(file)) {
            // rename đè thất bại (hiếm): ghi thẳng rồi xóa tmp, .bak vẫn còn để cứu.
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }
}

/** Toàn bộ trạng thái bền: jobs + outbox + bộ đếm seq. Một file, một lần ghi nguyên tử. */
class JobStore(dir: File) {
    private val atomic = AtomicJsonFile(File(dir, "jobqueue-state.json"))
    val recoveredFromBackup: Boolean get() = atomic.recoveredFromBackup

    data class State(
        val jobs: MutableList<JobRecord> = mutableListOf(),
        val outbox: MutableList<OutboxEntry> = mutableListOf(),
        var nextSeq: Long = 1,
        var droppedOutbox: Long = 0,
    )

    fun load(): State {
        val text = atomic.read() ?: return State()
        val root = runCatching { MiniJson.parseObject(text) }.getOrNull() ?: return State()
        val jobs = (root["jobs"] as? List<*>)?.mapNotNull { e ->
            @Suppress("UNCHECKED_CAST")
            (e as? Map<String, Any?>)?.let { runCatching { JobRecord.fromMap(it) }.getOrNull() }
        }?.toMutableList() ?: mutableListOf()
        val outbox = (root["outbox"] as? List<*>)?.mapNotNull { e ->
            @Suppress("UNCHECKED_CAST")
            (e as? Map<String, Any?>)?.let { runCatching { OutboxEntry.fromMap(it) }.getOrNull() }
        }?.toMutableList() ?: mutableListOf()
        return State(
            jobs = jobs,
            outbox = outbox.sortedBy { it.seq }.toMutableList(),
            nextSeq = (root.long("nextSeq") ?: 1).coerceAtLeast(1),
            droppedOutbox = root.long("droppedOutbox") ?: 0,
        )
    }

    fun save(state: State) {
        atomic.write(
            MiniJson.write(
                linkedMapOf(
                    "v" to 1,
                    "nextSeq" to state.nextSeq,
                    "droppedOutbox" to state.droppedOutbox,
                    "jobs" to state.jobs.map { it.toMap() },
                    "outbox" to state.outbox.map { it.toMap() },
                )
            )
        )
    }
}
