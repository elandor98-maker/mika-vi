package com.wangzan101.mika.task

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TaskChannelsTest {
    // 3.68 anh chot: mot kenh + mot ID thong bao duy nhat, cap nhat tai cho khong chong 2 thong bao.
    @Test fun singleChannelSingleId() {
        assertEquals("task_progress", TaskService.CHANNEL_PROGRESS)
        assertEquals(TaskService.CHANNEL_PROGRESS, TaskService.CHANNEL_RESULT)
        assertEquals(TaskService.CHANNEL_PROGRESS, TaskService.CHANNEL_ATTENTION)
        assertEquals(1, TaskService.CHANNEL_IMPORTANCE.size)
        assertEquals(NotificationManager.IMPORTANCE_LOW, TaskService.CHANNEL_IMPORTANCE["task_progress"])
        assertEquals(1, TaskService.ID_SINGLE)
        assertEquals(TaskService.ID_SINGLE, TaskService.ID_RESULT)
        assertEquals(TaskService.ID_SINGLE, TaskService.nextResultId())
        assertFalse(TaskService.CHANNEL_IMPORTANCE.containsKey(TaskService.OLD_CHANNEL_RESULT))
    }
}
