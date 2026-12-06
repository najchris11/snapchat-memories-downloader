package com.najdev.snapvault.ui

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal expect fun LibraryGridViewport(
    state: LazyGridState,
    modifier: Modifier,
    content: @Composable (Modifier) -> Unit,
)
