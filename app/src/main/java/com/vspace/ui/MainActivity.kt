package com.vspace.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vspace.core.AppDownloader
import com.vspace.core.AppUpdater
import com.vspace.core.GuestInstaller
import com.vspace.core.InstalledApp
import com.vspace.core.Instance
import com.vspace.core.VirtualCore
import com.vspace.vams.VAMS
import java.io.File
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private val crashTick = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { MainScreen() } }
    }

    override fun onResume() {
        super.onResume()
        crashTick.intValue++
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun registerInstance(pkg: String, apk: String): Instance {
        val inst = VirtualCore.registry.create(pkg, apk)
        VAMS.register(VAMS.Guest(pkg, apk, inst.userId))
        return inst
    }

    @Composable
    private fun MainScreen() {
        var tab by remember { mutableIntStateOf(0) }
        var instances by remember { mutableStateOf(VirtualCore.registry.all()) }
        var statusMsg by remember { mutableStateOf("") }
        var isError by remember { mutableStateOf(false) }

        fun setInfo(msg: String) { statusMsg = msg; isError = false }
        fun setErr(msg: String) { statusMsg = msg; isError = true }

        val pickApk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            uri ?: return@rememberLauncherForActivityResult
            setInfo("Đang cài APK...")
            io.execute {
                try {
                    val (pkg, apk) = GuestInstaller.install(this, uri)
                    val inst = registerInstance(pkg, apk)
                    runOnUiThread {
                        instances = VirtualCore.registry.all()
                        setInfo("Đã thêm $pkg (slot p${inst.slot})")
                    }
                } catch (t: Throwable) {
                    runOnUiThread { setErr(t.message ?: t.toString()) }
                }
            }
        }

        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Đã cài (${instances.size})") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Nhân bản") })
                Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("Tải về") })
            }

            if (statusMsg.isNotEmpty()) {
                Surface(
                    color = if (isError) MaterialTheme.colorScheme.errorContainer
                    else MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        statusMsg,
                        modifier = Modifier.padding(10.dp),
                        color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                        else MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            when (tab) {
                0 -> InstancesTab(
                    instances = instances,
                    onLaunch = { inst ->
                        try {
                            VAMS.launch(inst.pkg, inst.userId, inst.slot)
                        } catch (t: Throwable) {
                            setErr(t.message ?: t.toString())
                        }
                    },
                    onDelete = { inst ->
                        VirtualCore.registry.remove(inst.slot)
                        instances = VirtualCore.registry.all()
                        setInfo("Đã xoá ${inst.pkg} (p${inst.slot})")
                    },
                    onPickApk = { pickApk.launch(arrayOf("application/vnd.android.package-archive", "*/*")) }
                )

                1 -> CloneTab(
                    onClone = { app ->
                        setInfo("Đang nhân bản ${app.label}...")
                        io.execute {
                            try {
                                val (pkg, apk) = GuestInstaller.installInstalledApp(
                                    this@MainActivity, app.sourceDir, app.splitSourceDirs
                                )
                                val inst = registerInstance(pkg, apk)
                                runOnUiThread {
                                    instances = VirtualCore.registry.all()
                                    val splitCount = app.splitSourceDirs?.size ?: 0
                                    val note = if (splitCount > 0) " (đã chép $splitCount split APK)" else ""
                                    setInfo("Đã nhân bản ${app.label} vào p${inst.slot}$note")
                                    tab = 0
                                }
                            } catch (t: Throwable) {
                                runOnUiThread { setErr(t.message ?: t.toString()) }
                            }
                        }
                    }
                )

                2 -> DownloadTab(
                    onInstalled = { pkg, slot ->
                        instances = VirtualCore.registry.all()
                        setInfo("Đã tải & cài $pkg vào p$slot")
                        tab = 0
                    },
                    onError = { setErr(it) },
                    onRegister = { pkg, apk -> registerInstance(pkg, apk) }
                )
            }
        }
    }

    @Composable
    private fun InstancesTab(
        instances: List<Instance>,
        onLaunch: (Instance) -> Unit,
        onDelete: (Instance) -> Unit,
        onPickApk: () -> Unit
    ) {
        val token = remember { com.vspace.automation.AutomationReceiver.token(this@MainActivity) }
        val tick = crashTick.intValue
        var crashText by remember(tick) {
            mutableStateOf(
                VirtualCore.crashFile(this@MainActivity).let { if (it.exists()) it.readText() else "" }
            )
        }
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (crashText.isNotEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Log crash gần nhất (:pN)", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onErrorContainer)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = {
                                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("VirtualSpace Crash Log", crashText))
                                    Toast.makeText(this@MainActivity, "Đã copy log vào bộ nhớ tạm", Toast.LENGTH_SHORT).show()
                                }) { Text("Copy") }
                                TextButton(onClick = {
                                    VirtualCore.crashFile(this@MainActivity).delete()
                                    crashText = ""
                                }) { Text("Xoá") }
                            }
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                crashText.take(6000),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Automation token", style = MaterialTheme.typography.labelMedium)
                    Text(token, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            }

            var updating by remember { mutableStateOf(false) }
            var updateProgress by remember { mutableFloatStateOf(-1f) }
            var updateInfo by remember { mutableStateOf("") }
            var showTokenField by remember { mutableStateOf(false) }
            var ghToken by remember { mutableStateOf(AppUpdater.getToken(this@MainActivity)) }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("Cập nhật từ GitHub", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "${AppUpdater.REPO_OWNER}/${AppUpdater.REPO_NAME}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { showTokenField = !showTokenField }) { Text("Token") }
                            Button(
                                enabled = !updating,
                                onClick = {
                                    AppUpdater.saveToken(this@MainActivity, ghToken)
                                    updating = true
                                    updateProgress = -1f
                                    updateInfo = "Đang kiểm tra bản mới trên GitHub..."
                                    io.execute {
                                        try {
                                            val commit = AppUpdater.fetchLatestCommit(this@MainActivity)
                                            runOnUiThread {
                                                updateInfo = "Đang tải ${commit.shortSha}: ${commit.message}"
                                            }
                                            val apk = AppUpdater.downloadUpdateApk(this@MainActivity) { done, total ->
                                                val mbDone = done / (1024f * 1024f)
                                                runOnUiThread {
                                                    if (total > 0) {
                                                        updateProgress = done.toFloat() / total.toFloat()
                                                        updateInfo = "Tải ${commit.shortSha}: %.1f / %.1f MB".format(
                                                            mbDone, total / (1024f * 1024f)
                                                        )
                                                    } else {
                                                        updateProgress = -1f
                                                        updateInfo = "Tải ${commit.shortSha}: %.1f MB".format(mbDone)
                                                    }
                                                }
                                            }
                                            runOnUiThread {
                                                updating = false
                                                val launched = AppUpdater.launchInstaller(this@MainActivity, apk)
                                                updateInfo = if (launched) {
                                                    "Đã tải xong ${commit.shortSha}, mở trình cài đặt..."
                                                } else {
                                                    "Hãy bật quyền 'Cài đặt ứng dụng không rõ nguồn gốc' rồi bấm Cập nhật lại."
                                                }
                                            }
                                        } catch (t: Throwable) {
                                            val msg = t.message ?: t.toString()
                                            runOnUiThread {
                                                updating = false
                                                updateInfo = "Lỗi cập nhật: $msg"
                                                if (msg.contains("404")) showTokenField = true
                                            }
                                        }
                                    }
                                }
                            ) { Text(if (updating) "Đang tải..." else "Cập nhật") }
                        }
                    }
                    if (showTokenField) {
                        OutlinedTextField(
                            value = ghToken,
                            onValueChange = {
                                ghToken = it
                                AppUpdater.saveToken(this@MainActivity, it)
                            },
                            label = { Text("GitHub Token (nếu repo Private)") },
                            placeholder = { Text("github_pat_...") },
                            singleLine = true,
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (updating) {
                        if (updateProgress >= 0f) {
                            LinearProgressIndicator(progress = { updateProgress }, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    if (updateInfo.isNotEmpty()) {
                        Text(updateInfo, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            if (instances.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text(
                        "Chưa có instance nào.\nDùng tab \"Nhân bản\" hoặc \"Tải về\" để thêm app.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(instances, key = { it.slot }) { i ->
                        Card(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(i.pkg, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "User ${i.userId} • Slot p${i.slot} • ${i.manufacturer} ${i.model}",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(onClick = { onDelete(i) }) { Text("Xoá") }
                                    Button(onClick = { onLaunch(i) }) { Text("Mở") }
                                }
                            }
                        }
                    }
                }
            }

            OutlinedButton(onClick = onPickApk, modifier = Modifier.fillMaxWidth()) {
                Text("Chọn file APK thủ công")
            }
        }
    }

    @Composable
    private fun CloneTab(onClone: (InstalledApp) -> Unit) {
        var apps by remember { mutableStateOf<List<InstalledApp>>(emptyList()) }
        var loading by remember { mutableStateOf(true) }
        var query by remember { mutableStateOf("") }

        LaunchedEffect(Unit) {
            io.execute {
                val list = AppDownloader.listInstalledApps(this@MainActivity)
                runOnUiThread {
                    apps = list
                    loading = false
                }
            }
        }

        val filtered = remember(apps, query) {
            if (query.isBlank()) apps
            else apps.filter {
                it.label.contains(query, ignoreCase = true) ||
                    it.pkg.contains(query, ignoreCase = true)
            }
        }

        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Tìm ứng dụng đã cài trên máy") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (loading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(filtered, key = { it.pkg }) { app ->
                        Card(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(app.label, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        app.pkg + if (app.hasSplits) " (split APK)" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Button(onClick = { onClone(app) }) { Text("Nhân bản") }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun DownloadTab(
        onInstalled: (pkg: String, slot: Int) -> Unit,
        onError: (String) -> Unit,
        onRegister: (pkg: String, apk: String) -> Instance
    ) {
        var input by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var progress by remember { mutableFloatStateOf(-1f) }
        var detail by remember { mutableStateOf("") }

        fun startDownload(rawInput: String, isFDroidPkg: Boolean) {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) {
                onError(if (isFDroidPkg) "Nhập Package ID (vd: org.fdroid.fdroid)" else "Nhập URL file APK")
                return
            }
            busy = true
            progress = -1f
            detail = if (isFDroidPkg) "Đang lấy thông tin từ F-Droid..." else "Đang kết nối..."
            io.execute {
                try {
                    val apkUrl = if (isFDroidPkg) AppDownloader.resolveFDroidApkUrl(trimmed) else trimmed
                    val file = AppDownloader.downloadApk(this@MainActivity, apkUrl) { done, total ->
                        val mbDone = done / (1024f * 1024f)
                        runOnUiThread {
                            if (total > 0) {
                                progress = done.toFloat() / total.toFloat()
                                val mbTotal = total / (1024f * 1024f)
                                detail = "Đang tải: %.1f / %.1f MB".format(mbDone, mbTotal)
                            } else {
                                progress = -1f
                                detail = "Đang tải: %.1f MB".format(mbDone)
                            }
                        }
                    }
                    runOnUiThread { detail = "Đang cài vào sandbox..." }
                    val (pkg, apkPath) = GuestInstaller.installFile(this@MainActivity, file)
                    file.delete()
                    val inst = onRegister(pkg, apkPath)
                    runOnUiThread {
                        busy = false
                        progress = 0f
                        detail = ""
                        onInstalled(pkg, inst.slot)
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        busy = false
                        detail = ""
                        onError(t.message ?: t.toString())
                    }
                }
            }
        }

        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Tải trực tiếp vào Sandbox",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text("URL APK hoặc Package ID (F-Droid)") },
                placeholder = { Text("https://... hoặc org.fdroid.fdroid") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { startDownload(input, isFDroidPkg = false) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Tải từ URL") }
                OutlinedButton(
                    onClick = { startDownload(input, isFDroidPkg = true) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f)
                ) { Text("Tải từ F-Droid") }
            }

            if (busy) {
                if (progress >= 0f) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall)
            }

            Spacer(Modifier.height(4.dp))
            Text("Gợi ý tải nhanh từ F-Droid:", style = MaterialTheme.typography.labelLarge)
            val quickApps = listOf(
                "F-Droid Store" to "org.fdroid.fdroid",
                "Termux" to "com.termux",
                "Simple Gallery" to "com.simplemobiletools.gallery.pro"
            )
            quickApps.forEach { (name, pkg) ->
                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(name, fontWeight = FontWeight.Medium)
                            Text(pkg, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(
                            onClick = { input = pkg; startDownload(pkg, isFDroidPkg = true) },
                            enabled = !busy
                        ) { Text("Tải & cài") }
                    }
                }
            }
        }
    }
}
