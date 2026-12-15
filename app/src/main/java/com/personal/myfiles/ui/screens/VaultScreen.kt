@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package com.personal.myfiles.ui.screens

import android.content.Context
import android.content.ContextWrapper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavController
import com.personal.myfiles.core.FileEntry
import com.personal.myfiles.core.Location
import com.personal.myfiles.core.Storage
import com.personal.myfiles.core.Vault
import com.personal.myfiles.ui.MainViewModel
import com.personal.myfiles.ui.common.FileThumb
import com.personal.myfiles.ui.common.formatDate
import com.personal.myfiles.ui.common.formatSize
import com.personal.myfiles.ui.common.itemsLabel
import kotlinx.coroutines.launch
import java.io.File

private fun Context.findFragmentActivity(): FragmentActivity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is FragmentActivity) return c
        c = c.baseContext
    }
    return null
}

private const val AUTHENTICATORS =
    BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL

/** Asks for the fingerprint, face or screen-lock code. */
fun unlockWithBiometrics(ctx: Context, onSuccess: () -> Unit, onError: (String) -> Unit) {
    val activity = ctx.findFragmentActivity() ?: return onError("تعذّر فتح نافذة التحقق")
    val status = BiometricManager.from(activity).canAuthenticate(AUTHENTICATORS)
    if (status != BiometricManager.BIOMETRIC_SUCCESS) {
        onError("فعّل قفل الشاشة في جهازك (بصمة أو رمز) لتستخدم الخزنة")
        return
    }
    val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            if (errorCode != BiometricPrompt.ERROR_USER_CANCELED &&
                errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                errorCode != BiometricPrompt.ERROR_CANCELED
            ) onError(errString.toString())
        }
    })
    prompt.authenticate(
        BiometricPrompt.PromptInfo.Builder()
            .setTitle("فتح الخزنة")
            .setSubtitle("استخدم البصمة أو رمز قفل الشاشة")
            .setAllowedAuthenticators(AUTHENTICATORS)
            .build()
    )
}

private fun Vault.Item.asEntry() = FileEntry(Location.Remote("vault", "/$id"), name, false, size, addedAt)

@Composable
fun VaultScreen(vm: MainViewModel, nav: NavController) {
    val vault = vm.c.vault
    val ctx = LocalContext.current
    val items by vault.items.collectAsState()
    var opening by remember { mutableStateOf<String?>(null) }
    var menuFor by remember { mutableStateOf<Vault.Item?>(null) }
    var confirmDelete by remember { mutableStateOf<Vault.Item?>(null) }
    var renameItem by remember { mutableStateOf<Vault.Item?>(null) }

    fun unlock() = unlockWithBiometrics(ctx, { vault.unlocked = true }) { vm.c.ops.messages.tryEmit(it) }

    LaunchedEffect(Unit) { if (!vault.unlocked) unlock() }

    Scaffold(
        topBar = {
            BackTopBar(
                "الخزنة", nav,
                if (vault.unlocked) "${itemsLabel(items.size)} · ${formatSize(items.sumOf { it.size })}" else "مقفلة",
            ) {
                if (vault.unlocked) IconButton(onClick = { vault.lock() }) { Icon(Icons.Rounded.Lock, "قفل الآن") }
            }
        },
    ) { pad ->
        if (!vault.unlocked) {
            Column(
                Modifier.padding(pad).fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(112.dp).clip(RoundedCornerShape(36.dp)).background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Rounded.Lock, null, Modifier.size(52.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }
                Spacer(Modifier.height(24.dp))
                Text("الخزنة مقفلة", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    "ملفاتك هنا مشفّرة داخل مساحة التطبيق الخاصة، ولا يراها أي تطبيق آخر.",
                    textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(28.dp))
                Button(onClick = { unlock() }, modifier = Modifier.height(52.dp).fillMaxWidth(0.75f)) {
                    Icon(Icons.Rounded.Fingerprint, null)
                    Spacer(Modifier.width(10.dp))
                    Text("فتح بالبصمة", style = MaterialTheme.typography.titleMedium)
                }
            }
            return@Scaffold
        }

        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(8.dp, 4.dp, 8.dp, 32.dp)) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Rounded.Info, null, tint = MaterialTheme.colorScheme.onTertiaryContainer)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "أضف ملفات من شاشة التصفح: حدّدها ثم «نقل إلى الخزنة». تنقفل الخزنة تلقائيًا بعد دقيقة من الخروج من التطبيق.\n" +
                                "تنبيه: حذف التطبيق يحذف محتوى الخزنة، فاستعد ملفاتك قبل ذلك.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
            }
            if (items.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.Shield, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(12.dp))
                    Text("الخزنة فارغة", style = MaterialTheme.typography.titleMedium)
                }
            }
            items(items.sortedByDescending { it.addedAt }, key = { it.id }) { v ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .combinedClickable(
                            onClick = {
                                if (opening != null) return@combinedClickable
                                opening = v.id
                                vm.viewModelScope.launch {
                                    runCatching { vault.openToCache(v) }
                                        .onSuccess { f -> vm.openLocal(f, nav, ctx) }
                                        .onFailure { e -> vm.c.ops.messages.tryEmit(e.message ?: "تعذّر الفتح") }
                                    opening = null
                                }
                            },
                            onLongClick = { menuFor = v },
                        )
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FileThumb(v.asEntry(), 46.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(v.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${formatSize(v.size)} · أُضيف ${formatDate(v.addedAt)}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (opening == v.id) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    else IconButton(onClick = { menuFor = v }) { Icon(Icons.Rounded.MoreVert, "خيارات") }
                }
            }
        }
    }

    menuFor?.let { item ->
        ModalBottomSheet(onDismissRequest = { menuFor = null }) {
            Text(item.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            HorizontalDivider()
            VaultAction(Icons.Rounded.Restore, "استعادة إلى مكانها الأصلي") {
                menuFor = null; vm.c.ops.exportFromVault(listOf(item), null, removeAfter = true)
            }
            VaultAction(Icons.Rounded.Download, "حفظ نسخة في التنزيلات") {
                menuFor = null; vm.c.ops.exportFromVault(listOf(item), File(Storage.primaryPath, "Download"), removeAfter = false)
            }
            VaultAction(Icons.Rounded.DriveFileRenameOutline, "إعادة التسمية") { menuFor = null; renameItem = item }
            VaultAction(Icons.Rounded.DeleteForever, "حذف نهائي", danger = true) { menuFor = null; confirmDelete = item }
            Spacer(Modifier.height(24.dp))
        }
    }

    confirmDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("حذف نهائي؟") },
            text = { Text("«${item.name}» سيُحذف من الخزنة ولا يمكن استعادته.") },
            confirmButton = {
                Button(
                    onClick = { vault.remove(item); confirmDelete = null },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                ) { Text("حذف") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("إلغاء") } },
        )
    }

    renameItem?.let { item ->
        var name by remember(item.id) { mutableStateOf(item.name) }
        AlertDialog(
            onDismissRequest = { renameItem = null },
            title = { Text("إعادة التسمية") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                Button(enabled = name.isNotBlank() && !name.contains('/'), onClick = { vault.rename(item, name.trim()); renameItem = null }) { Text("حفظ") }
            },
            dismissButton = { TextButton(onClick = { renameItem = null }) { Text("إلغاء") } },
        )
    }
}

@Composable
private fun VaultAction(icon: ImageVector, label: String, danger: Boolean = false, onClick: () -> Unit) {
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
