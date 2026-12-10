package com.openminis.app.data.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [T-coding-m10-provider-delete-async] The provider instances whose deletion
 * has been requested but has not finished persisting yet.
 *
 * Deleting a provider rewrites the whole provider store (see
 * ProviderRepository.saveConfig), which is too slow for the main thread on a
 * gateway with thousands of models. The delete now runs in the background;
 * this set is what lets the UI drop the row at once instead of waiting for the
 * config to be re-emitted, and what lets an in-flight model refresh notice
 * that its instance is on the way out.
 *
 * Pure (no Android types) so it is unit-testable. Thread-safe: every change
 * is a compare-and-set on the StateFlow.
 */
class PendingInstanceDeletes {
    private val _ids = MutableStateFlow<Set<String>>(emptySet())

    /** Ids being deleted right now. Emits a new set on every change. */
    val ids: StateFlow<Set<String>> = _ids.asStateFlow()

    /**
     * Mark [instanceId] as being deleted. Returns false when it already is,
     * so a second tap on Delete does not queue a second removal.
     */
    fun begin(instanceId: String): Boolean {
        while (true) {
            val current = _ids.value
            if (instanceId in current) return false
            if (_ids.compareAndSet(current, current + instanceId)) return true
        }
    }

    /** The deletion of [instanceId] finished, successfully or not. */
    fun end(instanceId: String) {
        while (true) {
            val current = _ids.value
            if (instanceId !in current) return
            if (_ids.compareAndSet(current, current - instanceId)) return
        }
    }

    fun isPending(instanceId: String): Boolean = instanceId in _ids.value

    companion object {
        /**
         * [items] without the ones whose id is in [pending]. Returns the SAME
         * list when nothing is pending, so the common case allocates nothing.
         */
        fun <T> withoutPending(items: List<T>, pending: Set<String>, idOf: (T) -> String): List<T> {
            if (pending.isEmpty()) return items
            return items.filter { idOf(it) !in pending }
        }
    }
}
