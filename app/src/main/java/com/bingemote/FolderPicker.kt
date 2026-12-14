package com.bingemote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A listing owns its save destination; no later pairing can silently retarget it. */
internal data class FolderListing(
    val directories: List<BrowseItem>,
    val showSyntheticUp: Boolean,
    val save: ((String) -> FolderSelectionSave)?,
)
internal sealed interface FolderSelectionSave {
    data object Saved : FolderSelectionSave
    data class Failed(val detail: String? = null) : FolderSelectionSave
}
internal sealed interface FolderLoad {
    data class Loaded(val listing: FolderListing) : FolderLoad
    data class Failed(val detail: String) : FolderLoad
}
internal interface FolderPickerBackend {
    val haptics: Boolean
    val initialPath: String
    val selectionCorner: Int
    val backNavigatesUp: Boolean
    fun load(path: String, childPath: (String, String) -> String): FolderLoad
}

/** Shared folder layout and navigation. Each app binds its own browsing sources. */
@Composable
fun FolderPickerScreen(remote: RemoteState, listState: LazyListState, onPick: (String) -> Unit, onCancel: () -> Unit) {
    val backend = createFolderPickerBackend(remote)
    val scope = rememberCoroutineScope()
    var path by remember { mutableStateOf(backend.initialPath) }
    var listing by remember { mutableStateOf<FolderListing?>(null) }
    val dirs = listing?.directories.orEmpty()
    val showSyntheticUp = listing?.showSyntheticUp == true
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var loadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val scrollStack = remember { mutableStateListOf<Triple<String, Int, Int>>() }

    fun childPath(dir: String, name: String) =
        if (dir.isEmpty()) name else dir.trimEnd('\\', '/') + "\\" + name

    fun parentPath(dir: String): String {
        val d = dir.trimEnd('\\', '/')
        // A drive root ("C:") goes up to the drives list; "" is already there.
        if (d.length <= 3) return ""
        val i = d.lastIndexOfAny(charArrayOf('\\', '/'))
        if (i < 0) return ""
        val p = d.substring(0, i)
        // Keep the root slash: a bare "C:" is drive-relative on Windows, not the root.
        return if (p.length == 2 && p[1] == ':') p + d[i] else p
    }

    fun load(dir: String, restore: Pair<Int, Int>? = null) {
        loadJob?.cancel()
        loading = true
        error = null
        loadJob = scope.launch {
            when (val result = withContext(Dispatchers.IO) { backend.load(dir, ::childPath) }) {
                is FolderLoad.Loaded -> {
                    listing = result.listing
                    path = dir
                    loading = false
                    if (restore != null) listState.scrollToItem(restore.first, restore.second)
                    else listState.scrollToItem(0)
                }
                is FolderLoad.Failed -> {
                    listing = null
                    loading = false
                    error = result.detail
                }
            }
        }
    }

    LaunchedEffect(Unit) { load(path) }
    BackHandler { if (backend.backNavigatesUp && path.isNotEmpty()) load(parentPath(path)) else onCancel() }

    Column(Modifier.fillMaxSize().background(Bg)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HeaderIconButton(onCancel, backend.haptics) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextC) }
            Spacer(Modifier.width(12.dp))
            Text("Pick your movies folder", color = TextC, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            if (path.isEmpty()) "All drives" else prettyPath(path),
            color = Muted, fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(10.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
        ) {
            when {
                loading -> item { ListMessage("Loading\u2026", loading = true) }
                error != null -> item { ListMessage(error!!, isError = true, actionLabel = "Try again", onAction = { load(path) }) }
                dirs.isEmpty() && path.isEmpty() -> item { ListMessage("No folders here.") }
                else -> {
                    val rows = if (showSyntheticUp && path.isNotEmpty())
                        listOf(BrowseItem(name = "..", isDir = true, path = parentPath(path), uri = "", sizeBytes = 0L)) + dirs
                        else dirs
                    items(rows.size, key = { it }) { i ->
                        val item = rows[i]
                        PressTile(
                            onTap = {
                                if (item.name == "..") {
                                    val top = scrollStack.lastOrNull()
                                    val restore = if (top != null && top.first == item.path) {
                                        scrollStack.removeAt(scrollStack.size - 1)
                                        top.second to top.third
                                    } else null
                                    load(item.path, restore)
                                } else {
                                    scrollStack.add(Triple(path, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset))
                                    load(item.path)
                                }
                            },
                            background = CardGradient,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            corner = 16.dp,
                        ) {
                            BrowseRowContent(
                                name = if (item.name == "..") "Up one folder" else item.name,
                                kind = if (item.name == "..") BrowseKind.Up else BrowseKind.Folder,
                            )
                        }
                    }
                }
            }
        }

        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            PressTile(
                onTap = {
                    if (saving || loading || error != null || path.isEmpty()) return@PressTile
                    saving = true
                    saveError = null
                    scope.launch {
                        val listed = listing
                        val pathToSave = path
                        val saved = withContext(Dispatchers.IO) { listed?.save?.invoke(pathToSave) ?: FolderSelectionSave.Failed() }
                        saving = false
                        when (saved) {
                            FolderSelectionSave.Saved -> onPick(pathToSave)
                            is FolderSelectionSave.Failed -> saveError = saved.detail ?: "Couldn't save that on the PC. Check the connection and tap Select this folder again."
                        }
                    }
                },
                background = OrangeGradient,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                corner = backend.selectionCorner.dp,
                // Dimmed at "All drives", where there is nothing to select yet.
                enabled = path.isNotEmpty() && !loading && error == null && !saving,
            ) {
                Text(
                    if (saving) "Saving\u2026" else "Select this folder",
                    color = OnAccent,
                    fontSize = 15.sp, fontWeight = FontWeight.Bold,
                )
            }
            saveError?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = ErrorText, fontSize = 13.sp, lineHeight = 18.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
            TextButton(onClick = onCancel) { Text("Cancel", color = Muted) }
        }
    }
}
