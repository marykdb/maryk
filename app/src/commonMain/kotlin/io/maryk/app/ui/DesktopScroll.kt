package io.maryk.app.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
internal fun DesktopScrollColumn(
    scrollDescription: String,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    state: ScrollState = rememberScrollState(),
    scrolling: Boolean = true,
    scrollbarGutter: Dp = 12.dp,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollModifier = if (scrolling) Modifier.verticalScroll(state).padding(end = scrollbarGutter) else Modifier
    Box(modifier.fillMaxWidth(), propagateMinConstraints = true) {
        Column(
            Modifier.fillMaxWidth().then(scrollModifier).then(contentModifier),
            verticalArrangement = verticalArrangement,
            content = content,
        )
        if (scrolling && (state.canScrollForward || state.canScrollBackward)) {
            Box(Modifier.matchParentSize()) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(state),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        .semantics { contentDescription = scrollDescription },
                )
            }
        }
    }
}

@Composable
internal fun DesktopLazyList(
    scrollDescription: String,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: LazyListScope.() -> Unit,
) {
    Box(modifier.fillMaxWidth()) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            state = state,
            contentPadding = contentPadding,
            verticalArrangement = verticalArrangement,
            content = content,
        )
        if (state.canScrollForward || state.canScrollBackward) {
            Box(Modifier.matchParentSize()) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(state),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        .semantics { contentDescription = scrollDescription },
                )
            }
        }
    }
}
