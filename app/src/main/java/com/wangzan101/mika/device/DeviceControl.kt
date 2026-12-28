package com.wangzan101.mika.device

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.provider.Settings
import java.text.Normalizer

/**
 * 3.73: dieu khien thiet bi xac dinh (den pin, am luong, do sang, wifi,
 * bluetooth) chay noi bo ngay <2 giay, tuyet doi khong vao vong model va
 * khong do nha/benchmark trong duong viec (anh chup 23:24: bat den pin ket
 * Buoc 1 Do tung nha 29,8 giay). Chi kich hoat lenh ngan ro nghia; lenh phuc
 * tap tra null de vong model xu nhu cu.
 */
object DeviceControl {
    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "").replace('đ', 'd')

    fun handle(context: Context, words: String): String? {
        if (words.length > 90) return null
        val t = norm(words)
        val on = listOf("bat", "mo", "turn on", "enable").any { it in t }
        val off = listOf("tat", "dong", "turn off", "disable").any { it in t }
        if (!on && !off && "%" !in t && "tang" !in t && "giam" !in t) return null
        return runCatching {
            when {
                "den pin" in t || "flashlight" in t || "torch" in t -> torch(context, on && !off)
                "am luong" in t || "volume" in t || "tieng" in t -> volume(context, t, on, off)
                "do sang" in t || "brightness" in t -> brightness(context, t, on, off)
                "wifi" in t || "wi-fi" in t -> panel(context, Settings.Panel.ACTION_WIFI, "Wi-Fi")
                "bluetooth" in t -> panel(context, Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth")
                else -> null
            }
        }.getOrElse { "Dạ anh, em chưa điều khiển được: ${it.message ?: it.javaClass.simpleName}." }
    }

    private fun torch(context: Context, on: Boolean): String {
        val cm = context.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "Dạ anh, máy không có đèn pin khả dụng."
        cm.setTorchMode(id, on)
        return if (on) "Dạ anh, em đã bật đèn pin." else "Dạ anh, em đã tắt đèn pin."
    }

    private fun volume(context: Context, t: String, on: Boolean, off: Boolean): String {
        val am = context.getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val pct = Regex("(\\d{1,3})\\s*%").find(t)?.groupValues?.get(1)?.toInt()
        val target = when {
            pct != null -> (max * pct.coerceIn(0, 100) + 50) / 100
            off -> 0
            "tang" in t -> (cur + max / 5).coerceAtMost(max)
            "giam" in t -> (cur - max / 5).coerceAtLeast(0)
            on -> max / 2
            else -> cur
        }
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        val now = am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max.coerceAtLeast(1)
        return "Dạ anh, em đã đặt âm lượng $now%."
    }

    private fun brightness(context: Context, t: String, on: Boolean, off: Boolean): String {
        if (!Settings.System.canWrite(context)) {
            val i = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
                .setData(android.net.Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            return "Dạ anh, Android chưa cấp quyền sửa độ sáng, em đã mở đúng trang cấp quyền cho Phòng AI."
        }
        val pct = Regex("(\\d{1,3})\\s*%").find(t)?.groupValues?.get(1)?.toInt()
        val value = when {
            pct != null -> (255 * pct.coerceIn(0, 100) + 50) / 100
            off -> 30
            "tang" in t -> 220
            "giam" in t -> 60
            on -> 180
            else -> 128
        }
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
        return "Dạ anh, em đã đặt độ sáng ${value * 100 / 255}%."
    }

    private fun panel(context: Context, action: String, name: String): String {
        context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "Dạ anh, em đã mở bảng $name nhanh; Android không cho app ngoài tự gạt công tắc này."
    }
}
