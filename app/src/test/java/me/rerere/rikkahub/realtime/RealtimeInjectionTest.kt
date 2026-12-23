package me.rerere.rikkahub.realtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RealtimeInjectionTest {

    private fun record(
        atMs: Long,
        category: RealtimeInjection.Category,
        app: String = "微信",
        title: String = "小明",
        text: String = "",
    ) = RealtimeInjection.Record(atMs, category, app, title, text)

    @Test
    fun `推送只推动向不带显示内容`() {
        // 打字：只说在打字，不带打了什么
        assertEquals(
            "她在微信「小明」窗口打字",
            RealtimeInjection.movementOnlyText(
                record(1, RealtimeInjection.Category.CHAT, text = "她打字：秘密内容")
            )
        )
        // 聊天快照/识字：只说在聊天，不带屏幕文字
        assertEquals(
            "她在微信「小明」窗口聊天",
            RealtimeInjection.movementOnlyText(
                record(2, RealtimeInjection.Category.CHAT, text = "对方说的话")
            )
        )
        // 通知：只说谁发来，不带正文
        assertEquals(
            "「小明」发来微信通知",
            RealtimeInjection.movementOnlyText(
                record(3, RealtimeInjection.Category.NOTIFICATION, text = "通知正文")
            )
        )
        // 软件开关：只说打开了什么、在哪个窗口
        assertEquals(
            "她刚打开微信「小明」窗口",
            RealtimeInjection.movementOnlyText(
                record(4, RealtimeInjection.Category.APP_SWITCH, text = "打开了微信")
            )
        )
        // 心潮后端单独走桥，不进动向队列
        assertNull(
            RealtimeInjection.movementOnlyText(
                record(5, RealtimeInjection.Category.BACKEND, app = "心潮", text = "想她")
            )
        )
    }

    @Test
    fun `动向排队逐条连续相同只留一条`() {
        val now = 1_000_000L
        val eligible = listOf(
            record(now - 5_000, RealtimeInjection.Category.APP_SWITCH, text = "打开了微信") to 1,
            // 整屏快照多行都映射成「在聊天」，只排一条
            record(now - 4_000, RealtimeInjection.Category.CHAT, text = "第一行") to 1,
            record(now - 3_000, RealtimeInjection.Category.CHAT, text = "第二行") to 1,
            record(now - 2_000, RealtimeInjection.Category.CHAT, text = "她打字：在吗") to 1,
            record(now - 1_000, RealtimeInjection.Category.NOTIFICATION, text = "正文") to 1,
        )
        val (queue, _) = RealtimeInjection.buildMovementQueue(eligible, 0L, now)
        assertEquals(
            listOf(
                "她刚打开微信「小明」窗口",
                "她在微信「小明」窗口聊天",
                "她在微信「小明」窗口打字",
                "「小明」发来微信通知",
            ),
            queue.map { it.movement }
        )
    }

    @Test
    fun `过期和切回前的聊天不排队队列超长丢最旧`() {
        val now = 10_000_000L
        val expired = record(
            now - 16 * 60_000L, RealtimeInjection.Category.APP_SWITCH, text = "打开了微信"
        ) to 1
        val beforeReturn = record(
            now - 60_000L, RealtimeInjection.Category.CHAT, text = "旧快照"
        ) to 1
        val many = (1..15).map { i ->
            record(
                now - (15 - i) * 1_000L,
                RealtimeInjection.Category.APP_SWITCH,
                app = "应用$i",
                title = "",
                text = "打开了应用$i",
            ) to 1
        }
        val (queue, _) = RealtimeInjection.buildMovementQueue(
            listOf(expired, beforeReturn) + many,
            chatCutoffMs = now - 30_000L,
            nowMs = now,
        )
        assertEquals(12, queue.size)
        assertTrue(queue.first().movement.contains("应用4"))
        assertTrue(queue.last().movement.contains("应用15"))
    }
}
