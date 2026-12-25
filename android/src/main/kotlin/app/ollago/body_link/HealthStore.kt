package app.ollago.body_link

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Instant
import kotlin.reflect.KClass

/** Reads Health Connect. Every call needs Android 8+; [status] says so before anything else is touched. */
internal class HealthStore(private val context: Context) {
    fun status(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return "none"
        return when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> "ready"
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "update"
            else -> "none"
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun client() = HealthConnectClient.getOrCreate(context)

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun allowed(): Set<String> = client().permissionController.getGrantedPermissions()

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun granted(): Boolean = allowed().containsAll(NEEDED)

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun <T : Record> all(type: KClass<T>, from: Long, to: Long, origins: Set<DataOrigin> = emptySet()): List<T> {
        val out = ArrayList<T>()
        var token: String? = null
        var pages = 0
        do {
            val page = client().readRecords(
                ReadRecordsRequest(
                    recordType = type,
                    timeRangeFilter = TimeRangeFilter.between(Instant.ofEpochMilli(from), Instant.ofEpochMilli(to)),
                    dataOriginFilter = origins,
                    pageSize = 5000, // some apps write one record per heart beat reading: a long hike is tens of thousands
                    pageToken = token,
                ),
            )
            out.addAll(page.records)
            token = page.pageToken
            pages++
        } while (!token.isNullOrEmpty() && pages < 40)
        return out
    }

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun workouts(from: Long, to: Long): List<Map<String, Any?>> {
        val ok = allowed()
        return all(ExerciseSessionRecord::class, from, to).map { s ->
            val row = HashMap<String, Any?>()
            row["id"] = s.metadata.id
            row["start"] = s.startTime.toEpochMilli()
            row["end"] = s.endTime.toEpochMilli()
            row["type"] = when (s.exerciseType) {
                ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "hiking"
                ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "walking"
                ExerciseSessionRecord.EXERCISE_TYPE_RUNNING -> "running"
                // vendors without a matching type use these two for mountaineering, trekking and the like
                ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT, ExerciseSessionRecord.EXERCISE_TYPE_ROCK_CLIMBING -> "workout"
                else -> "other"
            }
            row["title"] = s.title.orEmpty()
            row["source"] = s.metadata.dataOrigin.packageName
            row["device"] = watch(s.metadata.device)
            row["route"] = when (s.exerciseRouteResult) {
                is ExerciseRouteResult.Data -> "data"
                is ExerciseRouteResult.ConsentRequired -> "consent"
                else -> "none"
            }
            // Sums are only worth a call for what may be a hike (phones log many short walks by themselves).
            val long = s.endTime.epochSecond - s.startTime.epochSecond >= 30 * 60
            if (row["type"] == "hiking" || (long && row["type"] != "other")) {
                try {
                    // One source only: a phone and a watch both counting must not be added together.
                    if (READ_HEART in ok) {
                        val beats = client().aggregate(
                            AggregateRequest(
                                setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MAX),
                                TimeRangeFilter.between(s.startTime, s.endTime),
                                setOf(s.metadata.dataOrigin),
                            ),
                        )
                        row["avgBpm"] = beats[HeartRateRecord.BPM_AVG]
                        row["maxBpm"] = beats[HeartRateRecord.BPM_MAX]
                    }
                    if (READ_DISTANCE in ok) row["distanceM"] = own(s, DistanceRecord::class) { Triple(it.startTime, it.endTime, it.distance.inMeters) }
                    if (READ_GAIN in ok) row["gainM"] = own(s, ElevationGainedRecord::class) { Triple(it.startTime, it.endTime, it.elevation.inMeters) }
                    if (READ_TOTAL in ok) row["kcal"] = own(s, TotalCaloriesBurnedRecord::class) { Triple(it.startTime, it.endTime, it.energy.inKilocalories) }
                    if (row["kcal"] == null && READ_ACTIVE in ok) row["kcal"] = own(s, ActiveCaloriesBurnedRecord::class) { Triple(it.startTime, it.endTime, it.energy.inKilocalories) }
                } catch (e: Exception) {
                    // the workout itself is still worth showing
                }
            }
            row
        }
    }

    /**
     * The app's own records for one workout, added up. Health Connect's own totals are not used for these: an app that is
     * not on the person's "app sources" list is left out of distance and climb, and calories then come back as an estimate
     * of the resting burn instead of what the watch measured.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun <T : Record> own(s: ExerciseSessionRecord, type: KClass<T>, value: (T) -> Triple<Instant, Instant, Double>): Double? {
        val from = s.startTime.toEpochMilli()
        val to = s.endTime.toEpochMilli()
        val rows = all(type, from - HOUR, to, setOf(s.metadata.dataOrigin)).map(value) // see [heartRecords]
        return Totals.within(from, to, rows.map { Triple(it.first.toEpochMilli(), it.second.toEpochMilli(), it.third) })
    }

    /**
     * Health Connect returns records that START in the range, and one record can hold a whole workout. So look an hour
     * earlier as well, and a day earlier when nothing covers the beginning. Samples outside the range are left out.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun heartRecords(from: Long, to: Long): List<HeartRateRecord> {
        val near = all(HeartRateRecord::class, from - HOUR, to)
        if (near.any { it.startTime.toEpochMilli() <= from + HOUR / 12 && it.endTime.toEpochMilli() >= from }) return near
        return all(HeartRateRecord::class, from - 24 * HOUR, from - HOUR).filter { it.endTime.toEpochMilli() > from } + near
    }

    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun heart(from: Long, to: Long): List<Map<String, Any?>> =
        heartRecords(from, to).groupBy { it.metadata.dataOrigin.packageName }.map { (source, records) ->
            val times = ArrayList<Long>()
            val bpms = ArrayList<Long>()
            for (r in records) for (s in r.samples) {
                val t = s.time.toEpochMilli()
                if (t in from..to) {
                    times.add(t)
                    bpms.add(s.beatsPerMinute)
                }
            }
            mapOf("source" to source, "t" to times, "b" to bpms)
        }

    /** The newest reading of each app in the last 7 days. */
    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun latest(source: String): List<Map<String, Any?>> {
        val now = Instant.now()
        val page = client().readRecords(
            ReadRecordsRequest(
                recordType = HeartRateRecord::class,
                timeRangeFilter = TimeRangeFilter.between(now.minusSeconds(7 * 24 * 3600L), now.plusSeconds(3600)),
                dataOriginFilter = if (source.isEmpty()) emptySet() else setOf(DataOrigin(source)),
                ascendingOrder = false,
                pageSize = 200,
            ),
        )
        return page.records.groupBy { it.metadata.dataOrigin.packageName }.mapNotNull { (app, records) ->
            val (record, last) = records.flatMap { r -> r.samples.map { r to it } }.maxByOrNull { it.second.time } ?: return@mapNotNull null
            mapOf(
                "source" to app,
                "time" to last.time.toEpochMilli(),
                "bpm" to last.beatsPerMinute,
                "device" to (watch(record.metadata.device).ifEmpty { records.firstNotNullOfOrNull { r -> watch(r.metadata.device).ifEmpty { null } }.orEmpty() }),
            )
        }
    }

    /** "samsung SM-L310" — empty for the phone itself: some apps write the phone they run on instead of the watch. */
    private fun watch(d: Device?): String {
        val model = d?.model.orEmpty().trim()
        if (d == null || model.isEmpty() || d.type == Device.TYPE_PHONE || model.equals(Build.MODEL, true)) return ""
        val maker = d.manufacturer.orEmpty().trim()
        return if (model.startsWith(maker, true)) model else "$maker $model"
    }

    /** The route when it can be read right away, otherwise null: ask the person first. */
    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun route(id: String): Pair<Boolean, ExerciseRoute?> =
        when (val r = client().readRecord(ExerciseSessionRecord::class, id).record.exerciseRouteResult) {
            is ExerciseRouteResult.Data -> true to r.exerciseRoute
            is ExerciseRouteResult.ConsentRequired -> false to null
            else -> true to null
        }

    companion object {
        const val READ_HEART = "android.permission.health.READ_HEART_RATE"
        const val READ_DISTANCE = "android.permission.health.READ_DISTANCE"
        const val READ_TOTAL = "android.permission.health.READ_TOTAL_CALORIES_BURNED"
        const val READ_ACTIVE = "android.permission.health.READ_ACTIVE_CALORIES_BURNED"
        const val READ_GAIN = "android.permission.health.READ_ELEVATION_GAINED"

        private const val HOUR = 3_600_000L

        /** Without these two there is nothing to show. */
        val NEEDED = setOf("android.permission.health.READ_EXERCISE", READ_HEART)
        val PERMISSIONS = NEEDED + setOf(READ_DISTANCE, READ_TOTAL, READ_ACTIVE, READ_GAIN)

        fun points(route: ExerciseRoute?): List<List<Any?>> = route?.route.orEmpty().map {
            listOf(it.time.toEpochMilli(), it.latitude, it.longitude, it.altitude?.inMeters)
        }
    }
}
