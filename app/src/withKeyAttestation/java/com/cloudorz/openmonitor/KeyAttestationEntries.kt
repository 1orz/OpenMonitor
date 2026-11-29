package com.cloudorz.openmonitor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import com.cloudorz.openmonitor.feature.keyattestation.KeyAttestationScreen
import com.cloudorz.openmonitor.ui.navigation.KeyAttestationRoute

fun EntryProviderScope<NavKey>.keyAttestationEntries() {
    entry<KeyAttestationRoute> {
        ScreenWithTopBarActions(R.string.nav_key_attestation) { p, setActions ->
            Box(Modifier.padding(p)) {
                KeyAttestationScreen(onProvideTopBarActions = setActions)
            }
        }
    }
}
