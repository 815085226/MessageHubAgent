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
        if (!acceptsNotification(sbn.packageName)) return
        val rich = agent.rich
        val epoch = rich.start
        if (epoch <= 0) return
        val at = System.currentTimeMillis()
        db.dispatch {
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
        }
    }

    private data class Entry(val time: Long, val sender: String?, val body: String,
                             val uri: android.net.Uri? = null, val type: String? = null,
                             val extras: android.os.Bundle? = null, val self: String? = null)

    @Suppress("DEPRECATION")
    private fun styleEntries(n: Notification, trace: NoticeTrace): List<Entry> {
        trace.mark(NoticeSignal.style)
        val compat = runCatching {
            val style=NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            val self=runCatching { style?.user?.uri }.getOrNull()
            style?.messages.orEmpty().map {
                Entry(it.timestamp,it.person?.name?.toString(),it.text?.toString().orEmpty(),it.dataUri,it.dataMimeType,it.extras,self)
            }
        }.onFailure { trace.mark(NoticeSignal.badStyle) }.getOrDefault(emptyList())
        if (compat.isNotEmpty()) return compat
        if (Build.VERSION.SDK_INT >= 30) {
            val native = runCatching {
                val bundles = n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: emptyArray()
                val self=runCatching {
                    n.extras.getParcelable<android.app.Person>(Notification.EXTRA_MESSAGING_PERSON)?.uri
                }.getOrNull()
                Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles).map {
                    Entry(it.timestamp,it.senderPerson?.name?.toString() ?: it.sender?.toString(),
                        it.text?.toString().orEmpty(),it.dataUri,it.dataMimeType,it.extras,self)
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
        val target = previewIndex(entries.map { Triple(it.time,it.sender,it.body) })
        val previewAt = if (big) target else -1
        val scope = when {
            e.getBoolean("android.isGroupConversation") || target < 0 -> "history"
            entries.size == 2 -> "pair"
            n.number > 1 -> "history"
            else -> "single"
        }
        if (big && previewAt<0) trace.mark(NoticeSignal.noPreviewTarget)
        val sims by lazy { snapshot() }
        return entries.mapIndexedNotNull { index, part ->
            val item = extract(sbn,part,epoch,now,big,index==previewAt,trace)
            if (item!=null) {
                val probe=simProbe(part.extras,e,entries.size>1) { sims }
                probe.put("selfSlot",selfSlot(part.self) { sims })
                probe.put("attachment",item.remove("attachmentProbe"))
                probe.put("route",noticeRoute(probe,scope,sims))
                item.put("simProbe",probe)
            }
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
            if (it=="outside") stats.timeRejected(time,epoch,now)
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
            if (uri!=null && epoch==agent.rich.start) {
                item.put("attachmentProbe",attachmentProbe(uri,time,epoch,now) { snapshot() })
            }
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

}
