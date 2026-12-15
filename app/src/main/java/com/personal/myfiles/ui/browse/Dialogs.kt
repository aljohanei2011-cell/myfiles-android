@file:OptIn(ExperimentalMaterial3Api::class)

package com.personal.myfiles.ui.browse

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavController
import com.personal.myfiles.core.FileEntry
import com.personal.myfiles.core.Location
import com.personal.myfiles.core.joinPath
import com.personal.myfiles.ui.DialogReq
import com.personal.myfiles.ui.MainViewModel
import com.personal.myfiles.ui.common.FileThumb
import com.personal.myfiles.ui.common.formatFullDate
import com.personal.myfiles.ui.common.formatSize
import com.personal.myfiles.ui.common.itemsLabel
import com.personal.myfiles.ui.common.openExternal
import com.personal.myfiles.ui.common.shareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun DialogHost(vm: MainViewModel, nav: NavController) {
    val req = vm.dialog ?: return
    val dismiss = { vm.dialog = null }
    val scope = vm.viewModelScope
    val ctx = LocalContext.current
    when (req) {
        is DialogReq.Rename -> NameDialog(
            title = "إعادة التسمية",
            initial = req.entry.name,
            selectBase = !req.entry.isDir,
            confirm = "حفظ",
            onDismiss = dismiss,
        ) { name ->
            scope.launch {
                runCatching { vm.c.registry.fs(req.entry.location).rename(req.entry.location.path, name) }
                    .onFailure { vm.c.ops.messages.tryEmit(it.message ?: "تعذّرت إعادة التسمية") }
                req.pane?.clearSelection()
                req.pane?.load(silent = true)
                vm.c.ops.changes.tryEmit(Unit)
            }
            dismiss()
        }

        is DialogReq.NewFolder -> NameDialog("مجلد جديد", "مجلد جديد", false, "إنشاء", dismiss) { name ->
            scope.launch {
                val loc = req.pane.location
                runCatching { vm.c.registry.fs(loc).mkdir(joinPath(loc.path, name)) }
                    .onFailure { vm.c.ops.messages.tryEmit(it.message ?: "تعذّر الإنشاء") }
                req.pane.load(silent = true)
            }
            dismiss()
        }

        is DialogReq.NewFile -> NameDialog("ملف نصي جديد", "ملاحظة.txt", true, "إنشاء", dismiss) { name ->
            scope.launch {
                val loc = req.pane.location
                runCatching { vm.c.registry.fs(loc).createFile(joinPath(loc.path, name)) }
                    .onFailure { vm.c.ops.messages.tryEmit(it.message ?: "تعذّر الإنشاء") }
                req.pane.load(silent = true)
            }
            dismiss()
        }

        is DialogReq.Compress -> CompressDialog(
            (if (req.entries.size == 1) req.entries[0].name.substringBeforeLast('.') else "أرشيف") + ".zip",
            dismiss,
        ) { name, password ->
            vm.c.ops.compress(req.entries, req.destDir, name, password)
            req.pane?.clearSelection()
            dismiss()
        }

        is DialogReq.ToVault -> AlertDialog(
            onDismissRequest = dismiss,
            icon = { Icon(Icons.Rounded.Lock, null) },
            title = { Text("نقل إلى الخزنة؟") },
            text = {
                Text(
                    (if (req.entries.size == 1) "«${req.entries[0].name}»" else itemsLabel(req.entries.size)) +
                        "\nتُشفَّر الملفات وتُحذف نسختها الأصلية، ولا تظهر إلا داخل الخزنة."
                )
            },
            confirmButton = {
                Button(onClick = { vm.c.ops.moveToVault(req.entries); req.pane?.clearSelection(); dismiss() }) { Text("نقل وتشفير") }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text("إلغاء") } },
        )

        is DialogReq.Delete -> {
            val canTrash = vm.c.settings.useTrash && req.entries.all { it.isLocal }
            AlertDialog(
                onDismissRequest = dismiss,
                icon = { Icon(Icons.Rounded.Delete, null) },
                title = { Text(if (canTrash) "نقل إلى المهملات؟" else "حذف نهائي؟") },
                text = {
                    Text(
                        (if (req.entries.size == 1) "«${req.entries[0].name}»" else itemsLabel(req.entries.size)) +
                            if (canTrash) "\nيمكنك استعادتها خلال ${vm.c.settings.trashDays} يومًا." else "\nلا يمكن التراجع عن هذا الإجراء."
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { vm.c.ops.delete(req.entries, canTrash); req.pane?.clearSelection(); dismiss() },
                        colors = if (canTrash) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError
                        ),
                    ) { Text(if (canTrash) "نقل للمهملات" else "حذف") }
                },
                dismissButton = {
                    Row {
                        if (canTrash) TextButton(onClick = { vm.c.ops.delete(req.entries, false); req.pane?.clearSelection(); dismiss() }) {
                            Text("حذف نهائي", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(onClick = dismiss) { Text("إلغاء") }
                    }
                },
            )
        }

        is DialogReq.Extract -> ArchiveSheet(vm, req.file, dismiss)

        is DialogReq.Details -> {
            val wide = LocalConfiguration.current.screenWidthDp >= 840
            if (wide && nav.currentDestination?.route == "browse") {
                LaunchedEffect(req) { vm.details = req.entry; vm.dialog = null }
            } else {
                ModalBottomSheet(onDismissRequest = dismiss) {
                    Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) { DetailsContent(vm, req.entry, large = false) }
                }
            }
        }

        is DialogReq.Actions -> ActionsSheet(vm, nav, req.entry, req.pane, dismiss)
    }
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    selectBase: Boolean,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val end = if (selectBase && initial.contains('.')) initial.lastIndexOf('.') else initial.length
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, end))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val invalid = value.text.isBlank() || value.text.contains('/')
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value, onValueChange = { value = it }, singleLine = true,
                isError = value.text.contains('/'),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { Button(onClick = { onConfirm(value.text.trim()) }, enabled = !invalid) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

@Composable
fun DetailsContent(vm: MainViewModel, e: FileEntry, large: Boolean) {
    val folderSize by produceState<Long?>(null, e) {
        val f = e.file
        value = if (e.isDir && f != null) withContext(Dispatchers.IO) {
            f.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } else if (!e.isDir) e.size else null
    }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            FileThumb(e, if (large) 180.dp else 96.dp, corner = 24.dp, iconScale = 0.4f)
        }
        Text(e.name, style = MaterialTheme.typography.titleMedium)
        Text(e.category.label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider()
        DetailRow("الحجم", folderSize?.let { formatSize(it) } ?: "جارٍ الحساب…")
        if (e.isDir && e.childCount >= 0) DetailRow("المحتوى", itemsLabel(e.childCount))
        DetailRow("آخر تعديل", formatFullDate(e.modified))
        val pathText = when (val l = e.location) {
            is Location.Local -> l.path
            is Location.Remote -> (vm.c.connections.get(l.connId)?.name ?: "") + ":" + l.path
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                Text("المسار", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(pathText, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(96.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ActionsSheet(vm: MainViewModel, nav: NavController, e: FileEntry, pane: com.personal.myfiles.ui.PaneState?, dismiss: () -> Unit) {
    val ctx = LocalContext.current
    val s = vm.c.settings
    ModalBottomSheet(onDismissRequest = dismiss) {
        Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            FileThumb(e, 48.dp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(e.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(e.category.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            SheetItem(Icons.Rounded.FileOpen, "فتح") { dismiss(); vm.openEntry(e, nav, ctx, pane) }
            if (e.isDir) SheetItem(Icons.Rounded.Tab, "فتح في لسان جديد") {
                dismiss(); vm.newTab(e.location)
                if (nav.currentDestination?.route != "browse") nav.navigate("browse") { launchSingleTop = true }
            }
            val f = e.file
            if (f != null && !e.isDir) {
                SheetItem(Icons.Rounded.OpenInNew, "فتح باستخدام…") { dismiss(); openExternal(ctx, f) }
                SheetItem(Icons.Rounded.Share, "مشاركة") { dismiss(); shareFiles(ctx, listOf(f)) }
            }
            if (pane == null && f != null) {
                SheetItem(Icons.Rounded.FolderOpen, "فتح موقع الملف") {
                    dismiss(); f.parentFile?.let { vm.openInBrowser(Location.Local(it.path), nav) }
                }
            }
            SheetItem(Icons.Rounded.ContentCopy, "نسخ") { dismiss(); vm.copyToClipboard(listOf(e), false, ctx) }
            SheetItem(Icons.Rounded.ContentCut, "نقل") { dismiss(); vm.copyToClipboard(listOf(e), true, ctx) }
            SheetItem(Icons.Rounded.DriveFileRenameOutline, "إعادة التسمية") { vm.dialog = DialogReq.Rename(e, pane) }
            if (f != null) {
                SheetItem(Icons.Rounded.Archive, "ضغط") { vm.dialog = DialogReq.Compress(listOf(e), f.parent ?: f.path, pane) }
                if (!e.isDir && com.personal.myfiles.core.Archives.isSupported(f)) SheetItem(Icons.Rounded.Unarchive, "فك الضغط") { vm.dialog = DialogReq.Extract(f) }
                SheetItem(Icons.Rounded.Lock, "نقل إلى الخزنة") { vm.dialog = DialogReq.ToVault(listOf(e), pane) }
                val fav = s.isFavorite(f.path)
                SheetItem(if (fav) Icons.Rounded.Star else Icons.Rounded.StarBorder, if (fav) "إزالة من المفضلة" else "إضافة للمفضلة") {
                    dismiss(); s.toggleFavorite(f.path)
                }
            }
            SheetItem(Icons.Rounded.Info, "التفاصيل") { vm.dialog = DialogReq.Details(e) }
            SheetItem(Icons.Rounded.Delete, "حذف", danger = true) { dismiss(); vm.requestDelete(listOf(e), pane) }
        }
    }
}

@Composable
private fun SheetItem(icon: ImageVector, label: String, danger: Boolean = false, onClick: () -> Unit) {
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = color)
        Spacer(Modifier.width(20.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = color)
    }
}

@Composable
private fun CompressDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String, CharArray?) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    var protect by remember { mutableStateOf(false) }
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    val mismatch = protect && pass2.isNotEmpty() && pass != pass2
    val ok = name.isNotBlank() && !name.contains('/') && (!protect || (pass.length >= 4 && pass == pass2))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ضغط إلى ZIP") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("اسم الملف") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().clickable { protect = !protect }, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(12.dp))
                    Text("حماية بكلمة مرور (AES-256)", Modifier.weight(1f))
                    Switch(checked = protect, onCheckedChange = { protect = it })
                }
                if (protect) {
                    val vt = if (show) androidx.compose.ui.text.input.VisualTransformation.None
                    else androidx.compose.ui.text.input.PasswordVisualTransformation()
                    OutlinedTextField(
                        pass, { pass = it }, label = { Text("كلمة المرور (4 أحرف على الأقل)") }, singleLine = true,
                        visualTransformation = vt, modifier = Modifier.fillMaxWidth(),
                        trailingIcon = {
                            IconButton(onClick = { show = !show }) { Icon(if (show) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, null) }
                        },
                    )
                    OutlinedTextField(
                        pass2, { pass2 = it }, label = { Text("تأكيد كلمة المرور") }, singleLine = true,
                        visualTransformation = vt, isError = mismatch, modifier = Modifier.fillMaxWidth(),
                        supportingText = { if (mismatch) Text("كلمتا المرور غير متطابقتين") },
                    )
                }
            }
        },
        confirmButton = {
            Button(enabled = ok, onClick = { onConfirm(name.trim(), if (protect) pass.toCharArray() else null) }) { Text("ضغط") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إلغاء") } },
    )
}

@Composable
private fun ArchiveSheet(vm: MainViewModel, file: File, dismiss: () -> Unit) {
    val ctx = LocalContext.current
    val kind = com.personal.myfiles.core.Archives.kind(file)
    var password by remember { mutableStateOf("") }
    var tried by remember { mutableIntStateOf(0) }
    val encrypted by produceState(false, file) { value = com.personal.myfiles.core.Archives.isEncrypted(file) }
    val listing by produceState<Result<List<com.personal.myfiles.core.Archives.Entry>>?>(null, file, tried) {
        value = runCatching { com.personal.myfiles.core.Archives.list(file, password.toCharArray().takeIf { password.isNotEmpty() }, 300) }
    }
    val pw = password.toCharArray().takeIf { password.isNotEmpty() }
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FileThumb(file.toEntryCompat(), 48.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(file.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val l = listing?.getOrNull()
                    Text(
                        listOfNotNull(kind?.label, formatSize(file.length()), l?.let { itemsLabel(it.count { e -> !e.isDir }) },
                            if (encrypted) "محمي بكلمة مرور" else null).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (encrypted || listing?.exceptionOrNull() is com.personal.myfiles.core.Archives.PasswordNeeded) {
                OutlinedTextField(
                    password, { password = it }, label = { Text("كلمة المرور") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    leadingIcon = { Icon(Icons.Rounded.Key, null) },
                    trailingIcon = { TextButton(onClick = { tried++ }) { Text("عرض") } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                val res = listing
                when {
                    res == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    res.isFailure -> Text(res.exceptionOrNull()?.message ?: "تعذّرت قراءة المحتوى", Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> androidx.compose.foundation.lazy.LazyColumn(contentPadding = PaddingValues(vertical = 6.dp)) {
                        val entries = res.getOrNull().orEmpty()
                        items(entries.size) { i ->
                            val e = entries[i]
                            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (e.isDir) Icons.Rounded.Folder else Icons.Rounded.InsertDriveFile, null, Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(10.dp))
                                Text(e.name.trimEnd('/'), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!e.isDir && e.size >= 0) Text(formatSize(e.size), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            val needPw = encrypted && password.isEmpty()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !needPw, modifier = Modifier.weight(1f), onClick = {
                    val base = file.name.removeSuffix(".gz").removeSuffix(".bz2").removeSuffix(".xz").substringBeforeLast('.')
                    vm.c.ops.extract(file, File(file.parentFile, base.ifEmpty { "مستخرج" }), pw); dismiss()
                }) { Text("فك إلى مجلد جديد") }
                OutlinedButton(enabled = !needPw, onClick = { vm.c.ops.extract(file, file.parentFile ?: file, pw); dismiss() }) { Text("هنا") }
            }
            TextButton(onClick = { openExternal(ctx, file); dismiss() }) {
                Icon(Icons.Rounded.OpenInNew, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("فتح بتطبيق آخر")
            }
        }
    }
}

private fun File.toEntryCompat(): FileEntry = FileEntry(Location.Local(path), name, false, length(), lastModified())
