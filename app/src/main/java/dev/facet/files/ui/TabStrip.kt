package dev.facet.files.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.facet.files.FilesViewModel
import dev.facet.files.Tab

/** Tabs with their own close buttons. The current one is filled. */
@Composable
fun TabStrip(model: FilesViewModel, title: (Tab) -> String) {
    val haptics = rememberHaptics()
    val list = rememberLazyListState()
    LaunchedEffect(model.current, model.tabs.size) { list.animateScrollToItem(model.current.coerceAtLeast(0)) }
    LazyRow(
        state = list,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(model.tabs, key = { _, tab -> tab.id }) { index, tab ->
            val current = index == model.current
            val shown = tab in model.panes
            val colors = MaterialTheme.colorScheme
            Surface(
                modifier = Modifier.dropTarget(tab.path),
                onClick = {
                    haptics.tap()
                    model.selectTab(index)
                },
                shape = RoundedCornerShape(12.dp),
                color = if (current) colors.primary else colors.surfaceVariant,
                contentColor = if (current) colors.onPrimary else colors.onSurfaceVariant,
                // Marks the tab shown in the other pane.
                border = if (shown && !current) BorderStroke(2.dp, colors.primary) else null,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title(tab),
                        Modifier.padding(start = 14.dp).widthIn(max = 140.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
                        style = MaterialTheme.typography.labelLarge,
                    )
                    IconButton(
                        onClick = {
                            haptics.tap()
                            model.closeTab(index)
                        },
                        modifier = Modifier.size(40.dp),
                    ) { Icon(Icons.Rounded.Close, "Close tab", Modifier.size(18.dp)) }
                }
            }
        }
        item { ActionIcon(Icons.Rounded.Add, "New tab", model::newTab) }
    }
}
