package com.awd.teledrive.ui.screens.preview

import java.io.RandomAccessFile
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.material3.TextButton
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.awd.teledrive.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextViewerScreen(
    filePath: String,
    onBack: () -> Unit
) {
    var content by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(true) }
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    var page by remember(filePath) { mutableStateOf(0L) }
    var hasNext by remember(filePath) { mutableStateOf(false) }
    val fileName = filePath.substringAfterLast('/')

    LaunchedEffect(filePath, page) {
        isLoading = true
        try {
            val result = withContext(Dispatchers.IO) { readTextPage(File(filePath), page) }
            content = result.first
            hasNext = result.second
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            hasNext = false
            content = context.getString(R.string.err_read_file, e.message ?: "")
        } finally {
            isLoading = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(fileName, maxLines = 1)
                        if (page > 0 || hasNext) {
                            Text(
                                stringResource(R.string.text_page_number, page + 1),
                                style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    if (page > 0) TextButton(onClick = { page-- }, enabled = !isLoading) { Text(stringResource(R.string.back)) }
                    if (hasNext) TextButton(onClick = { page++ }, enabled = !isLoading) { Text(stringResource(R.string.next)) }

                    IconButton(onClick = {
                        clipboardManager.setText(AnnotatedString(content))
                    }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = stringResource(R.string.copy))
                    }
                }
            )
        }
    ) { padding ->
        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .background(MaterialTheme.colorScheme.surface)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
            ) {
                Text(
                    text = content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/** Each UTF-8 code point belongs to the page containing its first byte. */
internal fun readTextPage(file: File, page: Long): Pair<String, Boolean> =
    RandomAccessFile(file, "r").use { input ->
        val size = input.length()
        val pageBytes = 32 * 1024L
        fun boundary(position: Long): Long {
            var offset = position.coerceAtMost(size)
            input.seek(offset)
            // A valid UTF-8 character has at most three continuation bytes.
            repeat(3) {
                if (offset >= size || input.read() and 0xC0 != 0x80) return offset
                offset++
            }
            return offset
        }
        val start = boundary(page * pageBytes)
        val end = boundary((page + 1) * pageBytes)
        val bytes = ByteArray((end - start).toInt())
        input.seek(start)
        input.readFully(bytes)
        String(bytes, Charsets.UTF_8) to (end < size)
    }
