# bgdisplay — nguồn cơ chế và giấy phép

Module này viết sạch cho Một Chạm. Không sao chép nguyên code của dự án
nào; các cơ chế dưới đây được học từ tài liệu/mã nguồn mở và hiện thực
lại theo thiết kế riêng (giao thức phong bì MAC, thang giảm cấp cờ,
watchdog, chính sách bật/tắt Gỡ lỗi Wi-Fi).

## Cơ chế tham chiếu

- **Mika** (wangzan101/Mika, Apache-2.0): tiến trình phụ uid shell chạy
  bằng `app_process` từ chính APK, VirtualDisplay tin cậy với bộ cờ theo
  API (PUBLIC|OWN_CONTENT_ONLY|SUPPORTS_TOUCH|ROTATES_WITH_CONTENT|
  DESTROY_CONTENT_ON_REMOVAL; API 33+ TOUCH_FEEDBACK_DISABLED|TRUSTED|
  OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED; API 34+ OWN_FOCUS|
  STEAL_TOP_FOCUS_DISABLED), cử chỉ Trợ năng gắn displayId, khung hình
  ImageReader giới hạn fps, ghép Gỡ lỗi Wi-Fi trên máy một lần rồi tự
  nối lại/tự bật lại.
- **scrcpy** (Genymobile/scrcpy, Apache-2.0): mẫu `app_process` +
  CLASSPATH, context danh tính shell, API ẩn qua reflection trong tiến
  trình shell.
- **Shizuku** (rikkaapps/Shizuku, Apache-2.0): trao Binder qua
  ContentProvider bằng `getContentProviderExternal`, khám phá mDNS
  `_adb-tls-pairing._tcp`/`_adb-tls-connect._tcp` lọc endpoint của
  chính máy, ghép ADB không dây (TLS exporter + SPAKE2 native
  BoringSSL + PeerInfo), khóa ADB mã hóa bằng AndroidKeyStore.
- **AOSP** (Apache-2.0): giá trị cờ `DisplayManager.VIRTUAL_DISPLAY_FLAG_*`
  (frameworks/base DisplayManager.java), giao thức ghép
  `packages/modules/adb/pairing_connection` + `pairing_auth`
  (khung gói 6 byte, PeerInfo 8192 byte, HKDF info
  `adb pairing_auth aes-128-gcm key`, label exporter `adb-label\0`),
  giao thức dây ADB (CNXN/STLS/AUTH/OPEN/OKAY/WRTE/CLSE), định dạng
  khóa công khai RSA của ADB.

## SPAKE2 tự hiện thực (6.2)

SPAKE2 biến thể BoringSSL (Edwards25519) hiện thực thuần Kotlin trong
`BgSpake2.kt`, đối chiếu từng bước với BoringSSL
`crypto/curve25519/spake25519.cc` (Apache-2.0): điểm mặt nạ M/N là
hằng số công khai trong file gốc, khóa tạm rút gọn mod l rồi nhân 8,
password scalar hack cộng l/2l/4l, transcript SHA-512 có tiền tố độ
dài. Không sao chép nguyên code BoringSSL/Shizuku/Mika; cơ chế tự
ghép một nút học từ Mika (wangzan101/Mika, Apache-2.0). Kiểm chứng:
unit test Alice/Bob cùng bí mật, sai mật khẩu khác bí mật, vector
khóa công khai RFC 8032, điểm M/N có thành phần đồng nhỏ (M bậc 8l, N bậc 4l) nên password scalar hack là bắt buộc.
Số học BigInteger không hằng-thời-gian như BoringSSL — giới hạn đã
ghi rõ trong `BgSpake2.kt`.

## Đối chiếu Mika xem trực tiếp (6.17, 18/12/2026)

Clone wangzan101/Mika (Apache-2.0, commit 48467477) đọc nguyên văn phần
display/shell: Mika KHÔNG có encoder H.264/stream mạng (không MediaCodec
trong app/core). Hình liên tục của Mika là ImageReader trong tiến trình
app (AgentDisplay, trần 10fps, tương tác 33ms/khung), Surface của
ImageReader được app ĐẨY thẳng qua Binder helper
(IMikaShell.createDisplay/resizeDisplay) để helper gắn VirtualDisplay;
ContentProvider chỉ dùng một lần trao Binder helper về app
(HelperProcess.deliver: getContentProviderExternal kèm token Binder,
kiểm holder.info package/uid, call đúng chữ ký AttributionSource 5
tham số, Bundle.putBinder/getBinder, removeContentProviderExternalAsUser).
Một Chạm 6.17 sao chép nguyên cơ chế gọi provider đó; đường chính xem
trực tiếp vẫn là app đẩy Surface encoder H.264 qua Binder helper
(BinderBgHelperTransport.attachSurface, tương đương resizeDisplay của
Mika nhưng Surface là của MediaCodec thay vì ImageReader) để có luồng
liên tục trễ thấp trong nhà. Kéo Surface qua provider chỉ còn là dự
phòng transport stdio. Không sao chép nguyên file Mika; giữ ghi nguồn
Apache-2.0 này trong APK (assets/NOTICE.md).
