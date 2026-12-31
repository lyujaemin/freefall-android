package com.freefall.android.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.freefall.android.FreefallController
import com.freefall.android.ui.screens.CommandHubScreen
import com.freefall.android.ui.screens.HistoryScreen
import com.freefall.android.ui.screens.MacroHubScreen
import com.freefall.android.ui.screens.NotesScreen
import com.freefall.android.ui.screens.OnboardingFlow
import com.freefall.android.ui.screens.SettingsScreen
import com.freefall.android.ui.theme.FreefallPalette
import com.freefall.android.ui.theme.FreefallTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val controller = FreefallController.init(applicationContext)
        setContent {
            FreefallTheme {
                FreefallRoot(controller)
            }
        }
    }
}

@Composable
private fun FreefallRoot(controller: FreefallController) {
    val settings by controller.settings.collectAsState()
    val pendingConfirm by controller.pendingInAppConfirm.collectAsState()
    val pendingConsentCompany by controller.pendingConsentCompany.collectAsState()
    var selectedTab by remember { mutableIntStateOf(0) }

    if (!settings.onboardingCompleted) {
        OnboardingFlow(
            controller = controller,
            onComplete = { selectedTab = 0 }
        )
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.PlayCircle, contentDescription = null) },
                    label = { Text("Command") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Bolt, contentDescription = null) },
                    label = { Text("Macro") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.History, contentDescription = null) },
                    label = { Text("History") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.EditNote, contentDescription = null) },
                    label = { Text("Notes") }
                )
                NavigationBarItem(
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                    label = { Text("Settings") }
                )
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            when (selectedTab) {
                0 -> CommandHubScreen(controller = controller, onOpenSettings = { selectedTab = 4 })
                1 -> MacroHubScreen(controller = controller)
                2 -> HistoryScreen(controller = controller)
                3 -> NotesScreen(controller = controller)
                else -> SettingsScreen(controller = controller)
            }
        }
    }

    // Dynamic Privacy Consent Sheet when switching to a provider company not agreed to before (v0.4.0)
    pendingConsentCompany?.let { company ->
        AlertDialog(
            onDismissRequest = { controller.declineConsent() },
            title = { Text("Send screen data to $company?") },
            text = {
                Text(
                    "Freefall will send your screen frames (${if (settings.captureMode.wireValue == "app") "Private app only" else "full screen"}), " +
                        "visible UI controls of the active app (never password fields), and your request to $company (${settings.activeModelId})."
                )
            },
            confirmButton = {
                Button(
                    onClick = { controller.acceptConsentAndContinue(company) },
                    colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                ) { Text("Agree & continue") }
            },
            dismissButton = {
                TextButton(onClick = { controller.declineConsent() }) { Text("Cancel") }
            }
        )
    }

    // In-app fallback safety confirmation dialog (when overlay service is not active)
    pendingConfirm?.let { req ->
        AlertDialog(
            onDismissRequest = { controller.answerInAppConfirm(false) },
            title = { Text(if (req.alwaysAsk) "Always-ask safety confirmation" else "Confirm action") },
            text = { Text("${req.commandSummary}\n\n${req.reason}") },
            confirmButton = {
                Button(
                    onClick = { controller.answerInAppConfirm(true) },
                    colors = ButtonDefaults.buttonColors(containerColor = FreefallPalette.Canopy)
                ) { Text("Allow Now") }
            },
            dismissButton = {
                TextButton(onClick = { controller.answerInAppConfirm(false) }) { Text("Cancel") }
            }
        )
    }
}
