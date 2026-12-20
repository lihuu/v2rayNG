package com.v2ray.ang.ui.mobile

import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.core.DirectCoreTestSelection
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.mobile.base.BaseComponentActivity
import com.v2ray.ang.ui.mobile.compose.AppTopBar
import com.v2ray.ang.ui.mobile.compose.LocalEmeraldPalette

class DirectCoreTestActivity : BaseComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        if (!DirectCoreTestSelection.isAvailable()) {
            super.onCreate(savedInstanceState)
            finish()
            return
        }
        super.onCreate(savedInstanceState)
    }

    @Composable
    override fun ScreenContent() {
        var legacyArmed by remember { mutableStateOf(DirectCoreTestSelection.isArmed()) }
        var blankRulesEnabled by remember {
            mutableStateOf(DirectCoreTestSelection.isBlankRulesEnabled())
        }
        var diagnosticsEnabled by remember {
            mutableStateOf(DirectCoreTestSelection.isDiagnosticsEnabled())
        }
        var showLegacyConfirm by remember { mutableStateOf(false) }
        var showBlankConfirm by remember { mutableStateOf(false) }
        val selectedGuid = remember {
            MmkvManager.getSelectServer().orEmpty().trim()
        }
        val selectedLabel = remember(selectedGuid) {
            if (selectedGuid.isEmpty()) {
                null
            } else {
                MmkvManager.decodeServerConfig(selectedGuid)?.remarks?.takeIf { it.isNotBlank() }
                    ?: selectedGuid
            }
        }
        val profileText = stringResource(
            R.string.direct_core_test_selected_profile,
            selectedLabel ?: stringResource(R.string.direct_core_test_no_profile),
        )

        Scaffold(
            containerColor = LocalEmeraldPalette.current.canvas,
            contentWindowInsets = WindowInsets(0),
            topBar = {
                AppTopBar(
                    title = stringResource(R.string.direct_core_test_title),
                    onBackClick = { finish() },
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
            ) {
                Text(stringResource(R.string.direct_core_test_description))
                Spacer(modifier = Modifier.height(12.dp))
                Text(profileText)
                Spacer(modifier = Modifier.height(20.dp))

                // Independent blank-rules mode: explicit confirmation, no legacy rules read.
                Text(stringResource(R.string.direct_core_test_blank_title))
                Spacer(modifier = Modifier.height(8.dp))
                Text(stringResource(R.string.direct_core_test_blank_description))
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    stringResource(
                        if (blankRulesEnabled) R.string.direct_core_test_blank_state_enabled
                        else R.string.direct_core_test_blank_state_disabled
                    )
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (blankRulesEnabled) {
                    OutlinedButton(onClick = {
                        DirectCoreTestSelection.setBlankRulesEnabled(false)
                        blankRulesEnabled = false
                    }) {
                        Text(stringResource(R.string.direct_core_test_blank_disable))
                    }
                } else {
                    Button(
                        enabled = selectedGuid.isNotEmpty(),
                        onClick = { showBlankConfirm = true },
                    ) {
                        Text(stringResource(R.string.direct_core_test_blank_enable))
                    }
                }
                Spacer(modifier = Modifier.height(24.dp))

                // Preserved legacy compat mode, unchanged behavior.
                Text(stringResource(R.string.direct_core_test_compat_title))
                Spacer(modifier = Modifier.height(8.dp))
                Text(stringResource(R.string.direct_core_test_compat_description))
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    stringResource(
                        if (legacyArmed) R.string.direct_core_test_state_armed
                        else R.string.direct_core_test_state_disarmed
                    )
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (legacyArmed) {
                    OutlinedButton(onClick = {
                        DirectCoreTestSelection.setArmed(false)
                        legacyArmed = false
                    }) {
                        Text(stringResource(R.string.direct_core_test_disarm))
                    }
                } else {
                    Button(
                        enabled = selectedGuid.isNotEmpty(),
                        onClick = { showLegacyConfirm = true },
                    ) {
                        Text(stringResource(R.string.direct_core_test_arm))
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(stringResource(R.string.direct_core_test_blank_precedence))
                Spacer(modifier = Modifier.height(20.dp))

                // Debug-only aggregate diagnostics, default off in normal mode.
                Text(stringResource(R.string.direct_core_test_diag_title))
                Spacer(modifier = Modifier.height(8.dp))
                Text(stringResource(R.string.direct_core_test_diag_description))
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    stringResource(
                        if (diagnosticsEnabled) R.string.direct_core_test_diag_state_enabled
                        else R.string.direct_core_test_diag_state_disabled
                    )
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (diagnosticsEnabled) {
                    OutlinedButton(onClick = {
                        DirectCoreTestSelection.setDiagnosticsEnabled(false)
                        diagnosticsEnabled = false
                    }) {
                        Text(stringResource(R.string.direct_core_test_diag_disable))
                    }
                } else {
                    Button(onClick = {
                        DirectCoreTestSelection.setDiagnosticsEnabled(true)
                        diagnosticsEnabled = true
                    }) {
                        Text(stringResource(R.string.direct_core_test_diag_enable))
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(stringResource(R.string.direct_core_test_summary))
            }
        }

        if (showBlankConfirm) {
            AlertDialog(
                onDismissRequest = { showBlankConfirm = false },
                title = { Text(stringResource(R.string.direct_core_test_blank_confirm_title)) },
                text = { Text(stringResource(R.string.direct_core_test_blank_confirm_message)) },
                confirmButton = {
                    TextButton(onClick = {
                        DirectCoreTestSelection.setBlankRulesEnabled(true)
                        blankRulesEnabled = true
                        showBlankConfirm = false
                    }) {
                        Text(stringResource(R.string.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showBlankConfirm = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                },
            )
        }

        if (showLegacyConfirm) {
            AlertDialog(
                onDismissRequest = { showLegacyConfirm = false },
                title = { Text(stringResource(R.string.direct_core_test_confirm_title)) },
                text = { Text(stringResource(R.string.direct_core_test_confirm_message)) },
                confirmButton = {
                    TextButton(onClick = {
                        DirectCoreTestSelection.setArmed(true)
                        legacyArmed = true
                        showLegacyConfirm = false
                    }) {
                        Text(stringResource(R.string.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showLegacyConfirm = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                },
            )
        }
    }
}
