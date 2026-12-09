package com.amplitude.android.migration

import com.amplitude.android.utilities.runCatchingCancellable
import com.amplitude.common.android.LogcatLogger
import com.amplitude.core.Amplitude
import com.amplitude.core.Storage
import com.amplitude.core.utilities.toBaseEvent
import org.json.JSONObject

/**
 * When switching the SDK from previous version to this version, remnant data might remain unsent in sqlite.
 * This migration:
 *      1. reads device/user id, events, identifies from sqlite tables
 *      2. converts the events and identifies to JsonObjects
 *      3. saves the device/user id, converted events and identifies to current storage
 *      4. deletes data from sqlite table
 */
@Deprecated("Not intended for public use. Will be internal in a future release.")
public class RemnantDataMigration(public val amplitude: Amplitude, private val databaseStorage: DatabaseStorage) {
    public companion object {
        public const val DEVICE_ID_KEY: String = "device_id"
        public const val USER_ID_KEY: String = "user_id"
        public const val LAST_EVENT_TIME_KEY: String = "last_event_time"
        public const val LAST_EVENT_ID_KEY: String = "last_event_id"
        public const val PREVIOUS_SESSION_ID_KEY: String = "previous_session_id"
    }

    public suspend fun execute() {
        val firstRunSinceUpgrade = amplitude.storage.read(Storage.Constants.LAST_EVENT_TIME)?.toLongOrNull() == null

        moveDeviceAndUserId()
        moveSessionData()

        if (firstRunSinceUpgrade) {
            moveInterceptedIdentifies()
            moveIdentifies()
        }
        moveEvents()
        amplitude.storage.rollover()
        amplitude.identifyInterceptStorage.rollover()
    }

    private fun moveDeviceAndUserId() {
        try {
            val deviceId = databaseStorage.getValue(DEVICE_ID_KEY)
            val userId = databaseStorage.getValue(USER_ID_KEY)
            if (deviceId == null && userId == null) {
                return
            }

            val currentIdentity = amplitude.identityStorage.load()

            if (currentIdentity.deviceId == null && deviceId != null) {
                amplitude.identityStorage.saveDeviceId(deviceId)
            }

            if (currentIdentity.userId == null && userId != null) {
                amplitude.identityStorage.saveUserId(userId)
            }
        } catch (e: Exception) {
            LogcatLogger.logger.error(
                "device/user id migration failed: ${e.message}",
            )
        }
    }

    private suspend fun moveSessionData() {
        runCatchingCancellable {
            val currentSessionId = amplitude.storage.read(Storage.Constants.PREVIOUS_SESSION_ID)?.toLongOrNull()
            val currentLastEventTime = amplitude.storage.read(Storage.Constants.LAST_EVENT_TIME)?.toLongOrNull()
            val currentLastEventId = amplitude.storage.read(Storage.Constants.LAST_EVENT_ID)?.toLongOrNull()

            val previousSessionId = databaseStorage.getLongValue(PREVIOUS_SESSION_ID_KEY)
            val lastEventTime = databaseStorage.getLongValue(LAST_EVENT_TIME_KEY)
            val lastEventId = databaseStorage.getLongValue(LAST_EVENT_ID_KEY)

            if (currentSessionId == null && previousSessionId != null) {
                amplitude.storage.write(Storage.Constants.PREVIOUS_SESSION_ID, previousSessionId.toString())
                databaseStorage.removeLongValue(PREVIOUS_SESSION_ID_KEY)
            }

            if (currentLastEventTime == null && lastEventTime != null) {
                amplitude.storage.write(Storage.Constants.LAST_EVENT_TIME, lastEventTime.toString())
                databaseStorage.removeLongValue(LAST_EVENT_TIME_KEY)
            }

            if (currentLastEventId == null && lastEventId != null) {
                amplitude.storage.write(Storage.Constants.LAST_EVENT_ID, lastEventId.toString())
                databaseStorage.removeLongValue(LAST_EVENT_ID_KEY)
            }
        }.onFailure { e ->
            LogcatLogger.logger.error(
                "session data migration failed: ${e.message}",
            )
        }
    }

    private suspend fun moveEvents() {
        runCatchingCancellable {
            val remnantEvents = databaseStorage.readEventsContent()

            for (event in remnantEvents) {
                moveEvent(event, amplitude.storage, databaseStorage::removeEvent)
            }
        }.onFailure { e ->
            LogcatLogger.logger.error(
                "events migration failed: ${e::class.java.name}",
            )
        }
    }

    private suspend fun moveIdentifies() {
        runCatchingCancellable {
            val remnantIdentifies = databaseStorage.readIdentifiesContent()

            for (event in remnantIdentifies) {
                moveEvent(event, amplitude.storage, databaseStorage::removeIdentify)
            }
        }.onFailure { e ->
            LogcatLogger.logger.error(
                "identifies migration failed: ${e::class.java.name}",
            )
        }
    }

    private suspend fun moveInterceptedIdentifies() {
        runCatchingCancellable {
            val remnantIdentifies = databaseStorage.readInterceptedIdentifiesContent()

            for (event in remnantIdentifies) {
                moveEvent(event, amplitude.identifyInterceptStorage, databaseStorage::removeInterceptedIdentify)
            }
        }.onFailure { e ->
            LogcatLogger.logger.error(
                "intercepted identifies migration failed: ${e::class.java.name}",
            )
        }
    }

    private suspend fun moveEvent(
        event: JSONObject,
        destinationStorage: Storage,
        removeFromSource: (rowId: Long) -> Unit,
    ) {
        runCatchingCancellable {
            val rowId = convertLegacyEvent(event)
            destinationStorage.writeEvent(event.toBaseEvent())
            removeFromSource(rowId)
        }.onFailure { e ->
            LogcatLogger.logger.error(
                "event migration failed: ${e::class.java.name}",
            )
        }
    }

    private fun convertLegacyEvent(event: JSONObject): Long {
        val rowId = event.getLong(DatabaseConstants.ROW_ID_FIELD)
        event.put("event_id", rowId)

        event.optJSONObject("library") ?.let { library ->
            event.put("library", "${library.getString("name")}/${library.getString("version")}")
        }

        event.opt("timestamp") ?.let { timestamp ->
            event.put("time", timestamp)
        }

        event.opt("uuid") ?.let { uuid ->
            event.put("insert_id", uuid)
        }

        event.optJSONObject("api_properties") ?.let { apiProperties ->
            apiProperties.opt("androidADID") ?.let { event.put("adid", it) }
            apiProperties.opt("android_app_set_id") ?.let { event.put("android_app_set_id", it) }

            apiProperties.opt("productId") ?.let { event.put("productId", it) }
            apiProperties.opt("quantity") ?.let { event.put("quantity", it) }
            apiProperties.opt("price") ?.let { event.put("price", it) }

            apiProperties.optJSONObject("location") ?.let { location ->
                location.opt("lat") ?.let { event.put("location_lat", it) }
                location.opt("lng") ?.let { event.put("location_lng", it) }
            }
        }

        event.opt("\$productId") ?.let {
            event.put("productId", it)
        }
        event.opt("\$quantity") ?.let {
            event.put("quantity", it)
        }
        event.opt("\$price") ?.let {
            event.put("price", it)
        }
        event.opt("\$revenueType") ?.let {
            event.put("revenueType", it)
        }

        return rowId
    }
}
