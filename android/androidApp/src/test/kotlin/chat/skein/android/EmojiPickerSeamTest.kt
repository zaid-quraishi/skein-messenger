package chat.skein.android

import org.junit.Assert.assertEquals
import org.junit.Test

class EmojiPickerSeamTest {

    @Test
    fun `AndroidPlatform's emoji picker is the emoji2 one`() {
        val getter = AndroidPlatform::class.java.declaredMethods.single { it.name == "getEmojiPicker" && !it.isBridge }
        assertEquals(AndroidEmojiPickerUi::class.java, getter.returnType)
    }
}
