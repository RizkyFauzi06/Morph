package com.morph.app.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import com.morph.app.core.AppStrings
import com.morph.app.core.ImageOrder
import com.morph.app.core.SelectedFileItem
import com.morph.app.ui.components.MorphCard
import com.morph.app.ui.theme.MorphSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val THUMB_PX = 112

/** PBI 6.7: [order] holds indices into [files], in page order. Every change applies at once. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ImageOrderDialog(
    files: List<SelectedFileItem>,
    order: List<Int>,
    onOrderChange: (List<Int>) -> Unit,
    onDismiss: () -> Unit
) {
    val strings = AppStrings.current
    val scheme = MaterialTheme.colorScheme
    val listState = rememberLazyListState()
    val pages by rememberUpdatedState(order)
    val change by rememberUpdatedState(onOrderChange)
    val maxScrollStep = with(LocalDensity.current) { 24.dp.toPx() }

    // The row under the finger (an index into files) and how far it is drawn from its slot
    var held by remember { mutableStateOf<Int?>(null) }
    var heldOffset by remember { mutableFloatStateOf(0f) }
    var heldTravel by remember { mutableFloatStateOf(0f) } // how far the finger itself has moved

    fun movePage(from: Int, to: Int) {
        // Keep the scroll where it is; by default the list follows its first visible row
        listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        change(ImageOrder.move(pages, from, to))
    }

    fun sortPages(sorted: List<Int>) {
        listState.requestScrollToItem(0)
        change(sorted)
    }

    // One pass per frame while a row is held: scroll at the list edges, then step past a neighbour
    LaunchedEffect(held) {
        val key = held ?: return@LaunchedEffect
        while (true) {
            withFrameNanos { }
            val layout = listState.layoutInfo
            val before = layout.visibleItemsInfo.firstOrNull { it.key == key } ?: continue
            val from = pages.indexOf(key)
            if (before.index != from) continue // not laid out since the last move

            val offsetBefore = before.offset // a scroll changes this same object in place
            val top = offsetBefore + heldOffset
            val past = minOf(0f, top - layout.viewportStartOffset) +
                maxOf(0f, top + before.size - layout.viewportEndOffset)
            // Only toward where the finger went: touching a half-hidden row must not scroll it away
            if (past * heldTravel > 0f) {
                listState.dispatchRawDelta((past * 0.2f).coerceIn(-maxScrollStep, maxScrollStep))
            }

            val rows = listState.layoutInfo.visibleItemsInfo
            val row = rows.firstOrNull { it.key == key } ?: continue
            heldOffset += offsetBefore - row.offset

            val next = rows.firstOrNull { it.index == from + 1 }
            val previous = rows.firstOrNull { it.index == from - 1 }
            val target = when {
                next != null && top + row.size > next.offset + next.size / 2 -> next
                previous != null && top < previous.offset + previous.size / 2 -> previous
                else -> continue
            }
            val slot = if (target.index > from) target.offset + target.size - row.size else target.offset
            heldOffset += row.offset - slot
            movePage(from, target.index)
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = scheme.background,
            topBar = {
                TopAppBar(
                    title = { Text(strings.imageOrderTitle, style = MaterialTheme.typography.titleLarge) },
                    actions = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, contentDescription = strings.btnClose)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = scheme.background,
                        scrolledContainerColor = scheme.background
                    )
                )
            }
        ) { insets ->
            Column(modifier = Modifier.fillMaxSize().padding(insets)) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = MorphSpace.screen, vertical = MorphSpace.s),
                    horizontalArrangement = Arrangement.spacedBy(MorphSpace.s)
                ) {
                    OutlinedButton(onClick = {
                        sortPages(pages.sortedWith(compareBy(ImageOrder.naturalNames) { files[it].fileName }))
                    }) { Text(strings.imageOrderAsc) }
                    OutlinedButton(onClick = {
                        sortPages(pages.sortedWith(compareByDescending(ImageOrder.naturalNames) { files[it].fileName }))
                    }) { Text(strings.imageOrderDesc) }
                    OutlinedButton(onClick = { sortPages(pages.reversed()) }) { Text(strings.imageOrderReverse) }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = MorphSpace.screen,
                        end = MorphSpace.screen,
                        bottom = MorphSpace.l
                    ),
                    verticalArrangement = Arrangement.spacedBy(MorphSpace.s)
                ) {
                    // Indices are unique even when one photo was shared twice, so they are safe keys
                    itemsIndexed(order, key = { _, fileIndex -> fileIndex }) { position, fileIndex ->
                        val file = files[fileIndex]
                        val isHeld = held == fileIndex
                        val moveActions = listOfNotNull(
                            if (position > 0) {
                                CustomAccessibilityAction(strings.imageOrderMoveUp) {
                                    movePage(position, position - 1)
                                    true
                                }
                            } else null,
                            if (position < order.lastIndex) {
                                CustomAccessibilityAction(strings.imageOrderMoveDown) {
                                    movePage(position, position + 1)
                                    true
                                }
                            } else null
                        )
                        val placement = if (isHeld) {
                            Modifier.zIndex(1f).graphicsLayer { translationY = heldOffset }
                        } else {
                            Modifier.animateItem()
                        }

                        MorphCard(
                            modifier = placement
                                .fillMaxWidth()
                                .semantics(mergeDescendants = true) { customActions = moveActions },
                            borderColor = if (isHeld) scheme.primary else scheme.outlineVariant
                        ) {
                            Row(
                                modifier = Modifier.padding(
                                    start = MorphSpace.m,
                                    end = MorphSpace.xs,
                                    top = MorphSpace.s,
                                    bottom = MorphSpace.s
                                ),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "${position + 1}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.widthIn(min = 32.dp)
                                )
                                Thumbnail(file.uri)
                                Spacer(Modifier.width(MorphSpace.m))
                                Text(
                                    file.fileName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                // Handle: the drag starts on touch, so the list does not scroll instead
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .pointerInput(fileIndex) {
                                            awaitEachGesture {
                                                val down = awaitFirstDown(requireUnconsumed = false)
                                                if (held != null) return@awaitEachGesture
                                                down.consume()
                                                heldOffset = 0f
                                                heldTravel = 0f
                                                held = fileIndex
                                                try {
                                                    drag(down.id) { move ->
                                                        heldOffset += move.positionChange().y
                                                        heldTravel += move.positionChange().y
                                                        move.consume()
                                                    }
                                                } finally {
                                                    held = null
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Rounded.DragHandle,
                                        contentDescription = strings.imageOrderHandle(file.fileName),
                                        tint = scheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Read only for the rows on screen; a photo that can't be read keeps the image icon. */
@Composable
private fun Thumbnail(uri: Uri) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val picture by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) { readThumbnail(context, uri) }
    }
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(scheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center
    ) {
        val loaded = picture
        if (loaded != null) {
            Image(loaded, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(Icons.Rounded.Image, contentDescription = null, tint = scheme.onSurfaceVariant)
        }
    }
}

/** About [THUMB_PX] on the short side, turned the way EXIF says, like the PDF page. */
private fun readThumbnail(context: Context, uri: Uri): ImageBitmap? = runCatching {
    val resolver = context.contentResolver
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    var sample = 1
    while (minOf(options.outWidth, options.outHeight) / (sample * 2) >= THUMB_PX) sample *= 2
    options.inJustDecodeBounds = false
    options.inSampleSize = sample
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: return@runCatching null

    val orientation = runCatching {
        resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.setRotate(270f); matrix.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
    }
    Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).asImageBitmap()
}.getOrNull()
