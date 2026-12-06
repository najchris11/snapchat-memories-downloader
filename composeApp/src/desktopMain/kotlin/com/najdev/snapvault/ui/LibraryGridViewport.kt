package com.najdev.snapvault.ui

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal actual fun LibraryGridViewport(
    state: LazyGridState,
    modifier: Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    Box(modifier) {
        // Keep the grid width stable as filtering shows or hides the scrollbar.
        content(Modifier.padding(end = 12.dp))
        if (state.canScrollForward || state.canScrollBackward) {
            val colors = MaterialTheme.colorScheme
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(state),
                modifier = Modifier.align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .testTag("LibraryScrollbar"),
                style = LocalScrollbarStyle.current.copy(
                    thickness = 8.dp,
                    unhoverColor = colors.outline,
                    hoverColor = colors.onSurfaceVariant,
                ),
            )
        }
    }
}
