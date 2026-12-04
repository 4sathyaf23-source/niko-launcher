package com.niko.launcher

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.os.Build
import android.os.Bundle
import android.os.UserHandle
import android.provider.Settings
import android.util.LruCache
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { NikoTheme { NikoApp() } }
    }
}

// ---------- Theme (follows system light/dark, wallpaper colours on Android 12+) ----------
@Composable
fun NikoTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

// ---------- Data ----------
data class AppEntry(val info: LauncherActivityInfo) {
    val label: String = info.label.toString()
    val component: ComponentName = info.componentName
    val user: UserHandle = info.user
    val key: String = component.flattenToString() + "#" + user.hashCode()
}

class AppRepo(ctx: Context) {
    private val la = ctx.getSystemService(LauncherApps::class.java)
    fun load(): List<AppEntry> =
        la.profiles.flatMap { la.getActivityList(null, it) }
            .map { AppEntry(it) }
            .sortedBy { it.label.lowercase() }
}

// Single place to swap in icon packs / shape overrides in v1.1
object IconProvider {
    private val cache = LruCache<String, ImageBitmap>(200)
    suspend fun get(app: AppEntry): ImageBitmap =
        cache.get(app.key) ?: withContext(Dispatchers.Default) {
            app.info.getIcon(0).toBitmap(128, 128).asImageBitmap().also { cache.put(app.key, it) }
        }
}

// Default dock: Phone, Messages, Browser, Camera (if found), then other apps. Never Niko itself.
fun defaultDockApps(ctx: Context, apps: List<AppEntry>): List<AppEntry> {
    val pm = ctx.packageManager
    val intents = listOf(
        Intent(Intent.ACTION_DIAL),
        Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
        Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE),
        Intent(MediaStore.ACTION_IMAGE_CAPTURE)
    )
    val picked = intents
        .mapNotNull { pm.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName }
        .filter { it != "android" }
        .distinct()
        .mapNotNull { pkg -> apps.firstOrNull { it.component.packageName == pkg } }
    val pickedKeys = picked.map { it.key }.toSet()
    val rest = apps.filter { it.component.packageName != ctx.packageName && it.key !in pickedKeys }
    return (picked + rest).take(4)
}

// ---------- Root ----------
@Composable
fun NikoApp() {
    val ctx = LocalContext.current
    val la = remember { ctx.getSystemService(LauncherApps::class.java) }
    val repo = remember { AppRepo(ctx) }
    val prefs = remember { ctx.getSharedPreferences("niko", Context.MODE_PRIVATE) }
    val haptic = LocalHapticFeedback.current

    var apps by remember { mutableStateOf(emptyList<AppEntry>()) }
    var dockKeys by remember {
        mutableStateOf(prefs.getString("dock", "")!!.split("|").filter { it.isNotEmpty() })
    }
    var drawerOpen by remember { mutableStateOf(false) }
    var showDock by remember { mutableStateOf(true) }
    var needPermission by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        fun reload() { apps = repo.load() }
        reload()
        val cb = object : LauncherApps.Callback() {
            override fun onPackageRemoved(p: String?, u: UserHandle?) = reload()
            override fun onPackageAdded(p: String?, u: UserHandle?) = reload()
            override fun onPackageChanged(p: String?, u: UserHandle?) = reload()
            override fun onPackagesAvailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = reload()
            override fun onPackagesUnavailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = reload()
        }
        la.registerCallback(cb)
        onDispose { la.unregisterCallback(cb) }
    }

    val dockApps = remember(apps, dockKeys) {
        val chosen = dockKeys.mapNotNull { k -> apps.firstOrNull { it.key == k } }
        (if (chosen.isEmpty()) defaultDockApps(ctx, apps) else chosen).take(4)
    }

    fun launch(app: AppEntry) = la.startMainActivity(app.component, app.user, null, null)

    fun pin(app: AppEntry) {
        dockKeys = (dockApps.map { it.key }.filter { it != app.key } + app.key).takeLast(4)
        prefs.edit().putString("dock", dockKeys.joinToString("|")).apply()
    }

    fun globalAction(action: Int, minSdk: Int = 26) {
        if (Build.VERSION.SDK_INT < minSdk) {
            Toast.makeText(ctx, "Not supported on this Android version", Toast.LENGTH_SHORT).show()
            return
        }
        val svc = NikoAccessibilityService.instance
        if (svc == null) needPermission = true else svc.performGlobalAction(action)
    }

    BackHandler(enabled = drawerOpen) { drawerOpen = false }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    globalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, 28)
                })
            }
            .pointerInput(Unit) {
                var total = 0f
                detectVerticalDragGestures(
                    onDragStart = { total = 0f },
                    onVerticalDrag = { _, d -> total += d },
                    onDragEnd = {
                        if (total < -120f) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            drawerOpen = true
                        } else if (total > 120f) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            globalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                        }
                    }
                )
            }
    ) {
        // Home screen
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars),
            verticalArrangement = Arrangement.Bottom
        ) {
            Text(
                "Swipe up for apps",
                Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                fontSize = 12.sp
            )
            if (showDock) {
                Surface(
                    Modifier.fillMaxWidth().padding(12.dp),
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f)
                ) {
                    Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        dockApps.forEach { app ->
                            AppIcon(app, showLabel = false, modifier = Modifier.weight(1f),
                                onClick = { launch(app) })
                        }
                    }
                }
            }
        }

        if (drawerOpen) {
            Drawer(
                apps = apps,
                onLaunch = { launch(it); drawerOpen = false },
                onPin = { pin(it) },
                showDock = showDock,
                onToggleDock = { showDock = !showDock }
            )
        }
    }

    if (needPermission) {
        AlertDialog(
            onDismissRequest = { needPermission = false },
            title = { Text("Enable Niko gestures") },
            text = {
                Text(
                    "To lock the screen and open notifications, Niko needs the Accessibility permission. " +
                    "Niko does not read or collect anything on your screen.\n\n" +
                    "On Android 13+, if the toggle is greyed out: Settings → Apps → Niko Launcher → ⋮ menu → Allow restricted settings."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    needPermission = false
                    ctx.startActivity(
                        android.content.Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }) { Text("Open Settings") }
            },
            dismissButton = { TextButton(onClick = { needPermission = false }) { Text("Not now") } }
        )
    }
}

// ---------- Drawer ----------
@Composable
fun Drawer(
    apps: List<AppEntry>,
    onLaunch: (AppEntry) -> Unit,
    onPin: (AppEntry) -> Unit,
    showDock: Boolean,
    onToggleDock: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var gridMode by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val filtered = remember(apps, query) {
        if (query.isBlank()) apps else apps.filter { it.label.contains(query, ignoreCase = true) }
    }
    val letters = remember(filtered) {
        filtered.map { it.label.first().uppercaseChar() }.filter { it.isLetter() }.distinct()
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).padding(horizontal = 12.dp)) {
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text("Search apps") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                shape = RoundedCornerShape(24.dp)
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { gridMode = !gridMode }) { Text(if (gridMode) "Switch to list" else "Switch to grid") }
                TextButton(onClick = onToggleDock) { Text(if (showDock) "Hide dock" else "Show dock") }
            }
            Row(Modifier.weight(1f)) {
                Box(Modifier.weight(1f)) {
                    if (gridMode) {
                        LazyVerticalGrid(GridCells.Fixed(4), state = gridState) {
                            gridItems(filtered, key = { it.key }) { app ->
                                AppIcon(app, true, onClick = { onLaunch(app) }, onLongClick = { onPin(app) })
                            }
                        }
                    } else {
                        LazyColumn(state = listState) {
                            items(filtered, key = { it.key }) { app -> AppRow(app, { onLaunch(app) }, { onPin(app) }) }
                        }
                    }
                }
                // A–Z index
                Column(
                    Modifier.fillMaxHeight().padding(start = 4.dp),
                    verticalArrangement = Arrangement.SpaceEvenly
                ) {
                    letters.forEach { c ->
                        Text(c.toString(), fontSize = 11.sp, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable {
                                val i = filtered.indexOfFirst { it.label.first().uppercaseChar() == c }
                                if (i >= 0) scope.launch {
                                    if (gridMode) gridState.scrollToItem(i) else listState.scrollToItem(i)
                                }
                            }.padding(horizontal = 6.dp, vertical = 1.dp))
                    }
                }
            }
            Text("Long-press an app to pin it to the dock", fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                modifier = Modifier.padding(vertical = 6.dp))
        }
    }
}

// ---------- Icons ----------
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppIcon(
    app: AppEntry, showLabel: Boolean, modifier: Modifier = Modifier,
    onClick: () -> Unit, onLongClick: () -> Unit = {}
) {
    val icon by produceState<ImageBitmap?>(null, app.key) { value = IconProvider.get(app) }
    Column(
        modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        icon?.let { Image(it, app.label, Modifier.size(56.dp)) } ?: Spacer(Modifier.size(56.dp))
        if (showLabel) Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppRow(app: AppEntry, onClick: () -> Unit, onLongClick: () -> Unit) {
    val icon by produceState<ImageBitmap?>(null, app.key) { value = IconProvider.get(app) }
    Row(
        Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        icon?.let { Image(it, app.label, Modifier.size(44.dp)) } ?: Spacer(Modifier.size(44.dp))
        Spacer(Modifier.width(16.dp))
        Text(app.label, fontSize = 16.sp)
    }
}
