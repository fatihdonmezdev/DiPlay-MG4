package com.shilapi.xcertplay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import com.shilapi.xcertplay.airplay.CarPlayMediaButton
import com.shilapi.xcertplay.orchestration.CarPlayController

/**
 * Steering-wheel and other hardware media buttons for CarPlay.
 *
 * Android delivers media keys to a media session; BYD picks the session of the audio-focus
 * owner. Once CarPlay plays music, DiPlay holds audio focus and an active session until the
 * CarPlay session ends, so play also works after a pause. Keys go to the iPhone as CarPlay media
 * HID presses ([CarPlayMediaButton]).
 */
internal object CarPlayMediaKeys {
    private const val TAG = "DiPlay-MediaKeys"
    private const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS

    private val mainHandler = Handler(Looper.getMainLooper())
    private var controller: CarPlayController? = null
    private var session: MediaSession? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusHeld = false
    private var appContext: Context? = null
    private var hardkeyRegistered = false

    private const val ACTION_SAIC_HARDKEY = "com.saic.keyevent.hardkey.report"
    private const val EXTRA_HARDKEY_CODE = "android.intent.extra.hardkey.keycode"
    private const val EXTRA_HARDKEY_DOWN = "android.intent.extra.hardkey.down"
    private const val EXTRA_HARDKEY_LONG = "android.intent.extra.hardkey.longpress"
    private const val MG4_HARDKEY_RIGHT_NEXT = 300
    private const val MG4_HARDKEY_LEFT_PREV = 299
    private const val MG4_HARDKEY_PLAY_PAUSE = 301
    private const val PROP_CLUSTER_SWC_FOCUS = 0x21407b14
    private var clusterManager: Any? = null
    private var clusterGetProperty: java.lang.reflect.Method? = null
    private var carConnected = false

    private fun connectClusterFocus(context: Context) {
        if (carConnected) return
        runCatching {
            val carClass = Class.forName("android.car.Car")
            val createCar = carClass.getMethod("createCar", Context::class.java, android.content.ServiceConnection::class.java)
            var carInstance: Any? = null
            val connection = object : android.content.ServiceConnection {
                override fun onServiceConnected(name: android.content.ComponentName?, service: android.os.IBinder?) {
                    runCatching {
                        val getCarManager = carClass.getMethod("getCarManager", String::class.java)
                        val mgr = getCarManager.invoke(carInstance, "vendor_instrument_cluster")
                            ?: getCarManager.invoke(carInstance, "instrument_cluster")
                            ?: getCarManager.invoke(carInstance, "property")
                        if (mgr != null) {
                            clusterManager = mgr
                            clusterGetProperty = mgr.javaClass.getMethod(
                                "getProperty",
                                Class::class.java,
                                Int::class.javaPrimitiveType,
                                Int::class.javaPrimitiveType,
                            )
                            carConnected = true
                            Log.i(TAG, "Cluster focus manager connected: ${mgr.javaClass.simpleName}")
                        } else {
                            Log.w(TAG, "Cluster focus manager returned null")
                        }
                    }.onFailure { Log.w(TAG, "Cluster focus manager lookup failed", it) }
                }
                override fun onServiceDisconnected(name: android.content.ComponentName?) {
                    carConnected = false
                    clusterManager = null
                    clusterGetProperty = null
                }
            }
            carInstance = createCar.invoke(null, context.applicationContext, connection)
            carInstance?.javaClass?.getMethod("connect")?.invoke(carInstance)
        }.onFailure { Log.w(TAG, "Car.createCar failed", it) }
    }

    private fun isClusterSwcFocused(): Boolean = runCatching {
        val mgr = clusterManager ?: return false
        val method = clusterGetProperty ?: return false
        val holder = method.invoke(mgr, Integer::class.java, PROP_CLUSTER_SWC_FOCUS, 0) ?: return false
        val value = (holder as? Int)
            ?: (holder.javaClass.getMethod("getValue").invoke(holder) as? Int)
        Log.i(TAG, "Cluster focus prop 0x21407b14 = $value")
        value != null && value != 0
    }.onFailure { Log.w(TAG, "Cluster focus read failed", it) }.getOrDefault(false)

    private val hardkeyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_SAIC_HARDKEY) return
            val down = intent.getBooleanExtra(EXTRA_HARDKEY_DOWN, false)
            val longPress = intent.getBooleanExtra(EXTRA_HARDKEY_LONG, false)
            if (!down || longPress) return
            val code = intent.getIntExtra(EXTRA_HARDKEY_CODE, -1)
            if (code != MG4_HARDKEY_RIGHT_NEXT && code != MG4_HARDKEY_LEFT_PREV && code != MG4_HARDKEY_PLAY_PAUSE) return
            if (isClusterSwcFocused()) {
                Log.i(TAG, "MG4 hardkey $code ignored (cluster focused)")
                return
            }
            when (code) {
                MG4_HARDKEY_RIGHT_NEXT -> send(CarPlayMediaButton.NEXT, "mg4_hardkey_300")
                MG4_HARDKEY_LEFT_PREV -> send(CarPlayMediaButton.PREVIOUS, "mg4_hardkey_299")
                MG4_HARDKEY_PLAY_PAUSE -> send(CarPlayMediaButton.PLAY_PAUSE, "mg4_hardkey_301")
            }
        }
    }

    @Synchronized
    fun attach(context: Context, next: CarPlayController) {
        if (controller !== next) releaseLocked()
        appContext = context.applicationContext
        controller = next
        next.playbackListener = ::onIphonePlaying
        if (!hardkeyRegistered) {
            runCatching {
                appContext?.registerReceiver(hardkeyReceiver, IntentFilter(ACTION_SAIC_HARDKEY))
                hardkeyRegistered = true
                Log.i(TAG, "MG4 hardkey receiver registered for $ACTION_SAIC_HARDKEY")
            }.onFailure { Log.w(TAG, "Failed to register MG4 hardkey receiver", it) }
        }
        connectClusterFocus(context)
        Log.i(TAG, "Android ${Build.VERSION.SDK_INT}: MediaSession and audio focus enabled")
    }

    /** Ends key handling for [expected]; a newer controller's state is left alone. */
    @Synchronized
    fun detach(expected: CarPlayController?) {
        if (expected == null || controller !== expected) return
        expected.playbackListener = null
        controller = null
        releaseLocked()
    }

    /** Called when CarPlay music starts or stops; may run on any thread. */
    fun onMediaAudioChanged(active: Boolean) {
        mainHandler.post { synchronized(this) { updateLocked(active) } }
    }

    /** The iPhone started or stopped playing; may run on any thread. */
    fun onIphonePlaying(playing: Boolean) {
        if (playing) mainHandler.post { synchronized(this) { regainFocusLocked() } }
    }

    // Another car app (its own Spotify, the radio) took audio focus and with it the steering-wheel
    // keys. When CarPlay starts playing again it becomes the car's media source again, as any player
    // would; only the start counts, so a car source picked while the iPhone plays on is not undone.
    private fun regainFocusLocked() {
        val request = focusRequest ?: return
        if (focusHeld) return
        val audio = appContext?.getSystemService(AudioManager::class.java) ?: return
        focusHeld = audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        Log.i(TAG, "audio focus regained=$focusHeld")
    }

    private fun updateLocked(active: Boolean) {
        val context = appContext ?: return
        if (controller == null) return
        if (active && session == null) start(context) else if (active) regainFocusLocked()
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(ACTIONS)
                .setState(if (active) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
    }

    private fun start(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener({ change ->
                Log.i(TAG, "audio focus change=$change")
                if (change == AudioManager.AUDIOFOCUS_LOSS) synchronized(this) { focusHeld = false }
            }, mainHandler)
            .build()
        focusHeld = audio?.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focusRequest = request
        session = MediaSession(context, "DiPlay CarPlay").apply {
            setCallback(callback, mainHandler)
            isActive = true
        }
        Log.i(TAG, "media keys active focusGranted=$focusHeld")
    }

    private fun releaseLocked() {
        session?.let {
            it.isActive = false
            it.release()
        }
        session = null
        focusRequest?.let { request -> appContext?.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(request) }
        focusRequest = null
        focusHeld = false
        if (hardkeyRegistered) {
            runCatching { appContext?.unregisterReceiver(hardkeyReceiver) }
            hardkeyRegistered = false
        }
    }

    private fun send(index: Int, source: String) {
        // While the car's video player is on screen the wheel drives it: a CarPlay play/pause would
        // make the iPhone end the video session.
        if (CarPlayVideo.onMediaKey(index)) {
            Log.i(TAG, "media key $source -> car video player $index")
            return
        }
        val sent = synchronized(this) { controller }?.sendMediaButton(index) ?: false
        Log.i(TAG, "media key $source -> CarPlay $index sent=$sent")
    }

    private val callback = CarPlayMediaCallback(::send)
}

/**
 * Media-session input → CarPlay presses. Hardware keys arrive as button events and keep the toggle;
 * media controllers (not hardware keys) call [onPlay] and [onPause] with an explicit intent.
 */
internal class CarPlayMediaCallback(private val send: (index: Int, source: String) -> Unit) : MediaSession.Callback() {
    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
        @Suppress("DEPRECATION")
        val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
        val index = CarPlayMediaButton.forKeyCode(event.keyCode) ?: return super.onMediaButtonEvent(mediaButtonIntent)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            send(index, KeyEvent.keyCodeToString(event.keyCode))
        }
        return true
    }

    override fun onPlay() = send(CarPlayMediaButton.PLAY, "play")
    override fun onPause() = send(CarPlayMediaButton.PAUSE, "pause")
    override fun onSkipToNext() = send(CarPlayMediaButton.NEXT, "next")
    override fun onSkipToPrevious() = send(CarPlayMediaButton.PREVIOUS, "previous")
}
