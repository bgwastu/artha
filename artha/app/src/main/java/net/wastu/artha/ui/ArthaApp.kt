package net.wastu.artha.ui

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import net.wastu.artha.ui.screens.HomeScreen

@Composable
fun ArthaApp(model: ArthaViewModel) {
    LifecycleEventEffect(Lifecycle.Event.ON_START) { model.enterForeground() }

    Surface { HomeScreen(model) }
}
