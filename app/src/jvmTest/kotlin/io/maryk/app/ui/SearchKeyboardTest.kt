package io.maryk.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import io.maryk.app.data.QuerySearchField
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SearchKeyboardTest {
    @Test
    fun shortcutsWorkOnLaunchAndAfterClosingTheFocusedPane() {
        val focus = FocusRequester()
        val field = TextFieldState("Person")
        var showing by mutableStateOf(true)
        var submissions = 0
        var finds = 0
        val scene = ImageComposeScene(420, 180) {
            Scaffold(
                modifier = Modifier.windowShortcuts { key ->
                    if (key == Key.F) {
                        finds++
                        if (showing) focus.requestFocus()
                        true
                    } else false
                },
                topBar = { Button(onClick = {}) { Text("Toolbar") } },
            ) { padding ->
                if (showing) {
                    QuerySearchField(
                        state = field,
                        placeholder = "Search",
                        modifier = Modifier.padding(padding).focusRequester(focus),
                        onSubmit = { submissions++ },
                        onDismiss = { showing = false },
                    )
                }
            }
        }
        try {
            // Scaffold measures its toolbar and content before focus can move.
            fun render() = repeat(3) { scene.render(System.nanoTime()).close() }
            @OptIn(InternalComposeUiApi::class)
            fun press(key: Key, ctrl: Boolean = false) {
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isCtrlPressed = ctrl))
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isCtrlPressed = ctrl))
                render()
            }
            render()
            press(Key.F, ctrl = true)
            assertEquals(1, finds)
            press(Key.Enter)
            assertEquals(1, submissions)
            press(Key.Escape)
            assertEquals("", field.text.toString())
            assertTrue(showing)
            press(Key.Escape)
            assertFalse(showing)
            press(Key.F, ctrl = true)
            assertEquals(2, finds)
        } finally {
            scene.close()
        }
    }
}
