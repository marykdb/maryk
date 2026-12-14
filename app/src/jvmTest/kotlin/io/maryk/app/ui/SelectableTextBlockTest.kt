package io.maryk.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.asAwtTransferable
import io.maryk.app.ui.browser.SelectableTextBlock
import java.awt.datatransfer.DataFlavor
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalComposeUiApi::class)
class SelectableTextBlockTest {
    @Test
    fun selectAllAndCopyStayInsideTheFocusedBlock() {
        val clipboard = object : Clipboard {
            var copied: Any? = null
            override suspend fun getClipEntry(): ClipEntry? = null
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                copied = clipEntry?.asAwtTransferable?.getTransferData(DataFlavor.stringFlavor)
            }
        }
        var dismissals = 0
        val scene = ImageComposeScene(320, 120) {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Column(Modifier.onKeyEvent {
                    if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) return@onKeyEvent false
                    dismissals++
                    true
                }) {
                    SelectableTextBlock { Text("Book 200") }
                    SelectableTextBlock { Text("Beloved") }
                }
            }
        }
        try {
            val mac = System.getProperty("os.name").startsWith("Mac")
            fun render() = repeat(3) { scene.render(System.nanoTime()).close() }
            @OptIn(InternalComposeUiApi::class)
            fun press(key: Key, command: Boolean = false) {
                for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) {
                    scene.sendKeyEvent(KeyEvent(key, type, isCtrlPressed = command && !mac, isMetaPressed = command && mac))
                }
                render()
            }
            render()
            press(Key.Tab)
            press(Key.A, command = true)
            press(Key.C, command = true)
            assertEquals("Book 200", clipboard.copied)
            press(Key.Escape)
            assertEquals(0, dismissals)
            press(Key.Escape)
            assertEquals(1, dismissals)
            press(Key.Tab)
            press(Key.A, command = true)
            press(Key.C, command = true)
            assertEquals("Beloved", clipboard.copied)
        } finally {
            scene.close()
        }
    }
}
