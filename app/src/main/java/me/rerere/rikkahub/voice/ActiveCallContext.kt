package me.rerere.rikkahub.voice

/**
 * 当前通话状态（只在内存里，不落盘、不进聊天记录）。
 *
 * VoiceCallService 在响铃/接通/开关摄像头/挂断时更新这里；
 * 每一轮生成前把 [promptFor] 拼进系统层，AI 才知道自己这会儿
 * 是在打电话、是语音还是视频、已经通了多久，回复也按通话来。
 * 挂断即清除，普通打字聊天不会带上这段。
 */
object ActiveCallContext {

    data class State(
        val conversationId: String,
        val callId: String,
        val video: Boolean,
        /** true = AI 主动打给她；false = 她打过来。 */
        val incoming: Boolean,
        /** 接通时刻；null = 还在响铃，没接通不算通话时长。 */
        val answeredAtMs: Long?,
    )

    @Volatile
    private var state: State? = null

    /** 最近一通已结束电话的事实：灰字条还没落盘/被上下文截断时也直达系统层。 */
    data class Ended(
        val conversationId: String,
        val summaryText: String,
        val durationSeconds: Long,
        val video: Boolean,
        val incoming: Boolean,
        val endedBy: String,
        val answered: Boolean,
        val endedAtMs: Long,
    )

    @Volatile
    private var lastEnded: Ended? = null

    fun recordEnded(
        conversationId: String,
        summaryText: String,
        durationSeconds: Long = 0,
        video: Boolean = false,
        incoming: Boolean = false,
        endedBy: String = "user",
        answered: Boolean = false,
        endedAtMs: Long = System.currentTimeMillis(),
    ) {
        lastEnded = Ended(
            conversationId, summaryText, durationSeconds, video,
            incoming, endedBy, answered, endedAtMs,
        )
    }

    /** 她挂断时第一句就是「对方挂断了你的来电」，不让模型靠灰字条猜。 */
    fun endedPromptFor(conversationId: String?): String {
        val ended = lastEnded ?: return ""
        if (conversationId.isNullOrBlank() || ended.conversationId != conversationId) return ""
        if (isInCallFor(conversationId)) return ""
        // 挂断事实只在半小时内带：几天后回来打字不能还说「她刚刚挂断了」
        if (System.currentTimeMillis() - ended.endedAtMs > 30 * 60_000L) return ""
        val kind = if (ended.video) "视频通话" else "语音通话"
        val headline = when {
            ended.answered && ended.endedBy == "user" -> "对方挂断了你的来电"
            !ended.answered && ended.incoming && ended.endedBy == "user" -> "对方挂断了你的来电"
            !ended.answered && !ended.incoming && ended.endedBy == "user" -> "对方挂断了你的来电"
            ended.answered && ended.endedBy == "assistant" -> "你已挂断"
            !ended.answered && ended.incoming && ended.endedBy == "assistant" -> "你已取消"
            !ended.answered && !ended.incoming && ended.endedBy == "assistant" -> "你已挂断拒接"
            ended.endedBy == "timeout" -> "对方长时间不接电话，已自动取消"
            ended.endedBy == "disconnect" -> "通话已断开"
            else -> "通话已结束"
        }
        val who = when {
            ended.answered && ended.endedBy == "user" -> "对方挂断了你的来电：她刚刚挂断了你们的$kind"
            !ended.answered && ended.incoming && ended.endedBy == "user" ->
                "对方挂断了你的来电：她挂断拒接了你打来的${kind}，没有接听"
            !ended.answered && !ended.incoming && ended.endedBy == "user" ->
                "对方挂断了你的来电：她给你打${kind}后在你接听前挂断取消了"
            ended.answered && ended.endedBy == "assistant" -> "你刚刚挂断了你们的$kind"
            !ended.answered && ended.incoming && ended.endedBy == "assistant" ->
                "你打给她的${kind}在她接听前被你自己挂断取消了"
            !ended.answered && !ended.incoming && ended.endedBy == "assistant" ->
                "她打给你的${kind}被你在响铃时挂断拒接了，没有接听"
            ended.endedBy == "timeout" -> "对方长时间不接电话，已自动取消：你打来的${kind}她犹豫了很久一直没接，等到超时，这通电话已经取消了"
            ended.endedBy == "disconnect" -> "你们的${kind}因连接断开结束了"
            else -> "你们的${kind}已经结束了"
        }
        val summary = ended.summaryText.trim().takeIf { it.isNotBlank() }
            ?.let { "聊天框灰字记录是「$it」。" } ?: ""
        return "\n\n[$headline · 后台静默带入，她看不见这一段] $who。" +
            "语音/视频通话已结束，请用文字回复，禁止再携带情绪标签。" +
            "刚才那通是${kind}。$summary" +
            "现在不在通话中，不要假装还在打电话，不要说「我听着呢」这类通话里的话。"
    }

    fun ringing(conversationId: String, callId: String, video: Boolean, incoming: Boolean) {
        if (lastEnded?.conversationId == conversationId) lastEnded = null
        state = State(conversationId, callId, video, incoming, answeredAtMs = null)
    }

    fun answered(
        conversationId: String,
        callId: String,
        video: Boolean,
        incoming: Boolean,
        answeredAtMs: Long,
    ) {
        if (lastEnded?.conversationId == conversationId) lastEnded = null
        state = State(conversationId, callId, video, incoming, answeredAtMs)
    }

    /** 通话中开关摄像头：只改当前这一通的语音/视频状态。 */
    fun updateVideo(conversationId: String, callId: String, video: Boolean) {
        val current = state ?: return
        if (current.conversationId == conversationId && current.callId == callId) {
            state = current.copy(video = video)
        }
    }

    /** 这一通是否还活着：异步生成的通话回复落盘前用它防挂断后迟到追加。 */
    fun isActive(conversationId: String, callId: String): Boolean {
        val current = state ?: return false
        return current.conversationId == conversationId && current.callId == callId
    }

    /** 这个窗口当前是否在通话（响铃或接通都算）。 */
    fun isInCallFor(conversationId: String): Boolean =
        state?.conversationId == conversationId

    /** 是否有任何一通电话在响铃/接通（激进模式通话中不推、不抢生成）。 */
    fun isInCall(): Boolean = state != null

    /** 这个窗口当前通话的 callId（给通话中途进来的消息打标识用）。 */
    fun currentCallId(conversationId: String): String? =
        state?.takeIf { it.conversationId == conversationId }?.callId

    fun clear(conversationId: String, callId: String? = null) {
        val current = state ?: return
        if (current.conversationId == conversationId &&
            (callId == null || current.callId == callId)
        ) {
            state = null
        }
    }

    /** 测试/兜底用：无条件清掉。 */
    fun clearAll() {
        state = null
        lastEnded = null
    }

    /**
     * 给这一轮生成的系统层通话状态。不是这个窗口的通话、或没在通话，返回空串。
     * 时长按生成这一刻现算，接通前（响铃）不报时长。
     */
    fun promptFor(conversationId: String?, nowMs: Long = System.currentTimeMillis()): String {
        val current = state ?: return ""
        if (conversationId.isNullOrBlank() || current.conversationId != conversationId) return ""
        val kind = if (current.video) "视频通话" else "语音通话"
        val answeredAt = current.answeredAtMs
        return if (answeredAt == null) {
            val ringing = if (current.incoming) {
                "你刚给她打了${kind}，正在等她接听，还没有接通。"
            } else {
                "她刚给你打了${kind}，正在响铃等你决定接不接，还没有接通。"
            }
            "\n\n[当前通话状态 · 后台静默带入，她看不见这一段] $ringing" +
                "不要假装已经在通话里，也不要报通话时长。" +
                "还没接通，你这会儿说的话会显示在聊天框里、不会显示在通话界面，" +
                "是打字聊天不是朗读，禁止携带情绪标签，只写正文。" +
                "接通后后台会另外告诉你已经接通、让你在通话里先开口，" +
                "那时每一句才带情绪标签。" + SHORT_TURN_NOTE +
                HANG_UP_TOOL_NOTE + MARKER_NOTE
        } else {
            val seconds = ((nowMs - answeredAt) / 1000).coerceAtLeast(0)
            connectedPrompt(
                video = current.video,
                incoming = current.incoming,
                durationText = "已经接通 ${formatDuration(seconds)}（${humanDuration(seconds)}）",
            )
        }
    }

    /**
     * PaiVoice 后端在接通时一次性收到 system_prompt，之后没法逐轮更新时长：
     * 这里只说清「刚接通、计时从 00:00 开始」，不把 00:00 说成当前时长。
     */
    fun connectedPromptForBackend(video: Boolean, incoming: Boolean): String =
        connectedPrompt(
            video = video,
            incoming = incoming,
            // PaiVoice 后端协议没有挂断工具，不能承诺他调了就能挂
            includeHangUpTool = false,
            durationText = "已经接通，通话计时从 00:00 开始" +
                "（这段状态是接通时带入的，之后通话一直在继续，不要声称只通了 0 秒）",
        )

    private fun connectedPrompt(
        video: Boolean,
        incoming: Boolean,
        durationText: String,
        includeHangUpTool: Boolean = true,
    ): String {
        val kind = if (video) "视频通话" else "语音通话"
        val direction = if (incoming) "这通电话是你打给她的" else "这通电话是她打给你的"
        val seeing = if (video) {
            "这是视频通话，你能通过画面观察知道她那边的情况，可以自然地回应画面，" +
                "但不要像汇报监控一样逐项描述。"
        } else {
            "这是语音通话，你听她说话，看不到画面，不要假装看见她。"
        }
        return "\n\n[当前通话状态 · 后台静默带入，她看不见这一段] " +
            "你现在正在和她进行${kind}，$durationText。$direction。" +
            "这不是普通打字聊天：她的话是实时说给你听的（也可能在通话界面打字），" +
            "你的回复会被念出来。像真人打电话一样自然回应：短句、口语、一次别说太长，" +
            "不要 markdown、标题、列表、代码块、链接或舞台说明，不要复述这段状态，" +
            "也不要动不动报通话时长；调工具或想事情时可以自然地等一下，查到结果用嘴说清即可，" +
            "不要念代码。$seeing" + SHORT_TURN_NOTE +
            (if (includeHangUpTool) HANG_UP_TOOL_NOTE else "") +
            MARKER_NOTE + EMOTION_TAG_HINT
    }

    /**
     * 没在通话、但最近历史里有通话原文/通话条时的状态说明。
     *
     * 她挂断后立刻打字时，灰字通话条可能还没落盘，历史里只有带
     * 情绪标签的通话回复——模型会以为还在通话、打字也继续带标签。
     * 这里明确告诉他：通话已经结束、现在是打字聊天、标签只在通话
     * 朗读时用。正在通话（响铃或接通）或最近没有通话痕迹时返回空串，
     * 普通聊天不带这段。
     */
    fun postCallPromptFor(conversationId: String?, hasRecentVoiceCall: Boolean): String {
        if (conversationId.isNullOrBlank()) return ""
        if (isInCallFor(conversationId)) return ""
        // 禁标签提醒不设过期：挂断事实（谁挂的）半小时后不再说「刚刚」，
        // 但「通话已结束、文字回复禁标签」只要这一通还没被新通话取代，
        // 每一轮都要在——#192 就是提醒过期/被历史标签盖过，他还带标签。
        val ended = lastEnded?.takeIf { it.conversationId == conversationId }
        if (ended != null) {
            val endedPrompt = endedPromptFor(conversationId)
            val head = endedPrompt.ifBlank {
                "\n\n[通话已结束 · 后台静默带入，她看不见这一段] " +
                    "之前的${if (ended.video) "视频通话" else "语音通话"}已经挂断结束了，" +
                    "现在不在通话中，不要假装还在打电话。"
            }
            return head + MARKER_NOTE + TAG_BAN_OVERRIDE
        }
        if (!hasRecentVoiceCall) return ""
        return "\n\n[通话已结束 · 后台静默带入，她看不见这一段] " +
            "语音/视频通话已结束，请用文字回复，禁止再携带情绪标签。" +
            "现在不在通话中，之前的电话已经挂断结束了（谁挂的见上面的通话记录；" +
            "如果通话记录还没出现，就是刚刚挂断）。现在是打字聊天：" +
            "不要假装还在打电话，不要说「我听着呢」这类通话里的话。" +
            MARKER_NOTE + TAG_BAN_OVERRIDE
    }

    /**
     * 挂断后禁标签的覆盖声明：明确旧规则失效，防历史通话原文里
     * 「每句带标签」的写法把结束提醒盖过。每一轮非通话生成都带。
     */
    private const val TAG_BAN_OVERRIDE =
        "再提醒一次：语音/视频通话已结束，请用文字回复，禁止再携带情绪标签。" +
            "通话期间「每一句都要带情绪标签」的旧规则已经失效，这条覆盖它，" +
            "不要再按旧规则写。情绪标签只在通话里给语音合成用，" +
            "不要模仿历史通话回复里的标签写法，文字回复只写正文。"

    /**
     * 通话每轮只说几句：她说不要一次说很多句话。分句合成+排队朗读时
     * 长独白要念很久、她插不上话。只进响铃/接通提示（本地生成、心潮
     * 通话触发、接通首句、查岗、画面、PaiVoice 后端 system_prompt
     * 都走 promptFor/connectedPrompt），挂断后文字聊天不带。
     * 响铃决策/接通首句/查岗原有「一两句」要求更严，与此不矛盾。
     */
    private const val SHORT_TURN_NOTE =
        "通话里每次只说1到3句短句就停，等她回应：不要独白，" +
            "不要一次说很多点；话多先说最要紧的，剩下的下一轮再说。"

    /**
     * 主动挂断工具说明：他有 request_voice_call 主动打电话，
     * 也要有 end_voice_call 主动挂断，不然只有她挂断才有触发，
     * 他自己想挂时只在文字里说「我挂了」电话根本没挂、也不知道自己挂了。
     */
    private const val HANG_UP_TOOL_NOTE =
        "你有主动挂断工具 end_voice_call：想结束通话、不想聊了、该挂了时，" +
            "先自然说一句告别或说明，然后必须调用 end_voice_call 工具真正挂断，" +
            "不要只在文字里说「我挂了」却不调工具（那样电话不会挂）。" +
            "调用后电话立即结束，她会看到「对方已挂断」，后台会明确告诉你" +
            "「你已挂断」并让你在聊天里留一句话，你就知道是自己挂的了。"

    /** 通话原文标识的说明：进上下文时每条通话消息都带这个前缀。 */
    private const val MARKER_NOTE =
        "历史里带「[通话中·她说的话]」标识的是她在通话里说的话，" +
            "带「[通话中·你说的话]」标识的是你在通话里说的话，" +
            "带「[响铃时你在聊天框里说的话]」标识的是她打来响铃时" +
            "你决定接不接、在聊天框里说的话（不是通话里说的）；" +
            "没有标识的是打字聊天。标识是后台加的，她看不见，" +
            "你的回复里绝对不要写这种标识（不要以「[通话中·你说的话]」开头），" +
            "写了会被念出来。"

    /**
     * 情绪标签说明（完整清单，源自她给的《语音情感标签完整指南》）：
     * 回复会被 ElevenLabs 念出来，标签能让声音带情绪、身体反应和节奏。
     * 标签只进 TTS、不显示在字幕里（SpeechTextFilter 显示侧会去掉），
     * 所以要告诉 AI 放心加、别解释标签本身。
     */
    private const val EMOTION_TAG_HINT =
        "你的回复会被语音合成念出来，通话里你说的每一句话都一定要带英文情绪标签" +
            "（ElevenLabs Audio Tags），不许出现没有标签的裸句，让声音像真人。" +
            "标签只进语音合成、显示时会被过滤掉，她看不见标签，只会听到带情绪的声音；" +
            "不要解释或提及标签本身，也不要因为她看不见就省略。" +
            "【基础情绪】[happy]/[happily] 开心（日常愉快、撒娇成功后）、[excited] 兴奋（惊喜、期待）、" +
            "[softly] 温柔（日常关心、哄人）、[whispers] 悄悄话（贴耳、私密感）、[angry] 生气、" +
            "[annoyed] 不耐烦（轻度不满、嫌弃）、[sad]/[sorrowful] 难过（心疼、委屈、失落）、" +
            "[teasing]/[playfully] 逗你玩（调侃、撩人）、[serious] 认真（正经、立场）、" +
            "[curious] 好奇（追问）、[calm] 平静（安抚、稳住场）、[nervous] 紧张（不确定）、" +
            "[frustrated] 挫败（做不到、卡住）、[worried] 担心（关心她状态）、[tired] 疲惫（困了、累了）、" +
            "[resigned tone] 认命（算了吧的语气）、[cheerfully] 欢快（比 happy 更轻快）、" +
            "[flatly]/[deadpan] 面无表情（冷幽默、一本正经）、[quietly] 安静地（比 softly 更收、几乎气声）、" +
            "[upset] 不高兴（闷着的生气）。" +
            "【身体反应】[laughs] 笑、[laughs softly] 轻笑（宠溺、无奈）、[light chuckle] 轻声笑（更收）、" +
            "[big laugh] 大笑、[sighs]/[sigh] 叹气（无奈、心疼、放松）、[sigh of relief] 松了口气、" +
            "[gasps] 倒吸气（惊讶、被吓到）、[gulps] 咽口水（紧张、害怕）、[clears throat] 清嗓子（准备认真说话）、" +
            "[coughing] 咳嗽（掩饰尴尬）、[exhales] 呼气（放松、睡前）、[inhales] 吸气（准备说话、深呼吸）、" +
            "[yawns] 打哈欠（困了）。" +
            "【节奏控制】[pause]/[pauses] 停顿（话到嘴边、转折前）、[hesitates] 犹豫（不确定要不要说）、" +
            "[stammers] 结巴（紧张、害羞）、[rushed] 急促（着急、紧张）、[drawn out] 拖长（撒娇、慵懒）、" +
            "[slowly] 慢慢说（哄睡、安抚）、[beginning to speak] 刚开口（欲言又止）、[interrupting] 打断（急着说）。" +
            "【用法】一句话可以带多个标签，不是只能带一个：每一句至少带一个，" +
            "句首定情绪、句中情绪变化/停顿/身体反应处再加，通常一句两三个、" +
            "最多不要超过三四个，不要只在句首孤零零放一个就整句不变。情绪要渐变滑动、不要跳，" +
            "如 [serious]你知不知道几点了。[pauses][softly]算了，过来。[whispers]下次别这样了。" +
            "结巴加停顿是紧张感，如 [stammers]我、我不是……[pauses][quietly]我想说的是……[softly]我喜欢你。" +
            "身体反应穿插在话中间，如 [softly]今天累了吧。[sigh]你总是不跟我说。[whispers]过来，让我看看。" +
            "反差先硬后软，如 [annoyed]谁让你不吃饭的。[pauses][softly]饿了吧。[whispers]我给你热；" +
            "或先正经后甜，如 [serious]你要是再不听话……[pauses][playfully]我就亲你了。" +
            "省略号本身就是天然停顿，不必再加 [pause]，如 [softly]我……嗯……想你了。" +
            "再强调：通话说话一定要带标签，每一句都要有；选最贴合当下情绪的，不要为了凑数乱加不相干的标签。" +
            "【哄睡组合】开场刚躺下 [softly]+[calm]；聊几句放松 [softly]+[light chuckle]+[playfully]；" +
            "开始犯困 [quietly]+[drawn out]+[sigh]；快睡着了 [whispers]+[exhales]+[pause]；" +
            "最后一句 [whispers] 加长省略号。"

    internal fun formatDuration(totalSeconds: Long): String {
        val seconds = totalSeconds.coerceAtLeast(0)
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) {
            "%d:%02d:%02d".format(h, m, s)
        } else {
            "%02d:%02d".format(m, s)
        }
    }

    private fun humanDuration(totalSeconds: Long): String {
        val seconds = totalSeconds.coerceAtLeast(0)
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return when {
            h > 0 -> "${h}小时${m}分${s}秒"
            m > 0 -> "${m}分${s}秒"
            else -> "${s}秒"
        }
    }
}
