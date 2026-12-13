package com.changyow.mediadler.ui.common

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext

@Composable
fun RequestNotificationPermission() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        val prompts = context.getSharedPreferences("permission_prompts", Context.MODE_PRIVATE)
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (!prompts.getBoolean(permission, false)) {
            launcher.launch(permission)
            prompts.edit().putBoolean(permission, true).apply()
        }
    }
}
