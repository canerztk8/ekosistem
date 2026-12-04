@file:OptIn(ExperimentalMaterial3Api::class)

package com.caner.ekosistem.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.caner.ekosistem.AppLocale
import com.caner.ekosistem.Container
import com.caner.ekosistem.EkosistemApp
import com.caner.ekosistem.R
import com.caner.ekosistem.core.Device
import com.caner.ekosistem.core.scan.ScanDocument
import com.caner.ekosistem.core.scan.ScanStore
import com.caner.ekosistem.core.scan.ScanPage
import com.caner.ekosistem.scan.PageRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Uygulamanın içindeki belge kitaplığı: taranmış PDF'leri listeler, açar, yeniden adlandırır, gönderir. */
class ScanLibraryActivity : ComponentActivity() {
    private val container get() = (application as EkosistemApp).container

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { EkosistemTheme { ScanLibraryScreen(container) { finish() } } }
    }
}

@Composable
fun ScanLibraryScreen(container: Container, onFinish: () -> Unit) {
    val context = LocalContext.current
    val store = container.scans
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val version by container.scansVersion.collectAsStateWithLifecycle()
    var docs by remember { mutableStateOf<List<ScanDocument>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var openId by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<ScanDocument?>(null) }
    var deleting by remember { mutableStateOf<ScanDocument?>(null) }
    val devices by container.devices.collectAsStateWithLifecycle()
    var sending by remember { mutableStateOf<ScanDocument?>(null) }
    var picking by remember { mutableStateOf<ScanDocument?>(null) }

    /** PDF'i bilgisayara gönderir; tek eşleşmiş cihaz varsa doğrudan, yoksa cihaz sorulur. */
    fun send(doc: ScanDocument, target: Device?) {
        if (target == null) {
            picking = doc
        } else {
            sending = doc
            sendFile(context, target, store.pdfFile(doc.id), store.fileNameFor(doc.title), "application/pdf", deleteAfter = false)
        }
    }

    LaunchedEffect(version) {
        docs = withContext(Dispatchers.IO) { store.list().sortedByDescending { it.updatedAt } }
        loading = false
    }

    val doc = docs.firstOrNull { it.id == openId }
    BackHandler(enabled = openId != null) { openId = null }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (sending != null) {
                UploadStatus(container, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), onDone = { sending = null }, onClose = { sending = null })
            }
        },
    ) { padding ->
        if (doc == null) {
            ScanList(
                store = store,
                docs = docs,
                loading = loading,
                padding = padding,
                onOpen = { openId = it.id },
                onSend = { d -> send(d, singlePairedDevice(devices)) },
                onRename = { renaming = it },
                onDelete = { deleting = it },
                onBack = onFinish,
            )
        } else {
            ScanDetail(
                doc = doc,
                padding = padding,
                onBack = { openId = null },
                onOpen = { openPdf(context, store, doc) },
                onShare = { sharePdf(context, store, doc) },
                onSend = { send(doc, singlePairedDevice(devices)) },
                onRename = { renaming = doc },
                onDelete = { deleting = doc },
            )
        }
    }

    picking?.let { d ->
        PickDeviceDialog(
            container,
            onPicked = { device ->
                picking = null
                send(d, device)
            },
            onDismiss = { picking = null },
        )
    }
    renaming?.let { d ->
        var name by remember(d.id) { mutableStateOf(d.title) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.rename)) },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text(stringResource(R.string.scan_title_label)) })
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = name.trim()
                    if (clean.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            store.save(d.copy(title = clean, updatedAt = System.currentTimeMillis()))
                            container.bumpScans()
                        }
                    }
                    renaming = null
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleting?.let { d ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.delete)) },
            text = { Text(stringResource(R.string.scan_delete_confirm, d.title)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    scope.launch(Dispatchers.IO) {
                        store.delete(d.id)
                        container.bumpScans()
                    }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun ScanList(
    store: ScanStore,
    docs: List<ScanDocument>,
    loading: Boolean,
    padding: PaddingValues,
    onOpen: (ScanDocument) -> Unit,
    onSend: (ScanDocument) -> Unit,
    onRename: (ScanDocument) -> Unit,
    onDelete: (ScanDocument) -> Unit,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(padding)) {
        TopAppBar(
            title = { Text(stringResource(R.string.scans_title)) },
            navigationIcon = { TextButton(onClick = onBack) { Text(stringResource(R.string.back)) } },
        )
        if (!loading && docs.isEmpty()) {
            Text(
                stringResource(R.string.scans_empty),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(24.dp),
            )
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(docs, key = { _, d -> d.id }) { _, d ->
                DocumentCard(store, d, onClick = { onOpen(d) }, onSend = { onSend(d) }, onRename = { onRename(d) }, onDelete = { onDelete(d) })
            }
        }
    }
}

@Composable
private fun DocumentCard(
    store: ScanStore,
    doc: ScanDocument,
    onClick: () -> Unit,
    onSend: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                PageThumb(store, doc.id, doc.pages.firstOrNull())
                Spacer(Modifier.size(12.dp))
                Column {
                    Text(doc.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        stringResource(R.string.scan_meta, doc.pages.size, formatDate(doc.updatedAt)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Column {
                TextButton(onClick = onSend) { Text(stringResource(R.string.send)) }
                TextButton(onClick = onRename) { Text(stringResource(R.string.rename)) }
                TextButton(onClick = onDelete) { Text(stringResource(R.string.delete)) }
            }
        }
    }
}

/** Kitaplıktaki bir sayfanın küçük resmi; dosya yoksa boş kutu gösterilir. */
@Composable
private fun PageThumb(store: ScanStore, docId: String, page: ScanPage?) {
    val bitmap by produceState<ImageBitmap?>(null, docId, page?.id) {
        val p = page ?: return@produceState
        value = withContext(Dispatchers.IO) {
            val file = store.thumbFile(docId, p.id)
            if (file.exists()) BitmapFactory.decodeFile(file.path)?.asImageBitmap() else null
        }
    }
    Box(Modifier.size(56.dp).clip(MaterialTheme.shapes.small).background(Color(0xFFDDDDDD))) {
        bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun ScanDetail(
    doc: ScanDocument,
    padding: PaddingValues,
    onBack: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onSend: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val store = (context.applicationContext as EkosistemApp).container.scans
    var text by remember(doc.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(doc.id, doc.pages) {
        text = withContext(Dispatchers.IO) {
            doc.pages.joinToString("\n\n") { store.textFile(doc.id, it.id).takeIf(File::exists)?.readText().orEmpty() }.trim()
        }
    }
    Column(Modifier.fillMaxSize().padding(padding)) {
        TopAppBar(
            title = { Text(doc.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            navigationIcon = { TextButton(onClick = onBack) { Text(stringResource(R.string.back)) } },
            actions = {
                IconButton(onClick = onRename) { Text(stringResource(R.string.rename)) }
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, stringResource(R.string.delete)) }
            },
        )
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(stringResource(R.string.scan_meta, doc.pages.size, formatDate(doc.updatedAt)), style = MaterialTheme.typography.bodySmall)
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onOpen, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.open)) }
                    Button(onClick = onSend, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.send)) }
                }
            }
            item {
                TextButton(onClick = onShare) { Text(stringResource(R.string.share)) }
            }
            itemsIndexed(doc.pages, key = { _, p -> p.id }) { index, page ->
                Column {
                    Text(stringResource(R.string.scan_page_number, index + 1), style = MaterialTheme.typography.labelLarge)
                    PageImage(store, doc.id, page.id)
                }
            }
            if (!text.isNullOrBlank()) {
                item {
                    Text(stringResource(R.string.scan_recognized_text), style = MaterialTheme.typography.titleSmall)
                    Text(text.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** Kayıtlı sayfanın tam görünümü (orijinal JPEG, kırpma ve filtreyle üretilmiş hâli değil; hızlı önizleme). */
@Composable
private fun PageImage(store: ScanStore, docId: String, pageId: String) {
    val bitmap by produceState<ImageBitmap?>(null, docId, pageId) {
        value = withContext(Dispatchers.IO) {
            val page = store.pageFile(docId, pageId)
            val model = store.load(docId)?.pages?.firstOrNull { it.id == pageId }
            if (page.exists() && model != null) PageRenderer.render(model, page, 1200).asImageBitmap() else null
        }
    }
    bitmap?.let { Image(it, null, Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small), contentScale = ContentScale.Fit) }
}

private fun formatDate(at: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))

private fun pdfUri(context: Context, store: ScanStore, doc: ScanDocument): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.updates", store.pdfFile(doc.id))

/** PDF'i cihazdaki bir görüntüleyiciyle açar; yoksa haber verilir. */
private fun openPdf(context: Context, store: ScanStore, doc: ScanDocument) {
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(pdfUri(context, store, doc), "application/pdf")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        (context.applicationContext as EkosistemApp).container.showMessage(AppLocale.localized(context).getString(R.string.no_app_to_open))
    }
}

/** PDF'i sistem paylaşım menüsüyle başka bir uygulamaya yollar. */
private fun sharePdf(context: Context, store: ScanStore, doc: ScanDocument) {
    val intent = Intent(Intent.ACTION_SEND)
        .setType("application/pdf")
        .putExtra(Intent.EXTRA_STREAM, pdfUri(context, store, doc))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        (context.applicationContext as EkosistemApp).container.showMessage(AppLocale.localized(context).getString(R.string.no_app_to_open))
    }
}
