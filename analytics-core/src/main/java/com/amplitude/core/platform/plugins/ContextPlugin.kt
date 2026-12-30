package com.amplitude.core.platform.plugins

import com.amplitude.core.Amplitude
import com.amplitude.core.Configuration
import com.amplitude.core.Constants
import com.amplitude.core.RestrictedAmplitudeFeature
import com.amplitude.core.events.BaseEvent
import com.amplitude.core.platform.Plugin
import java.util.UUID

public open class ContextPlugin : Plugin {
    override val type: Plugin.Type = Plugin.Type.Before
    override lateinit var amplitude: Amplitude

    public companion object {
        private const val RANDOM_DEVICE_ID_SUFFIX = "R"

        public fun generateRandomDeviceId(): String = UUID.randomUUID().toString() + RANDOM_DEVICE_ID_SUFFIX
    }

    override fun setup(amplitude: Amplitude) {
        super.setup(amplitude)
        initializeDeviceId(amplitude.configuration)
    }

    protected open fun setDeviceId(deviceId: String) {
        amplitude.setDeviceId(deviceId)
    }

    private fun initializeDeviceId(configuration: Configuration) {
        // Check configuration
        var deviceId = configuration.deviceId
        if (deviceId != null) {
            setDeviceId(deviceId)
            return
        }
    }

    @OptIn(RestrictedAmplitudeFeature::class)
    private fun applyContextData(event: BaseEvent) {
        event.timestamp ?: let {
            event.timestamp = System.currentTimeMillis()
        }
        event.insertId ?: let {
            event.insertId = UUID.randomUUID().toString()
        }
        event.library ?: let {
            event.library = "${Constants.SDK_LIBRARY}/${Constants.SDK_VERSION}"
        }
        if (event.userId == null || event.deviceId == null) {
            val identity = amplitude.identity
            if (event.userId == null && !event.hasCapturedUserId) event.userId = identity.userId
            if (event.deviceId == null) event.deviceId = identity.deviceId
        }
        event.partnerId ?: let {
            amplitude.configuration.partnerId ?. let {
                event.partnerId = it
            }
        }
        event.ip ?: let {
            // get the ip in server side if there is no event level ip
            event.ip = "\$remote"
        }
        event.plan ?: let {
            amplitude.configuration.plan ?. let {
                event.plan = it.clone()
            }
        }
        event.ingestionMetadata ?: let {
            amplitude.configuration.ingestionMetadata ?. let {
                event.ingestionMetadata = it.clone()
            }
        }
    }

    override fun execute(event: BaseEvent): BaseEvent? {
        applyContextData(event)
        return event
    }
}
