package com.aqm.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.aqm.app.ui.AppRoot
import com.aqm.app.ui.AqmTheme

class MainActivity : ComponentActivity() {
    private val controller: AqmController get() = (application as AqmApp).controller

    override fun onCreate(savedInstanceState: Bundle?) {
        // Light screens only: dark status/navigation bar icons on the light ground colour.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val version = appVersion()
        setContent {
            AqmTheme {
                AppRoot(controller, version)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        controller.setForeground(true)
    }

    override fun onStop() {
        controller.setForeground(false)
        super.onStop()
    }

    @Suppress("DEPRECATION")
    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }
}
