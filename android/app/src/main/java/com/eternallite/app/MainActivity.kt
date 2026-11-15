package com.eternallite.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.lifecycleScope
import com.eternallite.app.service.MeshService
import com.eternallite.app.service.NearbyPermissions
import com.eternallite.app.ui.DebugScreen
import com.eternallite.app.ui.LocalNearbyPermission
import com.eternallite.app.ui.NearbyPermissionState
import com.eternallite.app.ui.RelayScreen
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.eternallite.app.ui.CartScreen
import com.eternallite.app.ui.EternalTheme
import com.eternallite.app.ui.HomeScreen
import com.eternallite.app.ui.LocalContainer
import com.eternallite.app.ui.MenuScreen
import com.eternallite.app.ui.OnboardingScreen
import com.eternallite.app.ui.OrderStatusScreen
import com.eternallite.app.ui.OrdersScreen

class MainActivity : ComponentActivity() {
    private var permissionGranted by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionGranted = NearbyPermissions.granted(this)
        // The service decides whether it may start Nearby when it starts: restart it with the new answer.
        lifecycleScope.launch { if (container.isEnrolled()) MeshService.restart(this@MainActivity) }
    }

    private val container get() = (application as EternalLiteApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        permissionGranted = NearbyPermissions.granted(this)
        setContent {
            val perm = NearbyPermissionState(permissionGranted) {
                permissionLauncher.launch(NearbyPermissions.required() + NearbyPermissions.optional())
            }
            CompositionLocalProvider(LocalContainer provides container, LocalNearbyPermission provides perm) {
                EternalTheme { AppRoot() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val now = NearbyPermissions.granted(this)
        val changed = now != permissionGranted
        permissionGranted = now
        // Start the relay service once the phone is set up (it is safe to call repeatedly).
        lifecycleScope.launch {
            if (container.isEnrolled()) {
                if (changed) MeshService.restart(this@MainActivity) else MeshService.start(this@MainActivity)
            }
        }
    }
}

@Composable
private fun AppRoot() {
    val container = LocalContainer.current
    // null while the first read from the database is pending, so the wrong screen never flashes.
    val enrolled by container.settings.enrolled.collectAsState(initial = null)
    when (enrolled) {
        null -> Unit
        false -> OnboardingScreen()
        true -> AppNav()
    }
}

@Composable
private fun AppNav() {
    val nav = rememberNavController()
    val perm = LocalNearbyPermission.current
    val context = LocalContext.current
    // Right after setup: start the relay service and ask for the Nearby permissions once.
    LaunchedEffect(Unit) {
        MeshService.start(context)
        if (!perm.granted) perm.request()
    }
    NavHost(navController = nav, startDestination = "home") {
        composable("home") {
            HomeScreen(
                onStore = { nav.navigate("store/$it") },
                onCart = { nav.navigate("cart") },
                onOrders = { nav.navigate("orders") },
                onRelay = { nav.navigate("relay") },
            )
        }
        composable("relay") { RelayScreen(onBack = { nav.popBackStack() }, onDebug = { nav.navigate("debug") }) }
        composable("debug") { DebugScreen(onBack = { nav.popBackStack() }) }
        composable("store/{storeId}", arguments = listOf(navArgument("storeId") { type = NavType.StringType })) { entry ->
            MenuScreen(
                storeId = entry.arguments?.getString("storeId").orEmpty(),
                onBack = { nav.popBackStack() },
                onCart = { nav.navigate("cart") },
            )
        }
        composable("cart") {
            CartScreen(
                onBack = { nav.popBackStack() },
                onPlaced = { orderId ->
                    // Leave the cart behind: Back from the status screen goes home.
                    nav.navigate("order/$orderId") { popUpTo("home") }
                },
            )
        }
        composable("orders") {
            OrdersScreen(onBack = { nav.popBackStack() }, onOrder = { nav.navigate("order/$it") })
        }
        composable("order/{orderId}", arguments = listOf(navArgument("orderId") { type = NavType.StringType })) { entry ->
            OrderStatusScreen(orderId = entry.arguments?.getString("orderId").orEmpty(), onBack = { nav.popBackStack() })
        }
    }
}
