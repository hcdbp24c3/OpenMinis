package com.openminis.app.notification

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [batch1-event-sounds] Outcome mapping and wiring pins. */
class EventSoundsTest {

    @Test
    fun `outcomes map to done waiting and error`() {
        assertEquals(EventSounds.Event.DONE, EventSounds.eventFor(BackgroundTurnOutcome.COMPLETED))
        assertEquals(EventSounds.Event.WAITING, EventSounds.eventFor(BackgroundTurnOutcome.INTERRUPTED))
        assertEquals(EventSounds.Event.ERROR, EventSounds.eventFor(BackgroundTurnOutcome.FAILED))
    }

    @Test
    fun `notifiers and settings consult the toggles`() {
        assertTrue(
            ProductionSources.read("notification/BackgroundTaskNotifier.kt")
                .contains("EventSounds.isSilent(context, EventSounds.eventFor(outcome))"),
        )
        assertTrue(
            ProductionSources.read("notification/UserAskNotifier.kt")
                .contains("EventSounds.isSilent(app, EventSounds.Event.WAITING)"),
        )
        val settings = ProductionSources.read("ui/settings/BackgroundSettingsScreen.kt")
        assertTrue(settings.contains("R.string.event_sound_done"))
        assertTrue(settings.contains("R.string.event_sound_waiting"))
        assertTrue(settings.contains("R.string.event_sound_error"))
    }
}
