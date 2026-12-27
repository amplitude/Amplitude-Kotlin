package com.amplitude.android.utilities

internal data class LifecycleEventContext(
    val userId: String?,
    val eventProperties: Map<String, Any?>,
)

internal fun Map<String, Any?>.snapshotEventProperties(): Map<String, Any?> =
    mapValues { (_, value) -> value.snapshotEventValue() }

private fun Any?.snapshotEventValue(): Any? =
    when (this) {
        is Map<*, *> -> mapValues { (_, value) -> value.snapshotEventValue() }
        is Collection<*> -> map { it.snapshotEventValue() }
        is Array<*> -> map { it.snapshotEventValue() }
        else -> this
    }
