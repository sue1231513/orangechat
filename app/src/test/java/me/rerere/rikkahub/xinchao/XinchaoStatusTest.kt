package me.rerere.rikkahub.xinchao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class XinchaoStatusTest {

    @Test
    fun parseSignalLabelExtractsNowLine() {
        val msg = "想她的劲儿两个小时没下去了。\n此刻：想她（涌）、牵挂（涨）；情绪 安心"
        assertEquals("此刻：想她（涌）、牵挂（涨）；情绪 安心", XinchaoStatus.parseSignalLabel(msg))
    }

    @Test
    fun parseSignalLabelRejectsPlainText() {
        assertNull(XinchaoStatus.parseSignalLabel("她在小屋留了话"))
        assertNull(XinchaoStatus.parseSignalLabel("此刻：有点想她"))
    }

    @Test
    fun parseSignalLabelHandlesVariantsAndRejectsNonTier() {
        // 半角冒号 + 后面还有全角冒号，不能切错
        assertEquals(
            "此刻：想她（涌）；情绪：安心",
            XinchaoStatus.parseSignalLabel("【心潮】想她了\n此刻: 想她（涌）；情绪：安心")
        )
        // 普通括号不是档位，不认；此刻情绪行不是此刻行
        assertNull(XinchaoStatus.parseSignalLabel("此刻：有点想她（真的）"))
        assertNull(XinchaoStatus.parseSignalLabel("此刻情绪：平静（愉悦=0.61）"))
    }

    @Test
    fun parseSignalLabelAcceptsTierSubtype() {
        // 4.0 细分写法：偏爱（涨·吃醋）
        assertEquals(
            "此刻：偏爱（涨·吃醋）；情绪 安心",
            XinchaoStatus.parseSignalLabel("【心潮】有点吃醋。\n此刻：偏爱（涨·吃醋）；情绪 安心")
        )
    }

    @Test
    fun parseContextLabelEmotionWithoutParenStopsAtNextSegment() {
        val ctx = "[心潮动态状态]\n意识=awake 此刻情绪：平静 当前驱力：想她=0.55；牵挂=0.31"
        assertEquals("此刻：想她（平）、牵挂（落）；情绪 平静", XinchaoStatus.parseContextLabel(ctx))
    }

    @Test
    fun parseContextLabelBuildsFullLabel() {
        val ctx = "[心潮动态状态]\n意识=awake 此刻情绪：平静（愉悦=0.61 唤醒=0.34） 当前驱力：想她、想黏着她=0.55；牵挂、在意对方好不好=0.31；分享欲：有话想说=0.52"
        assertEquals("此刻：想她（平）、牵挂（落）、分享欲（平）；情绪 平静", XinchaoStatus.parseContextLabel(ctx))
    }
}
