package com.openminis.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * [T-coding-m10-back-stuck] Pure rule behind [rememberHasBeenResumed]: the
 * gate opens on the first resume and never closes again for that composition.
 *
 * It is a latch, not a mirror of "is RESUMED right now", on purpose. A mirror
 * would tear a sheet down every time the app is paused (app switch, permission
 * dialog, split screen) and rebuild it on return, losing its scroll position;
 * it would also remove the sheet before the screen's saved state is captured
 * when the user navigates forward, losing whatever the sheet itself saved.
 */
internal fun resumedLatchAfter(alreadyOpen: Boolean, resumedNow: Boolean): Boolean =
    alreadyOpen || resumedNow

/**
 * [T-coding-m10-back-stuck] True once the enclosing lifecycle owner (the
 * NavBackStackEntry of the screen) has been RESUMED at least once while this
 * composition exists.
 *
 * Use it to gate anything a screen restores from saved state that opens its
 * own window or takes over system back: a ModalBottomSheet, a Dialog, a
 * BackHandler.
 *
 * Why: with predictive back, navigation-compose composes the PREVIOUS
 * destination as soon as a back gesture starts on the current one, so it can
 * be shown under the finger (`NavHost` calls `prepareForTransition(previous)`,
 * which only moves that entry to STARTED). A saved "sheet is open" flag is
 * restored right then, and the sheet opens in a new window on top of the
 * screen the user is still leaving. The new window takes focus, which cancels
 * the gesture in progress, so the pop never commits: back looks dead and the
 * sheet flashes on every attempt. An entry is RESUMED only when it really is
 * the top destination and its transition has finished, which is exactly when
 * such UI may appear.
 */
@Composable
fun rememberHasBeenResumed(): Boolean {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var open by remember(owner) {
        mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            open = resumedLatchAfter(open, event == Lifecycle.Event.ON_RESUME)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return open
}
