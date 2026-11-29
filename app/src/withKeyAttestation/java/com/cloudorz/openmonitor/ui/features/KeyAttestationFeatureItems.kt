package com.cloudorz.openmonitor.ui.features

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.cloudorz.openmonitor.R
import com.cloudorz.openmonitor.ui.navigation.KeyAttestationRoute

@Composable
fun keyAttestationFeatureItems(): List<FeatureItem> = listOf(
    FeatureItem(
        title = stringResource(R.string.feature_key_attestation),
        icon = Icons.Outlined.VpnKey,
        route = KeyAttestationRoute,
    ),
)
