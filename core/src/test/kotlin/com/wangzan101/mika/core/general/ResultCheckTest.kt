package com.wangzan101.mika.core.general

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultCheckTest {
    @Test fun missingEvidenceCountsAsUnmet() {
        val out = ResultCheck.evaluate(listOf(
            ResultCriterion("Mở đúng app", "màn hình hiện Cài đặt", true),
            ResultCriterion("Đã lưu", "", true),
        ))
        assertFalse(out.passed)
        assertEquals(1, out.metCount)
        assertEquals(2, out.totalCount)
        assertTrue(out.unmet.single().contains("thiếu bằng chứng"))
        assertTrue(out.checkpoint.contains("1/2"))
    }

    @Test fun allMetWithEvidencePasses() {
        val out = ResultCheck.evaluate(listOf(ResultCriterion("Giá đúng", "đọc được 68500đ", true)))
        assertTrue(out.passed)
        assertTrue(out.nextStep.contains("báo kết quả"))
    }

    @Test fun tokenBudgetPercentAndWarning() {
        val out = ResultCheck.evaluate(
            listOf(ResultCriterion("Xong việc", "chưa thấy", false)),
            tokensUsed = 850, tokenBudget = 1000,
        )
        assertEquals(85, out.tokenPercent)
        assertTrue(out.nextStep.contains("85%"))
        assertTrue(out.checkpoint.contains("token 85%"))
    }
}
