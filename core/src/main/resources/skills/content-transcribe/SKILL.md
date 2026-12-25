---
name: content-transcribe
display: Đưa nội dung thành văn bản
description: Biến video, podcast, bài viết thành văn bản và tóm tắt
aliases: ["tóm tắt video", "sắp xếp podcast", "tóm tắt bài viết", "lấy phụ đề"]
apps: ["bilibili", "xiaohongshu"]
sites: ["youtube.com", "xiaoyuzhoufm.com"]
terms: ["tóm tắt", "tổng kết", "chuyển thành văn bản", "phụ đề", "podcast", "chương", "ý chính", "trích dẫn", "bản ghi văn bản"]
---
## Lối vào

Trước hết hỏi rõ muốn kết quả dạng nào: bản ghi văn bản toàn văn, tóm tắt, các chương, trích dẫn, hay viết lại thành một bài viết. Khi người dùng không nói, làm một bản tóm tắt từ năm đến mười câu.

Văn bản lấy từ nơi chứa nội dung: bài viết thì đọc nội dung chính của trang web; video thì lấy phụ đề hoặc bản ghi văn bản trong phần giới thiệu; podcast thì xem trang chương trình có bản ghi văn bản hay ghi chú chương trình không. Trên máy này không có chuyển giọng nói thành văn bản, nếu chỉ có âm thanh thì mời người dùng cung cấp bản ghi văn bản hoặc file phụ đề.

## Các bước

1. **Lấy toàn văn**: dùng `web_read_page` đọc nội dung chính của trang; file phụ đề hoặc bản ghi văn bản người dùng gửi tới nằm ở `/workspace/inbox/`, dùng `read_file` để đọc.
2. **Đọc theo đoạn**: nội dung dài thì chia thành vài đoạn để đọc, giữa các đoạn chừa một chút chồng lấp, đọc xong loại bỏ phần trùng, xác nhận từ đầu đến cuối không sót đoạn nào.
3. **Viết theo dạng được yêu cầu**: cách viết và ví dụ của các dạng xem ở `references/transcript-output-formats.md`, trước khi viết đọc một lượt. Khung của bản tóm tắt là: một hai câu tổng thuật; liệt kê ba đến tám chủ đề theo thứ tự xuất hiện, mỗi chủ đề kèm thời gian bắt đầu ước chừng và hai ba câu nội dung; cuối cùng liệt kê những quan điểm, con số đáng ghi nhớ và sách hoặc tác phẩm được nhắc tới.
4. **Viết bằng ngôn ngữ của nội dung gốc**, khi người dùng có yêu cầu khác thì theo người dùng.
5. **Đọc lại**: viết xong đối chiếu với bản gốc xem một lượt: thứ tự có đúng không, có sót chủ đề nào không, thời gian và trích dẫn có tìm thấy trong bản gốc không.

## Chỗ dễ sai

- Phụ đề chỉ có chữ, biểu đồ, phần trình diễn trong hình và chữ trên màn hình không đọc được, khi viết không được nói như thể đã xem hình.
- Phụ đề tạo tự động thường có chữ sai và lỗi ngắt câu, tên riêng, tên người và con số phải kết hợp ngữ cảnh hoặc phần giới thiệu để kiểm tra.
- Thời gian là ước tính dựa trên vị trí phụ đề thì viết "khoảng phút thứ 23", không viết chính xác đến giây.
- Đoạn nghe không rõ, phụ đề bị thiếu phải đánh dấu ra, không tự viết bổ sung.

## Cách nhận biết đã xong (bằng chứng kiểm chứng)

Kết quả bao phủ toàn bộ các đoạn của nội dung gốc; mỗi trích dẫn và thời gian đều tìm thấy được trong phụ đề hoặc nội dung chính đã lấy.

## Khi nào dừng lại và giao cho người dùng

Khi nội dung phải đăng nhập hoặc trả phí mới xem được, hoặc chỉ có âm thanh, không có bất kỳ bản ghi văn bản nào, hãy nói cho người dùng biết thiếu gì, mời người dùng cung cấp.
