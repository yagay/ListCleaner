package com.yagay.ListCleaner.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import com.yagay.ListCleaner.domain.RuntimeProtocol
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import com.yagay.ListCleaner.domain.IntentKind
import com.yagay.ListCleaner.domain.ObservedEntryCacheCodec
import com.yagay.ListCleaner.domain.ObservedEntryRecord
import com.yagay.ListCleaner.xposed.HookTaskScheduler
import com.yagay.ListCleaner.domain.RuntimeCaptureContract

/**
 * Pull-only capture transport. No manifest component, service binding or provider acquisition.
 * Broadcasts only address already-registered receivers. Capture contents travel over Binder,
 * where the recipient checks the real calling UID (also on Android 12/13).
 */
private object CaptureWire {
    const val REQUEST = "com.yagay.ListCleaner.capture.REQUEST_V2"
    const val OFFER = "com.yagay.ListCleaner.capture.OFFER_V2"
    const val SESSION = "session"
    const val BINDER = "binder"
    const val CODE = IBinder.FIRST_CALL_TRANSACTION
    const val DESCRIPTOR = "com.yagay.ListCleaner.capture.v2"
    const val MAX_CHARS = 2_000_000
    const val MAX_ITEMS = 32
    const val MAX_AGE = 120_000L

    fun register(context: Context, receiver: BroadcastReceiver, action: String) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, IntentFilter(action))
        }
    }

    fun intent(action: String) = Intent(action)
        .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)

    fun deliver(target: IBinder, write: (Parcel) -> Unit): Boolean = runCatching {
        val parcel = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            parcel.writeInterfaceToken(DESCRIPTOR)
            write(parcel)
            parcel.dataSize() <= 800_000 && target.transact(CODE, parcel, response, 0) && response.readInt() == 1
        } finally {
            parcel.recycle()
            response.recycle()
        }
    }.getOrDefault(false)

    fun transact(target: IBinder, write: (Parcel) -> Unit): Boolean = runCatching {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInterfaceToken(DESCRIPTOR)
            write(parcel)
            target.transact(CODE, parcel, null, IBinder.FLAG_ONEWAY)
        } finally {
            parcel.recycle()
        }
    }.getOrDefault(false)
}

/** Bounded cache inside each existing hooked process. An inactive manager receives nothing. */
internal object HookCaptureMailbox {
    private data class Item(val method: String, val payload: Bundle, val chars: Int,
                            val time: Long, val sequence: Long)
    private val items = linkedMapOf<String, Item>()
    private var registered = false
    @Volatile private var requestListener: (() -> Unit)? = null
    private var sequence = 0L
    private var lastRequest = -3_000L
    private var lastSession = ""
    private val acknowledged = mutableMapOf<String, Long>()

    private var offerInFlight = false
    private var offerCreated = 0L

    @Synchronized
    private fun completeOffer(session: String, delivered: Map<String, Long>) {
        if (session != lastSession) return
        delivered.forEach { (key, seq) ->
            acknowledged[key] = maxOf(acknowledged[key] ?: 0L, seq)
            // Persistent observations are consumed only after a terminal manager response.
            val item = items[key]
            if (item?.sequence == seq && item.method == RuntimeCaptureContract.METHOD_PUBLISH_OBSERVED) {
                items.remove(key)
                acknowledged.remove(key)
            }
        }
        offerInFlight = false
    }

    @Synchronized
    fun registerRequestListener(context: Context, callback: () -> Unit): () -> Unit {
        requestListener = callback
        register(context)
        return {
            synchronized(this) {
                if (requestListener === callback) requestListener = null
            }
        }
    }

    private fun register(context: Context) {
        val ctx = context.applicationContext ?: context
        if (!registered) {
            try {
                CaptureWire.register(ctx, object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val session = intent.getStringExtra(CaptureWire.SESSION) ?: return
                        if (session.length != 36) return
                        offer(ctx, session)
                    }
                }, CaptureWire.REQUEST)
                registered = true
            } catch (failure: Exception) {
                Log.w("ListCleaner.Capture", "MAILBOX_REGISTER_FAILED", failure)
            }
        }
    }

    @Synchronized
    fun store(context: Context, key: String, method: String, payload: Bundle, chars: Int): Boolean {
        if (chars !in 1..CaptureWire.MAX_CHARS) return false
        register(context)
        if (!registered) return false
        val now = SystemClock.elapsedRealtime()
        items.remove(key)
        items[key] = Item(method, Bundle(payload), chars, now, ++sequence)
        trim(now)
        return key in items
    }

    /** Coalesce deltas by scope; complete snapshots never silently truncate. */
    @Synchronized
    fun storeObserved(context: Context, kind: IntentKind, userId: Int, op: String,
                      capturedAt: Long, records: List<ObservedEntryRecord>): Boolean {
        val contract = RuntimeCaptureContract
        val key = "observed/$op/$kind/$userId"
        val previous = items[key]
        if (op == contract.OP_REPLACE_KIND &&
            (previous?.payload?.getLong(contract.KEY_OBSERVED_AT, 0L) ?: 0L) > capturedAt) return true
        val data = if (op == contract.OP_MERGE) {
            val prior = ObservedEntryCacheCodec.decode(previous?.payload?.getString(contract.KEY_OBSERVED_ENTRIES))
            ObservedEntryCacheCodec.merge(prior, records)
        } else records
        val encoded = ObservedEntryCacheCodec.encode(data)
        if (encoded.length > contract.MAX_OBSERVED_IPC_CHARS) return false
        val extras = Bundle().apply {
            putString(contract.KEY_OBSERVED_OP, op)
            putString(contract.KEY_OBSERVED_KIND, kind.name)
            putInt(contract.KEY_OBSERVED_USER, userId)
            putLong(contract.KEY_OBSERVED_AT, capturedAt)
            putString(contract.KEY_OBSERVED_ENTRIES, encoded)
        }
        return store(context, key, contract.METHOD_PUBLISH_OBSERVED, extras, encoded.length)
    }

    private fun trim(now: Long) {
        items.entries.removeAll { entry ->
            val lifetime = when (entry.value.method) {
                RuntimeCaptureContract.METHOD_PUBLISH_SHORTCUTS -> 600_000L
                RuntimeCaptureContract.METHOD_PUBLISH_OBSERVED -> 86_400_000L
                RuntimeCaptureContract.METHOD_PUBLISH_NOTIFICATION_HISTORY -> Long.MAX_VALUE
                else -> CaptureWire.MAX_AGE
            }
            now - entry.value.time > lifetime
        }
        acknowledged.keys.retainAll(items.keys)
        var chars = items.values.sumOf { it.chars }
        while (items.size > CaptureWire.MAX_ITEMS || chars > CaptureWire.MAX_CHARS) {
            val first = items.entries.firstOrNull {
                it.value.method != RuntimeCaptureContract.METHOD_PUBLISH_OBSERVED &&
                    it.value.method != RuntimeCaptureContract.METHOD_PUBLISH_NOTIFICATION_HISTORY
            } ?: items.entries.firstOrNull() ?: break
            chars -= first.value.chars
            items.remove(first.key)
        }
    }

    @Synchronized
    private fun offer(context: Context, session: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRequest < 1_000L) return
        lastRequest = now
        trim(now)
        if (lastSession != session) {
            lastSession = session
            acknowledged.clear()
            offerInFlight = false
        }
        if (offerInFlight && now - offerCreated < 10_000L) return
        val snapshot = items.filter { (key, item) -> (acknowledged[key] ?: 0L) < item.sequence }
        if (snapshot.isEmpty() && requestListener == null) return
        val claimed = AtomicBoolean(false)
        val offer = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != CaptureWire.CODE) return super.onTransact(code, data, reply, flags)
                return runCatching {
                    data.enforceInterface(CaptureWire.DESCRIPTOR)
                    // Only the actual installed manager UID may retrieve observations.
                    val caller = Binder.getCallingUid()
                    if (RuntimeProtocol.PACKAGE !in context.packageManager.getPackagesForUid(caller).orEmpty()) {
                        return@runCatching false
                    }
                    val sink = data.readStrongBinder() ?: return@runCatching false
                    if (SystemClock.elapsedRealtime() - now > 10_000L) return@runCatching false
                    if (!claimed.compareAndSet(false, true)) return@runCatching false
                    val queued = HookTaskScheduler.scan {
                        val delivered = linkedMapOf<String, Long>()
                        try {
                            runCatching { requestListener?.invoke() }
                            snapshot.forEach { (key, item) ->
                                if (CaptureWire.deliver(sink) { p ->
                                    p.writeString(session)
                                    p.writeString(item.method)
                                    p.writeBundle(item.payload)
                                }) delivered[key] = item.sequence
                            }
                        } finally {
                            completeOffer(session, delivered)
                        }
                    }
                    if (!queued) completeOffer(session, emptyMap())
                    queued
                }.getOrDefault(false)
            }
        }
        runCatching {
            context.sendBroadcast(CaptureWire.intent(CaptureWire.OFFER)
                .setPackage(RuntimeProtocol.PACKAGE)
                .putExtras(Bundle().apply {
                    putString(CaptureWire.SESSION, session)
                    putBinder(CaptureWire.BINDER, offer)
                }))
            offerInFlight = true
            offerCreated = now
        }.onFailure { Log.w("ListCleaner.Capture", "MAILBOX_OFFER_FAILED", it) }
    }
}

/** Only registered while the manager is visible or a user-requested native preview is active. */
internal object ManagerCaptureInbox {
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var context: Context? = null
    @Volatile private var session = ""
    private var foreground = false
    private var previewUntil = 0L
    private val store = RuntimeCaptureStore()

    private val sink = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != CaptureWire.CODE) return super.onTransact(code, data, reply, flags)
            val accepted = runCatching {
                val uid = Binder.getCallingUid()
                val ctx = context ?: return@runCatching false
                // UID validation precedes payload parsing and disk access.
                if (!store.trustedPublisher(ctx, uid)) return@runCatching false
                data.enforceInterface(CaptureWire.DESCRIPTOR)
                if (data.readString() != session || session.isEmpty()) return@runCatching false
                val method = data.readString() ?: return@runCatching false
                val payload = data.readBundle(javaClass.classLoader) ?: return@runCatching false
                // A rejected/stale capture is terminal, not a transport failure.
                // Do not block newer observations behind an invalid older item.
                val result = store.accept(ctx, uid, method, payload)
                if (result?.getBoolean("retry", false) == true) return@runCatching false
                if (result?.getBoolean("accepted", false) != true)
                    Log.d("ListCleaner.Capture", "CAPTURE_DISCARDED method=$method")
                true
            }.onFailure { Log.w("ListCleaner.Capture", "INBOX_REJECTED", it) }.getOrDefault(false)
            reply?.writeInt(if (accepted) 1 else 0)
            return true
        }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (session.isEmpty() || intent.getStringExtra(CaptureWire.SESSION) != session) return
            val offer = intent.extras?.getBinder(CaptureWire.BINDER) ?: return
            CaptureWire.transact(offer) { it.writeStrongBinder(sink) }
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            val ctx = context ?: return
            if (!foreground && SystemClock.elapsedRealtime() >= previewUntil) {
                close()
                return
            }
            request(ctx)
            handler.postDelayed(this, 2_000L)
        }
    }

    fun start(value: Context) {
        foreground = true
        val ctx = value.applicationContext
        if (context == null) {
            runCatching {
                CaptureWire.register(ctx, receiver, CaptureWire.OFFER)
                context = ctx
                session = UUID.randomUUID().toString()
            }.onFailure { Log.w("ListCleaner.Capture", "INBOX_REGISTER_FAILED", it) }
        }
        handler.removeCallbacks(tick)
        tick.run()
    }

    fun holdForPreview(value: Context) {
        previewUntil = SystemClock.elapsedRealtime() + CaptureWire.MAX_AGE
        if (context == null) {
            start(value)
            foreground = false
        }
    }

    fun stop() {
        foreground = false
        if (SystemClock.elapsedRealtime() >= previewUntil) close()
    }

    private fun request(ctx: Context) {
        runCatching {
            ctx.sendBroadcast(CaptureWire.intent(CaptureWire.REQUEST)
                .putExtra(CaptureWire.SESSION, session))
        }.onFailure { Log.w("ListCleaner.Capture", "INBOX_REQUEST_FAILED", it) }
    }

    private fun close() {
        handler.removeCallbacks(tick)
        val ctx = context ?: return
        session = ""
        context = null
        previewUntil = 0L
        runCatching { ctx.unregisterReceiver(receiver) }
    }
}
