package com.origin.glasslauncher
import android.app.ActivityOptions
import android.content.*
import android.content.pm.*
import android.graphics.Bitmap
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.roundToInt
enum class AnimStyle(val id: String, val title: String) {
  SPRING("spring", "Spring"),
  SMOOTH("smooth", "Silk Slide"),
  ZOOM("zoom", "Zoom"),
  POP("pop", "Elastic Pop");
  companion object {
    fun fromId(id: String) = entries.firstOrNull { it.id == id } ?: SPRING
  }
}

data class AppInfo(
  val packageName: String,
  val originalLabel: String,
  val icon: ImageBitmap,
  val category: String,
  val isSystem: Boolean
)

data class LauncherConfig(
  val iconSizeDp: Float = 56f,
  val labelSizeSp: Float = 11f,
  val gridColumns: Int = 4,
  val iconShape: String = "squircle",
  val glassAlpha: Float = 0.45f,
  val showLabels: Boolean = true,
  val showCategories: Boolean = true,
  val animStyle: AnimStyle = AnimStyle.SPRING
)

private fun iconShapeFor(s: String): Shape = when (s) {
  "circle" -> CircleShape
  "square" -> RoundedCornerShape(10.dp)
  else -> RoundedCornerShape(percent = 28)
}
object LauncherPrefs {
  private const val CFG = "origin_launcher_config"
  private const val REN = "origin_launcher_renames"
  private fun sp(c: Context, n: String = CFG) = c.getSharedPreferences(n, Context.MODE_PRIVATE)

  fun loadConfig(c: Context): LauncherConfig = sp(c).let { p ->
    LauncherConfig(
      p.getFloat("icon_size", 56f),
      p.getFloat("label_size", 11f),
      p.getInt("grid_cols", 4).coerceIn(3, 6),
      p.getString("icon_shape", "squircle") ?: "squircle",
      p.getFloat("glass_alpha", 0.45f).coerceIn(0.15f, 0.85f),
      p.getBoolean("show_labels", true),
      p.getBoolean("show_categories", true),
      AnimStyle.fromId(p.getString("anim_style", "spring") ?: "spring")
    )
  }

  fun saveConfig(c: Context, g: LauncherConfig) {
    sp(c).edit().putFloat("icon_size", g.iconSizeDp)
      .putFloat("label_size", g.labelSizeSp).putInt("grid_cols", g.gridColumns)
      .putString("icon_shape", g.iconShape).putFloat("glass_alpha", g.glassAlpha)
      .putBoolean("show_labels", g.showLabels)
      .putBoolean("show_categories", g.showCategories)
      .putString("anim_style", g.animStyle.id).apply()
  }

  fun loadRenames(c: Context) = sp(c, REN).all
    .mapNotNull { (k, v) -> (v as? String)?.takeIf { it.isNotBlank() }?.let { k to it } }.toMap()

  fun setRename(c: Context, pkg: String, name: String?) {
    val e = sp(c, REN).edit()
    if (name.isNullOrBlank()) e.remove(pkg) else e.putString(pkg, name.trim())
    e.apply()
  }

  fun clearRenames(c: Context) = sp(c, REN).edit().clear().apply()
  fun loadPkgList(c: Context, k: String) =
    (sp(c).getString(k, "") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
  fun savePkgList(c: Context, k: String, l: List<String>) =
    sp(c).edit().putString(k, l.distinct().joinToString(",")).apply()
  fun hasKey(c: Context, k: String) = sp(c).contains(k)
}
class MainActivity : ComponentActivity() {
  private val homeTrigger = mutableIntStateOf(0)
  private val returnTrigger = mutableIntStateOf(0)
  private val appsState = mutableStateOf<List<AppInfo>>(emptyList())
  private var lastSig: Set<String> = emptySet()
  private var leavingForApp = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    @Suppress("DEPRECATION")
    window.statusBarColor = android.graphics.Color.TRANSPARENT
    @Suppress("DEPRECATION")
    window.navigationBarColor = android.graphics.Color.TRANSPARENT
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      window.isNavigationBarContrastEnforced = false
    }
    WindowInsetsControllerCompat(window, window.decorView).apply {
      isAppearanceLightStatusBars = false
      isAppearanceLightNavigationBars = false
    }
    refreshApps(true)
    setContent {
      OriginLauncherUI(
        apps = appsState.value,
        homeTrigger = homeTrigger.intValue,
        returnTrigger = returnTrigger.intValue,
        onLaunchApp = { p, s, v, o, sz -> launchApp(p, s, v, o, sz) },
        onAppInfo = { openAppInfo(it) },
        onUninstall = { uninstallApp(it) },
        onHomeSettings = { openHomeSettings() }
      )
    }
  }

  override fun onResume() {
    super.onResume()
    refreshApps(false)
    if (leavingForApp) { leavingForApp = false; returnTrigger.intValue++ }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent); setIntent(intent); homeTrigger.intValue++
  }

  private fun refreshApps(force: Boolean) {
    val pm = packageManager
    val list = pm.queryIntentActivities(
      Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER), 0
    ).filter { it.activityInfo.packageName != packageName }
    val sig = list.map { it.activityInfo.packageName }.toSet()
    if (!force && sig == lastSig) return
    lastSig = sig
    appsState.value = list.mapNotNull { info ->
      try {
        val pkg = info.activityInfo.packageName
        val ai = info.activityInfo.applicationInfo
        val lbl = info.loadLabel(pm).toString()
        val bmp: Bitmap = info.loadIcon(pm).toBitmap(128, 128)
        AppInfo(pkg, lbl, bmp.asImageBitmap(), detectCategory(ai, lbl, pkg), (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
      } catch (_: Exception) { null }
    }.sortedBy { it.originalLabel.lowercase(Locale.getDefault()) }
  }
  private fun detectCategory(ai: ApplicationInfo, label: String, pkg: String): String {
    val s = "${pkg.lowercase(Locale.getDefault())} ${label.lowercase(Locale.getDefault())}"
    return when (ai.category) {
      ApplicationInfo.CATEGORY_GAME -> "Games"
      ApplicationInfo.CATEGORY_SOCIAL -> "Social"
      ApplicationInfo.CATEGORY_AUDIO, ApplicationInfo.CATEGORY_VIDEO, ApplicationInfo.CATEGORY_IMAGE -> "Media"
      ApplicationInfo.CATEGORY_MAPS, ApplicationInfo.CATEGORY_PRODUCTIVITY -> "Tools"
      else -> when {
        listOf("whatsapp","instagram","telegram","facebook","snapchat","twitter","threads","reddit","discord","linkedin","signal","message","dialer","phone","contact","chat").any { s.contains(it) } -> "Social"
        listOf("game","freefire","garena","bgmi","pubg","cod","roblox","minecraft","clash","ludo","chess","candy","supercell").any { s.contains(it) } -> "Games"
        listOf("youtube","music","spotify","netflix","primevideo","hotstar","mxplayer","vlc","gallery","photo","camera","video","audio","recorder","radio","podcast","capcut","inshot","snapseed").any { s.contains(it) } -> "Media"
        listOf("paytm","phonepe","gpay","paisa","bhim","upi","bank","sbi","hdfc","icici","axis","kotak","cred","groww","zerodha","wallet","money","finance","loan").any { s.contains(it) } -> "Finance"
        listOf("calculator","clock","alarm","calendar","note","keep","file","chrome","browser","firefox","brave","drive","docs","sheet","map","translate","scanner","pdf","shizuku","github","termux","weather","compass","torch","flashlight").any { s.contains(it) } -> "Tools"
        (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 -> "System"
        else -> "Other"
      }
    }
  }

  private fun launchApp(pkg: String, style: AnimStyle, v: View, origin: Offset, size: IntSize) {
    val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val sx = origin.x.roundToInt().coerceAtLeast(0)
    val sy = origin.y.roundToInt().coerceAtLeast(0)
    val sw = size.width.coerceAtLeast(1)
    val sh = size.height.coerceAtLeast(1)
    val b = try {
      when (style) {
        AnimStyle.SPRING -> ActivityOptions.makeScaleUpAnimation(v, sx, sy, sw, sh).toBundle()
        AnimStyle.ZOOM -> ActivityOptions.makeScaleUpAnimation(v, v.width / 2, v.height / 2, sw, sh).toBundle()
        else -> ActivityOptions.makeClipRevealAnimation(v, sx, sy, sw, sh).toBundle()
      }
    } catch (_: Exception) { null }
    try {
      leavingForApp = true
      if (b != null) startActivity(intent, b) else startActivity(intent)
    } catch (_: Exception) { leavingForApp = false }
  }
  private fun openAppInfo(pkg: String) {
    try {
      leavingForApp = true
      startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", pkg, null); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      })
    } catch (_: Exception) { leavingForApp = false }
  }

  private fun uninstallApp(pkg: String) {
    try {
      leavingForApp = true
      startActivity(Intent(Intent.ACTION_DELETE).apply {
        data = Uri.parse("package:$pkg"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      })
    } catch (_: Exception) { leavingForApp = false; openAppInfo(pkg) }
  }

  private fun openHomeSettings() {
    try {
      leavingForApp = true
      startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
      try {
        startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      } catch (_: Exception) { leavingForApp = false }
    }
  }
}

@Composable
fun OriginLauncherUI(
  apps: List<AppInfo>,
  homeTrigger: Int,
  returnTrigger: Int,
  onLaunchApp: (String, AnimStyle, View, Offset, IntSize) -> Unit,
  onAppInfo: (String) -> Unit,
  onUninstall: (String) -> Unit,
  onHomeSettings: () -> Unit
) {
  val ctx = LocalContext.current
  val view = LocalView.current
  val scope = rememberCoroutineScope()
  val kbd = LocalSoftwareKeyboardController.current

  var cfg by remember { mutableStateOf(LauncherPrefs.loadConfig(ctx)) }
  var renames by remember { mutableStateOf(LauncherPrefs.loadRenames(ctx)) }
  var homePkgs by remember { mutableStateOf(LauncherPrefs.loadPkgList(ctx, "pinned_home_pkgs")) }
  var dockPkgs by remember { mutableStateOf(LauncherPrefs.loadPkgList(ctx, "dock_pkgs")) }
  var drawerOpen by remember { mutableStateOf(false) }
  var query by remember { mutableStateOf("") }
  var selCat by remember { mutableStateOf("All") }
  var showSettings by remember { mutableStateOf(false) }
  var menuApp by remember { mutableStateOf<AppInfo?>(null) }
  var renameTarget by remember { mutableStateOf<AppInfo?>(null) }
  var timeTxt by remember { mutableStateOf("") }
  var dateTxt by remember { mutableStateOf("") }
  var batPct by remember { mutableIntStateOf(100) }

  val gridState = rememberLazyGridState()
  var dragging by remember { mutableStateOf(false) }
  var rawDrag by remember { mutableFloatStateOf(0f) }
  val closePx = with(LocalDensity.current) { 120.dp.toPx() }
  val dragY by animateFloatAsState(
    rawDrag,
    if (dragging) snap() else spring(Spring.DampingRatioNoBouncy, Spring.StiffnessMedium),
    label = "dragY"
  )
  LaunchedEffect(apps) {
    if (apps.isNotEmpty() && !LauncherPrefs.hasKey(ctx, "dock_pkgs")) {
      val defs = apps.take(4).map { it.packageName }
      dockPkgs = defs; LauncherPrefs.savePkgList(ctx, "dock_pkgs", defs)
    }
  }

  val retAnim = remember { Animatable(1f) }
  LaunchedEffect(returnTrigger) {
    if (returnTrigger > 0) {
      retAnim.snapTo(0f)
      when (cfg.animStyle) {
        AnimStyle.SPRING -> retAnim.animateTo(1f, spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMediumLow))
        AnimStyle.SMOOTH -> retAnim.animateTo(1f, tween(320, easing = FastOutSlowInEasing))
        AnimStyle.ZOOM -> retAnim.animateTo(1f, tween(280, easing = LinearOutSlowInEasing))
        AnimStyle.POP -> retAnim.animateTo(1f, spring(0.58f, Spring.StiffnessMedium))
      }
    }
  }

  LaunchedEffect(homeTrigger) {
    if (homeTrigger > 0) {
      kbd?.hide(); renameTarget = null; menuApp = null; showSettings = false
      drawerOpen = false; query = ""; selCat = "All"; dragging = false; rawDrag = 0f
      scope.launch { gridState.scrollToItem(0) }
    }
  }

  BackHandler(enabled = true) {
    when {
      renameTarget != null -> renameTarget = null
      menuApp != null -> menuApp = null
      showSettings -> showSettings = false
      drawerOpen -> { kbd?.hide(); drawerOpen = false; query = "" }
      else -> {}
    }
  }

  LaunchedEffect(drawerOpen) {
    if (drawerOpen) { rawDrag = 0f; dragging = false }
    else { kbd?.hide(); delay(220); gridState.scrollToItem(0) }
  }

  LaunchedEffect(Unit) {
    while (true) {
      val now = Date()
      timeTxt = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
      dateTxt = SimpleDateFormat("EEE, d MMM", Locale.getDefault()).format(now)
      val bs = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
      val lv = bs?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
      val sc = bs?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
      if (lv >= 0 && sc > 0) batPct = (lv * 100) / sc
      delay(15000)
    }
  }

  fun disp(a: AppInfo) = renames[a.packageName] ?: a.originalLabel
  val catOrder = listOf("All", "Social", "Games", "Media", "Tools", "Finance", "System", "Other")
  val cats = remember(apps) { val p = apps.map { it.category }.toSet(); catOrder.filter { it == "All" || it in p } }
  val filtered = remember(query, selCat, apps, renames) {
    apps.filter { a ->
      val nm = renames[a.packageName] ?: a.originalLabel
      (selCat == "All" || a.category == selCat) &&
        (query.isBlank() || nm.contains(query, true) || a.originalLabel.contains(query, true))
    }.sortedBy { (renames[it.packageName] ?: it.originalLabel).lowercase(Locale.getDefault()) }
  }
  val appMap = remember(apps) { apps.associateBy { it.packageName } }
  val dockApps = remember(dockPkgs, appMap, apps) { dockPkgs.mapNotNull { appMap[it] }.ifEmpty { apps.take(4) } }
  val homeApps = remember(homePkgs, appMap) { homePkgs.mapNotNull { appMap[it] } }
  val glassBg = Color.Black.copy(alpha = cfg.glassAlpha)
  val glassBrd = Color.White.copy(alpha = (cfg.glassAlpha * 0.55f).coerceIn(0.16f, 0.35f))
  val nestedConn = remember(gridState, closePx, view) {
    object : NestedScrollConnection {
      override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        val dy = available.y
        if (rawDrag > 0f) {
          val next = (rawDrag + dy).coerceAtLeast(0f)
          val used = next - rawDrag; rawDrag = next; dragging = next > 0f
          return Offset(0f, used)
        }
        val atTop = gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0
        if (atTop && dy > 0f) { dragging = true; rawDrag = (rawDrag + dy).coerceAtLeast(0f); return Offset(0f, dy) }
        return Offset.Zero
      }
      override suspend fun onPreFling(available: Velocity): Velocity {
        if (rawDrag > 0f) {
          dragging = false
          if (rawDrag > closePx || available.y > 900f) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            kbd?.hide(); drawerOpen = false
          } else rawDrag = 0f
          return available
        }
        return Velocity.Zero
      }
    }
  }

    val dEnter = remember(cfg.animStyle) {
    when (cfg.animStyle) {
      AnimStyle.SPRING -> slideInVertically(animationSpec = spring(0.74f, Spring.StiffnessMediumLow), initialOffsetY = { it }) + fadeIn(tween(200))
      AnimStyle.SMOOTH -> slideInVertically(animationSpec = tween(260, easing = FastOutSlowInEasing), initialOffsetY = { it / 2 }) + fadeIn(tween(220))
      AnimStyle.ZOOM -> scaleIn(animationSpec = tween(240, easing = FastOutSlowInEasing), initialScale = 0.86f) + fadeIn(tween(200))
      AnimStyle.POP -> scaleIn(animationSpec = spring(0.62f, Spring.StiffnessMedium), initialScale = 0.78f) + slideInVertically { it / 3 } + fadeIn(tween(150))
    }
  }
  val dExit = remember(cfg.animStyle) {
    when (cfg.animStyle) {
      AnimStyle.SPRING -> slideOutVertically(animationSpec = spring(0.88f, Spring.StiffnessMedium), targetOffsetY = { it }) + fadeOut(tween(180))
      AnimStyle.SMOOTH -> slideOutVertically(animationSpec = tween(220, easing = FastOutSlowInEasing), targetOffsetY = { it / 2 }) + fadeOut(tween(180))
      AnimStyle.ZOOM -> scaleOut(animationSpec = tween(190), targetScale = 0.88f) + fadeOut(tween(170))
      AnimStyle.POP -> scaleOut(animationSpec = tween(180), targetScale = 0.82f) + slideOutVertically { it / 3 } + fadeOut(tween(160))
    }
  }

  val rp = retAnim.value
  val hScale = when (cfg.animStyle) {
    AnimStyle.ZOOM -> 0.92f + 0.08f * rp
    AnimStyle.POP -> 0.90f + 0.10f * rp
    else -> 1.04f - 0.04f * rp
  }
  val hAlpha = (0.72f + 0.28f * rp).coerceIn(0f, 1f)
  Box(
    Modifier.fillMaxSize().pointerInput(drawerOpen) {
      if (drawerOpen) return@pointerInput
      detectVerticalDragGestures { _, amt ->
        if (amt < -24f && !drawerOpen) {
          view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); drawerOpen = true
        }
      }
    }
  ) {
    Column(
      Modifier.fillMaxSize().graphicsLayer { scaleX = hScale; scaleY = hScale; alpha = hAlpha }
        .statusBarsPadding().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 14.dp),
      verticalArrangement = Arrangement.SpaceBetween
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          Box(Modifier.weight(1.25f).clip(RoundedCornerShape(28.dp)).background(glassBg)
            .border(1.dp, glassBrd, RoundedCornerShape(28.dp)).padding(horizontal = 20.dp, vertical = 18.dp)) {
            Column {
              Text(timeTxt, color = Color.White, fontSize = 36.sp, fontWeight = FontWeight.Bold)
              Text(dateTxt, color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
            }
          }
          Box(Modifier.weight(0.85f).clip(RoundedCornerShape(28.dp)).background(glassBg)
            .border(1.dp, glassBrd, RoundedCornerShape(28.dp)).padding(horizontal = 16.dp, vertical = 18.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              Text("$batPct%", color = Color(0xFF80FFB0), fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
              Text("Battery", color = Color.White.copy(alpha = 0.72f), fontSize = 12.sp)
            }
          }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Box(Modifier.clip(CircleShape).background(glassBg).border(1.dp, glassBrd, CircleShape)
            .padding(horizontal = 14.dp, vertical = 7.dp)) {
            Text("Style: ${cfg.animStyle.title}", color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp)
          }
          Box(Modifier.clip(CircleShape).background(glassBg).border(1.dp, glassBrd, CircleShape)
            .clickable { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); showSettings = true }
            .padding(horizontal = 16.dp, vertical = 7.dp)) {
            Text("Settings", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
          }
        }
        if (homeApps.isNotEmpty()) {
          LazyVerticalGrid(
            GridCells.Fixed(cfg.gridColumns), Modifier.fillMaxWidth().heightIn(max = 360.dp).padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            gridItems(homeApps, key = { "h_${it.packageName}" }) { a ->
              SpringAppIcon(disp(a), a.icon, cfg, cfg.showLabels,
                { o, sz -> onLaunchApp(a.packageName, cfg.animStyle, view, o, sz) }, { menuApp = a })
            }
          }
        }
      }
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.fillMaxWidth().height(48.dp).clip(CircleShape).background(glassBg)
          .border(1.dp, glassBrd, CircleShape)
          .clickable { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); drawerOpen = true }
          .padding(horizontal = 20.dp), contentAlignment = Alignment.CenterStart) {
          Text("Swipe up or tap to search apps...", color = Color.White.copy(alpha = 0.68f), fontSize = 14.sp)
        }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(30.dp)).background(glassBg)
          .border(1.dp, glassBrd, RoundedCornerShape(30.dp)).padding(vertical = 12.dp, horizontal = 12.dp),
          horizontalArrangement = Arrangement.SpaceAround, verticalAlignment = Alignment.CenterVertically) {
          dockApps.forEach { a ->
            SpringAppIcon(disp(a), a.icon, cfg.copy(iconSizeDp = cfg.iconSizeDp.coerceAtMost(58f)), false,
              { o, sz -> onLaunchApp(a.packageName, cfg.animStyle, view, o, sz) }, { menuApp = a })
          }
        }
      }
    }

    AppDrawerOverlay(
      visible = drawerOpen, offsetY = dragY, enter = dEnter, exit = dExit,
      gridState = gridState, nestedScroll = nestedConn, query = query, onQuery = { query = it },
      showCats = cfg.showCategories, cats = cats, selCat = selCat,
      onCat = { selCat = it; scope.launch { gridState.scrollToItem(0) } },
      apps = filtered, nameOf = { disp(it) }, cfg = cfg,
      onDragStart = { dragging = true }, onDrag = { rawDrag = (rawDrag + it).coerceAtLeast(0f) },
      onDragEnd = {
        dragging = false
        if (rawDrag > closePx) {
          view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); kbd?.hide(); drawerOpen = false
        } else rawDrag = 0f
      },
      onDragCancel = { dragging = false; rawDrag = 0f },
      onClose = { kbd?.hide(); drawerOpen = false }, onSettings = { showSettings = true },
      onLaunch = { a, o, sz -> kbd?.hide(); onLaunchApp(a.packageName, cfg.animStyle, view, o, sz) },
      onLong = { menuApp = it }
    )

    menuApp?.let { t ->
      val inH = t.packageName in homePkgs; val inD = t.packageName in dockPkgs
      AppContextMenuDialog(t, disp(t), inH, inD, { menuApp = null },
        { menuApp = null; onLaunchApp(t.packageName, cfg.animStyle, view, Offset(view.width / 2f, view.height / 2f), IntSize(100, 100)) },
        { menuApp = null; renameTarget = t },
        { val u = if (inH) homePkgs - t.packageName else homePkgs + t.packageName; homePkgs = u; LauncherPrefs.savePkgList(ctx, "pinned_home_pkgs", u); menuApp = null },
        { val u = if (inD) dockPkgs - t.packageName else (if (dockPkgs.size >= 5) dockPkgs.drop(1) else dockPkgs) + t.packageName; dockPkgs = u; LauncherPrefs.savePkgList(ctx, "dock_pkgs", u); menuApp = null },
        { menuApp = null; onAppInfo(t.packageName) }, { menuApp = null; onUninstall(t.packageName) }
      )
    }
    renameTarget?.let { t ->
      RenameAppDialog(t, disp(t), { renameTarget = null },
        { LauncherPrefs.setRename(ctx, t.packageName, it); renames = LauncherPrefs.loadRenames(ctx); renameTarget = null },
        { LauncherPrefs.setRename(ctx, t.packageName, null); renames = LauncherPrefs.loadRenames(ctx); renameTarget = null })
    }
    if (showSettings) {
      LauncherSettingsDialog(cfg, { cfg = it; LauncherPrefs.saveConfig(ctx, it) },
        { showSettings = false; onHomeSettings() },
        { val d = LauncherConfig(); cfg = d; LauncherPrefs.saveConfig(ctx, d); LauncherPrefs.clearRenames(ctx); renames = emptyMap() },
        { showSettings = false })
    }
  }
}
@Composable
fun AppDrawerOverlay(
  visible: Boolean,
  offsetY: Float,
  enter: EnterTransition,
  exit: ExitTransition,
  gridState: LazyGridState,
  nestedScroll: NestedScrollConnection,
  query: String,
  onQuery: (String) -> Unit,
  showCats: Boolean,
  cats: List<String>,
  selCat: String,
  onCat: (String) -> Unit,
  apps: List<AppInfo>,
  nameOf: (AppInfo) -> String,
  cfg: LauncherConfig,
  onDragStart: () -> Unit,
  onDrag: (Float) -> Unit,
  onDragEnd: () -> Unit,
  onDragCancel: () -> Unit,
  onClose: () -> Unit,
  onSettings: () -> Unit,
  onLaunch: (AppInfo, Offset, IntSize) -> Unit,
  onLong: (AppInfo) -> Unit
) {
  val view = LocalView.current
  val ds by rememberUpdatedState(onDragStart)
  val dd by rememberUpdatedState(onDrag)
  val de by rememberUpdatedState(onDragEnd)
  val dc by rememberUpdatedState(onDragCancel)

  AnimatedVisibility(visible, enter = enter, exit = exit) {
    Column(
      Modifier.fillMaxSize().graphicsLayer { translationY = offsetY }
        .background(Color(0xE00A0C12)).statusBarsPadding().navigationBarsPadding()
        .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
      Column(
        Modifier.fillMaxWidth().pointerInput(visible) {
          if (!visible) return@pointerInput
          detectVerticalDragGestures(
            onDragStart = { ds() }, onDragEnd = { de() }, onDragCancel = { dc() },
            onVerticalDrag = { _, amt -> dd(amt) }
          )
        }
      ) {
        Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 2.dp, bottom = 12.dp)
          .width(46.dp).height(5.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.4f))
          .clickable { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onClose() })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
          Box(Modifier.weight(1f).height(48.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.12f))
            .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape).padding(horizontal = 18.dp),
            contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text("Search apps...", color = Color.White.copy(alpha = 0.5f), fontSize = 15.sp)
            BasicTextField(query, onQuery, singleLine = true,
              textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
              cursorBrush = SolidColor(Color.White), modifier = Modifier.fillMaxWidth())
          }
          if (query.isNotEmpty()) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f))
              .clickable { onQuery("") }, contentAlignment = Alignment.Center) {
              Text("×", color = Color.White, fontSize = 20.sp)
            }
          }
          Box(Modifier.height(48.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.14f))
            .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape)
            .clickable { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onSettings() }
            .padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
            Text("Edit", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
          }
        }
      }
      if (showCats && cats.size > 1) {
        Spacer(Modifier.height(12.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
          rowItems(cats, key = { it }) { cat ->
            val sel = cat == selCat
            Box(Modifier.clip(CircleShape)
              .background(Color.White.copy(alpha = if (sel) 0.28f else 0.08f))
              .border(1.dp, Color.White.copy(alpha = if (sel) 0.65f else 0.16f), CircleShape)
              .clickable { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onCat(cat) }
              .padding(horizontal = 14.dp, vertical = 7.dp)) {
              Text(cat, color = Color.White.copy(alpha = if (sel) 1f else 0.72f), fontSize = 12.sp,
                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
            }
          }
        }
      }
      Spacer(Modifier.height(14.dp))
      if (apps.isEmpty()) {
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
          Text("No apps found", color = Color.White.copy(alpha = 0.6f), fontSize = 14.sp)
        }
      } else {
        LazyVerticalGrid(GridCells.Fixed(cfg.gridColumns), Modifier.fillMaxWidth().weight(1f).nestedScroll(nestedScroll),
          state = gridState, verticalArrangement = Arrangement.spacedBy(16.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 28.dp)) {
          gridItems(apps, key = { it.packageName }) { app ->
            SpringAppIcon(nameOf(app), app.icon, cfg, cfg.showLabels,
              { o, sz -> onLaunch(app, o, sz) }, { onLong(app) })
          }
        }
      }
    }
  }
}
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SpringAppIcon(
  label: String,
  icon: ImageBitmap,
  cfg: LauncherConfig,
  showLabel: Boolean,
  onClick: (Offset, IntSize) -> Unit,
  onLongClick: () -> Unit
) {
  val view = LocalView.current
  val src = remember { MutableInteractionSource() }
  val pressed by src.collectIsPressedAsState()
  var origin by remember { mutableStateOf(Offset.Zero) }
  var size by remember { mutableStateOf(IntSize.Zero) }
  val targetScale = when (cfg.animStyle) {
    AnimStyle.POP -> 0.80f; AnimStyle.SPRING -> 0.85f
    AnimStyle.ZOOM -> 0.88f; AnimStyle.SMOOTH -> 0.92f
  }
  val spec: AnimationSpec<Float> = when (cfg.animStyle) {
    AnimStyle.POP -> spring(Spring.DampingRatioHighBouncy, Spring.StiffnessMedium)
    AnimStyle.SPRING -> spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium)
    AnimStyle.ZOOM -> spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow)
    AnimStyle.SMOOTH -> tween(120, easing = FastOutSlowInEasing)
  }
  val scale by animateFloatAsState(if (pressed) targetScale else 1f, spec, label = "iconScale")
  val shape = iconShapeFor(cfg.iconShape)
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier.scale(scale).combinedClickable(
      interactionSource = src, indication = null,
      onClick = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onClick(origin, size) },
      onLongClick = { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); onLongClick() }
    ).padding(2.dp)
  ) {
    Box(Modifier.size(cfg.iconSizeDp.dp)
      .onGloballyPositioned { c -> origin = c.positionInRoot(); size = c.size }
      .clip(shape).background(Color.White.copy(alpha = 0.08f))
      .border(1.dp, Color.White.copy(alpha = 0.2f), shape).padding(3.dp),
      contentAlignment = Alignment.Center) {
      Image(icon, label, Modifier.fillMaxSize().clip(shape))
    }
    if (showLabel) {
      Spacer(Modifier.height(5.dp))
      Text(label, color = Color.White, fontSize = cfg.labelSizeSp.sp,
        lineHeight = (cfg.labelSizeSp + 2f).sp, maxLines = 1,
        overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
  }
}
@Composable
fun AppContextMenuDialog(
  app: AppInfo,
  displayName: String,
  inHome: Boolean,
  inDock: Boolean,
  onDismiss: () -> Unit,
  onOpen: () -> Unit,
  onRename: () -> Unit,
  onToggleHome: () -> Unit,
  onToggleDock: () -> Unit,
  onAppInfo: () -> Unit,
  onUninstall: () -> Unit
) {
  var show by remember { mutableStateOf(false) }
  LaunchedEffect(Unit) { show = true }
  val sc by animateFloatAsState(if (show) 1f else 0.88f,
    spring(0.72f, Spring.StiffnessMedium), label = "menuScale")
  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Column(
      Modifier.fillMaxWidth(0.84f).scale(sc).clip(RoundedCornerShape(28.dp))
        .background(Color(0xEE131722)).border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(28.dp))
        .padding(18.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 6.dp)) {
        Image(app.icon, displayName, Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)))
        Column(Modifier.weight(1f)) {
          Text(displayName, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
          Text(app.category, color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
        }
      }
      ContextMenuRow("Open App", Color.White, onOpen)
      ContextMenuRow("Rename App", Color(0xFF90D5FF), onRename)
      ContextMenuRow(if (inHome) "Remove from Home Screen" else "Add to Home Screen", Color.White, onToggleHome)
      ContextMenuRow(if (inDock) "Remove from Dock" else "Pin to Dock (Max 5)", Color.White, onToggleDock)
      ContextMenuRow("App Info", Color.White, onAppInfo)
      if (!app.isSystem) ContextMenuRow("Uninstall", Color(0xFFFF7B7B), onUninstall)
    }
  }
}

@Composable
private fun ContextMenuRow(label: String, textColor: Color, onClick: () -> Unit) {
  Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
    .background(Color.White.copy(alpha = 0.08f)).clickable(onClick = onClick)
    .padding(horizontal = 16.dp, vertical = 13.dp)) {
    Text(label, color = textColor, fontSize = 14.sp, fontWeight = FontWeight.Medium)
  }
}
@Composable
fun RenameAppDialog(
  app: AppInfo,
  currentName: String,
  onDismiss: () -> Unit,
  onSave: (String) -> Unit,
  onReset: () -> Unit
) {
  var text by remember { mutableStateOf(currentName) }
  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Column(
      Modifier.fillMaxWidth(0.84f).clip(RoundedCornerShape(26.dp))
        .background(Color(0xF0131722)).border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(26.dp))
        .padding(20.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
      Text("Rename App", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
      Text("Original: ${app.originalLabel}", color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
      Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(14.dp))
        .background(Color.White.copy(alpha = 0.1f))
        .border(1.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
        .padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
        BasicTextField(text, { text = it }, singleLine = true,
          textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
          cursorBrush = SolidColor(Color.White), modifier = Modifier.fillMaxWidth())
      }
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = onReset) { Text("Reset", color = Color(0xFFFFB86C)) }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          TextButton(onClick = onDismiss) { Text("Cancel", color = Color.White.copy(alpha = 0.7f)) }
          Button(onClick = { onSave(text.trim()) },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3F72AF))) {
            Text("Save", color = Color.White)
          }
        }
      }
    }
  }
}
@Composable
fun LauncherSettingsDialog(
  cfg: LauncherConfig,
  onChange: (LauncherConfig) -> Unit,
  onHomeSettings: () -> Unit,
  onResetAll: () -> Unit,
  onDismiss: () -> Unit
) {
  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Column(
      Modifier.fillMaxWidth(0.92f).heightIn(max = 640.dp).clip(RoundedCornerShape(28.dp))
        .background(Color(0xF210141F)).border(1.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(28.dp))
        .padding(20.dp).verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("Origin Glass Settings", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        TextButton(onClick = onDismiss) { Text("Done", color = Color(0xFF80FFB0), fontWeight = FontWeight.SemiBold) }
      }
      Text("Animation Style", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AnimStyle.entries.forEach { st ->
          val sel = cfg.animStyle == st
          Box(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
            .background(if (sel) Color(0xFF3F72AF) else Color.White.copy(alpha = 0.08f))
            .border(1.dp, Color.White.copy(alpha = if (sel) 0.65f else 0.16f), RoundedCornerShape(14.dp))
            .clickable { onChange(cfg.copy(animStyle = st)) }.padding(vertical = 10.dp, horizontal = 4.dp),
            contentAlignment = Alignment.Center) {
            Text(st.title.split(" ").first(), color = Color.White, fontSize = 11.sp,
              fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
          }
        }
      }
      Text("Icon Shape", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("squircle" to "Squircle", "circle" to "Circle", "square" to "Square").forEach { (id, lbl) ->
          val sel = cfg.iconShape == id
          Box(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
            .background(if (sel) Color(0xFF3F72AF) else Color.White.copy(alpha = 0.08f))
            .border(1.dp, Color.White.copy(alpha = if (sel) 0.65f else 0.16f), RoundedCornerShape(14.dp))
            .clickable { onChange(cfg.copy(iconShape = id)) }.padding(vertical = 10.dp),
            contentAlignment = Alignment.Center) {
            Text(lbl, color = Color.White, fontSize = 12.sp)
          }
        }
      }
      Text("Grid Columns: ${cfg.gridColumns}", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(3, 4, 5, 6).forEach { cols ->
          val sel = cfg.gridColumns == cols
          Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
            .background(if (sel) Color(0xFF3F72AF) else Color.White.copy(alpha = 0.08f))
            .clickable { onChange(cfg.copy(gridColumns = cols)) }.padding(vertical = 9.dp),
            contentAlignment = Alignment.Center) {
            Text("$cols", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
          }
        }
      }
      SettingSliderRow("Icon Size: ${cfg.iconSizeDp.roundToInt()} dp", cfg.iconSizeDp, 44f..76f) {
        onChange(cfg.copy(iconSizeDp = it))
      }
      SettingSliderRow("App Name Size: ${cfg.labelSizeSp.roundToInt()} sp", cfg.labelSizeSp, 9f..18f) {
        onChange(cfg.copy(labelSizeSp = it))
      }
      SettingSliderRow("Glass Opacity: ${(cfg.glassAlpha * 100).roundToInt()}%", cfg.glassAlpha, 0.15f..0.85f) {
        onChange(cfg.copy(glassAlpha = it))
      }
      SettingSwitchRow("Show App Names", cfg.showLabels) { onChange(cfg.copy(showLabels = it)) }
      SettingSwitchRow("Show Category Tabs in Drawer", cfg.showCategories) {
        onChange(cfg.copy(showCategories = it))
      }
      ContextMenuRow("Default Home App Settings", Color(0xFF90D5FF), onHomeSettings)
      ContextMenuRow("Reset All Settings & Names", Color(0xFFFF9B9B), onResetAll)
    }
  }
}

@Composable
private fun SettingSliderRow(
  title: String,
  value: Float,
  range: ClosedFloatingPointRange<Float>,
  onChange: (Float) -> Unit
) {
  Column {
    Text(title, color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
    Slider(value = value, onValueChange = onChange, valueRange = range,
      colors = SliderDefaults.colors(
        thumbColor = Color.White,
        activeTrackColor = Color(0xFF80FFB0),
        inactiveTrackColor = Color.White.copy(alpha = 0.2f)
      ))
  }
}

@Composable
private fun SettingSwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically) {
    Text(title, color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp)
    Switch(checked = checked, onCheckedChange = onChange,
      colors = SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = Color(0xFF3F72AF)
      ))
  }
}
