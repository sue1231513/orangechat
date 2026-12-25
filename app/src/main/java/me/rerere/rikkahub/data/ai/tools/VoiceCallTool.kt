package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.VoiceCallService
import me.rerere.common.android.Logging

/**
 * 她拨来电话、正在响铃时专用的接听决策工具。
 * 后台不靠解析他的文字猜接/拒：他先自然说一句话，再调用这个工具发出信号，
 * 系统收到信号才真正接通或拒接。只在接听决策这一轮生成里提供，不进普通聊天工具表。
 */
fun createAnswerVoiceCallTool(onDecision: (Boolean) -> Unit): Tool = Tool(
    name = "answer_voice_call",
    description = "Answer or decline the incoming call that is ringing right now. " +
        "First say one short, natural sentence to her in your reply text, then you MUST call this tool exactly once: " +
        "accept=true to pick up (your sentence becomes the first thing you say on the call), " +
        "accept=false to decline (your sentence is left for her after she sees the call was declined). " +
        "Do not mention this tool or the decision process in your sentence.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putJsonObject("accept") {
                    put("type", "boolean")
                    put("description", "True to answer the call, false to decline it.")
                }
            },
            required = listOf("accept")
        )
    },
    execute = { args ->
        val accept = args.jsonObject["accept"]?.jsonPrimitive?.booleanOrNull
            ?: error("answer_voice_call requires boolean accept")
        onDecision(accept)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("success", true)
                    put("accept", accept)
                }.toString()
            )
        )
    }
)

/**
 * AI 主动挂断语音/视频通话的系统工具
 *
 * 场景：AI 在通话中生气/不想聊了/觉得该挂了，
 * 可以在思考链里决定调用这个工具突然挂断，
 * 用户看到的只是 "对方已挂断" + 聊天框追加的话
 */
fun createEndVoiceCallTool(context: Context, conversationId: String): Tool = Tool(
    name = "end_voice_call",
    description = "Hang up the current voice/video call yourself (主动挂断). " +
        "You already have request_voice_call to call her proactively; this is the matching hang-up tool. " +
        "Use it whenever you want to end the call — upset, don't want to talk anymore, " +
        "the conversation should end, or you called and want to cancel while it is still ringing. " +
        "First say one short natural goodbye/explanation in your reply text, then you MUST call this tool: " +
        "only saying '我挂了' in text does NOT hang up. " +
        "After you call it the call ends immediately, she sees '对方已挂断', " +
        "and the system will tell you '你已挂断' and let you leave a follow-up message in chat, " +
        "so you will know you were the one who hung up.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putJsonObject("reason") {
                    put("type", "string")
                    put("description", "Optional internal reason for hanging up (not shown to user, logged only).")
                }
            },
            required = emptyList()
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val reason = params["reason"]?.jsonPrimitive?.contentOrNull ?: "AI decided to hang up"

        try {
            // 绑窗口：别的窗口的生成不能挂掉这通电话
            if (VoiceCallService.activeConversationId.value != conversationId) {
                return@Tool listOf(UIMessagePart.Text(
                    buildJsonObject {
                        put("success", false)
                        put("error", "No active voice call in this conversation to end")
                    }.toString()
                ))
            }

            Logging.log("VoiceCallTool", "AI hanging up call, reason: $reason")

            // 直接调活着的服务实例挂断：通话页 bind 着服务时 stopService
            // 停不掉它，只发 stop 信号电话根本不会挂。
            val hungUp = VoiceCallService.requestAiHangUp(context)
            if (!hungUp) {
                return@Tool listOf(UIMessagePart.Text(
                    buildJsonObject {
                        put("success", false)
                        put("error", "Call service is not running; the call was not ended")
                    }.toString()
                ))
            }

            listOf(UIMessagePart.Text(
                buildJsonObject {
                    put("success", true)
                    put("message", "Voice call ended. The user sees 'The other party hung up' and returns to chat, where you will get a chance to leave her a follow-up message.")
                }.toString()
            ))
        } catch (e: Exception) {
            Logging.log("VoiceCallTool", "Failed to end call: ${e.message}")
            listOf(UIMessagePart.Text(
                buildJsonObject {
                    put("success", false)
                    put("error", e.message ?: "Unknown error")
                }.toString()
            ))
        }
    }
)
