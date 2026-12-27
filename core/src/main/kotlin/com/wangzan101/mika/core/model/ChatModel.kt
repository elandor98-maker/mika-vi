package com.wangzan101.mika.core.model

interface ChatModel {
    val capabilities: Capabilities

    /** 模型名,只用于记录。 */
    val name: String get() = ""

    /** 失败时抛 [ModelError]。 */
    suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply
}

/**
 * Chuỗi nhiều nhà/key có thể bị vòng lặp yêu cầu xoay sang mắt xích kế tiếp ngay trong cùng
 * nhiệm vụ — dùng khi mô hình vừa trả lời bỏ cuộc/chưa hoàn thành bằng chữ (không phải lỗi
 * HTTP hết lượt): nhà vừa bỏ cuộc bị bỏ qua một nhịp, nhà kế tiếp trong chuỗi gánh tiếp,
 * nhiệm vụ không dừng chờ người dùng (anh chốt 26/12/2026).
 */
interface RotatableChatModel : ChatModel {
    fun rotateAfterGiveUp()
}

/**
 * Gợi ý cho MỘT lượt gọi kế tiếp (Phòng AI 3.51): việc đơn giản lượt đầu ép gọi công cụ
 * (tool_choice required/any) để nhà free không stream suy luận mãi không ra tool-call;
 * việc đơn giản cũng hưởng trần stream ngắn + hedge sớm ở chuỗi nhà. Tầng gọi đặt trước
 * mỗi lượt, chuỗi/lớp bọc truyền xuống từng mắt xích; nhà không nhận ép công cụ thì tự
 * gửi lại không ép (fallback trong từng adapter).
 */
data class CallHints(
    val forceToolCall: Boolean = false,
    val forceToolName: String? = null,
    val simpleTask: Boolean = false,
    /** Tự chọn mức (anh chốt 27/12): việc đơn giản reasoning thấp trả nhanh; việc khó/kẹt tối đa. */
    val fastReasoning: Boolean = false,
    /** Đo từng nhà trong lượt này: dòng tiếng Việt sẵn để ghi Diễn biến. */
    val onProviderTiming: ((String) -> Unit)? = null,
)

interface HintedChatModel : ChatModel {
    var callHints: CallHints
}

/** 支持逐段文字的模型；不支持的实现继续走 [ChatModel.complete]。 */
interface StreamingChatModel : ChatModel {
    /** [onText] 收到的是本次请求已生成的可见文字全文；不包含模型私有思考或工具参数。 */
    suspend fun completeStreaming(
        system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit,
    ): ModelReply
}
