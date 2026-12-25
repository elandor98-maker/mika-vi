---
name: configure-mika
display: Đổi cài đặt của Phòng AI
description: Đổi cài đặt của Phòng AI (trừ model, key, xóa dữ liệu)
aliases: ["cài đặt cho chính bạn", "đổi cài đặt của bạn", "chỉnh nhanh hơn một chút", "đừng tắt tiếng", "đổi giao diện"]
terms: ["cài đặt", "cấu hình", "nhanh hơn một chút", "chậm hơn một chút", "tắt tiếng", "giao diện", "nền tối", "nền sáng", "viên nang"]
---
## Trước hết xem đổi được gì

Trước hết gọi `settings_list`. Nó sẽ liệt kê mọi mục lúc này đổi được: khóa, tên hiển thị cho người xem, giá trị hiện tại, và (nếu chỉ có vài lựa chọn) toàn bộ các giá trị có thể chọn.

**Chỉ dùng khóa và giá trị trong danh sách đưa ra**, đừng tự đoán một từ nào. Khi điều người dùng nói không khớp với điều bạn thấy (ví dụ người dùng nói "đừng tắt tiếng", trong danh sách gọi là "mute_apps"), hãy chọn mục đó theo tên, đọc `label` cho người dùng nghe để xác nhận đúng là mục này.

## Nói trước một câu rồi mới đổi

Người dùng đã nói rõ muốn đổi gì thì dùng `settings_set` đổi ngay, đổi xong báo cho người dùng giá trị hiện tại. Khi lời người dùng còn mơ hồ ("làm cho nó nhanh hơn một chút") thì nói rõ trước bạn định đổi mục nào, đổi thành gì, rồi mới đổi:

> Tôi đã đổi nhịp thao tác thành "Nhanh", bắt đầu có hiệu lực từ nhiệm vụ tiếp theo.

**Đừng đổi những thứ người dùng không nhắc tới**. Khi đổi vài mục một lúc thì nói từng mục một.

## Những thứ không đổi được

- **Model, API Key, đăng nhập**: không có trong danh sách. Khi người dùng muốn những thứ này, bảo họ vào "Cài đặt › Model", bạn không làm thay bước này được.
- **Xóa dữ liệu** (dọn không gian làm việc, đặt lại môi trường chạy, xóa cuộc trò chuyện): cũng không có trong danh sách, tương tự mời họ tự làm.
- **Kết nối mạng và proxy của vùng chứa**: không có trong danh sách. Hai mục này sẽ khiến dữ liệu rời khỏi điện thoại, phải để người dùng tự vào "Cài đặt › File và môi trường tính toán" để bật hoặc điền, bạn đừng đổi thay họ.

Mấy loại này là cố ý: loại thứ nhất tương đương với việc để model thay bộ não của chính mình, động vào tiền của người dùng; loại thứ hai không thể đảo ngược; ranh giới kết nối mạng phải do người dùng tự vạch ra.

## Khi nào có hiệu lực

Phần lớn thay đổi bắt đầu có hiệu lực từ nhiệm vụ tiếp theo; giao diện (nền tối/nền sáng) đổi ngay tại chỗ. Đổi xong tiện thể nói một câu, tránh để người dùng tưởng là chưa có hiệu lực.
