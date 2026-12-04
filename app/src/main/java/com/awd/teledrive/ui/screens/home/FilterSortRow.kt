package com.awd.teledrive.ui.screens.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.SortByAlpha
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.awd.teledrive.R

/**
 * Filter chips + one sort button. The chips fade out at the right edge (instead of being cut off
 * under the buttons) and the sort button shows what is active ("Date ↓"); tapping it opens a small
 * menu with "Sort by" and the order in plain words (Newest first, A → Z, Largest first ...).
 */
@Composable
fun FilterSortRow(
    filterType: FilterType,
    sortOrder: SortOrder,
    sortAscending: Boolean = false,
    onSetFilterType: (FilterType) -> Unit,
    onSetSortOrder: (SortOrder) -> Unit,
    onToggleSortDirection: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth()
    ) {
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(start = 4.dp, end = 20.dp),
            modifier = Modifier
                .weight(1f)
                .fadingEdgeEnd()
        ) {
            items(FilterType.entries) { category ->
                FilterChip(
                    selected = filterType == category,
                    onClick = { onSetFilterType(category) },
                    shape = RoundedCornerShape(10.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer
                    ),
                    label = {
                        Text(
                            when (category) {
                                FilterType.ALL -> stringResource(R.string.filter_all)
                                FilterType.PHOTOS -> stringResource(R.string.filter_photos)
                                FilterType.VIDEOS -> stringResource(R.string.filter_videos)
                                FilterType.AUDIO -> stringResource(R.string.filter_audio)
                                FilterType.DOCUMENTS -> stringResource(R.string.filter_documents)
                                FilterType.APKS -> stringResource(R.string.filter_apks)
                            }
                        )
                    },
                    leadingIcon = if (filterType == category) {
                        {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(FilterChipDefaults.IconSize)
                            )
                        }
                    } else if (category == FilterType.APKS) {
                        {
                            Icon(
                                Icons.Default.Android,
                                contentDescription = null,
                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                                tint = Color(0xFF3DDC84)
                            )
                        }
                    } else null
                )
            }
        }

        Spacer(Modifier.width(6.dp))
        SortButton(
            sortOrder = sortOrder,
            sortAscending = sortAscending,
            onSetSortOrder = onSetSortOrder,
            onToggleSortDirection = onToggleSortDirection
        )
    }
}

/** Fades the last few dp of a scrolling row into the background. */
private fun Modifier.fadingEdgeEnd(): Modifier = this
    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    .drawWithContent {
        drawContent()
        val fade = 28.dp.toPx().coerceAtMost(size.width)
        drawRect(
            brush = Brush.horizontalGradient(
                colors = listOf(Color.Black, Color.Transparent),
                startX = size.width - fade,
                endX = size.width
            ),
            blendMode = BlendMode.DstIn
        )
    }

@Composable
private fun sortLabel(order: SortOrder): String = when (order) {
    SortOrder.NAME -> stringResource(R.string.sort_name)
    SortOrder.DATE -> stringResource(R.string.sort_date)
    SortOrder.SIZE -> stringResource(R.string.sort_size)
}

private fun sortIcon(order: SortOrder): ImageVector = when (order) {
    SortOrder.NAME -> Icons.Default.SortByAlpha
    SortOrder.DATE -> Icons.Default.Schedule
    SortOrder.SIZE -> Icons.Default.DataUsage
}

/** Plain words for the order of the current sort: "Newest first", "A → Z", "Largest first". */
@Composable
private fun orderLabel(order: SortOrder, ascending: Boolean): String = when (order) {
    SortOrder.NAME -> stringResource(if (ascending) R.string.sort_order_a_z else R.string.sort_order_z_a)
    SortOrder.DATE -> stringResource(if (ascending) R.string.sort_order_oldest else R.string.sort_order_newest)
    SortOrder.SIZE -> stringResource(if (ascending) R.string.sort_order_smallest else R.string.sort_order_largest)
}

@Composable
private fun SortButton(
    sortOrder: SortOrder,
    sortAscending: Boolean,
    onSetSortOrder: (SortOrder) -> Unit,
    onToggleSortDirection: () -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { open = true },
            shape = CircleShape,
            color = if (open) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
            modifier = Modifier
                .height(34.dp)
                .testTag("sort_menu_button")
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 10.dp, end = 10.dp)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.Sort,
                    contentDescription = stringResource(R.string.sort_by),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = sortLabel(sortOrder),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 72.dp)
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = if (sortAscending) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,
                    contentDescription = orderLabel(sortOrder, sortAscending),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(18.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            shadowElevation = 8.dp
        ) {
            Column(Modifier.width(232.dp).padding(vertical = 4.dp)) {
                MenuHeader(stringResource(R.string.sort_by))
                SortOrder.entries.forEach { order ->
                    MenuOption(
                        icon = sortIcon(order),
                        label = sortLabel(order),
                        selected = order == sortOrder,
                        onClick = {
                            onSetSortOrder(order)
                            open = false
                        }
                    )
                }
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
                MenuHeader(stringResource(R.string.sort_order))
                listOf(false, true).forEach { ascending ->
                    MenuOption(
                        icon = if (ascending) Icons.Default.ArrowUpward else Icons.Default.ArrowDownward,
                        label = orderLabel(sortOrder, ascending),
                        selected = ascending == sortAscending,
                        onClick = {
                            if (ascending != sortAscending) onToggleSortDirection()
                            open = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 4.dp)
    )
}

@Composable
private fun MenuOption(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    val fg = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 1.dp)
            .clip(RoundedCornerShape(12.dp))
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(14.dp))
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = fg,
                modifier = Modifier.weight(1f)
            )
            if (selected) {
                Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }
    }
}
