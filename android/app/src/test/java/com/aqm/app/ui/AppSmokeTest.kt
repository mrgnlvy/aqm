package com.aqm.app.ui

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aqm.app.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The real app (Application + controller + BLE layer + Activity) starts and shows "Find your AQM". */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AppSmokeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun startsOnFindYourAqmAndAsksForBluetooth() {
        rule.onNodeWithText("Find your AQM").assertExists()
        rule.onNodeWithText("Allow Bluetooth access").assertExists()
        rule.onNodeWithText("Allow").assertExists()
    }
}
