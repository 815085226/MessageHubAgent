package com.gavinsilas.messagehub.agent

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.edit
import androidx.core.graphics.scale
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors

data class Sim(val id: Int, val slot: Int, val carrier: String, val number: String)
data class Sample(
    val kind: String,
    val time: Long,
    val title: String,
    val body: String,
    val sub: Int? = null,
    val fields: Map<String, String> = emptyMap(),
    val image: ByteArray? = null,
    val eventId: Long? = null,
    val previewBytes: Long = 0,
    val parts: List<ImagePart> = emptyList()
)

fun Context.allowed(permission: String) =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

// Keep notification snapshots and SMS broadcasts distinct from live inbox queries.
class Diagnostics private constructor(private val context: Context) :
    SQLiteOpenHelper(context, "diagnostics.db", null, 1) {
    private val worker = Executors.newSingleThreadExecutor()
    val revision = MutableStateFlow(0)
    val listening = MutableStateFlow(false)
    private val preferences = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
    val installationId: String by lazy {
        preferences.getString("installation_id", null) ?: UUID.randomUUID().toString().replace("-", "").also { id ->
            preferences.edit { putString("installation_id", id) }
        }
    }
    var testStart: Long
        get() = preferences.getLong("test_start", 0)
        set(value) { preferences.edit { putLong("test_start", value) } }
    var recording: Boolean
        get() = preferences.getBoolean("recording", false)
        set(value) { preferences.edit { putBoolean("recording", value) } }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE events (
            id INTEGER PRIMARY KEY, kind TEXT, time INTEGER, title TEXT, body TEXT,
            sub INTEGER, fields TEXT, image BLOB)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun capture(done: () -> Unit = {}, onReceive: () -> Unit = {}, sample: () -> Sample) {
        worker.execute {
            try {
                onReceive()
                if (!recording) return@execute
                val received = sample()
                val event = received.copy(fields = received.fields + ("eventKey" to (received.fields["eventKey"] ?: UUID.randomUUID().toString())))
                val row = ContentValues().apply {
                    put("kind", event.kind)
                    put("time", event.time)
                    put("title", event.title)
                    put("body", event.body)
                    put("sub", event.sub)
                    put("fields", JSONObject(event.fields).toString())
                    put("image", event.image)
                }
                writableDatabase.insertOrThrow("events", null, row)
                writableDatabase.execSQL("DELETE FROM events WHERE id <= (SELECT id FROM events ORDER BY id DESC LIMIT 1 OFFSET 200)")
                if (event.image != null) prune()
                revision.value++
            } finally {
                done()
            }
        }
    }

    fun tidy(all: Boolean = false) {
        worker.execute {
            if (all) {
                writableDatabase.execSQL("UPDATE events SET image=NULL WHERE image IS NOT NULL")
                writableDatabase.execSQL("VACUUM")
            } else prune()
            Agent.get(context).prefs.edit { putLong("cleared",System.currentTimeMillis()) }
            revision.value++
        }
    }

    private fun prune() {
        val db = writableDatabase
        val policy = Agent.get(context).policy
        db.execSQL("UPDATE events SET image=NULL WHERE image IS NOT NULL AND time < ?",
            arrayOf(System.currentTimeMillis() - policy.optInt("days",3) * 86400000L))
        val images = db.rawQuery("SELECT id,length(image) FROM events WHERE image IS NOT NULL ORDER BY id DESC", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getLong(1)) } }
        val old = expiredPreviews(images, policy.optInt("previewMiB",50) * 1024 * 1024L)
        if (old.isNotEmpty()) db.execSQL("UPDATE events SET image=NULL WHERE id IN (${old.joinToString()})")
    }

    fun thumbnail(sample: Sample): ByteArray? {
        if (sample.previewBytes == 0L) return sample.image
        return readableDatabase.rawQuery("SELECT image FROM events WHERE id=? AND time=?",
            arrayOf(sample.eventId.toString(), sample.time.toString())).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getBlob(0) else null
        }
    }

    fun clear() {
        worker.execute {
            writableDatabase.delete("events", null, null)
            revision.value++
        }
    }

    fun previewBytes(): Long = readableDatabase.rawQuery(
        "SELECT coalesce(sum(length(image)),0) FROM events",null
    ).use { it.moveToFirst(); it.getLong(0) }

    fun events(): List<Sample> = readableDatabase.rawQuery(
        "SELECT kind,time,title,body,sub,fields,id,coalesce(length(image),0) FROM events ORDER BY id DESC", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                val fields = JSONObject(cursor.getString(5))
                add(Sample(cursor.getString(0), cursor.getLong(1), cursor.getString(2),
                    cursor.getString(3), if (cursor.isNull(4)) null else cursor.getInt(4),
                    fields.keys().asSequence().associateWith { fields.getString(it) },
                    eventId = cursor.getLong(6), previewBytes = cursor.getLong(7)))
            }
        }
    }

    companion object {
        private var instance: Diagnostics? = null
        @Synchronized fun get(context: Context): Diagnostics =
            instance ?: Diagnostics(context.applicationContext).also { instance = it }
    }
}

fun Bitmap.thumbnail(): ByteArray {
    val ratio = minOf(1f, 480f / maxOf(width, height))
    val resized = scale((width * ratio).toInt().coerceAtLeast(1),
        (height * ratio).toInt().coerceAtLeast(1), true)
    return ByteArrayOutputStream().use {
        resized.compress(Bitmap.CompressFormat.JPEG, 78, it)
        it.toByteArray()
    }
}

fun Context.preview(uri: Uri): ByteArray? {
    if (uri.scheme != "content") return null
    return try {
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inSampleSize = 1
        }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        options.inJustDecodeBounds = false
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 960) {
            options.inSampleSize *= 2
        }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options)?.thumbnail() }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

// Aliases only correlate samples inside this export. No source strings or image data leave the device.
fun report(sims: List<Sim>, samples: List<Sample>, api: Int, deviceId: String? = null,
           selfCheck: SelfCheck? = null,
           hasImage: (Sample) -> Boolean = { it.image != null || it.previewBytes > 0L }): String {
    val aliases = mutableMapOf<Pair<String, String>, Int>()
    fun alias(key: String, value: String) = aliases.getOrPut(key to value) { aliases.size + 1 }
    val result = JSONObject().put("version", BuildConfig.VERSION_NAME).put("api", api)
    result.put("sims", JSONArray(sims.map { sim ->
        JSONObject().put("slotIndex", sim.slot).put("subscriptionAlias", alias("sub", sim.id.toString()))
            .put("hasNumber", sim.number.isNotBlank())
    }))
    result.put("samples", JSONArray(samples.map { sample ->
        val row = JSONObject().put("kind", sample.kind).put("time", sample.time)
            .put("bodyLength", sample.body.length).put("hasPreview", hasImage(sample))
        sample.sub?.let { row.put("subscriptionAlias", alias("sub", it.toString())) }
        val identifiers = JSONObject()
        for ((key, value) in sample.fields) {
            if (key in listOf("channel", "key", "group", "shortcut", "conversation", "subText", "tag", "user")) {
                identifiers.put(key, alias(key, value))
            }
            when (key) {
                "messages", "mediaCount", "imageCount", "slotIndex" -> value.toIntOrNull()?.let { row.put(key, it) }
                "summary" -> row.put(key, value == "true")
            }
        }
        row.put("aliases", identifiers)
    }))
    selfCheck?.let { result.put("selfCheck", it.json()) }
    if (deviceId != null) return result.put("deviceId", deviceId).toString()
    return result.toString(2)
}
