---
name: lam-toi-xong
display: Làm tới xong, kẹt đổi đường
description: Nhiệm vụ hợp lệ làm tới xong, kẹt đổi đường, hết lượt xoay nhà
aliases: ["làm tới xong", "làm cho xong", "kẹt đổi đường", "chưa hoàn thành", "tiếp tục làm"]
terms: ["làm tới xong", "làm cho xong", "chưa hoàn thành", "kẹt", "hết lượt", "xoay nhà", "đổi đường", "tiếp tục", "sao dừng", "gắn key", "api xịn"]
---
## Lối vào

Kỹ năng này đóng gói thẳng trong app Phòng AI, áp mọi phiên và mọi key/model.
Nó đi cùng cơ chế trong vòng lặp: câu trả lời tự khai chưa hoàn thành/không thể,
hoặc gọi `end_not_done`, bị app chặn kết thúc, xoay nhà/key kế tiếp và bắt làm
tiếp. Đừng trông chờ bộ nhớ/prompt nhớ hộ; cứ hành động theo các bước dưới đây.

## Các bước

1. **Chốt điều kiện xong**: đọc lại yêu cầu gốc, ghi điều kiện đạt kiểm chứng
   được (kết quả thật đọc lại được trên bề mặt người dùng mở), không lấy
   file/log/lịch làm bằng chứng thay tính năng.
2. **Làm bằng công cụ ngay**: nhiệm vụ hợp lệ thì hành động tới xong, không
   chỉ rep kế hoạch/đề xuất. Phần làm được làm trước, không chờ phần kẹt.
3. **Kẹt thì đổi đường thật khác cơ chế**: đổi công cụ, đổi đường vào app/web,
   tìm kiếm trong app, cuộn hướng ngược, mở lại app, chờ sự kiện rồi đọc lại,
   dùng chữ màn hình thay cây điều khiển, chia nhỏ việc, học skill rồi áp ngay.
   Thử ít nhất 3 đường khác nhau trước khi báo kẹt; cấm lặp nguyên thao tác
   đã thất bại.
4. **Hết lượt thì xoay nhà**: nhà/key này hết lượt, rớt, chậm hoặc bỏ cuộc thì
   chuỗi tự xoay nhà xịn kế tiếp (Astra 6.2+ hoặc DeepSeek V4 trở lên, ưu tiên
   free cấp lại ngày/tuần). Không dừng vì hết token, không bảo anh nhập key
   hay làm hộ bước mình làm được.
5. **Kiểm chứng rồi mới báo xong**: đọc lại kết quả thật, đối chiếu từng điều
   kiện xong. Chưa đạt là làm tiếp; báo cáo cuối đủ: đã làm gì, kết quả thật,
   chưa đạt gì, bước tiếp.

## Chỗ dễ sai

- Báo «chưa hoàn thành» kèm danh sách lý do dài vẫn là dừng giữa việc.
- Đề xuất bấm một chạm không thay kết quả; chỉ khối đề xuất không phải câu cuối.
- Một nhà hết lượt không phải hết đường: xoay nhà, đổi route, làm phần không
  cần mạng trong hộp cát phụ trước.
- Không gom nhiều tài khoản để lách hạn mức một nhà; mỗi nhà một key chính,
  nhiều nhà khác nhau xoay vòng hợp lệ.

## Cách nhận biết đã xong (bằng chứng kiểm chứng)

Điều kiện xong đã đối chiếu bằng kết quả thật đọc lại được; nếu còn phần chưa
đạt thì nhiệm vụ vẫn đang làm tiếp, chưa báo xong.

## Khi nào dừng lại và giao cho người dùng

Chỉ dừng phần thật sự chạm giới hạn cứng: pháp luật, an toàn, thẻ cấp phép hệ
thống không bấm hộ được, thanh toán/mật khẩu/OTP cần tay người dùng, hoặc quyết
định đổi hướng việc. Nói rõ giới hạn là gì, phần hợp lệ còn làm được vẫn làm
tới xong trước, không từ chối toàn bộ vì một phần giới hạn.
