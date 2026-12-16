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
    private val agent by lazy { Agent.get(this) }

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
        val rich = agent.rich
        val epoch = if (kind=="Google 信息") rich.start else 0L
        if (!db.recording && epoch==0L) return
        val at = System.currentTimeMillis()
        val sims = if (kind == "Google 信息") snapshot() else emptyList()
        db.capture(onReceive = {
            if (epoch>0 && epoch==rich.start) {
                val trace = NoticeTrace()
                trace.mark(NoticeSignal.callback)
                agent.images.add("callbacks")
                runCatching {
                    val entries = incoming(sbn,epoch,at,trace)
                    val count = rich.enqueue(epoch,entries)
                    if (count>0) agent.images.add("queued",count)
                    if (count>0 && entries.any { it.has("media") || isImageHint(it.optString("body")) }) {
                        agent.recheckImages()
                    }
                }.onFailure {
                    trace.mark(NoticeSignal.exception)
                    agent.images.add("errors")
                    agent.sms.wake()
                }
                if (epoch==rich.start) agent.images.record(trace,at)
            }
        }) {
            val item = snapshot(sbn, kind)
            if (kind == "Google 信息") item.observed(sims, at, true) else item
        }
    }

    private data class Entry(val time: Long, val sender: String?, val body: String,
                             val uri: android.net.Uri? = null, val type: String? = null)

    @Suppress("DEPRECATION")
    private fun styleEntries(n: Notification, trace: NoticeTrace): List<Entry> {
        trace.mark(NoticeSignal.style)
        val compat = runCatching {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)?.messages.orEmpty().map {
                Entry(it.timestamp,it.person?.name?.toString(),it.text?.toString().orEmpty(),it.dataUri,it.dataMimeType)
            }
        }.onFailure { trace.mark(NoticeSignal.badStyle) }.getOrDefault(emptyList())
        if (compat.isNotEmpty()) return compat
        if (Build.VERSION.SDK_INT >= 30) {
            val native = runCatching {
                val bundles = n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: emptyArray()
                Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles).map {
                    Entry(it.timestamp,it.senderPerson?.name?.toString() ?: it.sender?.toString(),
                        it.text?.toString().orEmpty(),it.dataUri,it.dataMimeType)
                }
            }.onFailure { trace.mark(NoticeSignal.badStyle) }.getOrDefault(emptyList())
            if (native.isNotEmpty()) {
                trace.mark(NoticeSignal.nativeStyle)
                return native
            }
        }
        trace.mark(NoticeSignal.emptyStyle)
        return emptyList()
    }

    // Never use a conversation summary, ambiguous history or our own reply as a new message.
    @Suppress("DEPRECATION")
    private fun incoming(sbn: StatusBarNotification, epoch: Long, now: Long, trace: NoticeTrace): List<org.json.JSONObject> {
        val n = sbn.notification
        val e = n.extras
        val stats = agent.images
        fun rejected(reason: String): List<org.json.JSONObject> {
            stats.add(reason)
            return emptyList()
        }
        fun text(key: String) = e.getCharSequence(key)?.toString().orEmpty()
        val title = text(Notification.EXTRA_TITLE)
        val body = text(Notification.EXTRA_TEXT)
        val expanded = text(Notification.EXTRA_BIG_TEXT)
        val lines = e.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().map { it.toString() }
        trace.mark(when (n.category) {
            Notification.CATEGORY_MESSAGE -> NoticeSignal.categoryMessage
            null,"" -> NoticeSignal.categoryMissing
            else -> NoticeSignal.categoryOther
        })
        if (title.isNotBlank()) trace.mark(NoticeSignal.hasTitle)
        if (body.isNotBlank()) trace.mark(NoticeSignal.hasText)
        if (expanded.isNotBlank()) trace.mark(NoticeSignal.bigText)
        if (lines.isNotEmpty()) trace.mark(if (lines.size==1) NoticeSignal.oneLine else NoticeSignal.multiLine)
        val picture = e.get(Notification.EXTRA_PICTURE)!=null
        val icon = Build.VERSION.SDK_INT>=31 && e.get(Notification.EXTRA_PICTURE_ICON)!=null
        val big = picture || icon
        if (picture) trace.mark(NoticeSignal.picture)
        if (icon) trace.mark(NoticeSignal.pictureIcon)
        if (!big && (e.containsKey(Notification.EXTRA_PICTURE) ||
                (Build.VERSION.SDK_INT>=31 && e.containsKey(Notification.EXTRA_PICTURE_ICON))))
            trace.mark(NoticeSignal.pictureEmpty)
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) {
            trace.mark(NoticeSignal.summary)
            return rejected("summary")
        }
        val style = e.containsKey(Notification.EXTRA_MESSAGES)
        val messages = if (style) styleEntries(n,trace) else emptyList()
        val entries = messages.ifEmpty {
            val multi = n.number>1
            val replies = e.containsKey(Notification.EXTRA_REMOTE_INPUT_HISTORY)
            val group = Build.VERSION.SDK_INT>=28 && e.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)
            val unparsed = style && !e.getParcelableArray(Notification.EXTRA_MESSAGES).isNullOrEmpty()
            if (multi) trace.mark(NoticeSignal.multiple)
            if (replies) trace.mark(NoticeSignal.replyHistory)
            if (group) trace.mark(NoticeSignal.groupChat)
            if (unparsed) trace.mark(NoticeSignal.unparsed)
            val line = singleNoticeText(n.category,title,body,expanded,lines,
                n.actions.orEmpty().any { !it.remoteInputs.isNullOrEmpty() },multi || replies || group || unparsed,trace)
                ?: return rejected("unsupported")
            listOf(Entry(n.`when`,title,line))
        }
        val previewAt = if (big) previewIndex(entries.map { Triple(it.time,it.sender,it.body) }) else -1
        if (big && previewAt<0) trace.mark(NoticeSignal.noPreviewTarget)
        return entries.mapIndexedNotNull { index, part ->
            val item = extract(sbn,part,epoch,now,big,index==previewAt,trace)
            if (item!=null && messages.isEmpty() && (style || n.category==null || body.isBlank() || lines.isNotEmpty()))
                trace.mark(NoticeSignal.fallback)
            item
        }
    }

    private fun extract(sbn: StatusBarNotification, part: Entry, epoch: Long, now: Long, big: Boolean,
                        previewTarget: Boolean, trace: NoticeTrace): org.json.JSONObject? {
        val (time,sender,body,data,declared) = part
        val stats = agent.images
        stats.add("parsed")
        val allowed = mediaAllowed(epoch,stats.consent,time)
        val hint = isImageHint(body)
        if (hint) {
            trace.mark(NoticeSignal.hint)
            if (data==null && !big) trace.mark(NoticeSignal.noMedia)
        }
        if (data!=null) trace.mark(NoticeSignal.rawUri)
        if (!allowed && (data!=null || big)) trace.mark(NoticeSignal.noConsent)
        val uri = data?.takeIf {
            if (!allowed || sender.isNullOrBlank() || time>now) return@takeIf false
            val unknown = declared.isNullOrBlank() || declared.equals("application/octet-stream",true)
            val type = if (unknown && it.scheme=="content") runCatching { contentResolver.getType(it) }.getOrNull() else declared
            eligibleNoticeImage(it.scheme,type,body,trace)
        }
        val image = allowed && (uri!=null || previewTarget)
        noticeFilter(sender,time,epoch,now,body,image)?.let {
            stats.add(it)
            trace.mark(when (it) {
                "senderMissing" -> NoticeSignal.noSender
                "outside" -> NoticeSignal.oldTime
                else -> NoticeSignal.noBody
            })
            return null
        }
        val item = noticeEntry(sbn.key,time,sender,body.ifBlank { "Photo" },epoch,now) ?: return null
        if (image) {
            val preview = if (previewTarget) ({ bigPreview(sbn.notification) }) else null
            runCatching { agent.noticeCache.capture(epoch,item,uri,preview) }
                .onFailure { stats.add("errors"); item.put("media","unreadable") }
            when (item.optString("media")) {
                "attachment" -> trace.mark(NoticeSignal.attachment)
                "preview" -> trace.mark(NoticeSignal.preview)
                "limited" -> trace.mark(NoticeSignal.limited)
                "unreadable" -> trace.mark(NoticeSignal.unreadable)
            }
        } else if (allowed && big && hint) {
            item.put("media","ambiguous")
        }
        trace.mark(NoticeSignal.accepted)
        return item
    }

    @Suppress("DEPRECATION")
    private fun bigPreview(n: Notification): ByteArray? {
        val picture = n.extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)
        val icon = if (Build.VERSION.SDK_INT >= 31) n.extras.getParcelable<Icon>(Notification.EXTRA_PICTURE_ICON) else null
        return (picture ?: (icon?.loadDrawable(this) as? BitmapDrawable)?.bitmap)?.thumbnail()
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
            image = runCatching { bigPreview(n) }.getOrNull()
            if (image != null) fields["preview"] = "通知大图（缩略图）"
        }
        return Sample(kind, sbn.postTime, text(Notification.EXTRA_TITLE), body,
            fields = fields, image = image)
    }
}
