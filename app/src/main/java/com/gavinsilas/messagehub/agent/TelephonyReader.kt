package com.gavinsilas.messagehub.agent

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SubscriptionManager

@Suppress("MissingPermission", "DEPRECATION")
fun Context.readSims(): List<Sim> {
    if (!allowed(Manifest.permission.READ_PHONE_STATE)) return emptyList()
    val manager = getSystemService(SubscriptionManager::class.java) ?: return emptyList()
    return manager.activeSubscriptionInfoList.orEmpty().map { info ->
        val number = if (!allowed(Manifest.permission.READ_PHONE_NUMBERS)) ""
        else if (Build.VERSION.SDK_INT >= 33) manager.getPhoneNumber(info.subscriptionId)
        else info.number.orEmpty()
        Sim(info.subscriptionId, info.simSlotIndex, info.carrierName?.toString().orEmpty(), number)
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val db = Diagnostics.get(context)
        val agent = Agent.get(context)
        agent.sms.wake()
        val epoch = agent.rich.start
        if (!db.recording && epoch==0L) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        val first = parts.firstOrNull() ?: return
        val received = System.currentTimeMillis()
        val sub = intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX",
            intent.getIntExtra("subscription", -1)).takeIf { it >= 0 }
        val slot = intent.getIntExtra("android.telephony.extra.SLOT_INDEX", intent.getIntExtra("slot", -1))
        val snapshot = context.snapshot()
        if (agent.enabled && agent.paired && snapshot.isNotEmpty()) agent.journal.remember(snapshot,received)
        val pending = goAsync()
        val fields = buildMap {
            if (slot >= 0) put("slotIndex", slot.toString())
            put("parts", parts.size.toString())
            put("smsTimestamp", first.timestampMillis.toString())
        }
        val sample = Sample("SMS 广播", received, first.originatingAddress.orEmpty(),
            parts.joinToString("") { it.messageBody.orEmpty() }, sub, fields)
        val marker = if (epoch>0) markerEntry(sample,snapshot) else null
        db.capture(done = { pending.finish() }, onReceive = {
            if (marker != null) agent.rich.enqueue(epoch,listOf(marker))
        }) {
            val observed=sample.observed(snapshot,received,true)
            if (marker==null) observed else observed.copy(fields=observed.fields+("eventKey" to marker.getString("key")))
        }
    }
}

fun Context.snapshot() = try { readSims() } catch (_: RuntimeException) { emptyList<Sim>() }

fun Context.readSms(since: Long = 0): List<Sample> = buildList {
    checkNotNull(contentResolver.query(Telephony.Sms.Inbox.CONTENT_URI,
        arrayOf("_id", "date", "address", "body", "sub_id"), "date >= ?", arrayOf(since.toString()), "date DESC, _id DESC")) { "短信收件箱暂不可读" }
        .use { rows ->
            while ((since > 0 || size < 60) && rows.moveToNext()) {
                add(Sample("SMS 收件箱", rows.getLong(1), rows.getString(2).orEmpty(),
                    rows.getString(3).orEmpty(), rows.getString(4)?.toIntOrNull()?.takeIf { it >= 0 },
                    mapOf("id" to rows.getString(0))))
            }
        }
}

fun Context.readMms(limit: Int = 15, since: Long = 0): List<Sample> = buildList {
    checkNotNull(contentResolver.query(Telephony.Mms.Inbox.CONTENT_URI,
        arrayOf("_id", "date", "sub", "sub_id"), "date >= ?", arrayOf((since / 1000).toString()), "date DESC, _id DESC")) { "系统彩信收件箱暂不可读" }.use { rows ->
        while ((since > 0 || size < limit) && rows.moveToNext()) {
            val id = rows.getLong(0)
            val base = ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, id)
            var sender: String? = null
            val recipients = mutableListOf<String>()
            var copies = 0
            contentResolver.query(Uri.withAppendedPath(base, "addr"),
                arrayOf("address", "type"), null, null, null)?.use { addresses ->
                while (addresses.moveToNext()) {
                    val address = addresses.getString(0).orEmpty()
                    when (addresses.getInt(1)) {
                        137 -> sender = address
                        151 -> recipients.add(address)
                        129, 130 -> copies++
                    }
                }
            }
            val text = mutableListOf<String>()
            rows.getString(2)?.takeIf { it.isNotBlank() }?.let(text::add)
            val media = mutableListOf<String>()
            val images = mutableListOf<ImagePart>()
            contentResolver.query(Uri.withAppendedPath(base, "part"),
                arrayOf("_id", "ct", "text", "seq"), null, null, "seq ASC, _id ASC")?.use { parts ->
                while (parts.moveToNext()) {
                    val type = parts.getString(1).orEmpty()
                    when (type) {
                        "application/smil" -> continue
                        "text/plain" -> parts.getString(2)?.let(text::add)
                        else -> {
                            media.add(type)
                            if (type.startsWith("image/", ignoreCase = true)) {
                                images.add(ImagePart(parts.getLong(0), type, parts.getInt(3)))
                            }
                        }
                    }
                }
            }
            val fields = buildMap {
                put("id", id.toString())
                put("mediaCount", media.size.toString())
                putAll(recipientEvidence(recipients, copies))
                put("imageCount", images.size.toString())
                images.forEachIndexed { i, part -> put("picture${i + 1}", "${part.id} · ${part.mime} · seq ${part.order}") }
                if (media.isNotEmpty()) put("MIME", media.joinToString())
            }
            add(Sample("MMS 收件箱", rows.getLong(1) * 1000, sender.orEmpty(), text.joinToString("\n"),
                rows.getString(3)?.toIntOrNull()?.takeIf { it >= 0 }, fields, parts = images))
        }
    }
}
