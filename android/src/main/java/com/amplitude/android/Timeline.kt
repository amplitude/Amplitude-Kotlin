package com.amplitude.android

import com.amplitude.android.Amplitude.Companion.END_SESSION_EVENT
import com.amplitude.android.Amplitude.Companion.START_SESSION_EVENT
import com.amplitude.core.RestrictedAmplitudeFeature
import com.amplitude.core.Storage
import com.amplitude.core.Storage.Constants
import com.amplitude.core.Storage.Constants.LAST_EVENT_ID
import com.amplitude.core.Storage.Constants.LAST_EVENT_TIME
import com.amplitude.core.Storage.Constants.PREVIOUS_SESSION_ID
import com.amplitude.core.events.BaseEvent
import com.amplitude.core.platform.Timeline
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val DEFAULT_SESSION_ID = -1L
private const val DEFAULT_EVENT_ID_OR_TIME = 0L

@Deprecated("Not intended for public use. Will be internal in a future release.")
@OptIn(RestrictedAmplitudeFeature::class)
public class Timeline(
    private val initialSessionId: Long? = null,
) : Timeline() {
    private val eventMessageChannel: Channel<EventQueueMessage> = Channel(Channel.UNLIMITED)

    private val _sessionId = AtomicLong(initialSessionId ?: DEFAULT_SESSION_ID)
    private val foreground = AtomicBoolean(false)
    private var sessionPendingForegroundCheck = false
    public val sessionId: Long
        get() {
            return _sessionId.get()
        }

    internal var lastEventId: Long = DEFAULT_EVENT_ID_OR_TIME
        private set
    internal var lastEventTime: Long = DEFAULT_EVENT_ID_OR_TIME
        private set

    private var processingJob: Job? = null

    internal fun start() {
        with(amplitude) {
            processingJob =
                amplitudeScope.launch(storageIODispatcher) {
                    // Wait until build (including possible legacy data migration) is finished.
                    isBuilt.await()

                    if (initialSessionId == null) {
                        val restoredSessionId = storage.readLong(PREVIOUS_SESSION_ID, DEFAULT_SESSION_ID)
                        _sessionId.set(restoredSessionId)
                        if (restoredSessionId > DEFAULT_SESSION_ID) {
                            (amplitude as Amplitude).notifySessionIdChanged(restoredSessionId)
                        }
                    } else if (initialSessionId > DEFAULT_SESSION_ID) {
                        (amplitude as Amplitude).notifySessionIdChanged(initialSessionId)
                    }
                    lastEventId = storage.readLong(LAST_EVENT_ID, DEFAULT_EVENT_ID_OR_TIME)
                    lastEventTime = storage.readLong(LAST_EVENT_TIME, DEFAULT_EVENT_ID_OR_TIME)

                    for (message in eventMessageChannel) {
                        processEventMessage(message)
                    }
                }
        }
    }

    internal fun stop() {
        this.eventMessageChannel.cancel()
    }

    /** Stop accepting new events. Anything already queued still drains to storage. */
    internal fun close() {
        this.eventMessageChannel.close()
    }

    /** Suspends until the events queued at [close] have been processed. */
    internal suspend fun awaitDrained() {
        processingJob?.join()
    }

    /**
     * Enqueue an event to be processed by the timeline.
     */
    override fun process(incomingEvent: BaseEvent) {
        val androidAmplitude = amplitude as Amplitude
        if (!androidAmplitude.isActive) {
            amplitude.logger.debug(
                "Dropping event '${incomingEvent.eventType}': this Amplitude instance was replaced.",
            )
            return
        }

        if (incomingEvent.timestamp == null) {
            incomingEvent.timestamp = System.currentTimeMillis()
        }

        // Keep the startup fallback only until identity is restored or explicitly set.
        val sessionIdentity = androidAmplitude.currentUserIdSnapshot()
        if (sessionIdentity != null) incomingEvent.captureUserId(sessionIdentity.userId)
        val message = EventQueueMessage.Event(incomingEvent).also { it.sessionIdentity = sessionIdentity }
        val result = eventMessageChannel.trySend(message)
        if (result.isFailure) {
            amplitude.logger.error("Failed to enqueue event: ${incomingEvent.eventType}. Channel is closed or full.")
        }
    }

    internal fun onEnterForeground(timestamp: Long) {
        onEnterForeground(timestamp, (amplitude as Amplitude).currentUserIdSnapshot())
    }

    internal fun onEnterForeground(timestamp: Long, identity: UserIdSnapshot?) {
        val message = EventQueueMessage.EnterForeground(timestamp).also { it.sessionIdentity = identity }
        eventMessageChannel.trySend(message)
    }

    internal fun onExitForeground(timestamp: Long) {
        eventMessageChannel.trySend(EventQueueMessage.ExitForeground(timestamp))
    }

    /**
     * Process an event message from the event queue.
     */
    private suspend fun processEventMessage(message: EventQueueMessage) {
        when (message) {
            is EventQueueMessage.EnterForeground -> {
                if (!ownsSessions()) return
                if (!foreground.get()) {
                    sessionPendingForegroundCheck = true
                }
                val stopAndStartSessionEvents = startNewSessionIfNeeded(message.timestamp, message.sessionIdentity)
                foreground.set(true)
                processAndPersistEvents(stopAndStartSessionEvents)
            }
            is EventQueueMessage.Event -> {
                processEvent(message.event, message.sessionIdentity)
            }
            is EventQueueMessage.ExitForeground -> {
                if (!ownsSessions()) return
                foreground.set(false)
                if (!sessionPendingForegroundCheck) {
                    refreshSessionTime(message.timestamp)
                }
            }
        }
    }

    /**
     * Sessions live in storage shared by instance name, so a replaced instance drains the events it
     * already accepted without starting, ending, or refreshing a session the replacement now owns.
     */
    private fun ownsSessions(): Boolean = (amplitude as Amplitude).isActive

    private suspend fun processEvent(event: BaseEvent, sessionIdentity: UserIdSnapshot?) {
        val eventTimestamp = event.timestamp ?: System.currentTimeMillis()

        when (event.eventType) {
            START_SESSION_EVENT -> {
                if (ownsSessions()) {
                    setSessionId(event.sessionId ?: eventTimestamp)
                    refreshSessionTime(eventTimestamp)
                }
            }

            END_SESSION_EVENT -> {
                // No specific action needed before processing this event type
            }

            else -> {
                if (event.sessionId != DEFAULT_SESSION_ID && ownsSessions()) {
                    val stopAndStartSessionEvents = startNewSessionIfNeeded(eventTimestamp, sessionIdentity)
                    processAndPersistEvents(stopAndStartSessionEvents)
                }
            }
        }

        // Process the incoming event
        processAndPersistEvents(listOf(event))
    }

    private suspend fun processAndPersistEvents(events: List<BaseEvent>) {
        if (events.isEmpty()) return

        val initialLastEventId = lastEventId
        for (event in events) {
            // Assign sessionId to the current event if it doesn't have one
            event.sessionId = event.sessionId ?: this.sessionId
            // Increment and set eventId if it is not set
            event.eventId = event.eventId ?: ++lastEventId
            super.process(event)
        }

        // Persist lastEventId if it changed
        if (lastEventId > initialLastEventId) {
            amplitude.storage.write(LAST_EVENT_ID, lastEventId.toString())
        }
    }

    private suspend fun startNewSessionIfNeeded(timestamp: Long, sessionIdentity: UserIdSnapshot?): List<BaseEvent> {
        if (amplitude.optOut) {
            return emptyList()
        }
        // A foreground transition while opted out still needs a timeout check after opting in.
        val sessionActiveInForeground = foreground.get() && !sessionPendingForegroundCheck
        sessionPendingForegroundCheck = false
        if (inSession() && (sessionActiveInForeground || isWithinMinTimeBetweenSessions(timestamp))) {
            refreshSessionTime(timestamp)
            return emptyList()
        }
        return startNewSession(timestamp, sessionIdentity)
    }

    private suspend fun setSessionId(timestamp: Long) {
        sessionPendingForegroundCheck = false
        _sessionId.set(timestamp)
        amplitude.storage.write(PREVIOUS_SESSION_ID, sessionId.toString())
        (amplitude as Amplitude).notifySessionIdChanged(timestamp)
    }

    private suspend fun startNewSession(timestamp: Long, sessionIdentity: UserIdSnapshot?): List<BaseEvent> {
        val sessionEvents = mutableListOf<BaseEvent>()
        val amplitude = (amplitude as? Amplitude) ?: return emptyList()
        val trackingSessionEvents = amplitude.autocaptureManager.state.value.sessions

        // end previous session
        if (trackingSessionEvents && inSession()) {
            val sessionEndEvent = BaseEvent()
            sessionEndEvent.eventType = END_SESSION_EVENT
            sessionEndEvent.timestamp = lastEventTime.takeIf { lastEventTime > DEFAULT_EVENT_ID_OR_TIME }
            sessionEndEvent.sessionId = sessionId
            sessionIdentity?.let { sessionEndEvent.captureUserId(it.userId) }
            sessionEvents.add(sessionEndEvent)
        }

        // start new session
        setSessionId(timestamp)
        refreshSessionTime(timestamp)
        if (trackingSessionEvents) {
            val sessionStartEvent = BaseEvent()
            sessionStartEvent.eventType = START_SESSION_EVENT
            sessionStartEvent.timestamp = timestamp
            sessionStartEvent.sessionId = sessionId
            sessionIdentity?.let { sessionStartEvent.captureUserId(it.userId) }
            sessionEvents.add(sessionStartEvent)
        }

        return sessionEvents
    }

    private suspend fun refreshSessionTime(timestamp: Long) {
        if (!inSession()) {
            return
        }
        lastEventTime = timestamp
        amplitude.storage.write(LAST_EVENT_TIME, lastEventTime.toString())
    }

    private fun isWithinMinTimeBetweenSessions(timestamp: Long): Boolean {
        val sessionLimit: Long =
            (amplitude.configuration as Configuration).minTimeBetweenSessionsMillis
        return timestamp - lastEventTime < sessionLimit
    }

    private fun inSession(): Boolean {
        return sessionId > DEFAULT_SESSION_ID
    }

    private fun Storage.readLong(
        key: Constants,
        default: Long,
    ): Long {
        return read(key)?.toLongOrNull() ?: default
    }
}

internal data class UserIdSnapshot(val userId: String?)

@Deprecated("Not intended for public use. Will be internal in a future release.")
public sealed class EventQueueMessage {
    public data class Event(val event: BaseEvent) : EventQueueMessage() {
        internal var sessionIdentity: UserIdSnapshot? = null
    }

    public data class EnterForeground(val timestamp: Long) : EventQueueMessage() {
        internal var sessionIdentity: UserIdSnapshot? = null
    }

    public data class ExitForeground(val timestamp: Long) : EventQueueMessage()
}
