package com.gavinsilas.messagehub.agent

import androidx.core.app.NotificationCompat
import android.app.Notification
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class MessageListener : NotificationListenerService() {
    private val db by lazy { Diagnostics.get(this) }
    private val agent by lazy { Agent.get(this) }

    // Accessed only from Diagnostics' serial executor. One delayed scan per burst.
    private var followUp: NoticeFollowUp? = null
    private val timer = Handler(Looper.getMainLooper())

    override fun onListenerConnected() {
        linkTest.event(System.currentTimeMillis(),"监听连接")
        db.listening.value = true
        val rich = agent.rich
        val epoch = rich.start
        if (epoch <= 0) return
        db.dispatch {
            if (epoch != rich.start || !db.listening.value) return@dispatch
            val at = System.currentTimeMillis()
            val recent = runCatching {
                requireNotNull(activeNotifications).filter {
                    acceptsNotification(it.packageName) && recentPost(it.postTime, epoch, at) &&
                        it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
                }.sortedByDescending { it.postTime }.take(8)
            }.getOrNull()
            rich.rechecked(epoch, at, recent?.size ?: -1)
            recent?.forEach { process(it, epoch, at, true) }
        }
    }

    override fun onListenerDisconnected() {
        linkTest.event(System.currentTimeMillis(),"监听断开",gap=true)
        db.listening.value = false
        timer.removeCallbacksAndMessages(null)
        db.dispatch { followUp = null }
    }

    private fun scheduleFollowUp(epoch: Long, at: Long) {
        if (followUp?.epoch == epoch || !db.listening.value) return
        val window = NoticeFollowUp(epoch, at)
        followUp = window
        timer.postDelayed({
            db.dispatch {
                if (followUp !== window) return@dispatch
                followUp = null
                val rich = agent.rich
                if (epoch != rich.start || !db.listening.value) return@dispatch
                val now = System.currentTimeMillis()
                val notices = runCatching {
                    requireNotNull(activeNotifications).filter {
                        acceptsNotification(it.packageName) &&
                            it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 &&
                            window.eligible(it.key, it.postTime, now)
                    }.sortedByDescending { it.postTime }.take(8)
                }.getOrNull()
                rich.rechecked(epoch, now, notices?.size ?: -1, delayed = true)
                notices?.forEach {
                    val trace = NoticeTrace().apply { note("delayed") }
                    process(it, epoch, now, true, trace)
                }
                // A zero-result recheck still needs a provider scan and updated diagnostics.
                if (epoch == rich.start) agent.sms.wake()
            }
        }, 12_000L)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!acceptsNotification(sbn.packageName)) return
        val epoch = agent.rich.start
        if (epoch <= 0) return
        val at = System.currentTimeMillis()
        val trace = NoticeTrace()
        // A sample of a posted message only. No channel id, name or conversation data.
        if (sbn.notification.category == Notification.CATEGORY_MESSAGE &&
            sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0) {
            runCatching {
                val ranking = Ranking()
                if (currentRanking.getRanking(sbn.key, ranking)) {
                    trace.channel = ranking.channel?.importance?.takeIf { it in 0..5 }
                    trace.interruption = ranking.matchesInterruptionFilter()
                }
            }
        }
        db.dispatch { process(sbn, epoch, at, false, trace) }
    }

    private fun process(sbn: StatusBarNotification, epoch: Long, at: Long, recheck: Boolean,
                        trace: NoticeTrace = NoticeTrace()) {
        val rich = agent.rich
        if (epoch != rich.start) return
        if (!recheck) {
            trace.mark(NoticeSignal.callback)
            agent.images.add("callbacks")
        }
        var count = 0
        runCatching {
            val entries = incoming(sbn,epoch,at,trace,recheck)
            if (entries.isNotEmpty()) count = rich.enqueue(epoch,entries)
            if (count>0) agent.images.add("queued",count)
            if (count>0 && entries.any { it.has("media") || isImageHint(it.optString("body")) }) {
                agent.recheckImages()
            }
        }.onFailure {
            trace.mark(NoticeSignal.exception)
            agent.images.add("errors")
            agent.sms.wake()
        }
        if (linkTest.result.value != null) {
            val signal = when {
                !trace.testHit -> null
                trace[NoticeSignal.exception]>0 -> DiagnosticCount.error
                trace[NoticeSignal.summary]>0 -> DiagnosticCount.summary
                trace[NoticeSignal.blockedCategory]>0 -> DiagnosticCount.category
                trace[NoticeSignal.history]>0 -> DiagnosticCount.history
                trace[NoticeSignal.conflict]>0 -> DiagnosticCount.conflict
                else -> trace.testCount
            }
            val reason = when (signal) {
                DiagnosticCount.error -> "处理异常"
                DiagnosticCount.summary -> "已过滤 · 分组摘要"
                DiagnosticCount.category -> "已过滤 · 通知类别或回复操作不符合"
                DiagnosticCount.history -> "已过滤 · 历史或多条内容"
                DiagnosticCount.conflict -> "已过滤 · 内容冲突"
                DiagnosticCount.stale -> "已过滤 · 超出补查窗口"
                DiagnosticCount.parsed -> "目标条目通过解析"
                DiagnosticCount.sender -> "已过滤 · 缺少发送人"
                DiagnosticCount.timing -> "已过滤 · 时间超出范围"
                else -> "可见字段命中，未提取到目标条目"
            }
            val source = if (recheck) "补查" else "通知"
            val media = if (trace[NoticeSignal.rawUri]>0 || trace[NoticeSignal.picture]>0 ||
                trace[NoticeSignal.pictureIcon]>0) " · 通知含附件线索" else ""
            val detail = when {
                trace.testHit -> "${source}命中 · $reason$media"
                recheck -> ""
                trace[NoticeSignal.summary]>0 -> "未命中 · 分组摘要"
                trace[NoticeSignal.categoryMessage]>0 -> "未命中 · 消息通知$media"
                else -> "未命中 · 其他通知"
            }
            linkTest.event(at, detail,
                signal=signal, media=trace.testHit && media.isNotEmpty(), callback=!recheck, hit=!recheck && trace.testHit, check=recheck && trace.testHit)
        }
        rich.record(epoch, at, trace, count, recheck)
        if (BuildConfig.STORAGE_TEST && !recheck && epoch == rich.start) {
            // Never wait on a provider query, network I/O or diagnostic state on this executor.
            agent.storageTest.notifyImage(at, trace)
        }
        if (!recheck && rich.start == epoch) {
            if (needsFollowUp(trace)) scheduleFollowUp(epoch, at)
            else if (trace[NoticeSignal.accepted] > 0) followUp?.accepted(sbn.key, sbn.postTime)
        }
    }

    private data class Entry(val time: Long, val sender: String?, val body: String,
                             val uri: android.net.Uri? = null, val type: String? = null,
                             val extras: android.os.Bundle? = null, val self: String? = null)

    @Suppress("DEPRECATION")
    private fun styleEntries(n: Notification, trace: NoticeTrace): List<Entry> {
        trace.mark(NoticeSignal.style)
        fun author(name: CharSequence?, uri: String?, self: String?, report: Boolean = true): String? {
            val sender = entrySender(name?.toString(), uri, self)
            if (report && sender != null && name.isNullOrBlank()) trace.note("tel")
            return sender
        }
        val compat = runCatching {
            val style=NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
            val self=runCatching { style?.user?.uri }.getOrNull()
            style?.messages.orEmpty().map {
                Entry(it.timestamp,author(it.person?.name,it.person?.uri,self),it.text?.toString().orEmpty(),it.dataUri,it.dataMimeType,it.extras,self)
            }
        }.onFailure { trace.mark(NoticeSignal.badStyle) }.getOrDefault(emptyList())
        if (compat.isNotEmpty() && compat.none { it.uri == null })
            return compat
        if (Build.VERSION.SDK_INT >= 30) {
            val native = runCatching {
                val bundles = n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: emptyArray()
                val self=runCatching {
                    n.extras.getParcelable<android.app.Person>(Notification.EXTRA_MESSAGING_PERSON)?.uri
                }.getOrNull()
                Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles).map {
                    Entry(it.timestamp,author(it.senderPerson?.name ?: it.sender,it.senderPerson?.uri,self,compat.isEmpty()),
                        it.text?.toString().orEmpty(),it.dataUri,it.dataMimeType,it.extras,self)
                }
            }.onFailure { trace.mark(NoticeSignal.badStyle) }.getOrDefault(emptyList())
            if (compat.isNotEmpty()) {
                if (native.size != compat.size) return compat
                return compat.mapIndexed { index, entry ->
                    val other = native[index]
                    if (entry.uri == null && other.uri != null &&
                        sameEntry(entry.time, entry.body, entry.sender, other.time, other.body, other.sender)) {
                        trace.note("nativeMedia")
                        entry.copy(uri = other.uri, type = other.type)
                    } else entry
                }
            }
            if (native.isNotEmpty()) {
                trace.mark(NoticeSignal.nativeStyle)
                return native
            }
        }
        if (compat.isNotEmpty()) return compat
        trace.mark(NoticeSignal.emptyStyle)
        return emptyList()
    }

    // Never use a conversation summary, ambiguous history or our own reply as a new message.
    @Suppress("DEPRECATION")
    private fun incoming(sbn: StatusBarNotification, epoch: Long, now: Long, trace: NoticeTrace, recheck: Boolean): List<org.json.JSONObject> {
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
        val reply = n.actions.orEmpty().any { action ->
            action.remoteInputs?.any { n.category.isNullOrEmpty() || it.allowFreeFormInput } == true
        }
        val background = n.flags and (Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_ONGOING_EVENT) != 0
        if (background) trace.note("ongoing")
        if (numericTitle(title)) trace.note("numberTitle")
        if (reply) trace.note("replyAction")
        if (isImageHint(body) || isImageHint(expanded) || lines.any(::isImageHint)) trace.note("imageLabel")
        val replies = blocksReplyHistory(e.containsKey(Notification.EXTRA_REMOTE_INPUT_HISTORY),
            e.get(Notification.EXTRA_REMOTE_INPUT_HISTORY), trace)
        val style = e.containsKey(Notification.EXTRA_MESSAGES)
        val messages = if (style) styleEntries(n,trace) else emptyList()
        if (linkTest.result.value != null) {
            trace.testHit = sequenceOf(title,body,expanded).plus(lines).plus(messages.map { it.body })
                .any { linkTest.matches(it,now) }
        }
        // Only structure counts before filtering. No URI is opened and no text is retained.
        for (entry in messages) {
            if (entry.uri != null) trace.note("entryUri")
            if (entry.type?.startsWith("image/", true) == true) trace.note("entryImage")
        }
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) {
            trace.mark(NoticeSignal.summary)
            return rejected("summary")
        }
        val entries = messages.ifEmpty {
            val multi = n.number>1
            val group = Build.VERSION.SDK_INT>=28 && e.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)
            val unparsed = style && !e.getParcelableArray(Notification.EXTRA_MESSAGES).isNullOrEmpty()
            if (multi) trace.mark(NoticeSignal.multiple)
            if (replies) trace.mark(NoticeSignal.replyHistory)
            if (group) trace.mark(NoticeSignal.groupChat)
            if (unparsed) trace.mark(NoticeSignal.unparsed)
            val line = singleNoticeText(n.category,title,body,expanded,lines,
                reply, multi || replies || group || unparsed, trace, big, background)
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
            val time = entryTime(part.time, sbn.postTime, now)
            if (time != part.time) trace.note("seconds")
            if (time in 1 until epoch) {
                trace.note(when {
                    time < 10_000_000_000L -> "nonMillis"
                    sbn.postTime - time > 86_400_000 -> "olderDay"
                    else -> "olderRecent"
                })
            }
            timeReason(time,epoch,now)?.let { trace.note(it) }
            if (recheck && time < now - RECHECK_MS) {
                if (trace.testHit && linkTest.matches(part.body,now)) {
                    trace.testCount = DiagnosticCount.stale
                }
                trace.note("stale")
                return@mapIndexedNotNull null
            }
            val item = extract(sbn,part.copy(time=time),epoch,now,big,index==previewAt,trace)
            if (trace.testHit && linkTest.matches(part.body,now)) {
                trace.testCount = when {
                    item != null -> DiagnosticCount.parsed
                    part.sender.isNullOrBlank() -> DiagnosticCount.sender
                    time !in epoch..now -> DiagnosticCount.timing
                    else -> DiagnosticCount.parse
                }
            }
            if (item!=null) {
                val probe=simProbe(part.extras,e,entries.size>1) { sims }
                probe.put("selfSlot",selfSlot(part.self) { sims })
                if (BuildConfig.STORAGE_TEST) {
                    item.optJSONObject("attachmentProbe")?.optString("source")?.let { origin ->
                        trace.storageOrigin = if (trace.storageOrigin == null || trace.storageOrigin == origin)
                            origin else "multiple"
                    }
                }
                probe.put("attachment",item.remove("attachmentProbe"))
                probe.put("route",noticeRoute(probe,scope,sims))
                item.put("simProbe",probe)
            }
            if (item!=null && messages.isEmpty() && (style || n.category!=Notification.CATEGORY_MESSAGE || body.isBlank() || lines.isNotEmpty()))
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
