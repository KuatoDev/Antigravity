package id.vern.antigravity.ui.components

import id.vern.antigravity.ui.theme.SemanticColors

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.vern.antigravity.R
import id.vern.antigravity.data.ProjectFile
import id.vern.antigravity.ui.theme.AntigravityAmber
import id.vern.antigravity.ui.theme.AntigravityBlue
import id.vern.antigravity.ui.theme.AntigravityGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun FileTree(
    rootDirectory: File,
    onFileSelected: (File) -> Unit,
    modifier: Modifier = Modifier
) {
    var expandedDirs by remember { mutableStateOf(setOf<String>()) }
    var refreshTrigger by remember { mutableStateOf(0) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var targetParentDir by remember { mutableStateOf(rootDirectory) }
    var newItemName by remember { mutableStateOf("") }
    var fileToDelete by remember { mutableStateOf<File?>(null) }

    // UI-S9: bounded walk — max depth, max total entries, and symlink guard
    // (a symlinked directory is listed but never descended into).
    val maxDepth = 8
    val maxEntries = 2000

    fun loadFiles(dir: File, depth: Int = 0, seen: MutableSet<String> = mutableSetOf(), count: IntArray = intArrayOf(0)): List<ProjectFile> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        if (depth > maxDepth || count[0] >= maxEntries) return emptyList()
        val canonical = try { dir.canonicalPath } catch (e: Exception) { return emptyList() }
        if (!seen.add(canonical)) return emptyList()
        val list = try { dir.listFiles() } catch (e: Exception) { null } ?: return emptyList()
        return list.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            .mapNotNull { file ->
                if (count[0] >= maxEntries) return@mapNotNull null
                count[0]++
                val isDir = try { file.isDirectory } catch (e: Exception) { false }
                val path = file.absolutePath
                val isExp = expandedDirs.contains(path)
                // Symlinked directories are shown but not walked (loop guard).
                // Only the entry itself is tested — a symlinked parent must not
                // flag every directory below it.
                val isSymlink = try { isDir && java.nio.file.Files.isSymbolicLink(file.toPath()) } catch (e: Exception) { false }
                ProjectFile(
                    name = file.name,
                    file = file,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else try { file.length() } catch (e: Exception) { 0L },
                    lastModified = try { file.lastModified() } catch (e: Exception) { 0L },
                    children = if (isDir && isExp && !isSymlink) loadFiles(file, depth + 1, seen, count) else emptyList(),
                    isExpanded = isExp
                )
            }
    }

    fun isValidItemName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return false
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) return false
        if (trimmed == "." || trimmed == "..") return false
        return true
    }

    // UI-S9: the recursive walk runs on Dispatchers.IO via produceState, never on
    // the main thread during composition.
    val fileItems by produceState(initialValue = emptyList<ProjectFile>(), rootDirectory, expandedDirs, refreshTrigger) {
        value = withContext(Dispatchers.IO) { loadFiles(rootDirectory) }
    }

    Column(modifier = modifier) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = rootDirectory.name.ifEmpty { stringResource(R.string.file_manager_title) },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Row {
                    IconButton(
                        onClick = {
                            targetParentDir = rootDirectory
                            newItemName = ""
                            showNewFileDialog = true
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.NoteAdd,
                            contentDescription = stringResource(R.string.file_manager_new_file),
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            targetParentDir = rootDirectory
                            newItemName = ""
                            showNewFolderDialog = true
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CreateNewFolder,
                            contentDescription = stringResource(R.string.file_manager_new_folder),
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    IconButton(
                        onClick = { refreshTrigger++ },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.file_manager_refresh),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        if (fileItems.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.file_manager_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(fileItems, key = { it.absolutePath }) { projectFile ->
                    FileTreeItem(
                        item = projectFile,
                        depth = 0,
                        onToggleExpand = { path ->
                            expandedDirs = if (expandedDirs.contains(path)) {
                                expandedDirs - path
                            } else {
                                expandedDirs + path
                            }
                        },
                        onFileClick = onFileSelected,
                        onDeleteClick = { fileToDelete = it.file }
                    )
                }
            }
        }
    }

    if (showNewFileDialog) {
        AlertDialog(
            onDismissRequest = { showNewFileDialog = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth(0.92f).wrapContentHeight(),
            title = {
                DialogBlurEffect()
                Text(stringResource(R.string.file_manager_new_file))
            },
            text = {
                OutlinedTextField(
                    value = newItemName,
                    onValueChange = { newItemName = it },
                    label = { Text(stringResource(R.string.file_manager_file_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    shape = RoundedCornerShape(8.dp),
                    onClick = {
                        if (isValidItemName(newItemName)) {
                            try {
                                val newF = File(targetParentDir, newItemName.trim())
                                newF.createNewFile()
                                showNewFileDialog = false
                                refreshTrigger++
                            } catch (e: Exception) {}
                        }
                    }
                ) { Text(stringResource(R.string.btn_create)) }
            },
            dismissButton = {
                TextButton(shape = RoundedCornerShape(8.dp), onClick = { showNewFileDialog = false }) { Text(stringResource(R.string.btn_cancel)) }
            }
        )
    }

    if (showNewFolderDialog) {
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth(0.92f).wrapContentHeight(),
            title = {
                DialogBlurEffect()
                Text(stringResource(R.string.file_manager_new_folder))
            },
            text = {
                OutlinedTextField(
                    value = newItemName,
                    onValueChange = { newItemName = it },
                    label = { Text(stringResource(R.string.file_manager_folder_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    shape = RoundedCornerShape(8.dp),
                    onClick = {
                        if (isValidItemName(newItemName)) {
                            try {
                                val newD = File(targetParentDir, newItemName.trim())
                                newD.mkdirs()
                                showNewFolderDialog = false
                                refreshTrigger++
                            } catch (e: Exception) {}
                        }
                    }
                ) { Text(stringResource(R.string.btn_create)) }
            },
            dismissButton = {
                TextButton(shape = RoundedCornerShape(8.dp), onClick = { showNewFolderDialog = false }) { Text(stringResource(R.string.btn_cancel)) }
            }
        )
    }

    fileToDelete?.let { file ->
        AlertDialog(
            onDismissRequest = { fileToDelete = null },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth(0.92f).wrapContentHeight(),
            title = {
                DialogBlurEffect()
                Text(stringResource(R.string.file_manager_delete_title))
            },
            text = { Text(stringResource(R.string.file_manager_delete_confirm, file.name)) },
            confirmButton = {
                Button(
                    shape = RoundedCornerShape(8.dp),
                    onClick = {
                        try { file.deleteRecursively() } catch (e: Exception) {}
                        fileToDelete = null
                        refreshTrigger++
                    }
                ) { Text(stringResource(R.string.file_manager_delete)) }
            },
            dismissButton = {
                TextButton(shape = RoundedCornerShape(8.dp), onClick = { fileToDelete = null }) { Text(stringResource(R.string.btn_cancel)) }
            }
        )
    }
}

@Composable
private fun FileTreeItem(
    item: ProjectFile,
    depth: Int,
    onToggleExpand: (String) -> Unit,
    onFileClick: (File) -> Unit,
    onDeleteClick: (ProjectFile) -> Unit
) {
    val paddingStart = (depth * 16 + 8).dp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable {
                if (item.isDirectory) {
                    onToggleExpand(item.absolutePath)
                } else {
                    onFileClick(item.file)
                }
            }
            .padding(start = paddingStart, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (item.isDirectory) {
            Icon(
                imageVector = if (item.isExpanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = if (item.isExpanded) Icons.Default.FolderOpen else Icons.Default.Folder,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = AntigravityAmber
            )
        } else {
            Spacer(modifier = Modifier.width(20.dp))
            Icon(
                imageVector = getFileIcon(item.extension),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = getFileColor(item.extension)
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = item.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (item.isDirectory) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        if (!item.isDirectory && item.sizeBytes > 0) {
            Text(
                text = item.formattedSize,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                fontSize = 10.sp
            )
        }

        IconButton(
            onClick = { onDeleteClick(item) },
            modifier = Modifier.size(24.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Delete,
                contentDescription = stringResource(R.string.file_manager_delete),
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )
        }
    }

    if (item.isDirectory && item.isExpanded) {
        item.children.forEach { child ->
            FileTreeItem(
                item = child,
                depth = depth + 1,
                onToggleExpand = onToggleExpand,
                onFileClick = onFileClick,
                onDeleteClick = onDeleteClick
            )
        }
    }
}

private fun getFileIcon(ext: String): ImageVector {
    return when (ext) {
        "kt", "java", "py", "js", "ts", "cpp", "c", "h", "rs", "go" -> Icons.Default.Code
        "md", "txt", "log", "rst" -> Icons.Default.Description
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
}

private fun getFileColor(ext: String): Color {
    return when (ext) {
        "kt" -> SemanticColors.AccentKotlinPurple
        "java" -> Color(0xFFE76F00)
        "py" -> Color(0xFF3572A5)
        "js", "ts" -> Color(0xFFF7DF1E)
        "sh", "bash" -> AntigravityGreen
        "json", "xml", "yaml", "yml" -> AntigravityAmber
        "md" -> AntigravityBlue
        else -> SemanticColors.TextMuted
    }
}

