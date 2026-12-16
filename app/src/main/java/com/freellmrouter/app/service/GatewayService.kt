package com.freellmrouter.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.freellmrouter.app.MainActivity
import com.freellmrouter.app.data.crypto.AndroidKeyStoreCipher
import com.freellmrouter.app.data.db.RouterDbHelper
import com.freellmrouter.app.data.db.RouterRepository
import com.freellmrouter.app.data.provider.AudioResult
import com.freellmrouter.app.data.provider.MediaAdapters
import com.freellmrouter.app.data.provider.ProviderRegistry
import com.freellmrouter.app.domain.pipeline.ResponseCache
import com.freellmrouter.app.domain.router.CandidateSelector
import com.freellmrouter.app.domain.router.CooldownManager
import com.freellmrouter.app.domain.router.FusionOrchestrator
import com.freellmrouter.app.domain.router.LocalTtsSynthesizer
import com.freellmrouter.app.domain.router.RateLedger
import com.freellmrouter.app.domain.router.RepositoryCooldownStore
import com.freellmrouter.app.domain.router.RepositoryDataSource
import com.freellmrouter.app.domain.router.RepositoryLedgerStore
import com.freellmrouter.app.domain.router.RouterEngine
import com.freellmrouter.app.domain.router.StickySessionStore
import com.freellmrouter.app.server.GatewayServer
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface ServerState {
    data object Stopped : ServerState
    data class Running(val host: String, val port: Int, val displayUrl: String, val lanIp: String?) : ServerState
    data class Error(val message: String) : ServerState
}

object FreeLlmAppContainer {
    @Volatile
    private var instance: AppComponents? = null

    data class AppComponents(
        val repository: RouterRepository,
        val ledger: RateLedger,
        val cooldowns: CooldownManager,
        val selector: CandidateSelector,
        val registry: ProviderRegistry,
        val engine: RouterEngine,
        val gatewayServer: GatewayServer
    )

    fun get(context: Context): AppComponents {
        return instance ?: synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }
    }

    private fun build(ctx: Context): AppComponents {
        val cipher = AndroidKeyStoreCipher()
        val dbHelper = RouterDbHelper(ctx, cipher)
        val repo = RouterRepository(dbHelper, cipher)
        val dataSource = RepositoryDataSource(repo)
        val ledger = RateLedger(store = RepositoryLedgerStore(repo))
        val cooldowns = CooldownManager(store = RepositoryCooldownStore(repo))
        val sticky = StickySessionStore()
        val selector = CandidateSelector(ledger, cooldowns, sticky)
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        val registry = ProviderRegistry(okHttp)
        val media = MediaAdapters(okHttp)
        val cache = ResponseCache()
        val fusion = FusionOrchestrator(selector, ledger, cooldowns, registry, dataSource)
        val localTts = AndroidLocalTtsSynthesizer(ctx)
        val engine = RouterEngine(dataSource, selector, ledger, cooldowns, registry, media, cache, fusion, sticky, localTts)
        val server = GatewayServer(engine, dataSource, selector)
        return AppComponents(repo, ledger, cooldowns, selector, registry, engine, server)
    }
}

private class AndroidLocalTtsSynthesizer(private val context: Context) : LocalTtsSynthesizer {
    override suspend fun synthesizeWav(text: String): AudioResult {
        val initDeferred = CompletableDeferred<Int>()
        lateinit var tts: TextToSpeech
        tts = TextToSpeech(context.applicationContext) { status ->
            initDeferred.complete(status)
        }
        val status = initDeferred.await()
        if (status != TextToSpeech.SUCCESS) {
            tts.shutdown()
            error("Android TTS initialization failed ($status)")
        }
        tts.language = Locale.US
        val outFile = File(context.cacheDir, "tts_${UUID.randomUUID()}.wav")
        val utteranceId = UUID.randomUUID().toString()
        return try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    tts.stop()
                    tts.shutdown()
                    outFile.delete()
                }
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id == utteranceId && !cont.isCancelled) {
                            val bytes = runCatching { outFile.readBytes() }.getOrDefault(ByteArray(0))
                            tts.shutdown()
                            outFile.delete()
                            cont.resume(AudioResult(bytes, "audio/wav", "local/android-tts"))
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        if (id == utteranceId && !cont.isCancelled) {
                            tts.shutdown()
                            outFile.delete()
                            cont.resumeWithException(IllegalStateException("Android TTS synthesis error"))
                        }
                    }
                })
                val rc = tts.synthesizeToFile(text, Bundle(), outFile, utteranceId)
                if (rc != TextToSpeech.SUCCESS && !cont.isCancelled) {
                    tts.shutdown()
                    outFile.delete()
                    cont.resumeWithException(IllegalStateException("TTS synthesizeToFile failed ($rc)"))
                }
            }
        } catch (t: Throwable) {
            outFile.delete()
            runCatching { tts.shutdown() }
            throw t
        }
    }
}

class GatewayService : Service() {
    private var embedded: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopGateway()
            stopSelf()
            return START_NOT_STICKY
        }

        val host = intent?.getStringExtra(EXTRA_HOST) ?: "127.0.0.1"
        val port = intent?.getIntExtra(EXTRA_PORT, 3001) ?: 3001
        val keepAwake = intent?.getBooleanExtra(EXTRA_WAKE_LOCK, true) ?: true

        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Starting gateway on $host:$port…"))

        stopGateway()
        val lanIp = findLanIpv4()
        if (host == "0.0.0.0" && lanIp == null) {
            _state.value = ServerState.Error("LAN mode enabled, but no Wi-Fi/LAN IPv4 address was detected.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val components = FreeLlmAppContainer.get(this)
        val res = components.gatewayServer.startEmbedded(host, port)
        res.onSuccess { server ->
            embedded = server
            if (keepAwake) acquireLocks()
            val shownHost = if (host == "0.0.0.0") (lanIp ?: "127.0.0.1") else host
            val url = "http://$shownHost:$port/v1"
            _state.value = ServerState.Running(host, port, url, lanIp)
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification("Serving $url"))
        }.onFailure { err ->
            _state.value = ServerState.Error("Failed to bind $host:$port — ${err.message ?: "port busy"}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopGateway()
        super.onDestroy()
    }

    private fun stopGateway() {
        runCatching { embedded?.stop(200, 1000) }
        embedded = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        if (_state.value is ServerState.Running) {
            _state.value = ServerState.Stopped
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FreeLLMRouter::GatewayWakeLock").apply {
            acquire(12 * 60 * 60 * 1000L)
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "FreeLLMRouter::WifiLock").apply { acquire() }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "API Gateway Server", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, GatewayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("FreeLLMRouter API Server")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "freellmrouter_gateway"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.freellmrouter.app.STOP_GATEWAY"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_WAKE_LOCK = "wake_lock"

        private val _state = MutableStateFlow<ServerState>(ServerState.Stopped)
        val state: StateFlow<ServerState> = _state

        fun start(context: Context, host: String, port: Int, keepAwake: Boolean) {
            val intent = Intent(context, GatewayService::class.java)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_PORT, port)
                .putExtra(EXTRA_WAKE_LOCK, keepAwake)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, GatewayService::class.java).setAction(ACTION_STOP))
        }

        fun findLanIpv4(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
