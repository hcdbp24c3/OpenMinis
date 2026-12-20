package com.openminis.app.notification

import android.content.Context
import android.media.RingtoneManager

/**
 * [batch1-event-sounds] A sound toggle per agent event, in the spirit of
 * dsh-claude-style's notification sound: task done, waiting for the user
 * (a question/approval, or a paused run), and task failed.
 *
 * Android already owns notification sound through channels, so this does
 * not play a second ringtone over the notification: the toggles decide
 * whether the background notification for that event is posted silently
 * ([isSilent]) or with the channel's sound as today. Defaults are ON,
 * which is exactly the previous behaviour. [preview] is only for the
 * Settings toggle itself, so turning one on audibly confirms it.
 */
object EventSounds {
    enum class Event(val key: String) {
        DONE("done"),
        WAITING("waiting"),
        ERROR("error"),
    }

    const val PREFS = "event_sounds"

    fun isEnabled(context: Context, event: Event): Boolean = try {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(event.key, true)
    } catch (_: Exception) {
        true
    }

    fun setEnabled(context: Context, event: Event, enabled: Boolean) {
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(event.key, enabled).apply()
        } catch (_: Exception) {
        }
    }

    /** Whether a background notification for [event] should post silently. */
    fun isSilent(context: Context, event: Event): Boolean = !isEnabled(context, event)

    fun eventFor(outcome: BackgroundTurnOutcome): Event = when (outcome) {
        BackgroundTurnOutcome.COMPLETED -> Event.DONE
        BackgroundTurnOutcome.FAILED -> Event.ERROR
        BackgroundTurnOutcome.INTERRUPTED -> Event.WAITING
    }

    /** Play the system notification sound once (Settings preview). Never throws. */
    fun preview(context: Context) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) ?: return
            RingtoneManager.getRingtone(context.applicationContext, uri)?.play()
        } catch (_: Exception) {
        }
    }
}
