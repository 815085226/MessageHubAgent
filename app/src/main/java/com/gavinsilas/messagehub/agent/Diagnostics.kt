package com.gavinsilas.messagehub.agent

import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.core.content.edit
import androidx.core.graphics.scale
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayOutputStream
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
    val parts: List<ImagePart> = emptyList()
)

fun Context.allowed(permission: String) =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

// Keep the original installation identity and preview retention policy on upgrade.
// No new diagnostic samples are written.
class Diagnostics private constructor(private val context: Context) {
    private val worker = Executors.newSingleThreadExecutor()
    val revision = MutableStateFlow(0)
    val listening = MutableStateFlow(false)
    private val preferences = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
    val installationId: String by lazy {
        preferences.getString("installation_id", null) ?: UUID.randomUUID().toString().replace("-", "").also { id ->
            preferences.edit { putString("installation_id", id) }
        }
    }
    init {
        preferences.edit { remove("recording"); remove("test_start") }
    }

    // Open the v0.3.x archive only for its retention policy. Never create it on clean installs.
    private val archive: SQLiteDatabase? by lazy {
        val file = context.getDatabasePath("diagnostics.db")
        if (file.isFile && file.length() > 0)
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        else null
    }

    fun dispatch(done: () -> Unit = {}, receive: () -> Unit) {
        worker.execute {
            try { receive() } finally { done() }
        }
    }

    fun tidy(all: Boolean = false) {
        worker.execute {
            val db = archive ?: return@execute
            if (all) {
                db.execSQL("UPDATE events SET image=NULL WHERE image IS NOT NULL")
                db.execSQL("VACUUM")
            } else prune(db)
            Agent.get(context).prefs.edit { putLong("cleared",System.currentTimeMillis()) }
            revision.value++
        }
    }

    private fun prune(db: SQLiteDatabase) {
        val policy = Agent.get(context).policy
        db.execSQL("UPDATE events SET image=NULL WHERE image IS NOT NULL AND time < ?",
            arrayOf(System.currentTimeMillis() - policy.optInt("days",3) * 86400000L))
        val images = db.rawQuery("SELECT id,length(image) FROM events WHERE image IS NOT NULL ORDER BY id DESC", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getLong(1)) } }
        val old = expiredPreviews(images, policy.optInt("previewMiB",50) * 1024 * 1024L)
        if (old.isNotEmpty()) db.execSQL("UPDATE events SET image=NULL WHERE id IN (${old.joinToString()})")
    }

    fun previewBytes(): Long = archive?.rawQuery(
        "SELECT coalesce(sum(length(image)),0) FROM events",null
    )?.use { it.moveToFirst(); it.getLong(0) } ?: 0L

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
