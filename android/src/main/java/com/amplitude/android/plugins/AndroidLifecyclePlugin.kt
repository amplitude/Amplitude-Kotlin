package com.amplitude.android.plugins

import android.app.Activity
import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Bundle
import com.amplitude.android.AutocaptureState
import com.amplitude.android.Configuration
import com.amplitude.android.FrustrationInteractionsDetector
import com.amplitude.android.GuardedAmplitudeFeature
import com.amplitude.android.UserIdSnapshot
import com.amplitude.android.InteractionType.DeadClick
import com.amplitude.android.InteractionType.RageClick
import com.amplitude.android.internal.gestures.WindowCallbackManager
import com.amplitude.android.utilities.ActivityCallbackType
import com.amplitude.android.utilities.ActivityLifecycleObserver
import com.amplitude.android.utilities.DefaultEventUtils
import com.amplitude.android.utilities.LifecycleEventContext
import com.amplitude.android.utilities.ProcessLifecycleObserver
import com.amplitude.android.utilities.getVersionCode
import com.amplitude.android.utilities.onChanged
import com.amplitude.android.utilities.runCatchingCancellable
import com.amplitude.android.utilities.snapshotEventProperties
import com.amplitude.core.Amplitude
import com.amplitude.core.Storage
import com.amplitude.core.platform.Plugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import com.amplitude.android.Amplitude as AndroidAmplitude

@OptIn(GuardedAmplitudeFeature::class)
@Deprecated("Not intended for public use. Will be internal in a future release.")
public class AndroidLifecyclePlugin internal constructor(
    private val activityLifecycleObserver: ActivityLifecycleObserver,
    private val processLifecycleObserver: ProcessLifecycleObserver,
) : Application.ActivityLifecycleCallbacks,
    Plugin {
    public constructor(activityLifecycleObserver: ActivityLifecycleObserver) : this(
        activityLifecycleObserver = activityLifecycleObserver,
        processLifecycleObserver = ProcessLifecycleObserver(),
    )

    override val type: Plugin.Type = Plugin.Type.Utility
    override lateinit var amplitude: Amplitude
    private lateinit var packageInfo: PackageInfo
    private lateinit var defaultEventUtils: DefaultEventUtils
    private lateinit var androidAmplitude: AndroidAmplitude
    private val autocaptureState: AutocaptureState
        get() = androidAmplitude.autocaptureManager.state.value

    private var frustrationInteractionsDetector: FrustrationInteractionsDetector? = null
    private var windowCallbackManager: WindowCallbackManager? = null

    private val created: MutableMap<Int, WeakReference<Activity>> = mutableMapOf()
    private val fragmentTrackingActivities: MutableSet<Int> = mutableSetOf()
    private val processedDeepLinkIntents: MutableMap<Int, Int> = mutableMapOf()

    private var appInForeground = false
    private var persistedAppVersion = false
    private var appInBackground = false
    private lateinit var pluginScope: CoroutineScope
    private var trackedAppLifecycleEvent = false
    private var firstForegroundContext: LifecycleEventContext? = null

    // Keep the previous foreground's version until this process enters the foreground.
    @Volatile private var previousAppVersion: String? = null

    @Volatile private var previousAppBuild: String? = null

    override fun setup(amplitude: Amplitude) {
        super.setup(amplitude)
        androidAmplitude = amplitude as AndroidAmplitude
        val parentContext = amplitude.amplitudeScope.coroutineContext
        pluginScope = CoroutineScope(parentContext + SupervisorJob(parentContext[Job]))
        val androidConfiguration = amplitude.configuration as Configuration

        val application = androidConfiguration.context as Application

        // Always initialize packageInfo — remote config may enable appLifecycles later.
        packageInfo =
            try {
                application.packageManager.getPackageInfo(application.packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                // This shouldn't happen, but in case it happens, fallback to empty package info.
                amplitude.logger.error("Cannot find package with application.packageName: " + application.packageName)
                PackageInfo()
            }

        defaultEventUtils = DefaultEventUtils(androidAmplitude)
        previousAppVersion = amplitude.storage.read(Storage.Constants.APP_VERSION)
        previousAppBuild = amplitude.storage.read(Storage.Constants.APP_BUILD)

        // Observe autocapture state changes (including the initial value) to
        // enable features at runtime via remote config. Collected on main thread
        // because fragment registration and created-map iteration require it.
        pluginScope.launch(Dispatchers.Main) {
            androidAmplitude.autocaptureManager.state.collect {
                trackAppLifecycleEventIfNeeded()
                startInteractionTrackingIfNeeded(application)
                startFragmentTrackingIfNeeded()
            }
        }

        // The observer is registered on the Application (process-lifetime) and its channel
        // roots this consumer coroutine. Hold the plugin weakly so that chain can't pin the
        // Amplitude instance after the app drops its reference.
        val eventChannel = activityLifecycleObserver.eventChannel
        val observer = activityLifecycleObserver
        val weakPlugin = WeakReference(this)
        val processObserver = processLifecycleObserver
        processObserver.captureContext = { foreground ->
            val plugin = weakPlugin.get()
            val identity = plugin?.androidAmplitude?.getUserId()
            val properties =
                if (foreground && plugin?.autocaptureState?.appLifecycles == true) {
                    androidConfiguration.applicationOpenedProperties?.invoke()?.snapshotEventProperties().orEmpty()
                } else {
                    emptyMap()
                }
            LifecycleEventContext(identity, properties)
        }
        pluginScope.launch(Dispatchers.Main.immediate) {
            processObserver.events
                .onSubscription { processObserver.start() }
                .onCompletion { processObserver.stop() }
                .onChanged { it.foreground }
                .collect { transition ->
                    val plugin = weakPlugin.get()
                    if (plugin == null) {
                        processObserver.stop()
                        return@collect
                    }
                    if (transition.foreground) {
                        plugin.onAppForeground(transition.timestamp, transition.context)
                    } else {
                        plugin.onAppBackground(transition.timestamp, transition.context)
                    }
                }
        }
        pluginScope.launch(Dispatchers.Main) {
            for ((activity, eventType) in eventChannel) {
                val plugin = weakPlugin.get()
                if (plugin == null) {
                    // The plugin has been collected; unregister the observer and cancel
                    // its channel so the abandoned instance leaves nothing behind.
                    application.unregisterActivityLifecycleCallbacks(observer)
                    eventChannel.cancel()
                    break
                }
                activity.get()?.let { activity ->
                    when (eventType) {
                        ActivityCallbackType.Created ->
                            plugin.onActivityCreated(
                                activity,
                                activity.intent?.extras,
                            )
                        ActivityCallbackType.Started -> plugin.onActivityStarted(activity)
                        ActivityCallbackType.Resumed -> plugin.onActivityResumed(activity)
                        ActivityCallbackType.Paused -> plugin.onActivityPaused(activity)
                        ActivityCallbackType.Stopped -> plugin.onActivityStopped(activity)
                        ActivityCallbackType.Destroyed -> plugin.onActivityDestroyed(activity)
                    }
                }
            }
        }
    }

    private fun onAppForeground(timestamp: Long, context: LifecycleEventContext?) {
        if (!androidAmplitude.isActive) return
        if (context != null) {
            androidAmplitude.enterForeground(timestamp, UserIdSnapshot(context.userId))
        } else {
            androidAmplitude.onEnterForeground(timestamp)
        }
        if (!trackedAppLifecycleEvent && firstForegroundContext == null) {
            firstForegroundContext = context
        }
        appInForeground = true
        trackAppLifecycleEventIfNeeded()
        // Persist even when autocapture is disabled, but never consume an update in a background-only process.
        persistAppVersionInfoIfNeeded()
        if (autocaptureState.appLifecycles) {
            defaultEventUtils.trackAppOpenedEvent(
                isFromBackground = appInBackground,
                context = context,
            )
        }
        appInBackground = false
    }

    private fun onAppBackground(timestamp: Long, context: LifecycleEventContext?) {
        if (!androidAmplitude.isActive) return
        appInForeground = false
        // Enqueue Backgrounded before exiting so it belongs to the departing session.
        if (autocaptureState.appLifecycles) {
            defaultEventUtils.trackAppBackgroundedEvent(context)
        }
        androidAmplitude.onExitForeground(timestamp)
        appInBackground = true
        if ((amplitude.configuration as Configuration).flushEventsOnClose) {
            androidAmplitude.flush()
        }
    }

    override fun onActivityCreated(
        activity: Activity,
        bundle: Bundle?,
    ) {
        created[activity.hashCode()] = WeakReference(activity)

        if (autocaptureState.screenViews) {
            registerFragmentTracking(activity)
        }
    }

    override fun onActivityStarted(activity: Activity) {
        if (!created.containsKey(activity.hashCode())) {
            // We check for On Create in case if sdk was initialised in Main Activity
            onActivityCreated(activity, activity.intent?.extras)
        }

        if (autocaptureState.deepLinks) {
            trackDeepLinkIfNew(activity)
        }

        if (autocaptureState.screenViews) {
            defaultEventUtils.trackScreenViewedEvent(activity)
        }
    }

    override fun onActivityResumed(activity: Activity) {
        // Handle onNewIntent() deep links for singleTop/singleTask activities.
        // Requires developers to call setIntent(newIntent) in their onNewIntent().
        if (autocaptureState.deepLinks) {
            trackDeepLinkIfNew(activity)
        }
    }

    override fun onActivityPaused(activity: Activity): Unit = Unit

    override fun onActivityStopped(activity: Activity): Unit = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        bundle: Bundle,
    ) {
    }

    override fun onActivityDestroyed(activity: Activity) {
        val hash = activity.hashCode()
        created.remove(hash)
        fragmentTrackingActivities.remove(hash)
        processedDeepLinkIntents.remove(hash)

        // Always unregister — screenViews may have been disabled by remote config since
        // callbacks were registered, so we cannot gate this on current state.
        defaultEventUtils.stopFragmentViewedEventTracking(activity)
    }

    /**
     * Tracks a deep link event only if this intent has not been processed before.
     * Uses the intent's identity to allow the same URL to be tracked from different intents,
     * while preventing duplicate tracking when returning from background to foreground.
     */
    private fun trackDeepLinkIfNew(activity: Activity) {
        val intent = activity.intent ?: return
        val intentIdentity = System.identityHashCode(intent)
        val activityHash = activity.hashCode()

        if (processedDeepLinkIntents[activityHash] == intentIdentity) {
            return
        }

        processedDeepLinkIntents[activityHash] = intentIdentity
        defaultEventUtils.trackDeepLinkOpenedEvent(activity)
    }

    /**
     * Registers fragment lifecycle callbacks for a single activity, guarded against
     * double-registration.
     */
    private fun registerFragmentTracking(activity: Activity) {
        val hash = activity.hashCode()
        if (hash in fragmentTrackingActivities) return
        fragmentTrackingActivities.add(hash)
        defaultEventUtils.startFragmentViewedEventTracking(
            activity,
            screenViewsEnabled = { autocaptureState.screenViews },
        )
    }

    private fun persistAppVersionInfoIfNeeded() {
        if (persistedAppVersion) return
        persistedAppVersion = true
        val currentVersion = packageInfo.versionName ?: "Unknown"
        val currentBuild = packageInfo.getVersionCode().toString()
        val storage = amplitude.storage

        amplitude.amplitudeScope.launch(amplitude.storageIODispatcher) {
            amplitude.isBuilt.await()
            runCatchingCancellable {
                storage.write(Storage.Constants.APP_VERSION, currentVersion)
                storage.write(Storage.Constants.APP_BUILD, currentBuild)
            }.onFailure { e ->
                amplitude.logger.error("Failed to persist app version/build: $e")
            }
        }
    }

    private fun trackAppLifecycleEventIfNeeded() {
        if (!appInForeground || trackedAppLifecycleEvent || !autocaptureState.appLifecycles) return
        trackedAppLifecycleEvent = true
        defaultEventUtils.trackAppUpdatedInstalledEvent(
            currentVersion = packageInfo.versionName ?: "Unknown",
            currentBuild = packageInfo.getVersionCode().toString(),
            previousVersion = previousAppVersion,
            previousBuild = previousAppBuild,
            context = firstForegroundContext,
        )
        firstForegroundContext = null
    }

    /**
     * When screen views are enabled at runtime via remote config, registers fragment
     * lifecycle callbacks for all currently alive activities that don't already have them.
     */
    private fun startFragmentTrackingIfNeeded() {
        if (!autocaptureState.screenViews) return
        for ((_, ref) in created) {
            val activity = ref.get() ?: continue
            registerFragmentTracking(activity)
        }
    }

    /**
     * Lazily creates and starts interaction tracking components when any interaction type
     * is enabled (either initially or via remote config). Once created, the components
     * persist for the lifetime of the plugin — they check autocaptureState dynamically
     * to decide whether to process individual events.
     */
    private fun startInteractionTrackingIfNeeded(application: Application) {
        if (autocaptureState.interactions.isEmpty()) return

        // Create frustration interactions detector if not yet created
        val hadFrustrationDetector = frustrationInteractionsDetector != null
        if (!hadFrustrationDetector &&
            (RageClick in autocaptureState.interactions || DeadClick in autocaptureState.interactions)
        ) {
            val density = application.resources.displayMetrics.density
            frustrationInteractionsDetector =
                FrustrationInteractionsDetector(
                    amplitude = amplitude,
                    logger = amplitude.logger,
                    density = density,
                    autocaptureStateProvider = { autocaptureState },
                )
            frustrationInteractionsDetector?.start()
        }

        // If frustration detector was just created but a window callback manager already
        // exists (created without the detector), recreate it so existing windows get
        // rewrapped with FrustrationAwareWindowCallback.
        if (!hadFrustrationDetector && frustrationInteractionsDetector != null && windowCallbackManager != null) {
            windowCallbackManager?.stop()
            windowCallbackManager = null
        }

        // Create window callback manager if not yet created
        if (windowCallbackManager == null) {
            windowCallbackManager =
                WindowCallbackManager(
                    track = androidAmplitude::track,
                    frustrationDetector = frustrationInteractionsDetector,
                    autocaptureStateProvider = { autocaptureState },
                    logger = androidAmplitude.logger,
                )
            windowCallbackManager?.start()
        }
    }

    override fun teardown() {
        super.teardown()
        if (::pluginScope.isInitialized) pluginScope.cancel()
        windowCallbackManager?.stop()
        frustrationInteractionsDetector?.stop()
    }
}
