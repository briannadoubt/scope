package com.briannadoubt.scope.ui.devices

import com.briannadoubt.scope.local.MeetingCode
import com.briannadoubt.scope.local.P256
import com.google.zxing.RGBLuminanceSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs

class QrCodeTest {
    /** `DeviceTest` reads the code as it is really drawn. This one needs no device. */
    @Test
    fun aCodeWithAPlaceForTheLogoCanBeRead() {
        val key = P256.compressed(P256.publicBytes(P256.privateKey(P256.newPrivateKey())!!))
        val link = MeetingCode.new(MeetingCode.Role.WantsIn, key, "https://mailbox.example.com").link
        val code = QrCode(link)
        val dot = 6
        val side = (code.size + 8) * dot
        fun isDark(x: Int, y: Int) = x in 0 until code.size && y in 0 until code.size && code.isDark(x, y) &&
            maxOf(abs(x - code.size / 2), abs(y - code.size / 2)) >= code.size * 0.11
        val pixels = IntArray(side * side) { if (isDark(it % side / dot - 4, it / side / dot - 4)) 0 else 0xFFFFFF }
        assertEquals(link, QrCode.read(RGBLuminanceSource(side, side, pixels)))
        assertNull(QrCode.read(RGBLuminanceSource(side, side, IntArray(side * side))))
    }
}
