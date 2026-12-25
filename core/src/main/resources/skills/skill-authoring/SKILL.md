---
name: skill-authoring
display: Viết kỹ năng
description: Tạo mới, nhập hoặc sửa một kỹ năng cho Phòng AI
aliases: ["tạo kỹ năng", "tạo kỹ năng mới", "viết một kỹ năng", "lưu kỹ năng", "nhập kỹ năng", "sửa kỹ năng", "skill"]
terms: ["kỹ năng", "cách làm", "quy trình", "các bước", "mẫu", "sau này cứ làm như vậy", "lưu thành kỹ năng", "nhập vào", "viết lại"]
---
## Khi nào thì viết

- Khi người dùng nói rõ muốn "tạo một kỹ năng", "lưu cách làm này lại", "nhập đoạn này thành kỹ năng", "sửa một kỹ năng nào đó" thì viết. Chỉ bàn cách làm, hỏi có làm được không, thì trước hết trả lời, đừng tự lưu.
- Kỹ năng viết về cách làm một loại việc về sau, không phải sự thật hay sở thích dùng một lần. Loại như "tôi không ăn rau mùi" là ký ức, không phải kỹ năng.
- Thứ duy nhất viết được kỹ năng là `skill_save`. Khi trong tay không có công cụ này, nói thẳng cho người dùng biết lần này không lưu được, đừng nói đã lưu xong.

## Trước hết kiểm tra đã có chưa

1. Dùng `skill_search` tra một lần theo cách nói của loại việc này.
2. Có một kỹ năng cá nhân (personal) đúng là loại việc này: dùng `skill_read` đọc toàn văn, sửa trên cơ sở của nó, khi lưu dùng lại tên của nó, kèm theo version đã đọc được. Đừng tạo thêm một bản nữa cho cùng một loại việc.
3. Chỉ có kỹ năng tích hợp sẵn khớp: kỹ năng tích hợp sẵn không sửa được. Khi người dùng muốn cách làm khác, đặt một tên khác viết thành kỹ năng của riêng mình, và nói cho người dùng biết về sau sẽ làm theo bản nào.

## Nói rõ trước rồi mới viết

Khi người dùng chỉ đưa một câu mơ hồ ("giúp tôi tạo một kỹ năng đặt cà phê"), trước hết dùng `ask_user` hỏi rõ một hai điểm ảnh hưởng nhất tới cách làm: ở App hoặc trang web nào, làm tới bước nào thì dừng, có yêu cầu cố định nào không. Liệt kê các ý chính định lưu thành mấy dòng cho người dùng xác nhận, rồi mới lưu. Người dùng đã nói rõ cách làm, hoặc đã dán nội dung đầy đủ tới, thì không cần hỏi nữa.

## Cách viết

Cả bản là một tài liệu: phần đầu cộng năm mục nhỏ, tiêu đề viết đúng như vậy, toàn văn không quá 4000 ký tự.

```
---
name: order-coffee
display: Đặt cà phê
description: Dùng khi người dùng muốn đặt một ly cà phê giao tận nơi hoặc tự lấy
aliases: ["đặt cà phê", "mua một ly cà phê"]
---
## Lối vào
## Các bước
## Chỗ dễ sai
## Cách nhận biết đã xong
## Khi nào dừng lại và giao cho người dùng
```

- name dùng chữ thường tiếng Anh, số và dấu gạch nối, nói rõ là loại việc gì; display là tên ngắn bằng tiếng Việt.
- description viết một câu "khi nào thì dùng", đưa các cách nói có thể có của người dùng vào aliases: về sau kỹ năng có được dùng tới hay không là nhờ hai chỗ này.
- Lối vào viết bắt đầu từ đâu (App nào, trang web nào hoặc tìm kiếm); Các bước viết câu ngắn có đánh số, mỗi bước một hành động, ghi tên nút và tên trang, không ghi tọa độ.
- Những thứ mỗi lần một khác (tên người, số tiền, địa chỉ, đoạn chữ cần gửi) viết thành `<tham số>` hoặc "người liên hệ do người dùng chỉ định", không ghi chết.
- Chỗ dễ sai viết những điểm dễ đi lệch và cách né; Cách nhận biết đã xong viết làm xong thì nhìn thấy kết quả ở đâu; Khi nào dừng lại viết những lúc cần người dùng đăng nhập, thanh toán, xác nhận hoặc lựa chọn.
- Dấu backtick chỉ dùng để bọc tên công cụ; tên App, chữ trên nút thì không dùng backtick. Không viết mật khẩu, mã xác minh, số thẻ và thông tin riêng tư của người khác.
- Thà ngắn còn hơn dài: những gì model tự biết rồi thì khỏi viết, chỉ viết cách làm riêng của loại việc này và những chỗ dễ vấp.

## Nhập nội dung người dùng dán vào

Khi người dùng dán tới một kỹ năng, ghi chú hoặc quy trình viết ở nơi khác, hãy viết lại nó thành định dạng ở trên: giữ lại chính cách làm, bỏ đi những thứ không liên quan tới nơi này (lệnh của phần mềm khác, công cụ không dùng được trên điện thoại, script), mục nhỏ nào nội dung còn thiếu thì bổ sung một hai câu theo ý gốc. Những thứ như tài khoản, mật khẩu trong nguyên văn đừng mang vào.

## Lưu lại và báo cho người dùng

1. Dùng `skill_save` để lưu: markdown là cả tài liệu, quote chép nguyên văn lời người dùng lần này bảo bạn tạo hoặc sửa kỹ năng.
2. Kết quả ok mới tính là đã lưu. Theo kết quả nói cho người dùng biết: kỹ năng tên là gì, là tạo mới hay đã sửa bản có sẵn, trong "Cài đặt › Ký ức & dữ liệu" xem được, lần sau gặp loại việc này sẽ thử dùng nó trước.
3. Khi kết quả thất bại, sửa theo nguyên nhân rồi lưu lại một lần; vẫn không được thì nói thật là chưa lưu được, vì sao, đừng nói đã tạo xong.
4. Đổi tên, xóa ở đây không làm được: mời người dùng vào "Cài đặt › Ký ức & dữ liệu" xóa bản cũ; muốn đổi tên thì lưu thêm một bản theo tên mới, rồi mời người dùng xóa bản cũ.

## Cách nhận biết đã xong

`skill_save` trả về ok, tên trong kết quả chính là bản định lưu; tên, tạo mới hay sửa đổi nói trong câu trả lời, khớp với kết quả.
