package com.gavinsilas.messagehub.agent

import androidx.core.app.NotificationCompat
import android.app.Notification
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class MessageListener : NotificationListenerService() {
    private val db by lazy { Diagnostics.get(this) }

    override fun onListenerConnected() {
        db.listening.value = true
    }

    override fun onListenerDisconnected() {
        db.listening.value = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val kind = when (sbn.packageName) {
            "com.google.android.apps.messaging" -> "Google 信息"
            "com.whatsapp" -> "WhatsApp"
            "com.whatsapp.w4b" -> "WhatsApp Business"
            else -> return
        }
        val rich = Agent.get(this).rich
        val epoch = if (kind=="Google 信息") rich.start else 0L
        if (!db.recording && epoch==0L) return
        val at = System.currentTimeMillis()
        val sims = if (kind == "Google 信息") snapshot() else emptyList()
        db.capture(onReceive = {
            if (epoch>0) {
                val entries = runCatching { incoming(sbn,epoch,at) }.getOrDefault(emptyList())
                rich.enqueue(epoch,entries)
            }
        }) {
            val item = snapshot(sbn, kind)
            if (kind == "Google 信息") item.observed(sims, at, true) else item
        }
    }

    // Never forward an entire conversation snapshot, a grouped summary or our own replies.
    private fun incoming(sbn: StatusBarNotification, epoch: Long, now: Long): List<org.json.JSONObject> {
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return emptyList()
        if (n.extras.containsKey(Notification.EXTRA_MESSAGES)) {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            return style?.messages.orEmpty().mapNotNull { part ->
                noticeEntry(sbn.key,part.timestamp,part.person?.name?.toString(),
                    part.text?.toString().orEmpty(),epoch,now)
            }
        }
        if (n.category!=Notification.CATEGORY_MESSAGE ||
            n.extras.containsKey(Notification.EXTRA_TEXT_LINES)) return emptyList()
        val title=n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val body=n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        return listOfNotNull(noticeEntry(sbn.key,n.`when`,title,body,epoch,now))
    }

    @Suppress("DEPRECATION")
    private fun snapshot(sbn: StatusBarNotification, kind: String): Sample {
        val n = sbn.notification
        val extras = n.extras
        fun text(key: String) = extras.getCharSequence(key)?.toString().orEmpty()
        val style = if (extras.containsKey(Notification.EXTRA_MESSAGES)) {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        } else null
        val messages = style?.messages.orEmpty()
        val body = messages.joinToString("\n") { it.text?.toString().orEmpty() }
            .ifBlank { text(Notification.EXTRA_BIG_TEXT) }
            .ifBlank { text(Notification.EXTRA_TEXT) }
            .ifBlank { extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n").orEmpty() }
        val media = messages.filter { it.dataUri != null }
        val images = media.filter { it.dataMimeType?.startsWith("image/") == true }
        val fields = buildMap {
            fun field(key: String, value: Any?) {
                if (value != null && value.toString().isNotBlank()) put(key, value.toString())
            }
            field("package", sbn.packageName)
            field("key", sbn.key)
            field("tag", sbn.tag)
            field("user", sbn.user)
            field("channel", n.channelId)
            field("group", sbn.groupKey)
            field("shortcut", n.shortcutId)
            if (Build.VERSION.SDK_INT >= 30) {
                field("conversation", currentRanking?.let { rankingMap ->
                    val ranking = Ranking()
                    if (rankingMap.getRanking(sbn.key, ranking)) ranking.channel?.conversationId else null
                })
            }
            field("subText", text(Notification.EXTRA_SUB_TEXT))
            field("conversationTitle", style?.conversationTitle)
            field("summary", n.flags and Notification.FLAG_GROUP_SUMMARY != 0)
            field("messages", messages.size)
            messages.forEachIndexed { index, part ->
                field("sender ${index + 1}", part.person?.name)
                field("time ${index + 1}", part.timestamp)
            }
            field("mediaCount", media.size)
            field("imageCount", images.size)
            field("MIME", media.joinToString { it.dataMimeType ?: "unknown" })
            field("extraKeys", extras.keySet().sorted().joinToString())
            field("actions", n.actions?.joinToString { it.title.toString() })
        }.toMutableMap()
        var image = images.asReversed().firstNotNullOfOrNull { it.dataUri?.let(::preview) }
        if (image != null) {
            fields["preview"] = "通知消息附件（缩略图）"
        } else {
            val picture = extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)
            val icon = if (Build.VERSION.SDK_INT >= 31) extras.getParcelable<Icon>(Notification.EXTRA_PICTURE_ICON) else null
            val bitmap = picture ?: (icon?.loadDrawable(this) as? BitmapDrawable)?.bitmap
            image = bitmap?.thumbnail()
            if (image != null) fields["preview"] = "通知大图（缩略图）"
        }
        return Sample(kind, sbn.postTime, text(Notification.EXTRA_TITLE), body,
            fields = fields, image = image)
    }
}
