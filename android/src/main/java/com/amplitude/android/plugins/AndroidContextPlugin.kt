package com.amplitude.android.plugins

import com.amplitude.android.BuildConfig
import com.amplitude.android.Configuration
import com.amplitude.android.TrackingOptions
import com.amplitude.android.utilities.ComposeUtils
import com.amplitude.common.android.AndroidContextProvider
import com.amplitude.core.Amplitude
import com.amplitude.core.RestrictedAmplitudeFeature
import com.amplitude.core.events.BaseEvent
import com.amplitude.core.platform.Plugin
import com.amplitude.core.platform.plugins.ContextPlugin
import java.util.UUID

@OptIn(RestrictedAmplitudeFeature::class)
public open class AndroidContextPlugin : Plugin {
    override val type: Plugin.Type = Plugin.Type.Before
    override lateinit var amplitude: Amplitude
    private lateinit var contextProvider: AndroidContextProvider

    override fun setup(amplitude: Amplitude) {
        super.setup(amplitude)
        val configuration = amplitude.configuration as Configuration
        val trackingOptions = effectiveTrackingOptions(configuration)
        contextProvider =
            AndroidContextProvider(
                configuration.context,
                configuration.locationListening,
                trackingOptions.shouldTrackAdid(),
                trackingOptions.shouldTrackAppSetId(),
            )
        initializeDeviceId(configuration)

        amplitude.diagnosticsClient.setTag(
            name = "sdk.${SDK_LIBRARY}.version",
            value = SDK_VERSION,
        )

        val composeAvailable = ComposeUtils.isComposeAvailable(amplitude.logger)
        amplitude.diagnosticsClient.setTag("lib.compose.available", composeAvailable.toString())
        if (composeAvailable) {
            ComposeUtils.getComposeRuntimeVersion(amplitude.logger)?.let {
                amplitude.diagnosticsClient.setTag("lib.compose.runtime.version", it)
            }
            ComposeUtils.getComposeUiVersion(amplitude.logger)?.let {
                amplitude.diagnosticsClient.setTag("lib.compose.ui.version", it)
            }
            ComposeUtils.getComposeRuntimeCompatibilityVersionCode(amplitude.logger)?.let {
                amplitude.diagnosticsClient.setTag("lib.compose.runtime.compatibility.version", it.toString())
            }
        }
        amplitude.diagnosticsClient.setTag("lib.kotlin.version", KotlinVersion.CURRENT.toString())
    }

    override fun execute(event: BaseEvent): BaseEvent? {
        applyContextData(event)
        return event
    }

    public fun initializeDeviceId(
        configuration: Configuration,
        forceRegenerate: Boolean = false,
    ) {
        resolveDeviceId(configuration, forceRegenerate)?.let { setDeviceId(it) }
    }

    /**
     * Resolve the device id without writing it. Returns the id to use, or `null` to mean
     * "keep the current one" (only possible when [forceRegenerate] is false). Splitting this
     * out lets reset() compute a fresh id and route it through the single identity-reset path.
     */
    internal fun resolveDeviceId(
        configuration: Configuration,
        forceRegenerate: Boolean = false,
    ): String? {
        // Check configuration
        configuration.deviceId?.let { return it }

        // Check store
        if (!forceRegenerate) {
            val deviceId = amplitude.store.deviceId
            if (deviceId != null && validDeviceId(deviceId) && !deviceId.endsWith(APP_SET_DEVICE_ID_SUFFIX)) {
                return null
            }
        }

        // Check new device id per install
        if (!configuration.newDeviceIdPerInstall &&
            configuration.useAdvertisingIdForDeviceId &&
            effectiveTrackingOptions(configuration).shouldTrackAdid() &&
            !contextProvider.isLimitAdTrackingEnabled()
        ) {
            val advertisingId = contextProvider.advertisingId
            if (advertisingId != null && validDeviceId(advertisingId)) {
                return advertisingId
            }
        }

        // Check app set id
        if (configuration.useAppSetIdForDeviceId) {
            val appSetId = contextProvider.appSetId
            if (appSetId != null && validDeviceId(appSetId)) {
                return "$appSetId$APP_SET_DEVICE_ID_SUFFIX"
            }
        }

        // Generate random id
        return ContextPlugin.generateRandomDeviceId()
    }

    private fun effectiveTrackingOptions(configuration: Configuration): TrackingOptions {
        val trackingOptions = configuration.trackingOptions
        if (configuration.enableCoppaControl) {
            trackingOptions.mergeIn(TrackingOptions.forCoppaControl())
        }
        return trackingOptions
    }

    private fun applyContextData(event: BaseEvent) {
        val configuration = amplitude.configuration as Configuration
        event.timestamp ?: let {
            val eventTime = System.currentTimeMillis()
            event.timestamp = eventTime
        }
        event.insertId ?: let {
            event.insertId = UUID.randomUUID().toString()
        }
        event.library ?: let {
            event.library = "$SDK_LIBRARY/$SDK_VERSION"
        }
        if (event.userId == null || event.deviceId == null) {
            val identity = amplitude.identity
            if (event.userId == null && !event.hasCapturedUserId) event.userId = identity.userId
            if (event.deviceId == null) event.deviceId = identity.deviceId
        }
        val trackingOptions = effectiveTrackingOptions(configuration)
        if (trackingOptions.shouldTrackVersionName()) {
            event.versionName = contextProvider.versionName
        }
        if (trackingOptions.shouldTrackOsName()) {
            event.osName = contextProvider.osName
        }
        if (trackingOptions.shouldTrackOsVersion()) {
            event.osVersion = contextProvider.osVersion
        }
        if (trackingOptions.shouldTrackDeviceBrand()) {
            event.deviceBrand = contextProvider.brand
        }
        if (trackingOptions.shouldTrackDeviceManufacturer()) {
            event.deviceManufacturer = contextProvider.manufacturer
        }
        if (trackingOptions.shouldTrackDeviceModel()) {
            event.deviceModel = contextProvider.model
        }
        if (trackingOptions.shouldTrackCarrier()) {
            event.carrier = contextProvider.carrier
        }
        if (trackingOptions.shouldTrackIpAddress()) {
            event.ip ?: let {
                // get the ip in server side if there is no event level ip
                event.ip = "\$remote"
            }
        }
        if (trackingOptions.shouldTrackCountry() && event.ip !== "\$remote") {
            event.country = contextProvider.country
        }
        if (trackingOptions.shouldTrackLanguage()) {
            event.language = contextProvider.language
        }
        if (trackingOptions.shouldTrackPlatform()) {
            event.platform = PLATFORM
        }
        if (trackingOptions.shouldTrackLatLng()) {
            contextProvider.mostRecentLocation?.let {
                event.locationLat = it.latitude
                event.locationLng = it.longitude
            }
        }
        if (trackingOptions.shouldTrackAdid()) {
            contextProvider.advertisingId?.let {
                event.adid = it
            }
        }
        if (trackingOptions.shouldTrackAppSetId()) {
            contextProvider.appSetId?.let {
                event.appSetId = it
            }
        }
        event.partnerId ?: let {
            amplitude.configuration.partnerId ?. let {
                event.partnerId = it
            }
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

    protected open fun setDeviceId(deviceId: String) {
        amplitude.setDeviceId(deviceId)
    }

    public companion object {
        public const val PLATFORM: String = "Android"
        private const val APP_SET_DEVICE_ID_SUFFIX = "S"
        public const val SDK_LIBRARY: String = "amplitude-analytics-android"
        public const val SDK_VERSION: String = BuildConfig.AMPLITUDE_VERSION
        private val INVALID_DEVICE_IDS =
            setOf("", "9774d56d682e549c", "unknown", "000000000000000", "Android", "DEFACE", "00000000-0000-0000-0000-000000000000")

        public fun validDeviceId(deviceId: String): Boolean {
            return !(deviceId.isEmpty() || INVALID_DEVICE_IDS.contains(deviceId))
        }
    }
}
