package com.wangzan101.mika.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleDeterministicTest {
    private val installed = listOf(
        "com.android.deskclock" to "Đồng hồ",
        "com.miui.calculator" to "Máy tính",
    )
    private val task = "Việc đơn giản: mở Đồng hồ xem giờ hiện tại, mở Máy tính tính 13579+24680 rồi kiểm ngược kết quả, tạo tệp test-346.txt ghi giờ và kết quả phép tính, cuối cùng dùng check_result kiểm tra kết quả và báo lại ngắn gọn."

    @Test fun fullSimpleTaskPlansOneBatch() {
        val plan = SimpleDeterministic.plan(task, installed, "11:40:00 28/12/2026")!!
        assertEquals(listOf("phone_launch_app", "phone_launch_app", "write_file", "check_result"), plan.steps.map { it.tool })
        assertTrue(plan.steps[2].argsJson.contains("38259"))
        assertTrue(plan.steps[2].argsJson.contains("test-346.txt"))
        assertTrue(plan.steps[3].argsJson.contains("38259-24680=13579"))
        assertTrue(plan.answer.contains("38259"))
    }

    @Test fun missingPieceFallsBackToModel() {
        assertNull(SimpleDeterministic.plan("mở Đồng hồ xem giờ", installed, "11:40"))
        assertNull(SimpleDeterministic.plan(task, emptyList(), "11:40"))
        assertNull(SimpleDeterministic.plan(task.replace("check_result", "kiểm tra"), installed, "11:40"))
    }
}
