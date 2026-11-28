package com.stepstack.app.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stepstack.app.viewmodel.AppViewModel

/**
 * Many phones (Tecno, Infinix, Xiaomi, Oppo, Vivo, Realme, Huawei, Samsung) stop background
 * apps aggressively. Android's own battery-optimization list is not enough on those: the user
 * also has to allow Autostart / "No restrictions". This explains exactly what to tap.
 */
@Composable
fun BackgroundTrackingHelpDialog(vm: AppViewModel) {
    val context = LocalContext.current
    val steps = backgroundHelpSteps(Build.MANUFACTURER)

    AlertDialog(
        onDismissRequest = { vm.showBackgroundHelp = false },
        title = { Text("Keep step counting reliable", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "StepStack counts in the background, but some phones close apps to save battery. Do these once:",
                    style = MaterialTheme.typography.bodyMedium
                )
                steps.forEachIndexed { i, step ->
                    Text("${i + 1}. $step", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                vm.openBatterySettings(context)
                vm.showBackgroundHelp = false
            }) { Text("Open settings") }
        },
        dismissButton = { TextButton(onClick = { vm.showBackgroundHelp = false }) { Text("Not now") } }
    )
}

internal fun backgroundHelpSteps(manufacturer: String): List<String> {
    val common = listOf(
        "Open StepStack's battery settings (button below) and set it to \"Unrestricted\" / \"No restrictions\" / \"Don't optimize\".",
        "Open the Recents screen and lock StepStack (long-press its card, or tap its icon, then \"Lock\") so it isn't swiped away by the cleaner."
    )
    val brand = when (manufacturer.lowercase()) {
        "tecno", "infinix", "itel" ->
            "Phone Master / Settings > Apps > Autostart: switch StepStack ON. Also Settings > Battery > App battery management > StepStack > No restrictions."
        "xiaomi", "redmi", "poco" ->
            "Settings > Apps > Manage apps > StepStack: turn on Autostart, and set Battery saver to \"No restrictions\"."
        "oppo", "realme", "oneplus" ->
            "Settings > Apps > StepStack > Battery usage: allow Background activity and Auto-launch."
        "vivo", "iqoo" ->
            "Settings > Battery > Background power consumption > StepStack: allow high background power use. Also allow Autostart in i Manager."
        "samsung" ->
            "Settings > Battery > Background usage limits: remove StepStack from \"Sleeping apps\" and \"Deep sleeping apps\"."
        "huawei", "honor" ->
            "Settings > Battery > App launch > StepStack: set to Manage manually and turn ON Auto-launch, Secondary launch and Run in background."
        else -> null
    }
    return if (brand != null) listOf(brand) + common else common
}
