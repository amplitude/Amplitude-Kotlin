package com.amplitude.core.remoteconfig

internal fun interface AppVisibilityProvider {
    /** Returns the host's current foreground state, or null if unknown. */
    fun isAppInForeground(): Boolean?
}
