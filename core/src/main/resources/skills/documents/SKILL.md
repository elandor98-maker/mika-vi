---
name: documents
display: Xử lý tài liệu PDF
description: Đọc PDF, tách/ghép file và gửi tài liệu cho người dùng
aliases: ["đọc PDF", "PDF thành văn bản", "ghép PDF"]
terms: ["PDF", "tài liệu", "lấy văn bản", "theo trang", "ghép", "tách", "bản quét"]
---
## Lối vào

Trước hết xem tài liệu ở đâu:
- Liên kết công khai trên mạng: dùng `web_navigate` mở, trình duyệt tích hợp hiển thị trực tiếp được thì đọc trang là đủ.
- File đính kèm người dùng gửi tới: ở `/workspace/inbox/`.
- File tải xuống từ trang web: ở `/workspace/downloads/`, có thể dùng `web_downloads` tra lịch sử tải xuống.

## Các bước

1. PDF dạng văn bản dùng `run_bundled_script` chạy `scripts/extract_pdf.py`, `source` điền `skills/documents`, đường dẫn file viết tương đối theo `/workspace`:
   - Toàn văn: `args: ["inbox/a.pdf"]`
   - Trang chỉ định (đếm từ 1, có thể viết `3`, `1-5`, `1,4,7-9`): `args: ["inbox/a.pdf", "--pages", "1-5"]`
   - Thông tin như tiêu đề, tác giả, số trang (JSON): `args: ["inbox/a.pdf", "--metadata"]`
   - Tài liệu dài trước hết lưu thành văn bản: `args: ["inbox/a.pdf", "--out", "a.txt"]`, rồi dùng `read_file` đọc theo đoạn, hoặc dùng `search_files` tìm từ khóa.
   - File có mật khẩu: thêm `--password` và mật khẩu.
2. Trong kết quả xuất ra, mỗi trang bắt đầu bằng `--- page N ---`, khi trích dẫn viết số trang theo đó.
3. Tách, ghép, rút trang dùng `run_command` viết một đoạn Python ngắn, gọi pypdf; file mới đặt dưới `/workspace`.
4. File làm xong dùng `share_file` giao cho người dùng.

## Chỗ dễ sai

- Mã thoát của script là 3, báo không có văn bản nào lấy được, nghĩa là PDF dạng hình ảnh quét ra; trên máy này không có nhận dạng chữ, chỉ có thể xem hình trang hoặc nói cho người dùng biết điều này. Khi một số trang không có văn bản, script sẽ báo riêng những trang đó.
- Thứ tự lấy ra từ bảng biểu, bố cục nhiều cột thường bị lộn xộn, trước khi trích dẫn con số trong bảng phải đối chiếu với trang gốc.
- Khi phạm vi số trang vượt quá số trang của tài liệu, script báo lỗi ngay, trước hết dùng `--metadata` xem số trang.

## Cách nhận biết đã xong (bằng chứng kiểm chứng)

Văn bản đưa ra đối chiếu được với trang gốc trong kết quả xuất ra của script, và đã viết số trang; file giao đi `share_file` thành công, số trang và nội dung khớp với dự kiến (có thể chạy lại `--metadata` một lần trên file mới để kiểm tra số trang).

## Khi nào dừng lại và giao cho người dùng

Khi tài liệu có mật khẩu mà người dùng chưa cho, hoặc cần người dùng quyết định giữ những trang nào, ghép theo thứ tự nào, trước hết hỏi người dùng.
