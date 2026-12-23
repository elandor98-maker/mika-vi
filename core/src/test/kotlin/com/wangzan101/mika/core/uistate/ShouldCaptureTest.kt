package com.wangzan101.mika.core.uistate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Điều kiện chụp PNG (bỏ chụp full mặc định): sendImage do caller tính
 * (withImage tường minh / adaptive + cây kém / adaptive tắt + visionEnabled),
 * ghi hình tường minh chỉ chụp khi cây kém.
 */
class ShouldCaptureTest {

    private fun capture(
        sendImage: Boolean = false,
        recordRequested: Boolean = false,
        treePoor: Boolean = false,
        textOnly: Boolean = false,
        protected: Boolean = false,
        captureError: Boolean = false,
    ) = shouldCapture(sendImage, recordRequested, treePoor, textOnly, protected, captureError)

    @Test fun goodTreeAdaptiveWithRecordFramesDoesNotCapture() {
        // Cây tốt + adaptive: sendImage=false, recordFrames=true vẫn không chụp, frame=null.
        assertFalse(capture(sendImage = false, recordRequested = true, treePoor = false))
    }

    @Test fun poorTreeCapturesForAdaptiveImageAndForRecord() {
        // Adaptive + cây kém: caller bật sendImage.
        assertTrue(capture(sendImage = true, recordRequested = true, treePoor = true))
        // Không gửi ảnh (vision tắt) nhưng ghi hình tường minh + cây kém: vẫn chụp để ghi hình.
        assertTrue(capture(sendImage = false, recordRequested = true, treePoor = true))
    }

    @Test fun explicitImageAndNonAdaptiveVisionKeepOldBehavior() {
        // withImage tường minh, hoặc adaptive tắt + visionEnabled (caller tính sendImage=true): chụp như cũ.
        assertTrue(capture(sendImage = true, recordRequested = false, treePoor = false))
        assertTrue(capture(sendImage = true, recordRequested = true, treePoor = false))
    }

    @Test fun noRecordNoImageNeverCaptures() {
        assertFalse(capture(sendImage = false, recordRequested = false, treePoor = false))
        assertFalse(capture(sendImage = false, recordRequested = false, treePoor = true))
    }

    @Test fun blockedStatesNeverCapture() {
        assertFalse(capture(sendImage = true, recordRequested = true, treePoor = true, textOnly = true))
        assertFalse(capture(sendImage = true, recordRequested = true, treePoor = true, protected = true))
        assertFalse(capture(sendImage = true, recordRequested = true, treePoor = true, captureError = true))
    }
}
