package io.github.hypercar.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarVoiceIntentRouterTest {
    @Test
    fun parsesNavigationIntents() {
        assertEquals(CarVoiceIntent.Navigate("东方明珠"), CarVoiceIntentRouter.parse("帮我导航去东方明珠。"))
        assertEquals(CarVoiceIntent.Navigate("虹桥机场"), CarVoiceIntentRouter.parse("导航到虹桥机场！"))
        assertEquals(CarVoiceIntent.Navigate("Central Park"), CarVoiceIntentRouter.parse("Navigate to Central Park"))
        assertEquals(CarVoiceIntent.NavigateHome, CarVoiceIntentRouter.parse("导航回家"))
        assertEquals(CarVoiceIntent.NavigateHome, CarVoiceIntentRouter.parse("请带我回家"))
        assertEquals(CarVoiceIntent.NavigateWork, CarVoiceIntentRouter.parse("去公司"))
        assertEquals(CarVoiceIntent.StopNavigation, CarVoiceIntentRouter.parse("退出导航。"))
    }

    @Test
    fun parsesMusicIntents() {
        assertEquals(CarVoiceIntent.MusicPlay, CarVoiceIntentRouter.parse("继续播放"))
        assertEquals(CarVoiceIntent.MusicPause, CarVoiceIntentRouter.parse("暂停音乐"))
        assertEquals(CarVoiceIntent.MusicNext, CarVoiceIntentRouter.parse("下一首"))
        assertEquals(CarVoiceIntent.MusicPrevious, CarVoiceIntentRouter.parse("上一首"))
        assertEquals(CarVoiceIntent.MusicSearch("周杰伦稻香"), CarVoiceIntentRouter.parse("帮我播放周杰伦稻香"))
        assertEquals(CarVoiceIntent.MusicSearch("Bohemian Rhapsody"), CarVoiceIntentRouter.parse("Play Bohemian Rhapsody"))
    }

    @Test
    fun parsesPhoneIntents() {
        assertEquals(CarVoiceIntent.AnswerCall, CarVoiceIntentRouter.parse("接电话"))
        assertEquals(CarVoiceIntent.HangupCall, CarVoiceIntentRouter.parse("挂断"))
        assertEquals(CarVoiceIntent.CallContact("张三"), CarVoiceIntentRouter.parse("帮我给张三打电话"))
        assertEquals(CarVoiceIntent.CallContact("Mom"), CarVoiceIntentRouter.parse("Call Mom"))
        assertEquals(CarVoiceIntent.CallNumber("10086"), CarVoiceIntentRouter.parse("拨打 10086"))
        assertEquals(CarVoiceIntent.CallNumber("+8613800138000"), CarVoiceIntentRouter.parse("打给 +86 138-0013-8000"))
    }

    @Test
    fun fallsBackToUnknownForGeneralQueries() {
        assertEquals(
            CarVoiceIntent.Unknown("今天上海天气怎么样"),
            CarVoiceIntentRouter.parse("今天上海天气怎么样？"),
        )
    }

    @Test
    fun mapsLlmStructuredActions() {
        assertEquals(CarVoiceIntent.Navigate("外滩"), CarVoiceIntentRouter.fromLlmAction("navigate", "外滩"))
        assertEquals(CarVoiceIntent.MusicNext, CarVoiceIntentRouter.fromLlmAction("music_next", null))
        assertEquals(CarVoiceIntent.CallContact("李四"), CarVoiceIntentRouter.fromLlmAction("call_contact", "李四"))
        assertNull(CarVoiceIntentRouter.fromLlmAction("navigate", "   "))
        assertNull(CarVoiceIntentRouter.fromLlmAction("unknown_action", "x"))
    }
}
