/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.desktop.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.metrolist.desktop.network.DesktopProxy
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.proxy_applied_message
import com.metrolist.shared.generated.resources.proxy_apply
import com.metrolist.shared.generated.resources.proxy_auth_section
import com.metrolist.shared.generated.resources.proxy_enable_description
import com.metrolist.shared.generated.resources.proxy_enable_title
import com.metrolist.shared.generated.resources.proxy_host_label
import com.metrolist.shared.generated.resources.proxy_host_placeholder
import com.metrolist.shared.generated.resources.proxy_localhost_note
import com.metrolist.shared.generated.resources.proxy_password_label
import com.metrolist.shared.generated.resources.proxy_port_label
import com.metrolist.shared.generated.resources.proxy_port_placeholder
import com.metrolist.shared.generated.resources.proxy_server_section
import com.metrolist.shared.generated.resources.proxy_test_connection
import com.metrolist.shared.generated.resources.proxy_test_failed
import com.metrolist.shared.generated.resources.proxy_test_http_error
import com.metrolist.shared.generated.resources.proxy_test_ip_location
import com.metrolist.shared.generated.resources.proxy_test_ip_only
import com.metrolist.shared.generated.resources.proxy_test_success
import com.metrolist.shared.generated.resources.proxy_testing_connection
import com.metrolist.shared.generated.resources.proxy_type_http
import com.metrolist.shared.generated.resources.proxy_type_https
import com.metrolist.shared.generated.resources.proxy_type_section
import com.metrolist.shared.generated.resources.proxy_type_socks5
import com.metrolist.shared.generated.resources.proxy_username_label
import com.metrolist.shared.generated.resources.proxy_validation_error
import com.metrolist.shared.generated.resources.settings_hide_secret
import com.metrolist.shared.generated.resources.settings_show_secret
import com.metrolist.shared.network.AppProxyConfig
import com.metrolist.shared.network.AppProxyManager
import com.metrolist.shared.network.AppProxyTestResult
import com.metrolist.shared.network.normalizeProxyHost
import com.metrolist.shared.settings.AppProxyType
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.utils.DragScrollableColumn
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
fun ProxySettingsScreen(colorScheme: ColorScheme) {
    val settings = Settings.shared
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(settings.windowsProxyEnabled) }
    var proxyType by remember { mutableStateOf(settings.windowsProxyType) }
    var hostInput by remember { mutableStateOf(settings.windowsProxyHost) }
    var portInput by remember {
        mutableStateOf(
            settings.windowsProxyPort
                .takeIf { it > 0 }
                ?.toString()
                .orEmpty(),
        )
    }
    var usernameInput by remember { mutableStateOf(settings.windowsProxyUsername) }
    val passwordState = remember { TextFieldState(settings.windowsProxyPassword) }
    var passwordVisible by remember { mutableStateOf(false) }

    var validationError by remember { mutableStateOf(false) }
    var appliedFeedback by remember { mutableStateOf(false) }
    var isTesting by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<AppProxyTestResult?>(null) }

    fun candidateConfig(overrideEnabled: Boolean = enabled): AppProxyConfig =
        AppProxyConfig(
            enabled = overrideEnabled,
            type = proxyType,
            host = hostInput,
            port = portInput.trim().toIntOrNull() ?: 0,
            username = usernameInput.trim(),
            password = passwordState.text.toString(),
        )

    fun saveAndApply(config: AppProxyConfig): Boolean {
        if (config.enabled && !config.isValid) {
            validationError = true
            appliedFeedback = false
            return false
        }
        validationError = false
        val normalizedHost = normalizeProxyHost(config.host).ifEmpty { config.host.trim() }
        val normalizedPort = config.port.takeIf { it in 1..65535 } ?: 0
        settings.windowsProxyEnabled = config.enabled
        settings.windowsProxyType = config.type
        settings.windowsProxyHost = normalizedHost
        settings.windowsProxyPort = normalizedPort
        settings.windowsProxyUsername = config.username
        settings.windowsProxyPassword = config.password
        hostInput = normalizedHost
        portInput = normalizedPort.takeIf { it > 0 }?.toString().orEmpty()
        usernameInput = config.username
        DesktopProxy.applyFromSettings(settings)
        appliedFeedback = true
        return true
    }

    val appliedMessage = stringResource(Res.string.proxy_applied_message)
    val validationErrorMessage = stringResource(Res.string.proxy_validation_error)

    DragScrollableColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Material3SettingsGroup(
                colorScheme = colorScheme,
                items =
                    listOf(
                        Material3SettingsItem(
                            title = { Text(stringResource(Res.string.proxy_enable_title)) },
                            description = { Text(stringResource(Res.string.proxy_enable_description)) },
                            trailingContent = { SettingsSwitch(checked = enabled) },
                            checked = enabled,
                            onClick = {
                                val nextEnabled = !enabled
                                val config = candidateConfig(overrideEnabled = nextEnabled)
                                if (!nextEnabled) {
                                    enabled = false
                                    saveAndApply(config)
                                } else if (config.isValid) {
                                    enabled = true
                                    saveAndApply(config)
                                } else {
                                    enabled = true
                                    validationError = true
                                    appliedFeedback = false
                                }
                            },
                        ),
                    ),
            )
        }

        item {
            Material3SettingsGroup(
                title = stringResource(Res.string.proxy_type_section),
                colorScheme = colorScheme,
                items =
                    AppProxyType.entries.map { option ->
                        val label =
                            when (option) {
                                AppProxyType.HTTP -> stringResource(Res.string.proxy_type_http)
                                AppProxyType.HTTPS -> stringResource(Res.string.proxy_type_https)
                                AppProxyType.SOCKS5 -> stringResource(Res.string.proxy_type_socks5)
                            }
                        Material3SettingsItem(
                            leadingContent = {
                                RadioButton(selected = proxyType == option, onClick = null)
                            },
                            title = { Text(label) },
                            onClick = {
                                proxyType = option
                                appliedFeedback = false
                                testResult = null
                            },
                        )
                    },
            )
        }

        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(Res.string.proxy_server_section),
                    style = MaterialTheme.typography.titleSmall,
                    color = colorScheme.primary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = hostInput,
                        onValueChange = {
                            hostInput = it
                            validationError = false
                            appliedFeedback = false
                            testResult = null
                        },
                        label = { Text(stringResource(Res.string.proxy_host_label)) },
                        placeholder = { Text(stringResource(Res.string.proxy_host_placeholder)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { input ->
                            if (input.length <= 5 && input.all(Char::isDigit)) {
                                portInput = input
                                validationError = false
                                appliedFeedback = false
                                testResult = null
                            }
                        },
                        label = { Text(stringResource(Res.string.proxy_port_label)) },
                        placeholder = { Text(stringResource(Res.string.proxy_port_placeholder)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.width(140.dp),
                    )
                }

                Text(
                    text = stringResource(Res.string.proxy_auth_section),
                    style = MaterialTheme.typography.titleSmall,
                    color = colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp),
                )
                OutlinedTextField(
                    value = usernameInput,
                    onValueChange = {
                        usernameInput = it
                        appliedFeedback = false
                        testResult = null
                    },
                    label = { Text(stringResource(Res.string.proxy_username_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedSecureTextField(
                    state = passwordState,
                    label = { Text(stringResource(Res.string.proxy_password_label)) },
                    textObfuscationMode =
                        if (passwordVisible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
                    trailingIcon = {
                        IconButton(
                            onClick = { passwordVisible = !passwordVisible },
                            shapes = IconButtonDefaults.shapes(),
                        ) {
                            Icon(
                                imageVector =
                                    if (passwordVisible) {
                                        MetrolistIcons.Filled.VisibilityOff
                                    } else {
                                        MetrolistIcons.Filled.Visibility
                                    },
                                contentDescription =
                                    stringResource(
                                        if (passwordVisible) {
                                            Res.string.settings_hide_secret
                                        } else {
                                            Res.string.settings_show_secret
                                        },
                                    ),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(
                    text = stringResource(Res.string.proxy_localhost_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                )

                if (validationError) {
                    Text(
                        text = validationErrorMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.error,
                    )
                } else if (appliedFeedback) {
                    Text(
                        text = appliedMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.primary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = { saveAndApply(candidateConfig()) },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(Res.string.proxy_apply))
                    }
                    OutlinedButton(
                        enabled = !isTesting,
                        onClick = {
                            val config = candidateConfig()
                            if (config.enabled && !config.isValid) {
                                validationError = true
                                testResult = null
                                return@OutlinedButton
                            }
                            validationError = false
                            isTesting = true
                            testResult = null
                            scope.launch {
                                try {
                                    testResult = AppProxyManager.testConnection(config)
                                } finally {
                                    isTesting = false
                                }
                            }
                        },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(
                            stringResource(
                                if (isTesting) Res.string.proxy_testing_connection else Res.string.proxy_test_connection,
                            ),
                        )
                    }
                }

                if (isTesting) {
                    LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                testResult?.let { result ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        when {
                            result.success -> {
                                Text(
                                    text =
                                        stringResource(
                                            Res.string.proxy_test_success,
                                            result.statusCode ?: 200,
                                            result.latencyMs ?: 0L,
                                        ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colorScheme.primary,
                                )
                            }

                            result.statusCode != null -> {
                                val code = result.statusCode
                                Text(
                                    text =
                                        stringResource(
                                            Res.string.proxy_test_http_error,
                                            code,
                                            result.latencyMs ?: 0L,
                                        ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colorScheme.error,
                                )
                            }

                            else -> {
                                Text(
                                    text = stringResource(Res.string.proxy_test_failed, result.error.orEmpty()),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colorScheme.error,
                                )
                            }
                        }
                        result.exitIp?.let { ip ->
                            val ipLine =
                                result.countryCode?.let { country ->
                                    stringResource(Res.string.proxy_test_ip_location, ip, country)
                                } ?: stringResource(Res.string.proxy_test_ip_only, ip)
                            Text(
                                text = ipLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
