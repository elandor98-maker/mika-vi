---
name: info-research
display: Tìm hiểu rõ một việc
description: Tìm hiểu trên mạng, đối chiếu nguồn, ghi rõ xuất xứ
aliases: ["nghiên cứu tìm hiểu", "tra giúp", "giúp tôi tìm hiểu"]
apps: ["xiaohongshu", "zhihu", "bilibili", "weibo"]
sites: ["zhihu.com", "tieba.baidu.com", "weibo.com", "douban.com"]
terms: ["nghiên cứu tìm hiểu", "tra giúp", "tìm hiểu", "bối cảnh", "so sánh", "có đáng tin không", "xuất xứ", "mới nhất"]
---
## Lối vào

Trước hết xác định đối tượng cần tra: tên đầy đủ, khu vực, khoảng thời gian, phiên bản hoặc mẫu mã. Khi có trùng tên, cách nói gây mơ hồ thì hỏi người dùng một lần, trong lúc chờ trả lời trước hết tra phần không bị câu hỏi này ảnh hưởng. Điều kiện người dùng không đưa ra (ví dụ phạm vi thời gian) thì tự chọn một bộ thường gặp, ở đầu kết luận viết rõ dùng bộ nào.

Khởi đầu dùng `web_navigate` mở trang tìm kiếm (Baidu, Bing), hoặc dùng tìm kiếm trong trang ở App liên quan.

## Các bước

1. **Tìm hướng**: trước hết làm hai ba lần tìm kiếm rộng hơn một chút, xem việc này có những cách nói nào, những trang web nào đang nói, có bên phát hành có thẩm quyền hay không. Tìm kiếm trong trang dùng hai đến bốn từ khóa, không dùng cả câu để hỏi.
2. **Tìm xuất xứ gốc**: sự thật người dùng hỏi trực tiếp, truy tới nơi đầu tiên phát hành nó: trang web của chính bên phát hành, thông báo chính thức, tài liệu gốc, nguyên văn bài báo khoa học, trang của chính sản phẩm hoặc dịch vụ. Tin tức và bài đăng lại chỉ coi là manh mối, men theo liên kết hoặc tên gọi chúng đưa ra để tìm nguyên văn.
3. **Bổ sung trải nghiệm và mặt trái**: cảm nhận dùng thật xem ở cộng đồng và nền tảng video (Xiaohongshu, Zhihu, Tieba, Weibo, Bilibili, Douban), vấn đề xem ở nền tảng khiếu nại. Đặc biệt tìm một lần các từ mặt trái ("vấn đề", "khiếu nại", "nhược điểm").
4. **Đối chiếu chéo**: kết luận then chốt ít nhất đọc được nguyên văn ở hai nguồn không liên quan gì với nhau. Khi hai bên nói không nhất quán, xem thời gian phát hành, xem bên nào gần với sự việc hơn, và viết chính sự khác biệt đó ra.
5. **Viết kết luận**: sau mỗi kết luận viết xuất xứ (trang web hoặc bên phát hành) và thời gian của nội dung đó; điều nguyên văn nói và điều tự mình suy luận viết tách ra; điều đã tra nhưng không tra được, viết rõ đã tra những nơi nào, còn thiếu gì.

## Chỗ dễ sai

- Phần tóm tắt trong kết quả tìm kiếm không phải nguyên văn, thường bị cắt ngắn hoặc đã cũ; phải dùng `web_read_page` mở ra đọc nội dung chính, và nhìn rõ cuối cùng rơi vào trang web nào.
- Cùng một bài thông cáo sẽ bị rất nhiều trang web đăng lại, trông như nhiều nguồn, thực ra chỉ có một xuất xứ.
- Bài quảng bá, bài đánh giá kèm liên kết mua hàng và tin rò rỉ ẩn danh có độ tin cậy thấp, khi dùng tới phải ghi rõ.
- Ngày tháng trên trang có thể là ngày đăng lại hoặc ngày cập nhật, không nhất thiết là thời gian sự việc xảy ra.
- Không tìm thấy, trang không mở được, bị trang đăng nhập chặn lại, đều chỉ nói lên lần này chưa đọc được, không thể coi như "không có chuyện này".

## Cách nhận biết đã xong (bằng chứng kiểm chứng)

Mỗi kết luận đều chỉ ngược lại được một trang nào đó lần này thực sự đã đọc, viết rõ xuất xứ và thời gian; kết luận then chốt có hai nguồn độc lập; chỗ yếu hoặc mâu thuẫn lẫn nhau đã nói rõ nguyên nhân.

## Khi nào dừng lại và giao cho người dùng

Khi nội dung muốn xem phải đăng nhập mới xem được, hoặc bước tiếp theo biến thành những việc như đặt hẹn, mua hàng, đăng ký cần chính người dùng quyết định hoặc trả tiền, hãy giao kết quả đã tra được cho người dùng.
