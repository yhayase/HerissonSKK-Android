package se.haya.skk.testeditor

import androidx.test.ext.junit.runners.AndroidJUnit4
import se.haya.skk.core.EditableBuffer
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** JVM と同じ ICU データを APK に含め、Android の実行環境でも読み込めることを確認します。 */
@RunWith(AndroidJUnit4::class)
class CoreUnicodeTest {
    @Test fun clustersAreDeletedAsUnitsOnAndroid() {
        for (cluster in listOf("か\u3099", "👩🏽‍💻", "🇯🇵", "\u0915\u094D\u0937")) {
            val buffer = EditableBuffer("前$cluster")
            buffer.backspace()
            assertEquals("前", buffer.text)
        }
    }
}
