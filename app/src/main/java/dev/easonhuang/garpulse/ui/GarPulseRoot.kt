package dev.easonhuang.garpulse.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Today
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.easonhuang.garpulse.GarPulseApp
import dev.easonhuang.garpulse.R
import kotlinx.coroutines.launch
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.easonhuang.garpulse.data.DashboardPreferences
import dev.easonhuang.garpulse.data.UnitPreferences
import dev.easonhuang.garpulse.data.ExportManager
import dev.easonhuang.garpulse.data.HealthConnectManager
import dev.easonhuang.garpulse.data.LanguagePreferences
import dev.easonhuang.garpulse.data.Metric
import dev.easonhuang.garpulse.ui.dashboard.DashboardScreen
import dev.easonhuang.garpulse.ui.detail.DetailScreen
import dev.easonhuang.garpulse.ui.onboarding.LoadingScreen
import dev.easonhuang.garpulse.ui.onboarding.OnboardingScreen
import dev.easonhuang.garpulse.ui.onboarding.UnavailableScreen
import dev.easonhuang.garpulse.ui.settings.SettingsScreen
import dev.easonhuang.garpulse.ui.widgets.WidgetManagerScreen

private const val HEALTH_CONNECT_PACKAGE = "com.google.android.apps.healthdata"

private enum class Dest(val route: String, @StringRes val label: Int, val icon: ImageVector) {
    TODAY("today", R.string.nav_today, Icons.Rounded.Today),
    WIDGETS("widgets", R.string.nav_widgets, Icons.Rounded.Widgets),
    SETTINGS("settings", R.string.nav_settings, Icons.Rounded.Settings),
}

@Composable
fun GarPulseRoot(
    manager: HealthConnectManager,
    exporter: ExportManager,
    dashboardPrefs: DashboardPreferences,
    units: UnitPreferences,
    language: LanguagePreferences,
    deepLinkMetric: String? = null,
    deepLinkDest: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val app = context.applicationContext as GarPulseApp
    val sourceState by app.metricSource.state.collectAsStateWithLifecycle(initialValue = null)
    // With a configured Garmin key OR the phone-step source enabled the app is usable without
    // Health Connect — in Garmin-only, native-only and mirrored modes alike.
    // Sticky for the session: once the app has entered with such a source, toggling it
    // on/off must not flip this back and tear MainNav down (that reset the nav to the home tab).
    var nonHcMode by remember { mutableStateOf(sourceState?.anyGarmin == true || sourceState?.nativeActive == true) }
    // Also treat an enabled-but-keyless region as Garmin mode: while the user clears and re-enters
    // a key the app must not fall back to the Health Connect gate / onboarding.
    if (sourceState?.anyGarmin == true || sourceState?.garminIntent == true || sourceState?.nativeActive == true) nonHcMode = true

    // Garmin-only users can dismiss the Health Connect gate and enter the app without it;
    // they configure their API key under 设置 → 数据来源.
    var gateDismissed by rememberSaveable { mutableStateOf(false) }
    var skipOnboarding by rememberSaveable { mutableStateOf(false) }

    var granted by remember { mutableStateOf<Set<String>?>(null) }
    // True while the initial setup is chaining its permission requests (data → background).
    // Setup state is saveable so the chain survives recreation while HC's permission screen is up.
    var inSetup by rememberSaveable { mutableStateOf(false) }
    var requestedExtras by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Counts permission-request answers, and the count when the setup step now in flight started.
    // Setup only moves on once its own request has been answered: reacting to `granted` alone
    // would judge the grants from *before* the prompt and cancel setup straight away.
    var permissionResults by rememberSaveable { mutableIntStateOf(0) }
    var awaitingAfter by rememberSaveable { mutableIntStateOf(0) }

    // The result only lists the permissions in that request, not everything held, so re-read the
    // full set rather than assigning it (which would e.g. drop background access after a data-only
    // request that was already granted and returned without a screen or resume).
    val permissionLauncher = rememberLauncherForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) {
        scope.launch {
            granted = manager.grantedPermissions()
            permissionResults++
            dev.easonhuang.garpulse.widget.WidgetUpdateScheduler.refreshNow(context)
        }
    }

    // Re-read grants every time we return to the app (e.g. after toggling in HC settings).
    LifecycleResumeEffect(Unit) {
        scope.launch { granted = manager.grantedPermissions() }
        onPauseOrDispose { }
    }

    val hasData = (granted ?: emptySet()).any { it in manager.metricPermissions }
    val hasBackground = granted?.contains(HealthConnectManager.PERMISSION_READ_IN_BACKGROUND) == true

    fun requestInSetup(permissions: Set<String>) {
        awaitingAfter = permissionResults
        permissionLauncher.launch(permissions)
    }

    // Setup is one continuous flow: after data is granted, immediately chain the background +
    // history prompt (HC won't allow it in the same request), so widgets work straight away.
    LaunchedEffect(inSetup, permissionResults) {
        if (!inSetup || permissionResults == awaitingAfter) return@LaunchedEffect
        when {
            !hasData -> inSetup = false              // user declined data; back to onboarding
            !hasBackground && !requestedExtras -> {  // data in, now ask for background once
                requestedExtras = true
                requestInSetup(manager.extraPermissions)
            }
            else -> inSetup = false                  // background resolved → enter the app
        }
    }

    fun startSetup() {
        requestedExtras = false
        inSetup = true
        requestInSetup(manager.metricPermissions)
    }

    fun manageAccess() {
        val g = granted ?: emptySet()
        when {
            // No data access yet → run the full setup chain again.
            !manager.metricPermissions.any { it in g } -> startSetup()
            // Data granted but background (for widgets) missing → add it now.
            HealthConnectManager.PERMISSION_READ_IN_BACKGROUND !in g ->
                permissionLauncher.launch(manager.extraPermissions)
            // Everything granted → open Health Connect's per-app screen where the OS allows it,
            // otherwise its home screen (App permissions → GarPulse) to review.
            else -> {
                val candidates = listOfNotNull(
                    HealthConnectManager.managePermissionsIntent(context.packageName),
                    HealthConnectManager.settingsIntent(),
                )
                for (intent in candidates) {
                    if (runCatching { context.startActivity(intent) }.isSuccess) return
                }
                permissionLauncher.launch(manager.permissions)
            }
        }
    }

    // Hoisted so the nav state survives the gate/onboarding/loading branch swaps below:
    // a new NavController always starts at the home tab, which looked like a random
    // "jump to home" whenever the data-source config flipped.
    val navController = rememberNavController()
    val main: @Composable () -> Unit = {
        MainNav(
            navController = navController,
            manager, exporter, dashboardPrefs, units, language,
            onManagePermissions = ::manageAccess,
            deepLinkMetric = deepLinkMetric,
            deepLinkDest = deepLinkDest,
            onDeepLinkConsumed = onDeepLinkConsumed,
        )
    }
    when {
        nonHcMode -> main()
        !manager.isAvailable && !gateDismissed -> UnavailableScreen(
            onInstall = {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$HEALTH_CONNECT_PACKAGE"))
                            .setPackage("com.android.vending")
                    )
                }
            },
            onSkip = { gateDismissed = true },
        )
        granted == null || inSetup -> LoadingScreen()
        !hasData && !skipOnboarding -> OnboardingScreen(
            onConnect = ::startSetup,
            // Skipping must always be possible: the user may prefer Garmin or the phone-step
            // source only, and both are configured inside the app (设置 → 数据来源).
            showSkip = true,
            onSkip = { skipOnboarding = true },
        )
        else -> main()
    }
}

@Composable
private fun MainNav(
    navController: NavHostController,
    manager: HealthConnectManager,
    exporter: ExportManager,
    dashboardPrefs: DashboardPreferences,
    units: UnitPreferences,
    language: LanguagePreferences,
    onManagePermissions: () -> Unit,
    deepLinkMetric: String? = null,
    deepLinkDest: String? = null,
    onDeepLinkConsumed: () -> Unit = {},
) {
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route
    val topLevel = remember { Dest.entries.toList() }
    val showBar = currentRoute in topLevel.map { it.route }

    // Open a metric's detail directly when launched from its widget.
    LaunchedEffect(deepLinkMetric) {
        val metric = deepLinkMetric?.let { Metric.fromKey(it) }
        if (metric != null) {
            navController.navigate("detail/${metric.key}")
            onDeepLinkConsumed()
        }
    }

    // Jump straight to a top-level tab when launched from a widget tap shortcut.
    LaunchedEffect(deepLinkDest) {
        val dest = deepLinkDest?.let { d -> Dest.entries.firstOrNull { it.route == d } }
        if (dest != null) {
            navController.navigate(dest.route) {
                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
            onDeepLinkConsumed()
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            if (showBar) {
                NavigationBar {
                    topLevel.forEach { dest ->
                        NavigationBarItem(
                            selected = currentRoute == dest.route,
                            onClick = {
                                navController.navigate(dest.route) {
                                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(dest.icon, contentDescription = stringResource(dest.label)) },
                            label = { Text(stringResource(dest.label)) },
                        )
                    }
                }
            }
        },
    ) { inner ->
        val bottomInset = inner.calculateBottomPadding()
        NavHost(
            navController = navController,
            startDestination = Dest.TODAY.route,
            modifier = Modifier.fillMaxSize(),
        ) {
            composable(Dest.TODAY.route) {
                DashboardScreen(
                    manager = manager,
                    dashboardPrefs = dashboardPrefs,
                    units = units,
                    bottomInset = bottomInset,
                    onOpenMetric = { metric -> navController.navigate("detail/${metric.key}") },
                    onManagePermissions = onManagePermissions,
                )
            }
            composable(Dest.SETTINGS.route) {
                SettingsScreen(
                    manager = manager,
                    exporter = exporter,
                    units = units,
                    language = language,
                    dashboardPrefs = dashboardPrefs,
                    bottomInset = bottomInset,
                    onManagePermissions = onManagePermissions,
                )
            }
            composable(Dest.WIDGETS.route) {
                WidgetManagerScreen(bottomInset = bottomInset)
            }
            composable("detail/{key}") { entry ->
                val metric = entry.arguments?.getString("key")?.let { Metric.fromKey(it) }
                if (metric == null) {
                    navController.popBackStack()
                } else {
                    DetailScreen(
                        manager = manager,
                        metric = metric,
                        units = units,
                        onBack = { navController.popBackStack() },
                    )
                }
            }
        }
    }
}
