package com.togetherscreen.app

import android.Manifest
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Rational
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.togetherscreen.app.databinding.ActivityMainBinding
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.VideoTrack
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(),
    SignalingClient.Listener,
    WebRtcManager.Listener,
    ScreenShareService.OverlayActionListener {

    private enum class PendingAction { NONE, CREATE_ROOM, JOIN_ROOM }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var signaling: SignalingClient
    private lateinit var webRtc: WebRtcManager
    private lateinit var audioManager: AudioManager
    private lateinit var relayVideoHelper: RelayVideoHelper
    private lateinit var relayAudioBridge: RelayAudioBridge

    private val mainHandler = Handler(Looper.getMainLooper())
    private val relayDecodeExecutor = Executors.newSingleThreadExecutor()
    private val relayDecodeBusy = AtomicBoolean(false)
    private var lastRelayBitmap: Bitmap? = null

    private var pendingAction = PendingAction.NONE
    private var pendingJoinCode = ""
    private var currentRoomCode = ""
    private var partnerName = "Partner"
    private var isHost = false
    private var isPartnerConnected = false
    private var isLocalSharing = false
    private var isRemoteSharing = false
    private var isRelayActive = false
    private var hasReceivedRelayVideo = false
    private var isMicEnabled = true
    private var isSpeakerOn = true
    private var isSettingsExpanded = false
    private var isInPip = false
    private var toneGenerator: ToneGenerator? = null

    private val iceFallbackRunnable = Runnable {
        if (isPartnerConnected && !isRelayActive) {
            activateCloudRelay(notifyPartner = true)
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(45, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasAudioPermission()
        if (!micGranted) {
            setLobbyStatus("Microphone permission is needed for voice teaching.")
            pendingAction = PendingAction.NONE
            return@registerForActivityResult
        }
        proceedAfterPermissions()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            beginLocalScreenShare(result.data!!)
        } else {
            Toast.makeText(this, "Screen sharing permission cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        signaling = SignalingClient(this)
        webRtc = WebRtcManager(this, this)
        relayVideoHelper = RelayVideoHelper(
            queuedBytesProvider = { signaling.queuedBytes() },
            sendBinary = { packet -> signaling.sendBinary(packet) }
        )
        relayAudioBridge = RelayAudioBridge { packet -> signaling.sendBinary(packet) }
        ScreenShareService.onStopOrClearListener = this

        try {
            toneGenerator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60)
        } catch (_: Exception) {
        }

        webRtc.attachRemoteRenderer(binding.remoteVideoView, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                runOnUiThread {
                    if (!isLocalSharing && isPartnerConnected) {
                        isRemoteSharing = true
                        hasReceivedRelayVideo = false
                        updateStageUi()
                    }
                }
            }

            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                runOnUiThread {
                    val effectiveW = if (rotation == 90 || rotation == 270) videoHeight else videoWidth
                    val effectiveH = if (rotation == 90 || rotation == 270) videoWidth else videoHeight
                    binding.teachingCanvas.setRemoteVideoSize(effectiveW, effectiveH)
                    binding.remoteVideoView.requestLayout()
                }
            }
        })

        setupLobbyUi()
        setupSessionUi()
        showLobbyView()
    }

    private fun setupLobbyUi() {
        binding.etName.setText(prefs.userName)
        binding.etServerUrl.setText(prefs.serverUrl)
        binding.etTurnUrl.setText(prefs.turnUrl)
        binding.etTurnUser.setText(prefs.turnUser)
        binding.etTurnPass.setText(prefs.turnPass)

        binding.btnToggleSettings.setOnClickListener {
            isSettingsExpanded = !isSettingsExpanded
            binding.settingsBody.visibility = if (isSettingsExpanded) View.VISIBLE else View.GONE
            binding.tvSettingsToggle.text = if (isSettingsExpanded) "Hide ▲" else "Show ▼"
        }

        binding.btnSaveTestServer.setOnClickListener {
            saveFormPrefs()
            testServerHealth(prefs.serverUrl)
        }

        binding.btnCreateRoom.setOnClickListener {
            saveFormPrefs()
            pendingAction = PendingAction.CREATE_ROOM
            ensurePermissionsAndConnect()
        }

        binding.btnJoinRoom.setOnClickListener {
            saveFormPrefs()
            val code = binding.etRoomCode.text?.toString()?.trim().orEmpty()
            if (!code.matches(Regex("^\\d{6}$"))) {
                setLobbyStatus("Please enter a 6-digit room code.")
                return@setOnClickListener
            }
            pendingJoinCode = code
            pendingAction = PendingAction.JOIN_ROOM
            ensurePermissionsAndConnect()
        }
    }

    private fun setupSessionUi() {
        binding.tvRoomCodeBadge.setOnClickListener {
            if (currentRoomCode.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Room Code", currentRoomCode))
                Toast.makeText(this, "Copied room code $currentRoomCode", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnShareCode.setOnClickListener {
            if (currentRoomCode.isNotEmpty()) {
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(
                        Intent.EXTRA_TEXT,
                        "Join my TogetherScreen teaching room! Open TogetherScreen and enter code: $currentRoomCode"
                    )
                }
                startActivity(Intent.createChooser(shareIntent, "Send Room Code"))
            }
        }

        binding.teachingCanvas.touchListener = object : TeachingOverlayView.TeachingTouchListener {
            override fun onDrawPoint(phase: String, normX: Float, normY: Float) {
                signaling.send(JSONObject().apply {
                    put("type", "draw-stroke")
                    put("phase", phase)
                    put("x", normX.toDouble())
                    put("y", normY.toDouble())
                })
            }

            override fun onTapPulse(normX: Float, normY: Float) {
                signaling.send(JSONObject().apply {
                    put("type", "tap-pulse")
                    put("x", normX.toDouble())
                    put("y", normY.toDouble())
                })
            }
        }

        binding.btnClearDrawings.setOnClickListener {
            binding.teachingCanvas.clearAll()
            binding.localPipCanvas.clearAll()
            signaling.send(JSONObject().apply { put("type", "clear-drawings") })
        }

        binding.btnToggleShare.setOnClickListener {
            if (!isPartnerConnected) {
                Toast.makeText(this, "Wait for your partner to join first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (isLocalSharing) {
                stopLocalScreenShare()
            } else {
                val projectionManager =
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
            }
        }

        binding.btnToggleMic.setOnClickListener {
            isMicEnabled = !isMicEnabled
            webRtc.setMicEnabled(isMicEnabled && !isRelayActive)
            relayAudioBridge.micEnabled = isMicEnabled
            updateAudioButtons()
        }

        binding.btnToggleSpeaker.setOnClickListener {
            isSpeakerOn = !isSpeakerOn
            applyAudioRouting()
            updateAudioButtons()
        }

        binding.btnEnterPip.setOnClickListener {
            enterPipModeIfSupported()
        }

        binding.btnEnableOverlayBanner.setOnClickListener {
            showOverlayPermissionGuide()
        }

        binding.btnLeaveRoom.setOnClickListener {
            leaveSession()
        }
    }

    private fun activateCloudRelay(notifyPartner: Boolean) {
        if (isRelayActive) return
        mainHandler.removeCallbacks(iceFallbackRunnable)
        isRelayActive = true
        webRtc.setMicEnabled(false)
        webRtc.setRelayVideoSink(relayVideoHelper)
        relayVideoHelper.enabled = true
        relayAudioBridge.micEnabled = isMicEnabled
        relayAudioBridge.start()

        if (notifyPartner) {
            signaling.send(JSONObject().apply {
                put("type", "relay-mode")
                put("active", true)
            })
        }

        if (isPartnerConnected) {
            binding.tvSessionStatus.text = "$partnerName • Live (Cloud Relay)"
        }
        updateStageUi()
    }

    private fun deactivateCloudRelay() {
        mainHandler.removeCallbacks(iceFallbackRunnable)
        if (!isRelayActive) return
        isRelayActive = false
        hasReceivedRelayVideo = false
        relayVideoHelper.enabled = false
        webRtc.setRelayVideoSink(null)
        relayAudioBridge.stop()
        webRtc.setMicEnabled(isMicEnabled)
        clearRelayImage()
    }

    private fun clearRelayImage() {
        binding.relayVideoView.setImageDrawable(null)
        lastRelayBitmap = null
    }

    private fun showOverlayPermissionGuide() {
        if (Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Full-screen floating overlay is already active!", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Optional: Floating Pointer Over Apps")
            .setMessage(
                "You do NOT need this permission — Mini Pointer Window (PiP) and voice already work without it.\n\n" +
                    "If you still want red circles to float directly over WhatsApp/Settings on Android 13+:\n" +
                    "1. Tap 'App Info' below\n" +
                    "2. Tap the 3 dots (⋮) at top-right → Allow restricted settings\n" +
                    "3. Then tap 'Overlay Settings' and enable Display over other apps."
            )
            .setPositiveButton("Overlay Settings") { _, _ ->
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            .setNeutralButton("App Info (⋮)") { _, _ ->
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            .setNegativeButton("Use PiP Instead", null)
            .show()
    }

    private fun enterPipModeIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            val aspect = Rational(9, 16)
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(aspect)
                .build()
            enterPictureInPictureMode(params)
        } else {
            Toast.makeText(this, "Picture-in-Picture is not supported on this phone", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if ((isLocalSharing && !Settings.canDrawOverlays(this)) || isRemoteSharing) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
            ) {
                enterPipModeIfSupported()
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        isInPip = isInPictureInPictureMode
        updateStageUi()
    }

    override fun onResume() {
        super.onResume()
        if (isLocalSharing) {
            ScreenShareService.instance?.showOverlayIfPermitted()
            updateStageUi()
        }
    }

    private fun saveFormPrefs() {
        prefs.userName = binding.etName.text?.toString().orEmpty()
        prefs.serverUrl = binding.etServerUrl.text?.toString().orEmpty()
        prefs.turnUrl = binding.etTurnUrl.text?.toString().orEmpty()
        prefs.turnUser = binding.etTurnUser.text?.toString().orEmpty()
        prefs.turnPass = binding.etTurnPass.text?.toString().orEmpty()
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissionsAndConnect() {
        val needed = mutableListOf<String>()
        if (!hasAudioPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            proceedAfterPermissions()
        }
    }

    private fun proceedAfterPermissions() {
        setLobbyStatus("Connecting to server (may take ~30s on first wake-up)...")
        binding.btnCreateRoom.isEnabled = false
        binding.btnJoinRoom.isEnabled = false
        signaling.connect(prefs.serverUrl)
    }

    private fun testServerHealth(rawUrl: String) {
        setLobbyStatus("Testing server connection...")
        val healthUrl = SignalingClient.toHealthUrl(rawUrl)
        Thread {
            try {
                val req = Request.Builder().url(healthUrl).build()
                httpClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    runOnUiThread {
                        if (resp.isSuccessful) {
                            setLobbyStatus("Server reachable! ($body)")
                        } else {
                            setLobbyStatus("Server returned HTTP ${resp.code}")
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setLobbyStatus("Cannot reach server: ${e.message}")
                }
            }
        }.start()
    }

    private fun setLobbyStatus(text: String) {
        binding.tvLobbyStatus.text = text
    }

    private fun showLobbyView() {
        binding.lobbyContainer.visibility = View.VISIBLE
        binding.sessionContainer.visibility = View.GONE
        binding.btnCreateRoom.isEnabled = true
        binding.btnJoinRoom.isEnabled = true
    }

    private fun showSessionView() {
        binding.lobbyContainer.visibility = View.GONE
        binding.sessionContainer.visibility = View.VISIBLE
        binding.tvRoomCodeBadge.text = "Room $currentRoomCode"
        updateAudioButtons()
        updateStageUi()
    }

    private fun startForegroundCallService() {
        val intent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_START_CALL
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun beginLocalScreenShare(permissionData: Intent) {
        ScreenShareService.onForegroundProjectionReady = {
            val started = webRtc.startScreenShare(permissionData)
            if (started) {
                isLocalSharing = true
                isRemoteSharing = false
                hasReceivedRelayVideo = false
                webRtc.clearRemoteVideoView()
                clearRelayImage()
                binding.teachingCanvas.clearAll()
                binding.localPipCanvas.clearAll()
                if (isRelayActive) {
                    webRtc.setRelayVideoSink(relayVideoHelper)
                    relayVideoHelper.enabled = true
                }
                signaling.send(JSONObject().apply {
                    put("type", "share-state")
                    put("sharing", true)
                })
                updateStageUi()
            } else {
                val revertIntent = Intent(this, ScreenShareService::class.java).apply {
                    action = ScreenShareService.ACTION_STOP_SCREEN_SHARE
                }
                startService(revertIntent)
            }
        }

        val svcIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_START_SCREEN_SHARE
        }
        ContextCompat.startForegroundService(this, svcIntent)
    }

    private fun stopLocalScreenShare() {
        ScreenShareService.onForegroundProjectionReady = null
        if (!isLocalSharing) return
        isLocalSharing = false
        webRtc.stopScreenShare()

        val svcIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_STOP_SCREEN_SHARE
        }
        startService(svcIntent)

        signaling.send(JSONObject().apply {
            put("type", "share-state")
            put("sharing", false)
        })
        updateStageUi()
    }

    private fun leaveSession() {
        stopLocalScreenShare()
        deactivateCloudRelay()
        signaling.sendLeaveRoom()
        signaling.disconnect()
        webRtc.closeSession()

        val stopIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_STOP_ALL
        }
        startService(stopIntent)

        restoreAudioRouting()
        currentRoomCode = ""
        isPartnerConnected = false
        isLocalSharing = false
        isRemoteSharing = false
        hasReceivedRelayVideo = false
        pendingAction = PendingAction.NONE
        showLobbyView()
        setLobbyStatus("Left the room.")
    }

    private fun applyAudioRouting() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = isSpeakerOn
    }

    private fun restoreAudioRouting() {
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = false
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    private fun updateAudioButtons() {
        binding.btnToggleMic.text = if (isMicEnabled) "Mic On" else "Muted"
        binding.btnToggleMic.setIconResource(
            if (isMicEnabled) R.drawable.ic_mic else R.drawable.ic_mic_off
        )
        binding.btnToggleSpeaker.text = if (isSpeakerOn) "Spkr On" else "Ear"
    }

    private fun updateStageUi() {
        binding.sessionTopBar.visibility = if (isInPip) View.GONE else View.VISIBLE
        binding.sessionBottomBar.visibility = if (isInPip) View.GONE else View.VISIBLE
        binding.btnToggleShare.text = if (isLocalSharing) "Stop Share" else "Share Screen"
        binding.btnToggleShare.isEnabled = isPartnerConnected

        when {
            isLocalSharing -> {
                binding.remoteVideoView.visibility = View.INVISIBLE
                binding.relayVideoView.visibility = View.GONE
                binding.teachingCanvas.visibility = View.GONE
                binding.teachingCanvas.interactionEnabled = false
                binding.drawToolbar.visibility = View.GONE
                binding.idleStageCard.visibility = View.GONE
                binding.localSharingCard.visibility = View.VISIBLE
                binding.localSharingContent.visibility = if (isInPip) View.GONE else View.VISIBLE
                binding.btnEnableOverlayBanner.visibility =
                    if (Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
            }
            isRemoteSharing -> {
                val showRelayImg = isRelayActive || hasReceivedRelayVideo
                binding.remoteVideoView.visibility = if (showRelayImg) View.INVISIBLE else View.VISIBLE
                binding.relayVideoView.visibility = if (showRelayImg) View.VISIBLE else View.GONE
                if (!showRelayImg) binding.remoteVideoView.requestLayout()
                binding.teachingCanvas.visibility = View.VISIBLE
                binding.teachingCanvas.interactionEnabled = !isInPip
                binding.drawToolbar.visibility = if (isInPip) View.GONE else View.VISIBLE
                binding.idleStageCard.visibility = View.GONE
                binding.localSharingCard.visibility = View.GONE
            }
            else -> {
                binding.remoteVideoView.visibility = View.INVISIBLE
                binding.relayVideoView.visibility = View.GONE
                binding.teachingCanvas.visibility = View.GONE
                binding.teachingCanvas.interactionEnabled = false
                binding.drawToolbar.visibility = View.GONE
                binding.localSharingCard.visibility = View.GONE
                binding.idleStageCard.visibility = View.VISIBLE
                binding.tvIdleTitle.text = if (isPartnerConnected) {
                    "Connected with $partnerName"
                } else {
                    "Waiting for Partner..."
                }
                binding.tvIdleHint.text = if (isPartnerConnected) {
                    "Voice audio is live. Tap Share Screen below to show your phone, or wait for $partnerName to share theirs."
                } else {
                    "Tap Invite above to send code $currentRoomCode to your partner."
                }
            }
        }
    }

    // --- SignalingClient.Listener ---

    override fun onConnected() {
        when (pendingAction) {
            PendingAction.CREATE_ROOM -> signaling.sendCreateRoom(prefs.userName)
            PendingAction.JOIN_ROOM -> signaling.sendJoinRoom(pendingJoinCode, prefs.userName)
            PendingAction.NONE -> {}
        }
    }

    override fun onDisconnected(reason: String) {
        if (currentRoomCode.isNotEmpty()) {
            binding.tvSessionStatus.text = "Disconnected ($reason)"
        } else {
            binding.btnCreateRoom.isEnabled = true
            binding.btnJoinRoom.isEnabled = true
            setLobbyStatus("Disconnected: $reason")
        }
    }

    override fun onConnectionError(message: String) {
        binding.btnCreateRoom.isEnabled = true
        binding.btnJoinRoom.isEnabled = true
        pendingAction = PendingAction.NONE
        if (currentRoomCode.isNotEmpty()) {
            binding.tvSessionStatus.text = "Network error: $message"
        } else {
            setLobbyStatus("Connection failed: $message")
        }
    }

    override fun onMessage(json: JSONObject) {
        when (json.optString("type")) {
            "room-created" -> {
                pendingAction = PendingAction.NONE
                currentRoomCode = json.optString("roomCode")
                isHost = true
                isPartnerConnected = false
                binding.tvSessionStatus.text = "Waiting for partner..."
                showSessionView()
                startForegroundCallService()
            }
            "room-joined" -> {
                pendingAction = PendingAction.NONE
                currentRoomCode = json.optString("roomCode")
                partnerName = json.optString("partnerName", "Partner").ifBlank { "Partner" }
                isHost = false
                isPartnerConnected = true
                binding.tvSessionStatus.text = "$partnerName • Connecting media..."
                showSessionView()
                startForegroundCallService()
                applyAudioRouting()
                webRtc.startSession(
                    isHost = false,
                    turnUrl = prefs.turnUrl,
                    turnUser = prefs.turnUser,
                    turnPass = prefs.turnPass
                )
                mainHandler.removeCallbacks(iceFallbackRunnable)
                mainHandler.postDelayed(iceFallbackRunnable, 7000)
            }
            "peer-joined" -> {
                partnerName = json.optString("partnerName", "Partner").ifBlank { "Partner" }
                isPartnerConnected = true
                binding.tvSessionStatus.text = "$partnerName • Connecting media..."
                applyAudioRouting()
                webRtc.startSession(
                    isHost = true,
                    turnUrl = prefs.turnUrl,
                    turnUser = prefs.turnUser,
                    turnPass = prefs.turnPass
                )
                mainHandler.removeCallbacks(iceFallbackRunnable)
                mainHandler.postDelayed(iceFallbackRunnable, 7000)
                updateStageUi()
            }
            "peer-left" -> {
                isPartnerConnected = false
                isRemoteSharing = false
                hasReceivedRelayVideo = false
                stopLocalScreenShare()
                deactivateCloudRelay()
                webRtc.closeSession()
                binding.tvSessionStatus.text = "$partnerName left the room"
                updateStageUi()
            }
            "offer" -> {
                webRtc.handleRemoteOffer(json.optString("sdp"))
            }
            "answer" -> {
                webRtc.handleRemoteAnswer(json.optString("sdp"))
            }
            "ice-candidate" -> {
                webRtc.handleRemoteIceCandidate(
                    json.optString("sdpMid"),
                    json.optInt("sdpMLineIndex"),
                    json.optString("candidate")
                )
            }
            "relay-mode" -> {
                if (json.optBoolean("active", false)) {
                    activateCloudRelay(notifyPartner = false)
                }
            }
            "share-state" -> {
                val sharing = json.optBoolean("sharing", false)
                if (sharing) {
                    if (isLocalSharing) {
                        stopLocalScreenShare()
                    }
                    isRemoteSharing = true
                    binding.teachingCanvas.clearAll()
                    binding.localPipCanvas.clearAll()
                    binding.tvSessionStatus.text = "Viewing $partnerName's screen"
                } else {
                    isRemoteSharing = false
                    hasReceivedRelayVideo = false
                    webRtc.clearRemoteVideoView()
                    clearRelayImage()
                    binding.teachingCanvas.clearAll()
                    binding.localPipCanvas.clearAll()
                    binding.tvSessionStatus.text = if (isRelayActive) {
                        "$partnerName • Live (Cloud Relay)"
                    } else {
                        "Connected with $partnerName"
                    }
                }
                updateStageUi()
            }
            "draw-stroke" -> {
                val phase = json.optString("phase")
                val x = json.optDouble("x", 0.0).toFloat()
                val y = json.optDouble("y", 0.0).toFloat()
                binding.teachingCanvas.addRemoteDrawPoint(phase, x, y)
                binding.localPipCanvas.addRemoteDrawPoint(phase, x, y)
                ScreenShareService.instance?.onRemoteDrawPoint(phase, x, y)
            }
            "tap-pulse" -> {
                val x = json.optDouble("x", 0.0).toFloat()
                val y = json.optDouble("y", 0.0).toFloat()
                binding.teachingCanvas.addTapPulse(x, y)
                binding.localPipCanvas.addTapPulse(x, y)
                ScreenShareService.instance?.onRemoteTapPulse(x, y)
                if (isLocalSharing) {
                    try {
                        toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                    } catch (_: Exception) {
                    }
                }
            }
            "clear-drawings" -> {
                binding.teachingCanvas.clearAll()
                binding.localPipCanvas.clearAll()
                ScreenShareService.instance?.onClearDrawings()
            }
            "error" -> {
                val msg = json.optString("message", "Unknown server error")
                binding.btnCreateRoom.isEnabled = true
                binding.btnJoinRoom.isEnabled = true
                pendingAction = PendingAction.NONE
                if (currentRoomCode.isEmpty()) {
                    setLobbyStatus(msg)
                } else {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onBinaryMessage(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        when (bytes[0]) {
            RelayVideoHelper.FRAME_TYPE_VIDEO -> {
                if (!relayDecodeBusy.compareAndSet(false, true)) return
                relayDecodeExecutor.execute {
                    try {
                        val bmp = RelayVideoHelper.decodeFrame(bytes) ?: return@execute
                        mainHandler.post {
                            if (isLocalSharing || !isPartnerConnected) {
                                return@post
                            }
                            if (!isRelayActive) {
                                activateCloudRelay(notifyPartner = false)
                            }
                            lastRelayBitmap = bmp
                            binding.relayVideoView.setImageBitmap(bmp)
                            binding.teachingCanvas.setRemoteVideoSize(bmp.width, bmp.height)
                            hasReceivedRelayVideo = true
                            if (!isRemoteSharing) {
                                isRemoteSharing = true
                            }
                            updateStageUi()
                        }
                    } finally {
                        relayDecodeBusy.set(false)
                    }
                }
            }
            RelayAudioBridge.FRAME_TYPE_AUDIO -> {
                if (!isRelayActive && isPartnerConnected) {
                    mainHandler.post { activateCloudRelay(notifyPartner = false) }
                }
                relayAudioBridge.feedIncomingAudio(bytes)
            }
        }
    }

    // --- WebRtcManager.Listener ---

    override fun onSignalMessage(json: JSONObject) {
        signaling.send(json)
    }

    override fun onIceConnectionStateChanged(state: PeerConnection.IceConnectionState) {
        when (state) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED -> {
                mainHandler.removeCallbacks(iceFallbackRunnable)
                if (isRelayActive) {
                    deactivateCloudRelay()
                    updateStageUi()
                }
                if (isPartnerConnected) {
                    binding.tvSessionStatus.text = "$partnerName • Live (Direct)"
                }
            }
            PeerConnection.IceConnectionState.CHECKING -> {
                if (isPartnerConnected && !isRelayActive) {
                    binding.tvSessionStatus.text = "$partnerName • Connecting video..."
                }
            }
            PeerConnection.IceConnectionState.FAILED -> {
                if (isPartnerConnected && !isRelayActive) {
                    activateCloudRelay(notifyPartner = true)
                }
            }
            PeerConnection.IceConnectionState.DISCONNECTED -> {
                if (isPartnerConnected && !isRelayActive) {
                    binding.tvSessionStatus.text = "$partnerName • Switching to Cloud Relay..."
                    mainHandler.postDelayed(iceFallbackRunnable, 2500)
                }
            }
            else -> {}
        }
    }

    override fun onRemoteVideoTrack(track: VideoTrack?) {
        // Stage transitions on share-state and onFirstFrameRendered
    }

    override fun onScreenShareStoppedBySystem() {
        if (isLocalSharing) {
            isLocalSharing = false
            val svcIntent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_STOP_SCREEN_SHARE
            }
            startService(svcIntent)
            signaling.send(JSONObject().apply {
                put("type", "share-state")
                put("sharing", false)
            })
            updateStageUi()
        }
    }

    override fun onWebRtcError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    // --- ScreenShareService.OverlayActionListener ---

    override fun onOverlayStopShareRequested() {
        runOnUiThread { stopLocalScreenShare() }
    }

    override fun onOverlayClearRequested() {
        runOnUiThread {
            binding.teachingCanvas.clearAll()
            binding.localPipCanvas.clearAll()
            signaling.send(JSONObject().apply { put("type", "clear-drawings") })
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(iceFallbackRunnable)
        ScreenShareService.onStopOrClearListener = null
        ScreenShareService.onForegroundProjectionReady = null
        relayVideoHelper.shutdown()
        relayAudioBridge.stop()
        relayDecodeExecutor.shutdownNow()
        clearRelayImage()
        toneGenerator?.release()
        toneGenerator = null
        signaling.disconnect()
        webRtc.dispose()
        restoreAudioRouting()
        super.onDestroy()
    }
}
