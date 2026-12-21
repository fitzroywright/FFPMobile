package org.ffp.mobile.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LoginScreenTest {
    @get:Rule val compose = createComposeRule()
    private val brand = LoginBrand("Gate\nControl", R.drawable.login_lock, "Guardhouse",
        "Example Organization", Color.Blue, "2.4")

    @Test fun independentlyBrandedFormSupportsSmallWidthsAndConnectivityChanges() {
        val connection = mutableStateOf(LoginConnection.Checking)
        compose.setContent {
            Box(Modifier.width(320.dp)) {
                LoginScreen(brand, connection.value, true, LoginState(), { _, _ -> })
            }
        }
        compose.onNodeWithText("Gate\nControl").assertIsDisplayed()
        compose.onNodeWithContentDescription("Guardhouse").assertIsDisplayed()
        compose.onNodeWithText("Example Organization").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("v2.4").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Online").assertDoesNotExist()
        for (state in listOf(LoginConnection.Online, LoginConnection.Offline, LoginConnection.Local)) {
            compose.runOnIdle { connection.value = state }
            compose.onNodeWithText(state.label).performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun validatesTogglesSubmitsOnceAndClearsPassword() {
        val submitted = mutableListOf<Pair<String, String>>()
        compose.setContent {
            LoginScreen(brand, LoginConnection.Offline, true, LoginState(),
                { user, pass -> submitted.add(user to pass) })
        }
        val button = compose.onNodeWithTag("sign-in")
        button.performScrollTo().performClick()
        compose.onNodeWithText("Enter your username.").assertExists()
        compose.onNodeWithTag("username").performTextInput(" sample ")
        button.performScrollTo().performClick()
        compose.onNodeWithText("Enter your password.").assertExists()
        compose.onNodeWithTag("password").performTextInput("test-only")
        compose.onNodeWithContentDescription("Show password").performClick()
        compose.onNodeWithContentDescription("Hide password").performClick()
        compose.onNodeWithContentDescription("Show password").assertExists()
        compose.onNodeWithTag("password").performImeAction()
        compose.runOnIdle { assertEquals(listOf("sample" to "test-only"), submitted) }
        button.performScrollTo().performClick()
        compose.onNodeWithText("Enter your password.").assertExists()
        compose.onNodeWithTag("password").performTextInput("second")
        button.performScrollTo().performClick()
        compose.runOnIdle { assertEquals("sample" to "second", submitted.single { it.second == "second" }) }
    }

    @Test fun honorsLoadingServiceFailuresAndMissingConfiguration() {
        val auth = mutableStateOf(LoginState(loading = true))
        val configured = mutableStateOf(true)
        compose.setContent {
            LoginScreen(brand, LoginConnection.Online, configured.value, auth.value,
                { _, _ -> error("Unexpected submission") })
        }
        for (tag in listOf("username", "password", "sign-in")) compose.onNodeWithTag(tag).assertIsNotEnabled()
        compose.onNodeWithText("Signing in…").assertExists()
        compose.runOnIdle { auth.value = LoginState(error = "Directory unavailable") }
        compose.onNodeWithText("Directory unavailable").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("sign-in").assertIsEnabled()
        compose.runOnIdle { configured.value = false }
        compose.onNodeWithTag("sign-in").assertIsNotEnabled()
        compose.onNodeWithText("Configure the private API in Device Settings.").assertExists()
    }
}
