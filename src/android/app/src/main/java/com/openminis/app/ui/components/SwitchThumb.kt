package com.openminis.app.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * [m3-expressive] Standard M3 Expressive switch thumb: a check mark inside the
 * thumb while on, plain thumb while off. Passed as `thumbContent` to every
 * material3 `Switch` in the app.
 */
fun minisSwitchThumb(checked: Boolean): (@Composable () -> Unit)? =
    if (checked) {
        { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
    } else {
        null
    }
