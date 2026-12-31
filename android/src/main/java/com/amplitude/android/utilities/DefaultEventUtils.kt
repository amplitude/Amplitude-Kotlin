package com.amplitude.android.utilities

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ParseException
import android.net.Uri
import android.os.Build
import com.amplitude.android.Amplitude
import com.amplitude.android.Configuration
import com.amplitude.android.Constants
import com.amplitude.android.internal.fragments.FragmentActivityHandler.registerFragmentLifecycleCallbacks
import com.amplitude.android.internal.fragments.FragmentActivityHandler.unregisterFragmentLifecycleCallbacks
import com.amplitude.core.RestrictedAmplitudeFeature
import com.amplitude.core.Storage
import com.amplitude.core.events.BaseEvent
import com.amplitude.android.Constants.EventProperties as ConstantsEventProperties
import com.amplitude.android.Constants.EventTypes as ConstantsEventTypes

@Deprecated("This class is deprecated and will be removed in future releases.")
public class DefaultEventUtils(
    private val amplitude: Amplitude,
) {
    private val packageInfo by lazy {
        val androidConfiguration = amplitude.configuration as Configuration
        val application = androidConfiguration.context as Application
        try {
            application.packageManager.getPackageInfo(application.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            // This shouldn't happen, but in case it happens, fallback to empty package info.
            amplitude.logger.error("Cannot find package with application.packageName: " + application.packageName)
            PackageInfo()
        }
    }

    /** Superseded by [com.amplitude.android.plugins.AndroidLifecyclePlugin]; no-op after SDK init. */
    public fun trackAppUpdatedInstalledEvent(packageInfo: PackageInfo) {
        val storage = amplitude.storage
        trackAppUpdatedInstalledEvent(
            currentVersion = packageInfo.versionName ?: "Unknown",
            currentBuild = packageInfo.getVersionCode().toString(),
            previousVersion = storage.read(Storage.Constants.APP_VERSION),
            previousBuild = storage.read(Storage.Constants.APP_BUILD),
        )
    }

    internal fun trackAppUpdatedInstalledEvent(
        currentVersion: String,
        currentBuild: String,
        previousVersion: String?,
        previousBuild: String?,
        context: LifecycleEventContext? = null,
    ) {
        if (previousBuild == null) {
            trackLifecycle(
                ConstantsEventTypes.APPLICATION_INSTALLED,
                mapOf(
                    ConstantsEventProperties.VERSION to currentVersion,
                    ConstantsEventProperties.BUILD to currentBuild,
                ),
                context,
            )
        } else if (currentBuild != previousBuild) {
            trackLifecycle(
                ConstantsEventTypes.APPLICATION_UPDATED,
                mapOf(
                    ConstantsEventProperties.PREVIOUS_VERSION to previousVersion,
                    ConstantsEventProperties.PREVIOUS_BUILD to previousBuild,
                    ConstantsEventProperties.VERSION to currentVersion,
                    ConstantsEventProperties.BUILD to currentBuild,
                ),
                context,
            )
        }
    }

    internal fun trackAppOpenedEvent(isFromBackground: Boolean, context: LifecycleEventContext? = null) {
        trackAppOpenedEvent(packageInfo, isFromBackground, context)
    }

    @Deprecated(
        "This is deprecated and will be removed in future releases.",
    )
    public fun trackAppOpenedEvent(
        packageInfo: PackageInfo,
        isFromBackground: Boolean,
    ) {
        trackAppOpenedEvent(packageInfo, isFromBackground, null)
    }

    private fun trackAppOpenedEvent(
        packageInfo: PackageInfo,
        isFromBackground: Boolean,
        context: LifecycleEventContext?,
    ) {
        val currentVersion = packageInfo.versionName
        val currentBuild = packageInfo.getVersionCode().toString()

        trackLifecycle(
            ConstantsEventTypes.APPLICATION_OPENED,
            context?.eventProperties.orEmpty() + mapOf(
                ConstantsEventProperties.FROM_BACKGROUND to isFromBackground,
                ConstantsEventProperties.VERSION to currentVersion,
                ConstantsEventProperties.BUILD to currentBuild,
            ),
            context,
        )
    }

    public fun trackAppBackgroundedEvent() {
        trackAppBackgroundedEvent(null)
    }

    internal fun trackAppBackgroundedEvent(context: LifecycleEventContext?) {
        trackLifecycle(ConstantsEventTypes.APPLICATION_BACKGROUNDED, null, context)
    }

    @OptIn(RestrictedAmplitudeFeature::class)
    private fun trackLifecycle(
        eventType: String,
        properties: Map<String, Any?>?,
        context: LifecycleEventContext?,
    ) {
        if (context == null) {
            amplitude.track(eventType, properties)
            return
        }
        val event = BaseEvent()
        event.eventType = eventType
        event.eventProperties = properties?.toMutableMap()
        event.captureUserId(context.userId)
        amplitude.track(event)
    }

    public fun trackDeepLinkOpenedEvent(activity: Activity) {
        val intent = activity.intent
        intent?.let {
            val referrer = getReferrer(activity)?.toString()
            it.data?.let { uri ->
                val url = uri.toString()
                amplitude.track(
                    ConstantsEventTypes.DEEP_LINK_OPENED,
                    mapOf(
                        ConstantsEventProperties.LINK_URL to url,
                        ConstantsEventProperties.LINK_REFERRER to referrer,
                    ),
                )
            }
        }
    }

    public fun trackScreenViewedEvent(activity: Activity) {
        try {
            amplitude.track(
                ConstantsEventTypes.SCREEN_VIEWED,
                mapOf(
                    ConstantsEventProperties.SCREEN_NAME to activity.screenName,
                ),
            )
        } catch (e: Exception) {
            amplitude.logger.error("Failed to track screen viewed event: $e")
        }
    }

    private val isFragmentActivityAvailable by lazy {
        LoadClass.isClassAvailable(FRAGMENT_ACTIVITY_CLASS_NAME, amplitude.logger)
    }

    public fun startFragmentViewedEventTracking(
        activity: Activity,
        screenViewsEnabled: () -> Boolean = { true },
    ) {
        if (isFragmentActivityAvailable) {
            activity.registerFragmentLifecycleCallbacks(amplitude::track, amplitude.logger, screenViewsEnabled)
        }
    }

    public fun stopFragmentViewedEventTracking(activity: Activity) {
        if (isFragmentActivityAvailable) {
            activity.unregisterFragmentLifecycleCallbacks(amplitude.logger)
        }
    }

    public companion object {
        private const val FRAGMENT_ACTIVITY_CLASS_NAME = "androidx.fragment.app.FragmentActivity"
        internal val Activity.screenName: String
            get() {
                try {
                    val info =
                        packageManager.getActivityInfo(
                            componentName,
                            PackageManager.GET_META_DATA,
                        )

                    // 1. Activity title first
                    if (title.isNotBlank()) {
                        return title.toString()
                    }

                    // 2. Return label from activity info
                    if (info.labelRes != 0) {
                        return getString(info.labelRes)
                    } else if (info.nonLocalizedLabel.isNotBlank()) {
                        return info.nonLocalizedLabel.toString()
                    }

                    // 3. Fall back to activity name
                    if (info.name.isNotBlank()) {
                        return info.name
                    }

                    // 4. Fall back to activity class name
                    return localClassName
                } catch (_: Exception) {
                    // 3. Fall back to application name
                    return applicationInfo.loadLabel(packageManager).toString()
                }
            }
    }

    private fun getReferrer(activity: Activity): Uri? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            return activity.referrer
        } else {
            var referrerUri: Uri? = null
            val intent = activity.intent
            referrerUri = intent.getParcelableExtra(Intent.EXTRA_REFERRER)
            if (referrerUri == null) {
                referrerUri =
                    intent.getStringExtra("android.intent.extra.REFERRER_NAME")?.let {
                        try {
                            Uri.parse(it)
                        } catch (_: ParseException) {
                            amplitude.logger.error("Failed to parse the referrer uri: $it")
                            null
                        }
                    }
            }
            return referrerUri
        }
    }

    @Deprecated("This object is deprecated. Use Constants.EventTypes.* instead.")
    public object EventTypes {
        @Deprecated(
            "Use Constants.EventTypes.APPLICATION_INSTALLED instead",
            ReplaceWith(
                "Constants.EventTypes.APPLICATION_INSTALLED",
                "com.amplitude.android.Constants.EventTypes.APPLICATION_INSTALLED",
            ),
        )
        public const val APPLICATION_INSTALLED: String = Constants.EventTypes.APPLICATION_INSTALLED

        @Deprecated(
            "Use Constants.EventTypes.APPLICATION_UPDATED instead",
            ReplaceWith(
                "Constants.EventTypes.APPLICATION_UPDATED",
                "com.amplitude.android.Constants.EventTypes.APPLICATION_UPDATED",
            ),
        )
        public const val APPLICATION_UPDATED: String = Constants.EventTypes.APPLICATION_UPDATED

        @Deprecated(
            "Use Constants.EventTypes.APPLICATION_OPENED instead",
            ReplaceWith(
                "Constants.EventTypes.APPLICATION_OPENED",
                "com.amplitude.android.Constants.EventTypes.APPLICATION_OPENED",
            ),
        )
        public const val APPLICATION_OPENED: String = Constants.EventTypes.APPLICATION_OPENED

        @Deprecated(
            "Use Constants.EventTypes.APPLICATION_BACKGROUNDED instead",
            ReplaceWith(
                "Constants.EventTypes.APPLICATION_BACKGROUNDED",
                "com.amplitude.android.Constants.EventTypes.APPLICATION_BACKGROUNDED",
            ),
        )
        public const val APPLICATION_BACKGROUNDED: String = Constants.EventTypes.APPLICATION_BACKGROUNDED

        @Deprecated(
            "Use Constants.EventTypes.DEEP_LINK_OPENED instead",
            ReplaceWith(
                "Constants.EventTypes.DEEP_LINK_OPENED",
                "com.amplitude.android.Constants.EventTypes.DEEP_LINK_OPENED",
            ),
        )
        public const val DEEP_LINK_OPENED: String = Constants.EventTypes.DEEP_LINK_OPENED

        @Deprecated(
            "Use Constants.EventTypes.SCREEN_VIEWED instead",
            ReplaceWith(
                "Constants.EventTypes.SCREEN_VIEWED",
                "com.amplitude.android.Constants.EventTypes.SCREEN_VIEWED",
            ),
        )
        public const val SCREEN_VIEWED: String = Constants.EventTypes.SCREEN_VIEWED

        @Deprecated(
            "Use Constants.EventTypes.FRAGMENT_VIEWED instead",
            ReplaceWith(
                "Constants.EventTypes.FRAGMENT_VIEWED",
                "com.amplitude.android.Constants.EventTypes.FRAGMENT_VIEWED",
            ),
        )
        public const val FRAGMENT_VIEWED: String = Constants.EventTypes.FRAGMENT_VIEWED

        @Deprecated(
            "Use Constants.EventTypes.ELEMENT_INTERACTED instead",
            ReplaceWith(
                "Constants.EventTypes.ELEMENT_INTERACTED",
                "com.amplitude.android.Constants.EventTypes.ELEMENT_INTERACTED",
            ),
        )
        public const val ELEMENT_INTERACTED: String = Constants.EventTypes.ELEMENT_INTERACTED
    }

    @Deprecated("This object is deprecated. Use Constants.EventProperties.* instead.")
    public object EventProperties {
        @Deprecated(
            "Use Constants.EventProperties.VERSION instead",
            ReplaceWith(
                "Constants.EventProperties.VERSION",
                "com.amplitude.android.Constants.EventProperties.VERSION",
            ),
        )
        public const val VERSION: String = Constants.EventProperties.VERSION

        @Deprecated(
            "Use Constants.EventProperties.BUILD instead",
            ReplaceWith(
                "Constants.EventProperties.BUILD",
                "com.amplitude.android.Constants.EventProperties.BUILD",
            ),
        )
        public const val BUILD: String = Constants.EventProperties.BUILD

        @Deprecated(
            "Use Constants.EventProperties.PREVIOUS_VERSION instead",
            ReplaceWith(
                "Constants.EventProperties.PREVIOUS_VERSION",
                "com.amplitude.android.Constants.EventProperties.PREVIOUS_VERSION",
            ),
        )
        public const val PREVIOUS_VERSION: String = Constants.EventProperties.PREVIOUS_VERSION

        @Deprecated(
            "Use Constants.EventProperties.PREVIOUS_BUILD instead",
            ReplaceWith(
                "Constants.EventProperties.PREVIOUS_BUILD",
                "com.amplitude.android.Constants.EventProperties.PREVIOUS_BUILD",
            ),
        )
        public const val PREVIOUS_BUILD: String = Constants.EventProperties.PREVIOUS_BUILD

        @Deprecated(
            "Use Constants.EventProperties.FROM_BACKGROUND instead",
            ReplaceWith(
                "Constants.EventProperties.FROM_BACKGROUND",
                "com.amplitude.android.Constants.EventProperties.FROM_BACKGROUND",
            ),
        )
        public const val FROM_BACKGROUND: String = Constants.EventProperties.FROM_BACKGROUND

        @Deprecated(
            "Use Constants.EventProperties.LINK_URL instead",
            ReplaceWith(
                "Constants.EventProperties.LINK_URL",
                "com.amplitude.android.Constants.EventProperties.LINK_URL",
            ),
        )
        public const val LINK_URL: String = Constants.EventProperties.LINK_URL

        @Deprecated(
            "Use Constants.EventProperties.LINK_REFERRER instead",
            ReplaceWith(
                "Constants.EventProperties.LINK_REFERRER",
                "com.amplitude.android.Constants.EventProperties.LINK_REFERRER",
            ),
        )
        public const val LINK_REFERRER: String = Constants.EventProperties.LINK_REFERRER

        @Deprecated(
            "Use Constants.EventProperties.SCREEN_NAME instead",
            ReplaceWith(
                "Constants.EventProperties.SCREEN_NAME",
                "com.amplitude.android.Constants.EventProperties.SCREEN_NAME",
            ),
        )
        public const val SCREEN_NAME: String = Constants.EventProperties.SCREEN_NAME

        @Deprecated(
            "Use Constants.EventProperties.FRAGMENT_CLASS instead",
            ReplaceWith(
                "Constants.EventProperties.FRAGMENT_CLASS",
                "com.amplitude.android.Constants.EventProperties.FRAGMENT_CLASS",
            ),
        )
        public const val FRAGMENT_CLASS: String = Constants.EventProperties.FRAGMENT_CLASS

        @Deprecated(
            "Use Constants.EventProperties.FRAGMENT_IDENTIFIER instead",
            ReplaceWith(
                "Constants.EventProperties.FRAGMENT_IDENTIFIER",
                "com.amplitude.android.Constants.EventProperties.FRAGMENT_IDENTIFIER",
            ),
        )
        public const val FRAGMENT_IDENTIFIER: String = Constants.EventProperties.FRAGMENT_IDENTIFIER

        @Deprecated(
            "Use Constants.EventProperties.FRAGMENT_TAG instead",
            ReplaceWith(
                "Constants.EventProperties.FRAGMENT_TAG",
                "com.amplitude.android.Constants.EventProperties.FRAGMENT_TAG",
            ),
        )
        public const val FRAGMENT_TAG: String = Constants.EventProperties.FRAGMENT_TAG

        @Deprecated(
            "Use Constants.EventProperties.ACTION instead",
            ReplaceWith(
                "Constants.EventProperties.ACTION",
                "com.amplitude.android.Constants.EventProperties.ACTION",
            ),
        )
        public const val ACTION: String = Constants.EventProperties.ACTION

        @Deprecated(
            "Use Constants.EventProperties.TARGET_CLASS instead",
            ReplaceWith(
                "Constants.EventProperties.TARGET_CLASS",
                "com.amplitude.android.Constants.EventProperties.TARGET_CLASS",
            ),
        )
        public const val TARGET_CLASS: String = Constants.EventProperties.TARGET_CLASS

        @Deprecated(
            "Use Constants.EventProperties.TARGET_RESOURCE instead",
            ReplaceWith(
                "Constants.EventProperties.TARGET_RESOURCE",
                "com.amplitude.android.Constants.EventProperties.TARGET_RESOURCE",
            ),
        )
        public const val TARGET_RESOURCE: String = Constants.EventProperties.TARGET_RESOURCE

        @Deprecated(
            "Use Constants.EventProperties.TARGET_TAG instead",
            ReplaceWith(
                "Constants.EventProperties.TARGET_TAG",
                "com.amplitude.android.Constants.EventProperties.TARGET_TAG",
            ),
        )
        public const val TARGET_TAG: String = Constants.EventProperties.TARGET_TAG

        @Deprecated(
            "Use Constants.EventProperties.TARGET_TEXT instead",
            ReplaceWith(
                "Constants.EventProperties.TARGET_TEXT",
                "com.amplitude.android.Constants.EventProperties.TARGET_TEXT",
            ),
        )
        public const val TARGET_TEXT: String = Constants.EventProperties.TARGET_TEXT

        @Deprecated(
            "Use Constants.EventProperties.TARGET_SOURCE instead",
            ReplaceWith(
                "Constants.EventProperties.TARGET_SOURCE",
                "com.amplitude.android.Constants.EventProperties.TARGET_SOURCE",
            ),
        )
        public const val TARGET_SOURCE: String = Constants.EventProperties.TARGET_SOURCE

        @Deprecated(
            "Use Constants.EventProperties.HIERARCHY instead",
            ReplaceWith(
                "Constants.EventProperties.HIERARCHY",
                "com.amplitude.android.Constants.EventProperties.HIERARCHY",
            ),
        )
        public const val HIERARCHY: String = Constants.EventProperties.HIERARCHY
    }
}

internal fun PackageInfo.getVersionCode(): Number =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        this.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        this.versionCode
    }
