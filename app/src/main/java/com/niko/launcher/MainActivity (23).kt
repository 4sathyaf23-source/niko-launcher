package com.niko.launcher

import android.Manifest
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.graphics.BitmapFactory
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.CancellationSignal
import android.os.UserHandle
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.format.DateFormat
import android.util.LruCache
import android.util.Xml
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

class MainActivity : ComponentActivity() {
    // Bumped every time the Home button is pressed while Niko is already running
    private var homeSignal by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { NikoTheme { NikoApp(homeSignal) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.hasCategory(Intent.CATEGORY_HOME)) homeSignal++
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

// ---------- Settings storage ----------
class BoolPref(private val sp: SharedPreferences, private val key: String, def: Boolean) :
    ReadWriteProperty<Any?, Boolean> {
    private val state = mutableStateOf(sp.getBoolean(key, def))
    override fun getValue(thisRef: Any?, property: KProperty<*>): Boolean = state.value
    override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
        state.value = value
        sp.edit().putBoolean(key, value).apply()
    }
}

class StrPref(private val sp: SharedPreferences, private val key: String, def: String) :
    ReadWriteProperty<Any?, String> {
    private val state = mutableStateOf(sp.getString(key, def) ?: def)
    override fun getValue(thisRef: Any?, property: KProperty<*>): String = state.value
    override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) {
        state.value = value
        sp.edit().putString(key, value).apply()
    }
}

data class WeatherInfo(val tempC: Double, val code: Int, val time: Long)

class NikoPrefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("niko", Context.MODE_PRIVATE)
    var showClock by BoolPref(sp, "show_clock", true)
    var showDate by BoolPref(sp, "show_date", true)
    var showWeather by BoolPref(sp, "show_weather", false)
    var showDock by BoolPref(sp, "show_dock", true)
    var haptic by BoolPref(sp, "haptic", true)
    var drawerGrid by BoolPref(sp, "drawer_grid", true)
    var setupDone by BoolPref(sp, "setup_done", false)
    var showNews by BoolPref(sp, "show_news", true)       // swipe right
    var showVideos by BoolPref(sp, "show_videos", true)   // swipe left
    var newsFeeds by StrPref(sp, "news_feeds", DEFAULT_NEWS.joinToString("\n"))
    var videoFeeds by StrPref(sp, "video_feeds", DEFAULT_VIDEOS.joinToString("\n"))
    var showRecents by BoolPref(sp, "show_recents", true)
    var tempUnit by StrPref(sp, "temp_unit", "C")        // C | F

    // null = never customised (use smart default)
    fun loadPinned(): List<String>? =
        sp.getString("dock", null)?.split("|")?.filter { it.isNotEmpty() }
    fun savePinned(keys: List<String>) { sp.edit().putString("dock", keys.joinToString("|")).apply() }
    fun loadRecents(): List<String> =
        sp.getString("recents", "").orEmpty().split("|").filter { it.isNotEmpty() }
    fun saveRecents(keys: List<String>) { sp.edit().putString("recents", keys.joinToString("|")).apply() }

    fun loadWeather(): WeatherInfo? {
        val t = sp.getLong("w_time", 0L)
        if (t == 0L) return null
        return WeatherInfo(sp.getFloat("w_temp", 0f).toDouble(), sp.getInt("w_code", 0), t)
    }
    fun saveWeather(w: WeatherInfo) {
        sp.edit().putFloat("w_temp", w.tempC.toFloat()).putInt("w_code", w.code).putLong("w_time", w.time).apply()
    }
}

// ---------- Apps ----------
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

// Single place to swap in icon packs / shape overrides later
object IconProvider {
    private val cache = LruCache<String, ImageBitmap>(200)
    fun clear() = cache.evictAll()
    suspend fun get(app: AppEntry): ImageBitmap =
        cache.get(app.key) ?: withContext(Dispatchers.Default) {
            val bmp = try {
                app.info.getIcon(0).toBitmap(128, 128)
            } catch (e: Exception) {
                ColorDrawable(0xFFBDBDBD.toInt()).toBitmap(128, 128)   // grey fallback tile
            }
            bmp.asImageBitmap().also { cache.put(app.key, it) }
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

// ---------- Default launcher ----------
fun isDefaultLauncher(ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 29) {
        return ctx.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_HOME)
    }
    val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    return ctx.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo?.packageName == ctx.packageName
}

fun defaultLauncherIntent(ctx: Context): Intent {
    if (Build.VERSION.SDK_INT >= 29) {
        val rm = ctx.getSystemService(RoleManager::class.java)
        if (rm.isRoleAvailable(RoleManager.ROLE_HOME)) return rm.createRequestRoleIntent(RoleManager.ROLE_HOME)
    }
    return Intent(Settings.ACTION_HOME_SETTINGS)
}

// ---------- Gestures ----------
class LockAdmin : DeviceAdminReceiver()

fun openNotifications(ctx: Context) {
    try {
        val bar = ctx.getSystemService("statusbar")
        Class.forName("android.app.StatusBarManager").getMethod("expandNotificationsPanel").invoke(bar)
    } catch (e: Exception) {
        Toast.makeText(ctx, "This phone did not allow that gesture", Toast.LENGTH_SHORT).show()
    }
}

fun lockScreen(ctx: Context) {
    try {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(ctx, LockAdmin::class.java)
        if (dpm.isAdminActive(admin)) dpm.lockNow()
        else ctx.startActivity(
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Lets double-tap lock the screen.")
        )
    } catch (e: Exception) {
        Toast.makeText(ctx, "This phone did not allow that gesture", Toast.LENGTH_SHORT).show()
    }
}

// Short, readable names for feeds
fun sourceName(title: String): String =
    listOf("The Hindu", "BBC News", "Al Jazeera").firstOrNull { title.contains(it) } ?: title

fun feedName(url: String): String = when {
    "bbci.co.uk/news/world" in url -> "BBC World"
    "thehindu.com/news/national" in url -> "The Hindu National"
    "aljazeera.com/xml" in url -> "Al Jazeera"
    "UC16niRr50-MSBwiO3YDb3RA" in url -> "BBC News"
    "UCNye-wNBqNL5ZzHSJj3l8Bg" in url -> "Al Jazeera English"
    "UCknLrEdhRCp1aegoMqRaCZg" in url -> "DW News"
    else -> url.removePrefix("https://")
}

// ---------- Weather (Open-Meteo, approximate location) ----------
fun hasLocationPermission(ctx: Context) =
    ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

suspend fun getApproxLocation(ctx: Context): Location? {
    if (!hasLocationPermission(ctx)) return null
    val lm = ctx.getSystemService(LocationManager::class.java)
    val last = lm.getProviders(true).mapNotNull {
        try { lm.getLastKnownLocation(it) } catch (e: Exception) { null }
    }.maxByOrNull { it.time }
    if (last != null) return last
    if (Build.VERSION.SDK_INT >= 30) {
        return withTimeoutOrNull(10_000L) {
            if (!lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) return@withTimeoutOrNull null
            suspendCancellableCoroutine<Location?> { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER, signal, ctx.mainExecutor) {
                        if (cont.isActive) cont.resume(it)
                    }
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }
    return null
}

suspend fun fetchWeather(lat: Double, lon: Double): WeatherInfo? = withContext(Dispatchers.IO) {
    var conn: HttpURLConnection? = null
    try {
        // Coordinates rounded to ~1 km before leaving the phone
        val la = Math.round(lat * 100) / 100.0
        val lo = Math.round(lon * 100) / 100.0
        val url = URL("https://api.open-meteo.com/v1/forecast?latitude=$la&longitude=$lo&current=temperature_2m,weather_code")
        val c = url.openConnection() as HttpURLConnection
        conn = c
        c.connectTimeout = 8000
        c.readTimeout = 8000
        val text = c.inputStream.bufferedReader().use { it.readText() }
        val cur = JSONObject(text).getJSONObject("current")
        WeatherInfo(cur.getDouble("temperature_2m"), cur.getInt("weather_code"), System.currentTimeMillis())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

fun weatherEmoji(code: Int): String = when (code) {
    0 -> "☀️"
    1, 2 -> "⛅"
    3 -> "☁️"
    45, 48 -> "🌫️"
    in 51..67 -> "🌧️"
    in 71..77 -> "❄️"
    in 80..82 -> "🌦️"
    in 95..99 -> "⛈️"
    else -> "🌡️"
}

// ---------- News & videos (RSS / Atom, no account, no tracking) ----------
val DEFAULT_NEWS = listOf(
    "https://feeds.bbci.co.uk/news/world/rss.xml",
    "https://www.thehindu.com/news/national/feeder/default.rss",
    "https://www.aljazeera.com/xml/rss/all.xml"
)
val DEFAULT_VIDEOS = listOf(
    "https://www.youtube.com/feeds/videos.xml?channel_id=UC16niRr50-MSBwiO3YDb3RA",  // BBC News
    "https://www.youtube.com/feeds/videos.xml?channel_id=UCNye-wNBqNL5ZzHSJj3l8Bg",  // Al Jazeera English
    "https://www.youtube.com/feeds/videos.xml?channel_id=UCknLrEdhRCp1aegoMqRaCZg"   // DW News
)

data class FeedItem(val title: String, val link: String, val source: String, val time: Long, val thumb: String?)

fun feedList(s: String): List<String> = s.split("\n").map { it.trim() }.filter { it.isNotEmpty() }

fun normalizeFeedInput(raw: String, video: Boolean): String? {
    val t = raw.trim()
    if (video) {
        Regex("UC[0-9A-Za-z_-]{22}").find(t)?.let {
            return "https://www.youtube.com/feeds/videos.xml?channel_id=${it.value}"
        }
    }
    return if (t.startsWith("https://")) t else null
}

fun parseDate(s: String): Long {
    if (s.isEmpty()) return 0L
    val formats = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm:ss zzz",
        "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX"
    )
    for (f in formats) {
        try {
            val t = SimpleDateFormat(f, Locale.US).parse(s)?.time
            if (t != null) return t
        } catch (e: Exception) {}
    }
    return 0L
}

fun timeAgo(ms: Long): String {
    if (ms <= 0L) return ""
    val mins = (System.currentTimeMillis() - ms) / 60_000L
    return when {
        mins < 1 -> "just now"
        mins < 60 -> "${mins}m ago"
        mins < 60 * 24 -> "${mins / 60}h ago"
        else -> "${mins / (60 * 24)}d ago"
    }
}

fun imgInHtml(html: String): String =
    Regex("""<img[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.get(1)?.replace("&amp;", "&") ?: ""

fun parseFeed(xml: String): List<FeedItem> {
    val out = mutableListOf<FeedItem>()
    try {
        val p = Xml.newPullParser()
        p.setInput(StringReader(xml))
        var feedTitle = ""
        var inItem = false
        var title = ""; var link = ""; var date = ""; var videoId = ""; var image = ""
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                val n = p.name.substringAfter(':')  // same result with or without XML prefixes
                if (n == "item" || n == "entry") {
                    inItem = true; title = ""; link = ""; date = ""; videoId = ""; image = ""
                } else if (n == "title") {
                    val t = p.nextText().trim()
                    if (inItem) title = t else if (feedTitle.isEmpty()) feedTitle = t
                } else if (inItem) {
                    when (n) {
                        "link" -> {
                            val href = p.getAttributeValue(null, "href")
                            if (href != null) {
                                val rel = p.getAttributeValue(null, "rel")
                                if (rel == null || rel == "alternate") link = href
                            } else link = p.nextText().trim()
                        }
                        "pubDate", "published", "date" -> date = p.nextText().trim()
                        "updated" -> if (date.isEmpty()) date = p.nextText().trim()
                        "videoId" -> videoId = p.nextText().trim()
                        "thumbnail", "content", "enclosure" -> {
                            val src = p.getAttributeValue(null, "url")
                            val type = p.getAttributeValue(null, "type")
                            if (image.isEmpty() && src != null && (type == null || type.startsWith("image"))) image = src
                        }
                        "description", "encoded" -> {
                            val html = p.nextText()
                            if (image.isEmpty()) image = imgInHtml(html)
                        }
                    }
                }
            } else if (ev == XmlPullParser.END_TAG && (p.name == "item" || p.name == "entry")) {
                if (title.isNotEmpty() && link.isNotEmpty()) {
                    val thumb = if (videoId.isNotEmpty()) "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
                        else image.replaceFirst("http://", "https://").takeIf { it.startsWith("https://") }
                    out.add(FeedItem(title, link, sourceName(feedTitle), parseDate(date), thumb))
                }
                inItem = false
            }
            ev = p.next()
        }
    } catch (e: Exception) {}
    return out
}

suspend fun fetchFeed(url: String): List<FeedItem> = withContext(Dispatchers.IO) {
    var conn: HttpURLConnection? = null
    try {
        val c = URL(url).openConnection() as HttpURLConnection
        conn = c
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "NikoLauncher/1.0")
        parseFeed(c.inputStream.bufferedReader().use { it.readText() }).take(15)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    } finally {
        conn?.disconnect()
    }
}

suspend fun fetchAll(urls: List<String>): List<FeedItem> = coroutineScope {
    urls.map { async { fetchFeed(it) } }.awaitAll().flatten()
        .sortedByDescending { it.time }.distinctBy { it.link }.take(60)
}

object ThumbCache { val cache = LruCache<String, ImageBitmap>(60) }

suspend fun loadThumb(url: String): ImageBitmap? = withContext(Dispatchers.IO) {
    var conn: HttpURLConnection? = null
    try {
        val c = URL(url).openConnection() as HttpURLConnection
        conn = c
        c.connectTimeout = 8000
        c.readTimeout = 8000
        val bytes = c.inputStream.use { it.readBytes() }
        // Shrink large pictures so scrolling stays smooth
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        opts.inSampleSize = 1
        while (opts.outWidth / (opts.inSampleSize * 2) >= 360) opts.inSampleSize *= 2
        opts.inJustDecodeBounds = false
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()?.also { ThumbCache.cache.put(url, it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    } finally {
        conn?.disconnect()
    }
}

// ---------- Root ----------
@Composable
fun NikoApp(homeSignal: Int = 0) {
    val ctx = LocalContext.current
    val la = remember { ctx.getSystemService(LauncherApps::class.java) }
    val repo = remember { AppRepo(ctx) }
    val prefs = remember { NikoPrefs(ctx) }
    val haptic = LocalHapticFeedback.current

    var apps by remember { mutableStateOf(emptyList<AppEntry>()) }
    var pinnedKeys by remember { mutableStateOf(prefs.loadPinned()) }
    var recentKeys by remember { mutableStateOf(prefs.loadRecents()) }
    var drawerOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var weatherExplainer by remember { mutableStateOf(false) }
    var weather by remember { mutableStateOf(prefs.loadWeather()) }
    var refreshTick by remember { mutableStateOf(0) }
    var isDefault by remember { mutableStateOf(isDefaultLauncher(ctx)) }
    var setupOpen by remember { mutableStateOf(!prefs.setupDone) }
    var newsOpen by remember { mutableStateOf(false) }
    var videosOpen by remember { mutableStateOf(false) }
    var newsItems by remember { mutableStateOf(emptyList<FeedItem>()) }
    var videoItems by remember { mutableStateOf(emptyList<FeedItem>()) }
    var newsLoading by remember { mutableStateOf(false) }
    var videosLoading by remember { mutableStateOf(false) }
    var newsTime by remember { mutableStateOf(0L) }
    var videosTime by remember { mutableStateOf(0L) }
    var newsRefresh by remember { mutableStateOf(0) }
    var videosRefresh by remember { mutableStateOf(0) }
    var editSources by remember { mutableStateOf<String?>(null) }

    val roleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        isDefault = isDefaultLauncher(ctx)
    }
    val locationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { prefs.showWeather = true; refreshTick++ }
        else Toast.makeText(ctx, "Weather needs approximate location", Toast.LENGTH_SHORT).show()
    }

    DisposableEffect(Unit) {
        val act = ctx as? ComponentActivity ?: return@DisposableEffect onDispose {}
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                isDefault = isDefaultLauncher(ctx)
                refreshTick++
            }
        }
        act.lifecycle.addObserver(obs)
        onDispose { act.lifecycle.removeObserver(obs) }
    }

    val loadScope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        // Load the app list off the main thread so launching and package changes stay smooth
        fun reload() { loadScope.launch { apps = withContext(Dispatchers.IO) { repo.load() } } }
        reload()
        val cb = object : LauncherApps.Callback() {
            override fun onPackageRemoved(p: String?, u: UserHandle?) { IconProvider.clear(); reload() }
            override fun onPackageAdded(p: String?, u: UserHandle?) { IconProvider.clear(); reload() }
            override fun onPackageChanged(p: String?, u: UserHandle?) { IconProvider.clear(); reload() }
            override fun onPackagesAvailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = reload()
            override fun onPackagesUnavailable(p: Array<out String>?, u: UserHandle?, r: Boolean) = reload()
        }
        la.registerCallback(cb)
        onDispose { la.unregisterCallback(cb) }
    }

    // Weather refresh: at most every 30 minutes
    LaunchedEffect(prefs.showWeather, refreshTick) {
        if (!prefs.showWeather || !hasLocationPermission(ctx)) return@LaunchedEffect
        val cached = weather
        if (cached != null && System.currentTimeMillis() - cached.time < 30 * 60 * 1000L) return@LaunchedEffect
        val loc = getApproxLocation(ctx) ?: return@LaunchedEffect
        fetchWeather(loc.latitude, loc.longitude)?.let { weather = it; prefs.saveWeather(it) }
    }

    // News and video pages load when opened, at most every 15 minutes (keeps old items if a refresh fails)
    LaunchedEffect(newsOpen, newsRefresh) {
        if (!newsOpen) return@LaunchedEffect
        if (newsItems.isNotEmpty() && System.currentTimeMillis() - newsTime < 15 * 60_000L) return@LaunchedEffect
        newsLoading = true
        val items = fetchAll(feedList(prefs.newsFeeds))
        if (items.isNotEmpty()) { newsItems = items; newsTime = System.currentTimeMillis() }
        newsLoading = false
    }
    LaunchedEffect(videosOpen, videosRefresh) {
        if (!videosOpen) return@LaunchedEffect
        if (videoItems.isNotEmpty() && System.currentTimeMillis() - videosTime < 15 * 60_000L) return@LaunchedEffect
        videosLoading = true
        val items = fetchAll(feedList(prefs.videoFeeds))
        if (items.isNotEmpty()) { videoItems = items; videosTime = System.currentTimeMillis() }
        videosLoading = false
    }

    // Drop saved dock/recents entries for apps that no longer exist
    LaunchedEffect(apps) {
        if (apps.isEmpty()) return@LaunchedEffect
        val valid = apps.map { it.key }.toSet()
        pinnedKeys?.let { ks ->
            val cleaned = ks.filter { it in valid }
            if (cleaned.size != ks.size) { pinnedKeys = cleaned; prefs.savePinned(cleaned) }
        }
        val rc = recentKeys.filter { it in valid }
        if (rc.size != recentKeys.size) { recentKeys = rc; prefs.saveRecents(rc) }
    }

    // ----- Dock -----
    val defaultDock = remember(apps) { defaultDockApps(ctx, apps) }
    val pinnedApps = remember(apps, pinnedKeys) {
        pinnedKeys?.let { ks -> ks.mapNotNull { k -> apps.firstOrNull { it.key == k } } } ?: defaultDock
    }
    val recentApps = remember(apps, recentKeys) {
        recentKeys.mapNotNull { k -> apps.firstOrNull { it.key == k } }
    }
    val dockApps = pinnedApps
    // Separate recents dock: recently opened apps that aren't already pinned
    val recentDockApps = recentApps.filter { r -> dockApps.none { it.key == r.key } }.take(5)

    fun tick() { if (prefs.haptic) haptic.performHapticFeedback(HapticFeedbackType.LongPress) }

    fun launch(app: AppEntry) {
        try {
            la.startMainActivity(app.component, app.user, null, null)
        } catch (e: Exception) {
            Toast.makeText(ctx, "Couldn't open ${app.label}", Toast.LENGTH_SHORT).show()
            return
        }
        if (app.component.packageName != ctx.packageName) {
            recentKeys = (listOf(app.key) + recentKeys.filter { it != app.key }).take(10)
            prefs.saveRecents(recentKeys)
        }
    }

    fun pin(app: AppEntry) {
        val list = (pinnedApps.map { it.key }.filter { it != app.key } + app.key)
        pinnedKeys = list
        prefs.savePinned(list)
        Toast.makeText(ctx, "${app.label} pinned to dock", Toast.LENGTH_SHORT).show()
    }

    fun removeFromDock(app: AppEntry) {
        val list = pinnedApps.map { it.key }.filter { it != app.key }
        pinnedKeys = list
        prefs.savePinned(list)
    }

    fun removeFromRecents(app: AppEntry) {
        recentKeys = recentKeys.filter { it != app.key }
        prefs.saveRecents(recentKeys)
    }

    fun openSafely(intent: Intent) {
        try {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(ctx, "No app found to open that", Toast.LENGTH_SHORT).show()
        }
    }

    fun appInfo(app: AppEntry) {
        openSafely(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${app.component.packageName}")))
    }

    fun uninstall(app: AppEntry) {
        drawerOpen = false
        openSafely(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.component.packageName}")))
    }

    // Home button: close drawer/settings and return to the home screen
    LaunchedEffect(homeSignal) {
        drawerOpen = false
        settingsOpen = false
        newsOpen = false
        videosOpen = false
    }

    BackHandler(enabled = setupOpen || settingsOpen || newsOpen || videosOpen || drawerOpen) {
        if (setupOpen) { setupOpen = false; prefs.setupDone = true }
        else if (settingsOpen) settingsOpen = false
        else if (newsOpen) newsOpen = false
        else if (videosOpen) videosOpen = false
        else drawerOpen = false
    }

    Box(Modifier.fillMaxSize()) {
        // ----- Home layer (gestures live here only) -----
        Column(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            tick()
                            lockScreen(ctx)
                        },
                        onLongPress = { tick(); settingsOpen = true }
                    )
                }
                .pointerInput(Unit) {
                    var total = 0f
                    detectVerticalDragGestures(
                        onDragStart = { total = 0f },
                        onVerticalDrag = { _, d -> total += d },
                        onDragEnd = {
                            if (total < -120f) { tick(); drawerOpen = true }
                            else if (total > 120f) { tick(); openNotifications(ctx) }
                        }
                    )
                }
                .pointerInput(Unit) {
                    // Swipe right → news & articles, swipe left → news videos
                    var dx = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { dx = 0f },
                        onHorizontalDrag = { _, d -> dx += d },
                        onDragEnd = {
                            if (dx > 150f && prefs.showNews) { tick(); newsOpen = true }
                            else if (dx < -150f && prefs.showVideos) { tick(); videosOpen = true }
                        }
                    )
                }
                .windowInsetsPadding(WindowInsets.systemBars)
        ) {
            if (prefs.showClock || prefs.showDate || prefs.showWeather) {
                ClockWidget(
                    prefs = prefs, weather = weather,
                    onClockTap = { openSafely(Intent(AlarmClock.ACTION_SHOW_ALARMS)) },
                    onDateTap = {
                        openSafely(Intent(Intent.ACTION_VIEW,
                            Uri.parse("content://com.android.calendar/time/${System.currentTimeMillis()}")))
                    }
                )
            }
            Spacer(Modifier.weight(1f))

            if (!isDefault) {
                Surface(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Row(
                        Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Niko is not your default launcher", Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = 14.sp)
                        Button(onClick = {
                            try { roleLauncher.launch(defaultLauncherIntent(ctx)) }
                            catch (e: Exception) { openSafely(Intent(Settings.ACTION_HOME_SETTINGS)) }
                        }) { Text("Set default") }
                    }
                }
            }

            OutlinedLabel(
                "Swipe up for apps", 12.sp,
                Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp)
            )
            if (prefs.showRecents && recentDockApps.isNotEmpty()) {
                Surface(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 4.dp),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
                ) {
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        recentDockApps.forEach { app ->
                            DockItem(app, Modifier.weight(1f), onClick = { launch(app) },
                                onRemove = { removeFromRecents(app) },
                                removeLabel = "Remove from recents", iconSize = 44.dp)
                        }
                    }
                }
            }
            if (prefs.showDock && dockApps.isNotEmpty()) {
                Surface(
                    Modifier.fillMaxWidth().padding(12.dp),
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f)
                ) {
                    // Two rows are visible; scroll the dock for more
                    val dockScroll = rememberScrollState()
                    Column(
                        Modifier.heightIn(max = 150.dp)
                            .then(if (dockApps.size > 8) Modifier.verticalScroll(dockScroll) else Modifier)
                            .padding(8.dp)
                    ) {
                        dockApps.chunked(4).forEach { row ->
                            Row {
                                row.forEach { app ->
                                    key(app.key) {
                                        DockItem(app, Modifier.weight(1f), onClick = { launch(app) },
                                            onRemove = { removeFromDock(app) })
                                    }
                                }
                                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }

        if (drawerOpen) {
            Drawer(
                apps = apps, prefs = prefs,
                onLaunch = { launch(it); drawerOpen = false },
                onPin = { pin(it) },
                onInfo = { appInfo(it) },
                onUninstall = { uninstall(it) },
                onSettings = { settingsOpen = true }
            )
        }

        if (newsOpen) {
            FeedScreen(
                title = "News", items = newsItems, loading = newsLoading, video = false,
                onOpen = { openSafely(Intent(Intent.ACTION_VIEW, Uri.parse(it.link))) },
                onClose = { newsOpen = false },
                onRefresh = { newsTime = 0L; newsRefresh++ },
                onSources = { editSources = "news" }
            )
        }
        if (videosOpen) {
            FeedScreen(
                title = "Videos", items = videoItems, loading = videosLoading, video = true,
                onOpen = { openSafely(Intent(Intent.ACTION_VIEW, Uri.parse(it.link))) },
                onClose = { videosOpen = false },
                onRefresh = { videosTime = 0L; videosRefresh++ },
                onSources = { editSources = "videos" }
            )
        }

        if (settingsOpen) {
            SettingsScreen(
                prefs = prefs,
                onBack = { settingsOpen = false },
                onRunSetup = { settingsOpen = false; setupOpen = true },
                onEditSources = { editSources = it },
                onWeatherToggle = { enable ->
                    if (!enable) prefs.showWeather = false
                    else if (hasLocationPermission(ctx)) { prefs.showWeather = true; refreshTick++ }
                    else weatherExplainer = true
                }
            )
        }
    }

    editSources?.let { kind ->
        val isVideo = kind == "videos"
        FeedSourcesDialog(
            title = if (isVideo) "Video channels" else "News sources",
            hint = if (isVideo) "youtube.com/channel/UC… link" else "RSS feed link (https://…)",
            feeds = feedList(if (isVideo) prefs.videoFeeds else prefs.newsFeeds),
            isVideo = isVideo,
            onChange = { list ->
                val text = list.joinToString("\n")
                if (isVideo) { prefs.videoFeeds = text; videosTime = 0L; videosRefresh++ }
                else { prefs.newsFeeds = text; newsTime = 0L; newsRefresh++ }
            },
            onReset = {
                if (isVideo) { prefs.videoFeeds = DEFAULT_VIDEOS.joinToString("\n"); videosTime = 0L; videosRefresh++ }
                else { prefs.newsFeeds = DEFAULT_NEWS.joinToString("\n"); newsTime = 0L; newsRefresh++ }
            },
            onDismiss = { editSources = null }
        )
    }

    if (setupOpen) {
        SetupScreen(
            isDefault = isDefault, weatherOn = prefs.showWeather,
            onDefault = {
                try { roleLauncher.launch(defaultLauncherIntent(ctx)) }
                catch (e: Exception) { openSafely(Intent(Settings.ACTION_HOME_SETTINGS)) }
            },
            onWeather = {
                if (hasLocationPermission(ctx)) { prefs.showWeather = true; refreshTick++ }
                else weatherExplainer = true
            },
            onDone = { setupOpen = false; prefs.setupDone = true }
        )
    }

    if (weatherExplainer) {
        AlertDialog(
            onDismissRequest = { weatherExplainer = false },
            title = { Text("Show weather?") },
            text = {
                Text("Niko needs your approximate location to fetch the forecast from Open-Meteo. " +
                     "Your location is rounded to about 1 km before it is sent, and Niko never tracks you in the background.")
            },
            confirmButton = {
                TextButton(onClick = {
                    weatherExplainer = false
                    locationLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { weatherExplainer = false }) { Text("Not now") } }
        )
    }
}

// White text with a dark outline, readable on light and dark wallpapers
@Composable
fun OutlinedLabel(
    text: String, fontSize: TextUnit, modifier: Modifier = Modifier,
    fontWeight: FontWeight? = null, outline: Float = 2.5f
) {
    val width = with(LocalDensity.current) { outline.dp.toPx() }
    Box(modifier) {
        Text(text, fontSize = fontSize, fontWeight = fontWeight, color = Color.Black.copy(alpha = 0.75f),
            style = LocalTextStyle.current.copy(drawStyle = Stroke(width = width, join = StrokeJoin.Round)),
            modifier = Modifier.clearAndSetSemantics {})
        Text(text, fontSize = fontSize, fontWeight = fontWeight, color = Color.White)
    }
}

// ---------- Clock / date / weather ----------
@Composable
fun ClockWidget(prefs: NikoPrefs, weather: WeatherInfo?, onClockTap: () -> Unit, onDateTap: () -> Unit) {
    val ctx = LocalContext.current
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    // The system says when the minute, time or time zone changes, including after sleep
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) { now = System.currentTimeMillis() }
        }
        ctx.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
        now = System.currentTimeMillis()
        onDispose { ctx.unregisterReceiver(receiver) }
    }
    val timeFmt = if (DateFormat.is24HourFormat(ctx)) "HH:mm" else "h:mm"
    val time = SimpleDateFormat(timeFmt, Locale.getDefault()).format(Date(now))
    val date = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date(now))
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, top = 40.dp, end = 24.dp)) {
        if (prefs.showClock) {
            OutlinedLabel(time, 64.sp, fontWeight = FontWeight.Medium, outline = 3.5f,
                modifier = Modifier.clickable(onClick = onClockTap))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (prefs.showDate) {
                OutlinedLabel(date, 16.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable(onClick = onDateTap))
            }
            if (prefs.showWeather && weather != null) {
                val temp = if (prefs.tempUnit == "F") weather.tempC * 9 / 5 + 32 else weather.tempC
                if (prefs.showDate) Spacer(Modifier.width(12.dp))
                OutlinedLabel("${weatherEmoji(weather.code)} ${Math.round(temp)}°${prefs.tempUnit}",
                    16.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

// ---------- Dock item with remove menu ----------
@Composable
fun DockItem(
    app: AppEntry, modifier: Modifier, onClick: () -> Unit, onRemove: () -> Unit,
    removeLabel: String = "Remove from dock",
    iconSize: androidx.compose.ui.unit.Dp = 56.dp
) {
    var menu by remember { mutableStateOf(false) }
    Box(modifier) {
        AppIcon(app, showLabel = false, modifier = Modifier.fillMaxWidth(), onClick = onClick,
            onLongClick = { menu = true }, iconSize = iconSize)
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(removeLabel) },
                leadingIcon = { Icon(Icons.Filled.Close, contentDescription = null) },
                onClick = { menu = false; onRemove() })
        }
    }
}

// ---------- Drawer ----------
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Drawer(
    apps: List<AppEntry>,
    prefs: NikoPrefs,
    onLaunch: (AppEntry) -> Unit,
    onPin: (AppEntry) -> Unit,
    onInfo: (AppEntry) -> Unit,
    onUninstall: (AppEntry) -> Unit,
    onSettings: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    var gridMode by remember { mutableStateOf(prefs.drawerGrid) }
    val searching = WindowInsets.isImeVisible   // hide A–Z only while the keyboard is actually open
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    val filtered = remember(apps, query) {
        if (query.isBlank()) apps else apps.filter { it.label.contains(query, ignoreCase = true) }
    }
    val letters = remember(filtered) {
        filtered.mapNotNull { it.label.firstOrNull()?.uppercaseChar() }.filter { it.isLetter() }.distinct()
    }

    var activeLetter by remember { mutableStateOf<Char?>(null) }
    var stripHeight by remember { mutableStateOf(0) }
    val haptic = LocalHapticFeedback.current

    fun jumpTo(c: Char) {
        val i = filtered.indexOfFirst { it.label.firstOrNull()?.uppercaseChar() == c }
        if (i >= 0) scope.launch {
            if (gridMode) gridState.scrollToItem(i) else listState.scrollToItem(i)
        }
    }
    fun letterAt(y: Float): Char? {
        if (letters.isEmpty() || stripHeight <= 0) return null
        val idx = (y / stripHeight * letters.size).toInt().coerceIn(0, letters.size - 1)
        return letters[idx]
    }
    fun select(c: Char?) {
        if (c != null && c != activeLetter) {
            activeLetter = c
            if (prefs.haptic) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            jumpTo(c)
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).imePadding()
                .padding(horizontal = 12.dp)
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { gridMode = !gridMode; prefs.drawerGrid = gridMode }) { Text(if (gridMode) "Switch to list" else "Switch to grid") }
                TextButton(onClick = onSettings) { Text("Settings") }
            }
            Row(Modifier.weight(1f)) {
                Box(Modifier.weight(1f)) {
                    if (gridMode) {
                        LazyVerticalGrid(GridCells.Fixed(4), state = gridState) {
                            gridItems(filtered, key = { it.key }) { app ->
                                DrawerApp(app, false, { onLaunch(app) }, { onPin(app) }, { onInfo(app) }, { onUninstall(app) })
                            }
                        }
                    } else {
                        LazyColumn(state = listState) {
                            items(filtered, key = { it.key }) { app ->
                                DrawerApp(app, true, { onLaunch(app) }, { onPin(app) }, { onInfo(app) }, { onUninstall(app) })
                            }
                        }
                    }
                    activeLetter?.let { c ->
                        Surface(
                            Modifier.align(Alignment.Center).size(76.dp), shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(c.toString(), fontSize = 34.sp, fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                    }
                }
                // A–Z index: letters share the full height so all of them fit
                if (!searching) Column(
                    Modifier.fillMaxHeight().width(36.dp)
                        .onSizeChanged { stripHeight = it.height }
                        .pointerInput(letters) {
                            detectTapGestures(onPress = { off ->
                                select(letterAt(off.y))
                                tryAwaitRelease()
                                activeLetter = null
                            })
                        }
                        .pointerInput(letters, gridMode) {
                            detectVerticalDragGestures(
                                onDragStart = { off -> select(letterAt(off.y)) },
                                onDragEnd = { activeLetter = null },
                                onDragCancel = { activeLetter = null },
                                onVerticalDrag = { change, _ ->
                                    change.consume()
                                    select(letterAt(change.position.y))
                                }
                            )
                        }
                ) {
                    letters.forEach { c ->
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(c.toString(), fontSize = 11.sp,
                                fontWeight = if (c == activeLetter) FontWeight.Bold else FontWeight.Normal,
                                color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            if (!searching) Text("Long-press an app for options", fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                modifier = Modifier.padding(vertical = 6.dp))
            // Search bar at the bottom, within thumb reach; rises above the keyboard
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text("Search apps") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 8.dp),
                shape = RoundedCornerShape(24.dp)
            )
        }
    }
}

// ---------- Drawer app with long-press menu ----------
@Composable
fun DrawerApp(
    app: AppEntry, asRow: Boolean,
    onLaunch: () -> Unit, onPin: () -> Unit, onInfo: () -> Unit, onUninstall: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        if (asRow) AppRow(app, onLaunch) { menu = true }
        else AppIcon(app, true, onClick = onLaunch, onLongClick = { menu = true })
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text("Pin to dock") },
                leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
                onClick = { menu = false; onPin() })
            DropdownMenuItem(
                text = { Text("App info") },
                leadingIcon = { Icon(Icons.Filled.Info, contentDescription = null) },
                onClick = { menu = false; onInfo() })
            DropdownMenuItem(
                text = { Text("Uninstall") },
                leadingIcon = {
                    Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                },
                onClick = { menu = false; onUninstall() })
        }
    }
}

// ---------- News & video pages ----------
@Composable
fun ThumbImage(url: String, modifier: Modifier) {
    val img by produceState<ImageBitmap?>(ThumbCache.cache.get(url), url) {
        if (value == null) value = loadThumb(url)
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant)) {
        img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
fun FeedRow(item: FeedItem, video: Boolean, onOpen: (FeedItem) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onOpen(item) }.padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        if (item.thumb != null) {
            ThumbImage(item.thumb, Modifier.width(120.dp).height(68.dp).clip(RoundedCornerShape(10.dp)))
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(item.title, maxLines = 3, overflow = TextOverflow.Ellipsis, fontSize = 15.sp,
                fontWeight = FontWeight.Medium)
            Text(listOf(item.source, timeAgo(item.time)).filter { it.isNotEmpty() }.joinToString(" · "),
                Modifier.padding(top = 2.dp), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun FeedScreen(
    title: String, items: List<FeedItem>, loading: Boolean, video: Boolean,
    onOpen: (FeedItem) -> Unit, onClose: () -> Unit, onRefresh: () -> Unit, onSources: () -> Unit
) {
    val close by rememberUpdatedState(onClose)
    // Swipe back the opposite way to the one that opened the page
    val swipeBack = Modifier.pointerInput(video) {
        var dx = 0f
        detectHorizontalDragGestures(
            onDragStart = { dx = 0f },
            onHorizontalDrag = { _, d -> dx += d },
            onDragEnd = { if (if (video) dx > 150f else dx < -150f) close() }
        )
    }
    Surface(Modifier.fillMaxSize().then(swipeBack), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onClose) { Text("‹ Back") }
                Text(title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Medium)
                TextButton(onClick = onRefresh) { Text("Refresh") }
                TextButton(onClick = onSources) { Text("Sources") }
            }
            if (loading && items.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (items.isEmpty()) {
                Text("Nothing to show. Check your connection, or tap Sources to change what Niko loads.",
                    Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LazyColumn(Modifier.weight(1f)) {
                items(items, key = { it.link }) { item -> FeedRow(item, video, onOpen) }
            }
        }
    }
}

@Composable
fun FeedSourcesDialog(
    title: String, hint: String, feeds: List<String>, isVideo: Boolean,
    onChange: (List<String>) -> Unit, onReset: () -> Unit, onDismiss: () -> Unit
) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Column(Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                    feeds.forEach { f ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(feedName(f), Modifier.weight(1f), fontSize = 12.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { onChange(feeds - f) }) { Text("✕") }
                        }
                    }
                }
                OutlinedTextField(
                    value = input, onValueChange = { input = it; error = false },
                    label = { Text(hint) }, singleLine = true, isError = error,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
                if (error) Text(
                    if (isVideo) "Paste a youtube.com/channel/UC… link or a feed link."
                    else "Paste an https:// RSS feed link.",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.error
                )
                Row {
                    TextButton(onClick = {
                        val n = normalizeFeedInput(input, isVideo)
                        if (n == null) error = true else { if (n !in feeds) onChange(feeds + n); input = "" }
                    }) { Text("Add") }
                    TextButton(onClick = onReset) { Text("Reset defaults") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } }
    )
}

// ---------- First-run setup ----------
@Composable
fun SetupStep(title: String, description: String, done: Boolean, content: @Composable () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.Medium)
                if (done) Text("✓ Done", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
            }
            Text(description, Modifier.padding(top = 4.dp, bottom = 8.dp), fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!done) content()
        }
    }
}

@Composable
fun SetupScreen(
    isDefault: Boolean, weatherOn: Boolean,
    onDefault: () -> Unit,
    onWeather: () -> Unit, onDone: () -> Unit
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)
                .verticalScroll(rememberScrollState()).padding(20.dp)
        ) {
            Text("Set up Niko", fontSize = 28.sp, fontWeight = FontWeight.Medium)
            Text("Two quick steps. Every one is optional, and you can run setup again from Settings.",
                Modifier.padding(top = 4.dp, bottom = 12.dp), fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)

            SetupStep("1. Make Niko your home app",
                "So the Home button always brings you back to Niko.", isDefault) {
                Button(onClick = onDefault) { Text("Set default") }
            }

            SetupStep("2. Show weather (optional)",
                "Uses your approximate location, rounded to about 1 km, only while Niko is open.", weatherOn) {
                Button(onClick = onWeather) { Text("Turn on weather") }
            }

            Spacer(Modifier.height(16.dp))
            Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Done") }
        }
    }
}

// ---------- Settings ----------
@Composable
fun SettingsScreen(
    prefs: NikoPrefs, onBack: () -> Unit, onRunSetup: () -> Unit,
    onEditSources: (String) -> Unit, onWeatherToggle: (Boolean) -> Unit
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("‹ Back") }
                Text("Niko settings", fontSize = 20.sp, fontWeight = FontWeight.Medium)
            }
            SectionTitle("Home screen")
            SwitchRow("Show clock", prefs.showClock) { prefs.showClock = it }
            SwitchRow("Show date", prefs.showDate) { prefs.showDate = it }
            SwitchRow("Show weather (approximate location)", prefs.showWeather) { onWeatherToggle(it) }
            ChoiceRow("Temperature unit", listOf("C" to "°C", "F" to "°F"), prefs.tempUnit) { prefs.tempUnit = it }

            SectionTitle("Dock")
            SwitchRow("Show pinned dock", prefs.showDock) { prefs.showDock = it }
            SwitchRow("Show recents dock", prefs.showRecents) { prefs.showRecents = it }
            Text("Pin apps from the long-press menu in the drawer (as many as you like; scroll the dock to see more). Recents shows the last apps you opened from Niko. Long-press a dock icon to remove it.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))

            SectionTitle("Drawer")
            SwitchRow("Open drawer in grid view", prefs.drawerGrid) { prefs.drawerGrid = it }

            SectionTitle("Swipe pages")
            SwitchRow("Swipe right: news & articles", prefs.showNews) { prefs.showNews = it }
            SwitchRow("Swipe left: news videos", prefs.showVideos) { prefs.showVideos = it }
            Row {
                TextButton(onClick = { onEditSources("news") }) { Text("News sources") }
                TextButton(onClick = { onEditSources("videos") }) { Text("Video channels") }
            }
            Text("These pages contact only the sources you choose, and only when you open them. " +
                 "Articles open in your browser and videos in YouTube.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))

            SectionTitle("Gestures")
            SwitchRow("Haptic feedback", prefs.haptic) { prefs.haptic = it }
            Text("Swipe up: apps · Swipe down: notifications · Swipe right: news · Swipe left: videos · Double-tap: lock · Long-press: settings",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            TextButton(onClick = onRunSetup) { Text("Run setup again") }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(text, Modifier.padding(top = 20.dp, bottom = 4.dp), fontSize = 13.sp,
        fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 16.sp)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun ChoiceRow(label: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(label, fontSize = 16.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            options.forEach { (value, title) ->
                RadioButton(selected = selected == value, onClick = { onSelect(value) })
                Text(title, Modifier.clickable { onSelect(value) }.padding(end = 12.dp), fontSize = 14.sp)
            }
        }
    }
}

// ---------- Icons ----------
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppIcon(
    app: AppEntry, showLabel: Boolean, modifier: Modifier = Modifier,
    onClick: () -> Unit, onLongClick: () -> Unit = {},
    iconSize: androidx.compose.ui.unit.Dp = 56.dp
) {
    val icon by produceState<ImageBitmap?>(null, app.key, app.info) { value = IconProvider.get(app) }
    Column(
        modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        icon?.let { Image(it, app.label, Modifier.size(iconSize)) } ?: Spacer(Modifier.size(iconSize))
        if (showLabel) Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppRow(app: AppEntry, onClick: () -> Unit, onLongClick: () -> Unit) {
    val icon by produceState<ImageBitmap?>(null, app.key, app.info) { value = IconProvider.get(app) }
    Row(
        Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick).padding(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        icon?.let { Image(it, app.label, Modifier.size(44.dp)) } ?: Spacer(Modifier.size(44.dp))
        Spacer(Modifier.width(16.dp))
        Text(app.label, fontSize = 16.sp)
    }
}
