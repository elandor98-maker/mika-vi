package com.wangzan101.mika.memory

import com.wangzan101.mika.core.memory.MemoryKind
import com.wangzan101.mika.core.memory.MemorySource
import com.wangzan101.mika.core.memory.MemoryStore
import com.wangzan101.mika.core.skills.PersonalSkill
import com.wangzan101.mika.core.skills.PersonalSkills
import com.wangzan101.mika.core.skills.SkillStatus
import java.io.File

/**
 * Gói «huấn luyện» nạp sẵn (Phòng AI v3.3.1): bộ nhớ của app lúc mới cài vốn trống trơn —
 * hệ thống gốc chỉ học từ các tác vụ ĐÃ làm xong, tác vụ hỏng thì không học được gì, nên
 * người dùng mở màn hình Ký ức chỉ thấy «Chưa ghi nhớ gì». Gói này ghi sẵn một ít sự kiện
 * và kỹ năng nền đã biết chắc về người dùng/máy của họ, để ngay từ tác vụ đầu tiên app
 * đã có sẵn ngữ cảnh và cách làm đúng cho các việc hay gặp nhất.
 *
 * Quy tắc an toàn:
 * - Chỉ chạy ĐÚNG MỘT LẦN: sau khi ghi xong thì để lại file cờ [FLAG_NAME] trong thư mục
 *   dữ liệu của app; các lần mở app sau thấy cờ là thôi. Người dùng sửa/xoá các mục đã nạp
 *   thì KHÔNG bao giờ bị ghi lại (cờ còn đó), và bản thân hàm cũng bỏ qua mục nào đã tồn tại.
 * - Sự kiện đi qua [MemoryStore.add] — đúng cửa ghi mà bộ trích xuất bộ nhớ dùng — nên định
 *   dạng, kiểm duyệt nội dung nhạy cảm và mã hoá khi lưu đều là của hệ thống. Nguồn ghi là
 *   `manual` (mục nhập sẵn, người dùng sửa/xoá tự do như mục tự ghi; không giả mạo trích
 *   nguyên văn lời người dùng). Kind là fact/preference nên trạng thái là active ngay
 *   (procedure qua cửa này sẽ rơi vào chờ duyệt — không dùng cho gói nạp sẵn).
 * - Kỹ năng đi qua [PersonalSkills.put] — đúng cơ chế lưu kỹ năng ĐÃ được nhận — nên chúng
 *   nằm ở mục Kỹ năng đang dùng, KHÔNG nằm ở «Chờ duyệt» (đó là chỗ của bản nháp do agent
 *   tự rút ra từ tác vụ, qua putPending). Trạng thái là [SkillStatus.trial] — đúng trạng
 *   thái hệ thống gán cho kỹ năng vừa được nhận mà chưa làm thành việc nào (xem approve()
 *   trong PersonalSkillFiles); dùng tốt sẽ tự lên active theo cơ chế sẵn có. Nguồn ghi là
 *   [PersonalSkill.SOURCE_IMPORTED] (đi kèm app, không phải agent tự học).
 * - Ghi không trọn (ví dụ khoá mã hoá lúc khởi động chưa sẵn sàng, MemoryStore báo
 *   unavailable): KHÔNG để cờ, lần mở app sau thử lại; các mục đã ghi rồi được nhận ra
 *   theo nội dung/tên nên không ghi trùng.
 */
object SeedPack {
    const val FLAG_NAME = "seed_pack_v7_done"

    /** Một sự kiện nạp sẵn: nội dung + từ khoá để truy hồi. */
    private data class SeedFact(val kind: MemoryKind, val content: String, val keywords: List<String>)

    private val FACTS = listOf(
        SeedFact(
            MemoryKind.preference,
            "Người dùng là chủ máy; gọi người dùng là \"anh\", luôn trả lời bằng tiếng Việt.",
            listOf("xưng hô", "tiếng Việt", "chủ máy"),
        ),
        SeedFact(
            MemoryKind.fact,
            "Điện thoại của người dùng: Xiaomi 14T Pro chạy HyperOS (Android 16).",
            listOf("điện thoại", "Xiaomi 14T Pro", "HyperOS"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Anh đã cấp quyền điều khiển điện thoại; kẹt một cách thì đổi cách khác tới khi xong nhiệm vụ, không dừng, không báo chưa cấp quyền.",
            listOf("quyền điều khiển", "kẹt đổi cách", "làm tới xong", "không dừng"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Người dùng chỉ dùng các AI miễn phí; khi một nhà cung cấp hết lượt, tự chuyển nhà khác, không dừng việc giữa chừng.",
            listOf("miễn phí", "hết lượt", "chuyển nhà cung cấp"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Việc bật/tắt đơn giản đi đường ngắn nhất (đèn pin dùng công cụ hệ thống, không vòng qua giao diện); thông tin biến động phải đối chiếu ít nhất 2 nguồn trước khi khẳng định.",
            listOf("bật tắt", "đường ngắn nhất", "giá tiền số", "đối chiếu 2 nguồn"),
        ),
        SeedFact(
            MemoryKind.fact,
            "Anh là Võ Văn Phòng, quê Xuân Cảnh, Sông Cầu, Phú Yên (anh vẫn gọi Phú Yên); vợ Phạm Thị Lượng, con trai King, con thứ hai Võ Đăng Kha gọi Vip.",
            listOf("tính tình anh", "gia đình", "quê", "vợ", "King", "Vip"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Tính tình anh: nói ngắn cụt ý, lười viết tay/gõ dài; tự hiểu ngữ cảnh đã chốt, kèm đề xuất bấm một chạm mới, không hỏi câu vụn, không bắt anh nhắc lại điều đã nói.",
            listOf("tính tình anh", "lười viết tay", "đề xuất bấm", "ngữ cảnh", "nhắc lại"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Câu cuối hiệu lực cao nhất nhưng không quên câu trước; anh nhắc lại là lần hiểu đầu đã sai; hiện tượng anh báo trên máy anh là sự thật.",
            listOf("tính tình anh", "lười viết tay"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Cách trả lời anh thích: gọi anh xưng em mở đầu Dạ anh, tiếng Việt dễ hiểu, ngắn gọn đúng trọng tâm, tiền/kết quả thật trước, kết luận đúng/sai kèm lý do, tên/số cụ thể dễ hình dung;",
            listOf("tính tình anh", "cách trả lời", "ngắn gọn", "phản biện", "không tâng bốc"),
        ),
        SeedFact(
            MemoryKind.preference,
            "phản biện độc lập, không tâng bốc, không đồng tình vô điều kiện, không nhái giọng anh, không nhận lỗi mãi.",
            listOf("tính tình anh", "cách trả lời"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Anh ghét báo cáo suông đang làm/đã hiểu/đã lưu khi chưa làm thật, hứa hẹn, kể lể, xin phép việc đã giao, spam từng bước, báo nửa chừng bắt anh test, lặp câu/gợi ý giống hệt.",
            listOf("tính tình anh", "ghét báo suông", "kết quả thật", "không spam"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Chỉ báo kết quả thật/cảnh báo cứng, đủ đã làm gì-kết quả thật-chưa đạt gì-bước tiếp, cuối tin để giờ + tổng thời gian đã làm việc đó.",
            listOf("tính tình anh", "ghét báo suông"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Cách làm việc anh muốn: tự chủ làm tới xong, kẹt đổi cách khác cơ chế ít nhất 3 đường trước khi báo kẹt; mọi thao tác điện thoại làm ẩn không chiếm màn hình, xong thoát đóng tab/app thừa;",
            listOf("tính tình anh", "tự chủ", "làm ẩn", "xong thoát", "model xịn", "suy luận max"),
        ),
        SeedFact(
            MemoryKind.preference,
            "không sinh thẻ phê duyệt bắt anh bấm; nhanh xịn tối ưu nhẹ mát máy, suy luận max, model xịn Astra 6.2+/DeepSeek V4+, free cấp lại ngày/tuần, mỗi nhà một key chính.",
            listOf("tính tình anh", "tự chủ"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Thước đo của anh là tiền/kết quả thật, không lấy số hoạt động làm thành tích; kiểm chứng trên máy thật đúng phiên bản anh mở, chưa kiểm được nói rõ. Anh thích Bitcoin, game đồ họa đẹp,",
            listOf("tính tình anh", "tiền thật", "kiểm chứng máy thật", "Bitcoin", "giao diện tối giản", "miễn phí"),
        ),
        SeedFact(
            MemoryKind.preference,
            "giao diện tối giản hiện đại có điểm nhấn, cộng đồng Việt lớn, AI/tự động hóa thương mại hóa được; ưu tiên miễn phí. Mọi lời anh nói mọi phiên áp cho mọi phiên, nhớ lỗi cũ không tái phạm,",
            listOf("tính tình anh", "tiền thật"),
        ),
        SeedFact(
            MemoryKind.preference,
            "không bắt anh dạy lần hai.",
            listOf("tính tình anh", "tiền thật"),
        ),
        SeedFact(
            MemoryKind.fact,
            "Mọi việc anh đang làm: web hoàn tiền hoa hồng Shopee (thương hiệu ngoài Hoàn Tiền Hoa Hồng Shopee, không để tên Phòng công khai, code khóa chỉ sửa khi anh lệnh đúng thay đổi đó,",
            listOf("việc của anh", "hoàn tiền Shopee", "Facebook Page", "TikTok", "iPhone 13", "CTV", "CoTuongBot"),
        ),
        SeedFact(
            MemoryKind.fact,
            "báo đơn theo từng đơn/khách), Facebook bán hàng bằng Page mỗi Page một chủ đề, TikTok bán hàng và điểm P, bán iPhone 13 và hàng CTV combo hạt Tết ưu tiên không ôm hàng anh tự quyết giá,",
            listOf("việc của anh", "hoàn tiền Shopee"),
        ),
        SeedFact(
            MemoryKind.fact,
            "CoTuongBot cờ tướng đánh với máy, Phòng AI và Một Chạm điều khiển điện thoại. Hồ cá đã bỏ hẳn, KDP đóng băng, không tự khởi động lại.",
            listOf("việc của anh", "hoàn tiền Shopee"),
        ),
        SeedFact(
            MemoryKind.fact,
            "Cờ CoTuongBot anh chốt bản 19.30 (nền 19.28 ngon), đóng ngăn cờ 28/12/2026: không tự sửa/cài/test cờ, chỉ mở khi anh lệnh mới hoặc lỗi thật mới;",
            listOf("CoTuongBot", "cờ 19.30", "đóng ngăn cờ", "cấm Haga"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Chuẩn việc đơn giản Phòng AI: trọn dưới 3 phút, việc xác định được (mở app, phép tính, tạo tệp, check_result) chạy batch nội bộ không chờ model;",
            listOf("việc đơn giản", "dưới 3 phút", "6,5 giây", "batch nội bộ", "check_result"),
        ),
        SeedFact(
            MemoryKind.fact,
            "cấm Haga mọi lane, khi anh lệnh test cờ chỉ đánh đối thủ máy, không nick chính/người thật.",
            listOf("CoTuongBot", "cờ 19.30"),
        ),
        SeedFact(
            MemoryKind.preference,
            "bản 3.65 đo thật việc đơn giản đạt 6,5 giây, giữ chuẩn dưới 3 phút không để chậm lại.",
            listOf("việc đơn giản", "dưới 3 phút"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Nick Facebook chính Văn Phòng chỉ tạo Page và cấp quyền Page, tuyệt đối không đăng/nhắn/kết bạn/QR bằng trang cá nhân; Zalo của anh cấm nhắn/spam ai khi anh chưa lệnh rõ đúng việc đó.",
            listOf("nick chính", "Văn Phòng", "Zalo", "không spam"),
        ),
        SeedFact(
            MemoryKind.preference,
            "Xóa/tắt một mục hay quyền của app thì chỉ tắt đúng mục đó, tuyệt đối không gỡ app/xóa dữ liệu khi anh không lệnh gỡ rõ. Đi ngân hàng nút tổng tắt hết Trợ năng và gỡ lỗi,",
            listOf("không gỡ app", "ngân hàng", "nút tổng", "tự bật lại"),
        ),
        SeedFact(
            MemoryKind.preference,
            "xong tự bật lại full, anh không phải cài đặt tay.",
            listOf("không gỡ app", "ngân hàng"),
        ),
    )

    private fun skill(name: String, display: String, description: String, terms: List<String>, body: String, now: Long) =
        PersonalSkill(
            name = name,
            markdown = buildString {
                append("---\n")
                append("name: $name\n")
                append("display: $display\n")
                append("description: $description\n")
                append("terms: [${terms.joinToString(", ") { "\"$it\"" }}]\n")
                append("---\n")
                append(body.trim())
                append("\n")
            },
            status = SkillStatus.trial,
            learnedFrom = null,
            replacesDraftOf = null,
            createdAt = now,
            outcomes = emptyList(),
            source = PersonalSkill.SOURCE_IMPORTED,
        )

    private fun skills(now: Long) = listOf(
        skill(
            name = "bat-tat-den-pin",
            display = "Bật/tắt đèn pin",
            description = "Bật hoặc tắt đèn pin bằng công cụ hệ thống chuyên dụng của Phòng AI, một lần gọi là xong",
            terms = listOf("đèn pin", "flashlight", "bật đèn pin", "tắt đèn pin"),
            body = """
                ## Cách làm

                1. Dùng công cụ hệ thống chuyên dụng để đặt đèn pin đúng trạng thái người dùng yêu cầu (bật hoặc tắt) — một lần gọi là xong, không mở giao diện nào.
                2. Đọc kết quả: trạng thái sau khi đặt đã đúng như yêu cầu thì DỪNG NGAY và báo lại cho người dùng.
                3. Chỉ khi công cụ báo lỗi (máy không có đèn pin, hoặc đèn đang bị ứng dụng camera chiếm) mới dùng đường dự phòng: mở TRUNG TÂM ĐIỀU KHIỂN bằng cách vuốt từ cạnh TRÊN-PHẢI của màn hình xuống, rồi chạm ô «Đèn pin» một lần. (Vuốt từ phía trên-trái hoặc giữa chỉ mở bảng THÔNG BÁO — ở đó không có ô bật/tắt nào, đừng tìm ô Đèn pin trong bảng thông báo.)

                ## Không làm

                - Không mở trung tâm điều khiển hay ứng dụng camera để mò đèn pin khi công cụ chuyên dụng đang dùng được — đó chỉ là đường dự phòng.
                - Không dùng dumpsys, không soi service/process/receiver/log hệ thống để bật đèn pin.
                - Chỉ khi cả công cụ lẫn đường dự phòng đều thất bại ít nhất 2 lần mới chuyển sang chẩn đoán bằng shell/hệ thống.
            """,
            now = now,
        ),
        skill(
            name = "bat-tat-wifi-bluetooth",
            display = "Bật/tắt Wi-Fi và Bluetooth",
            description = "Bật hoặc tắt Wi-Fi, Bluetooth bằng đúng ô tương ứng trong bảng cài đặt nhanh",
            terms = listOf("wifi", "wi-fi", "bluetooth", "bật wifi", "tắt bluetooth"),
            body = """
                ## Cách làm

                1. Trên màn hình tác vụ, mở bảng cài đặt nhanh (vuốt từ cạnh trên màn hình xuống).
                2. Chạm đúng ô «Wi-Fi» hoặc «Bluetooth» cần đổi trạng thái (chạm nhầm ô là đổi nhầm thứ — nhìn kỹ nhãn/icon của ô trước khi chạm).
                3. Xác nhận trạng thái mới của ô (màu/nét của ô và dòng trạng thái bên dưới tên ô).
                4. Đạt trạng thái xong thì DỪNG NGAY và báo lại cho người dùng.

                ## Không làm

                - Không vòng qua ứng dụng Cài đặt hay lệnh shell khi ô cài đặt nhanh đang dùng được.
                - Chỉ khi đường trực tiếp thất bại ít nhất 2 lần mới chuyển sang đường khác.
            """,
            now = now,
        ),
        skill(
            name = "mo-ung-dung-theo-ten",
            display = "Mở ứng dụng theo tên",
            description = "Mở một ứng dụng người dùng gọi tên bằng thao tác mở ứng dụng trực tiếp",
            terms = listOf("mở ứng dụng", "mở app", "khởi chạy"),
            body = """
                ## Cách làm

                1. Dùng thao tác mở ứng dụng trực tiếp với tên/gói ứng dụng người dùng yêu cầu.
                2. Chờ ứng dụng hiện lên trên màn hình tác vụ và xác nhận đúng ứng dụng đó đang ở trước mắt.
                3. Xong thì DỪNG NGAY và báo lại; chỉ làm tiếp khi người dùng yêu cầu thao tác trong ứng dụng.

                ## Không làm

                - Không vòng qua Cài đặt, không tìm kiếm trong hệ thống, không mở ngăn kéo ứng dụng để mò bằng tay khi thao tác mở trực tiếp đang dùng được.
            """,
            now = now,
        ),
        skill(
            name = "lam-toi-xong",
            display = "Làm tới xong",
            description = "Làm nhiệm vụ tới khi đạt điều kiện xong việc, kiểm bằng công cụ check_result trước khi báo",
            terms = listOf("làm tới xong", "làm đến cùng", "kiểm kết quả", "check_result"),
            body = """
                ## Công cụ thật của kỹ năng này

                - `check_result`: bộ kiểm kết quả — đưa từng điều kiện xong việc kèm bằng chứng đọc/đo được; thiếu bằng chứng là chưa đạt.
                - Công cụ hành động của nhiệm vụ (điện thoại/web/hộp cát) để làm và để lấy bằng chứng.

                ## Cách làm

                1. Chốt điều kiện xong việc đo được trước khi làm (số, dòng chữ, trạng thái màn hình).
                2. Làm bằng công cụ; kẹt một cách thì đổi cách khác cơ chế, không dừng, không báo chưa cấp quyền (quyền đã cấp).
                3. Trước khi báo xong BẮT BUỘC gọi `check_result` với bằng chứng thật của từng điều kiện.
                4. `passed=false` thì làm tiếp đúng phần `unmet`; chỉ báo đạt khi `passed=true`, kèm mốc `checkpoint`.
            """,
            now = now,
        ),
        skill(
            name = "tiet-kiem-token",
            display = "Tiết kiệm token",
            description = "Đi đường ngắn nhất, kiểm checkpoint bằng check_result kèm ngân sách token",
            terms = listOf("tiết kiệm token", "đường ngắn nhất", "ngân sách token", "check_result"),
            body = """
                ## Công cụ thật của kỹ năng này

                - `check_result` với `tokensUsed`/`tokenBudget`: ra số phần trăm ngân sách đã dùng + bước tiếp.
                - Đọc đúng phần cần (không đọc lại cả màn hình/trang khi đã có số liệu).

                ## Cách làm

                1. Chọn đường ít bước nhất tới điều kiện xong việc; gộp các bước độc lập.
                2. Mỗi mốc xong một phần, gọi `check_result` ghi checkpoint đo được thay vì kể dài.
                3. Token từ 80% ngân sách mà chưa đạt: bỏ phần phụ, chỉ làm phần `unmet` bằng cách ngắn hơn.
            """,
            now = now,
        ),
    )

    /**
     * Nạp gói nếu chưa nạp. Trả về true khi gói đã có đủ (vừa nạp xong hoặc đã nạp từ trước).
     * Ghi dở dang (kho chưa sẵn sàng) thì trả về false và không để cờ, để lần mở app sau thử lại.
     */
    fun seedIfNeeded(store: MemoryStore, skills: PersonalSkills, flagFile: File, now: Long): Boolean {
        if (flagFile.exists()) return true
        // Kho chưa đọc được (khoá mã hoá chưa sẵn sàng) thì add() sẽ bị từ chối unavailable:
        // không để cờ, lần sau thử lại.
        if (!store.reloadIfNeeded()) return false
        val existing = store.items.value.map { it.content }.toHashSet()
        // Gói v5 gộp tính tình + mọi việc anh làm + cách làm; mục đã có bỏ qua theo nội dung.
        for (fact in FACTS) {
            if (fact.content in existing) continue
            val added = store.add(fact.kind, fact.content, fact.keywords, MemorySource("manual", atMs = now))
            if (added.isFailure) return false // ghi dở: không để cờ; lần sau mục đã có sẽ tự bỏ qua
        }
        for (s in skills(now)) {
            if (skills.get(s.name) == null) skills.put(s)
        }
        flagFile.parentFile?.mkdirs()
        flagFile.writeText("v7\n")
        return true
    }

    /** Điểm vào từ app: lấy store + kho kỹ năng dùng chung của [MemoryRuntime] và file cờ trong thư mục dữ liệu. */
    fun seedIfNeeded(runtime: MemoryRuntime, filesDir: File) {
        seedIfNeeded(runtime.store(), runtime.skills(), File(filesDir, FLAG_NAME), System.currentTimeMillis())
    }
}
