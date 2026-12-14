package com.voiddrop.app.ui

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.voiddrop.app.data.VoidFile
import com.voiddrop.app.data.VoidPrefs
import com.voiddrop.app.network.R2MultipartUploader
import com.voiddrop.app.service.ChatLinkInterceptor
import com.voiddrop.app.service.FloatingVoidService
import com.voiddrop.app.service.RiftSpriteOverlay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_OPEN_PICKER = "open_picker"
        const val EXTRA_PICK_WATCH_FOLDER = "pick_watch_folder"
    }

    private var openPickerSignal = mutableIntStateOf(0)
    private var openFolderSignal = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = VoidPrefs(this)
        RiftSpriteOverlay.prewarm(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        if (prefs.floatingEnabled && Settings.canDrawOverlays(this)) {
            ContextCompat.startForegroundService(this, Intent(this, FloatingVoidService::class.java))
        }

        if (intent?.getBooleanExtra(EXTRA_OPEN_PICKER, false) == true) {
            openPickerSignal.intValue += 1
        }
        if (intent?.getBooleanExtra(EXTRA_PICK_WATCH_FOLDER, false) == true) {
            openFolderSignal.intValue += 1
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF07070D),
                    surface = Color(0xFF10101C),
                    primary = Color(0xFF8B5CF6),
                    secondary = Color(0xFF22D3EE),
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF07070D)) {
                    VoidDropScreen(prefs, openPickerSignal.intValue, openFolderSignal.intValue)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_PICKER, false)) {
            openPickerSignal.intValue += 1
        }
        if (intent.getBooleanExtra(EXTRA_PICK_WATCH_FOLDER, false)) {
            openFolderSignal.intValue += 1
        }
    }
}

@Composable
private fun VoidDropScreen(prefs: VoidPrefs, openPickerTrigger: Int, openFolderTrigger: Int) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var jwt by remember { mutableStateOf(prefs.jwt) }
    var serverUrl by remember { mutableStateOf(prefs.serverUrl) }
    var deviceName by remember { mutableStateOf(prefs.deviceName) }
    var pin by remember { mutableStateOf("") }
    var authStatus by remember { mutableStateOf<String?>(null) }

    var files by remember { mutableStateOf<List<VoidFile>>(emptyList()) }
    var activePcCount by remember { mutableIntStateOf(0) }
    var uploadProgressText by remember { mutableStateOf<String?>(null) }

    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var notifListenerGranted by remember { mutableStateOf(isNotificationListenerEnabled(context)) }
    var orbRunning by remember { mutableStateOf(FloatingVoidService.isRunning) }
    var orbError by remember { mutableStateOf(FloatingVoidService.lastError) }
    var watchFolderUri by remember { mutableStateOf(prefs.watchFolderUri) }
    var fastRift by remember { mutableStateOf(prefs.fastRiftAnimation) }
    var interceptZalo by remember { mutableStateOf(prefs.interceptZalo) }
    var interceptMessenger by remember { mutableStateOf(prefs.interceptMessenger) }
    var interceptTelegram by remember { mutableStateOf(prefs.interceptTelegram) }

    fun refreshFeed() {
        scope.launch {
            R2MultipartUploader.fetchFiles(prefs).onSuccess { res ->
                files = res.files
                activePcCount = res.activePcs.size
            }.onFailure { err ->
                Toast.makeText(context, err.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val pickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val dm = context.resources.displayMetrics
        RiftSpriteOverlay.play(context, dm.widthPixels / 2f, dm.heightPixels / 2f, prefs.riftDurationMs())
        scope.launch {
            for (uri in uris) {
                uploadProgressText = "Đang stream chunk 10MB lên R2..."
                R2MultipartUploader.uploadUriMultipart(context, prefs, uri) { done, total ->
                    uploadProgressText = "Đã đẩy Part $done/$total..."
                }
            }
            uploadProgressText = null
            refreshFeed()
        }
    }

    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            prefs.watchFolderUri = uri.toString()
            watchFolderUri = uri.toString()
            Toast.makeText(
                context,
                "Đã cấp quyền thư mục! Kéo Orb vào khung chat để tự bắt file mới.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    LaunchedEffect(openPickerTrigger) {
        if (openPickerTrigger > 0 && !jwt.isNullOrBlank()) {
            pickerLauncher.launch("*/*")
        }
    }

    LaunchedEffect(openFolderTrigger) {
        if (openFolderTrigger > 0) {
            folderLauncher.launch(null)
        }
    }

    // Auto-refresh permissions and start Floating Orb immediately when user returns from Settings
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val canOverlay = Settings.canDrawOverlays(context)
                overlayGranted = canOverlay
                notifListenerGranted = isNotificationListenerEnabled(context)
                if (canOverlay && prefs.floatingEnabled && !FloatingVoidService.isRunning) {
                    ContextCompat.startForegroundService(context, Intent(context, FloatingVoidService::class.java))
                }
                orbRunning = FloatingVoidService.isRunning || (canOverlay && prefs.floatingEnabled)
                orbError = FloatingVoidService.lastError
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(jwt) {
        if (!jwt.isNullOrBlank()) {
            refreshFeed()
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("VOID DROPZONE", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("Zero-Storage Android Power App v1.2", fontSize = 12.sp, color = Color(0xFF94A3B8))
                }
                if (!jwt.isNullOrBlank()) {
                    OutlinedButton(onClick = {
                        prefs.jwt = null
                        jwt = null
                    }) {
                        Text("Đăng xuất", fontSize = 12.sp)
                    }
                }
            }
        }

        if (jwt.isNullOrBlank()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF10101C)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color(0xFF8B5CF6).copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Kết nối Cloud Relay", fontWeight = FontWeight.SemiBold, color = Color.White)
                        OutlinedTextField(
                            value = serverUrl,
                            onValueChange = { serverUrl = it },
                            label = { Text("Server API URL") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = deviceName,
                            onValueChange = { deviceName = it },
                            label = { Text("Tên thiết bị") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = pin,
                            onValueChange = { pin = it },
                            label = { Text("ACCESS_SECRET PIN") },
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        authStatus?.let {
                            Text(it, color = Color(0xFFFCA5A5), fontSize = 12.sp)
                        }
                        Button(
                            onClick = {
                                scope.launch {
                                    authStatus = "Đang xác thực..."
                                    R2MultipartUploader.registerDevice(prefs, serverUrl, pin, deviceName)
                                        .onSuccess {
                                            jwt = prefs.jwt
                                            authStatus = null
                                            pin = ""
                                        }
                                        .onFailure { err -> authStatus = err.message }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Đăng ký thiết bị Android")
                        }
                    }
                }
            }
        } else {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF10101C)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color(0xFF8B5CF6).copy(alpha = 0.3f), RoundedCornerShape(16.dp)),
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (orbRunning && overlayGranted) {
                                "Bong bóng nổi: ĐANG BẬT (Chạm orb trên cạnh màn hình)"
                            } else {
                                "Bảng điều khiển Bong Bóng Nổi & Quyền Hệ Thống"
                            },
                            fontWeight = FontWeight.SemiBold,
                            color = if (orbRunning && overlayGranted) Color(0xFF6EE7B7) else Color(0xFFC4B5FD),
                            fontSize = 13.sp,
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    overlayGranted = Settings.canDrawOverlays(context)
                                    if (!overlayGranted) {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}"),
                                            )
                                        )
                                    } else if (FloatingVoidService.isRunning) {
                                        context.startService(
                                            Intent(context, FloatingVoidService::class.java)
                                                .setAction(FloatingVoidService.ACTION_STOP_ORB)
                                        )
                                        orbRunning = false
                                        Toast.makeText(context, "Đã tắt Void Orb", Toast.LENGTH_SHORT).show()
                                    } else {
                                        prefs.floatingEnabled = true
                                        ContextCompat.startForegroundService(context, Intent(context, FloatingVoidService::class.java))
                                        orbRunning = true
                                        orbError = FloatingVoidService.lastError
                                        Toast.makeText(context, "Đã bật bong bóng nổi Void Orb!", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    when {
                                        !overlayGranted -> "1. Cấp Overlay"
                                        orbRunning -> "Tắt Void Orb"
                                        else -> "Bật Void Orb"
                                    },
                                    fontSize = 12.sp,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    val dm = context.resources.displayMetrics
                                    RiftSpriteOverlay.play(context, dm.widthPixels / 2f, dm.heightPixels / 2f, prefs.riftDurationMs())
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Test Rift", fontSize = 12.sp)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Chế độ 60FPS nhanh (600ms thay vì 1100ms)", fontSize = 12.sp, color = Color(0xFFCBD5E1))
                            Switch(checked = fastRift, onCheckedChange = {
                                fastRift = it
                                prefs.fastRiftAnimation = it
                            })
                        }

                        orbError?.let { err ->
                            Text("Chẩn đoán Overlay: $err", color = Color(0xFFFCA5A5), fontSize = 11.sp)
                        }

                        OutlinedButton(
                            onClick = { folderLauncher.launch(null) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (watchFolderUri != null) {
                                    "3. Thư mục Zalo / Download: ĐÃ CẤP (Chạm để đổi)"
                                } else {
                                    "3. Chọn thư mục Zalo / Download (Bắt file khi kéo Orb)"
                                },
                                fontSize = 11.sp,
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (notifListenerGranted) "Bắt Link Zalo / Messenger: ĐÃ BẬT" else "2. Cấp quyền đọc Link Zalo / Messenger",
                                fontSize = 12.sp,
                            )
                        }

                        // Android 13+ Restricted Settings helper for sideloaded APKs
                        if (!notifListenerGranted || !overlayGranted) {
                            OutlinedButton(
                                onClick = {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.parse("package:${context.packageName}"),
                                        )
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Mở Thông tin App (Bật 'Cho phép cài đặt bị hạn chế' trên Android 13+)", fontSize = 11.sp)
                            }
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = interceptZalo, onCheckedChange = {
                                    interceptZalo = it
                                    prefs.interceptZalo = it
                                })
                                Text("Zalo", fontSize = 12.sp)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = interceptMessenger, onCheckedChange = {
                                    interceptMessenger = it
                                    prefs.interceptMessenger = it
                                })
                                Text("Messenger", fontSize = 12.sp)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = interceptTelegram, onCheckedChange = {
                                    interceptTelegram = it
                                    prefs.interceptTelegram = it
                                })
                                Text("Telegram", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = { pickerLauncher.launch("*/*") },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C3AED)),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Đẩy file lên R2 (0-copy)")
                    }
                    IconButton(onClick = {
                        notifListenerGranted = isNotificationListenerEnabled(context)
                        overlayGranted = Settings.canDrawOverlays(context)
                        orbRunning = FloatingVoidService.isRunning
                        refreshFeed()
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Color(0xFF22D3EE))
                    }
                }
                uploadProgressText?.let {
                    Text(it, color = Color(0xFF22D3EE), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }

            item {
                Text(
                    "Cloud Vault (${files.size} tệp · $activePcCount PC Active)",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF94A3B8),
                )
            }

            items(files, key = { it.id }) { file ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF10101C), RoundedCornerShape(14.dp))
                        .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(14.dp))
                        .padding(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(file.originalName, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "${formatBytes(file.sizeBytes)} · ${file.originDevice} · ${file.receipts.size}/$activePcCount PC",
                                fontSize = 11.sp,
                                color = Color(0xFF94A3B8),
                            )
                        }
                        Row {
                            IconButton(onClick = {
                                scope.launch {
                                    R2MultipartUploader.getStreamUrl(prefs, file.id, false).onSuccess { url ->
                                        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                        context.startActivity(viewIntent)
                                    }
                                }
                            }) {
                                Icon(Icons.Default.PlayArrow, contentDescription = "Stream", tint = Color(0xFF22D3EE))
                            }
                            IconButton(onClick = {
                                scope.launch {
                                    R2MultipartUploader.deleteFile(prefs, file.id).onSuccess { refreshFeed() }
                                }
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete", tint = Color(0xFFF87171))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun isNotificationListenerEnabled(context: android.content.Context): Boolean {
    val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
    val cn = ComponentName(context, ChatLinkInterceptor::class.java).flattenToString()
    return flat.contains(cn)
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "${"%.1f".format(kb)} KB"
    val mb = kb / 1024.0
    if (mb < 1024) return "${"%.1f".format(mb)} MB"
    return "${"%.2f".format(mb / 1024.0)} GB"
}
