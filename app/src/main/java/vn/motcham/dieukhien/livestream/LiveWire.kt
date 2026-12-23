package vn.motcham.dieukhien.livestream

/**
 * Định dạng khung binary dùng chung cho cả hai đường truyền (LAN trực
 * tiếp và relay): trang xem chỉ cần một bộ giải mã duy nhất.
 *
 * Cấu hình: [1][0][width 2B BE][height 2B BE][SPS+PPS Annex-B]
 * Khung:    [2][flags bit0=keyframe][ptsUs 8B BE][serverNano 8B BE][H.264 Annex-B]
 */
object LiveWire {

    fun configWire(configAnnexB: ByteArray, width: Int, height: Int): ByteArray {
        val wire = ByteArray(6 + configAnnexB.size)
        wire[0] = 1
        wire[1] = 0
        wire[2] = (width ushr 8).toByte()
        wire[3] = width.toByte()
        wire[4] = (height ushr 8).toByte()
        wire[5] = height.toByte()
        configAnnexB.copyInto(wire, 6)
        return wire
    }

    fun frameWire(annexB: ByteArray, isKeyFrame: Boolean, ptsUs: Long): ByteArray {
        val wire = ByteArray(18 + annexB.size)
        wire[0] = 2
        wire[1] = if (isKeyFrame) 1 else 0
        putLongBE(wire, 2, ptsUs)
        putLongBE(wire, 10, System.nanoTime())
        annexB.copyInto(wire, 18)
        return wire
    }

    private fun putLongBE(target: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            target[offset + i] = (value ushr (56 - i * 8)).toByte()
        }
    }
}
