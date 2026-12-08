package com.togetherscreen.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.togetherscreen.app.databinding.ActivityMainBinding
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.webrtc.PeerConnection
import org.webrtc.RendererCommon
import org.webrtc.VideoTrack
import java.util.concurrent.TimeUnit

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

    private var pendingAction = PendingAction.NONE
    private var pendingJoinCode = ""
    private var currentRoomCode = ""
    private var partnerName = "Partner"
    private var isHost = false
    private var isPartnerConnected = false
    private var isLocalSharing = false
    private var isRemoteSharing = false
    private var isMicEnabled = true
    private var isSpeakerOn = true
    private var isSettingsExpanded = false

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
        ScreenShareService.onStopOrClearListener = this

        webRtc.attachRemoteRenderer(binding.remoteVideoView, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {}
            override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {
                runOnUiThread {
                    val effectiveW = if (rotation == 90 || rotation == 270) videoHeight else videoWidth
                    val effectiveH = if (rotation == 90 || rotation == 270) videoWidth else videoHeight
                    binding.teachingCanvas.setRemoteVideoSize(effectiveW, effectiveH)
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
            webRtc.setMicEnabled(isMicEnabled)
            updateAudioButtons()
        }

        binding.btnToggleSpeaker.setOnClickListener {
            isSpeakerOn = !isSpeakerOn
            applyAudioRouting()
            updateAudioButtons()
        }

        binding.btnEnableOverlayBanner.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }

        binding.btnLeaveRoom.setOnClickListener {
            leaveSession()
        }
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
        isLocalSharing = true
        isRemoteSharing = false
        webRtc.clearRemoteVideo()
        binding.teachingCanvas.clearAll()

        val svcIntent = Intent(this, ScreenShareService::class.java).apply {
            action = ScreenShareService.ACTION_START_SCREEN_SHARE
        }
        ContextCompat.startForegroundService(this, svcIntent)

        webRtc.startScreenShare(permissionData)
        signaling.send(JSONObject().apply {
            put("type", "share-state")
            put("sharing", true)
        })
        updateStageUi()
    }

    private fun stopLocalScreenShare() {
        if (!isLocalSharing) return
        isLocalSharing = false
        webRtc.stopScreenShare(renegotiate = true)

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
        binding.btnToggleShare.text = if (isLocalSharing) "Stop Share" else "Share Screen"
        binding.btnToggleShare.isEnabled = isPartnerConnected

        when {
            isLocalSharing -> {
                binding.remoteVideoView.visibility = View.GONE
                binding.teachingCanvas.visibility = View.GONE
                binding.teachingCanvas.interactionEnabled = false
                binding.drawToolbar.visibility = View.GONE
                binding.idleStageCard.visibility = View.GONE
                binding.localSharingCard.visibility = View.VISIBLE
                binding.btnEnableOverlayBanner.visibility =
                    if (Settings.canDrawOverlays(this)) View.GONE else View.VISIBLE
            }
            isRemoteSharing -> {
                binding.remoteVideoView.visibility = View.VISIBLE
                binding.teachingCanvas.visibility = View.VISIBLE
                binding.teachingCanvas.interactionEnabled = true
                binding.drawToolbar.visibility = View.VISIBLE
                binding.idleStageCard.visibility = View.GONE
                binding.localSharingCard.visibility = View.GONE
            }
            else -> {
                binding.remoteVideoView.visibility = View.GONE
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
                binding.tvSessionStatus.text = "Connected with $partnerName"
                showSessionView()
                startForegroundCallService()
                applyAudioRouting()
                webRtc.startSession(
                    isHost = false,
                    turnUrl = prefs.turnUrl,
                    turnUser = prefs.turnUser,
                    turnPass = prefs.turnPass
                )
            }
            "peer-joined" -> {
                partnerName = json.optString("partnerName", "Partner").ifBlank { "Partner" }
                isPartnerConnected = true
                binding.tvSessionStatus.text = "Connected with $partnerName"
                applyAudioRouting()
                webRtc.startSession(
                    isHost = true,
                    turnUrl = prefs.turnUrl,
                    turnUser = prefs.turnUser,
                    turnPass = prefs.turnPass
                )
                updateStageUi()
            }
            "peer-left" -> {
                isPartnerConnected = false
                isRemoteSharing = false
                stopLocalScreenShare()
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
            "share-state" -> {
                val sharing = json.optBoolean("sharing", false)
                if (sharing) {
                    if (isLocalSharing) {
                        stopLocalScreenShare()
                    }
                    isRemoteSharing = true
                    binding.teachingCanvas.clearAll()
                    binding.tvSessionStatus.text = "Viewing $partnerName's screen"
                } else {
                    isRemoteSharing = false
                    webRtc.clearRemoteVideo()
                    binding.teachingCanvas.clearAll()
                    binding.tvSessionStatus.text = "Connected with $partnerName"
                }
                updateStageUi()
            }
            "draw-stroke" -> {
                val phase = json.optString("phase")
                val x = json.optDouble("x", 0.0).toFloat()
                val y = json.optDouble("y", 0.0).toFloat()
                binding.teachingCanvas.addRemoteDrawPoint(phase, x, y)
                ScreenShareService.instance?.onRemoteDrawPoint(phase, x, y)
            }
            "tap-pulse" -> {
                val x = json.optDouble("x", 0.0).toFloat()
                val y = json.optDouble("y", 0.0).toFloat()
                binding.teachingCanvas.addTapPulse(x, y)
                ScreenShareService.instance?.onRemoteTapPulse(x, y)
            }
            "clear-drawings" -> {
                binding.teachingCanvas.clearAll()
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

    // --- WebRtcManager.Listener ---

    override fun onSignalMessage(json: JSONObject) {
        signaling.send(json)
    }

    override fun onIceConnectionStateChanged(state: PeerConnection.IceConnectionState) {
        val statusSuffix = when (state) {
            PeerConnection.IceConnectionState.CONNECTED,
            PeerConnection.IceConnectionState.COMPLETED -> "Live"
            PeerConnection.IceConnectionState.CHECKING -> "Connecting media..."
            PeerConnection.IceConnectionState.DISCONNECTED -> "Reconnecting..."
            PeerConnection.IceConnectionState.FAILED -> "Media failed (check TURN/network)"
            else -> null
        }
        if (statusSuffix != null && isPartnerConnected) {
            binding.tvSessionStatus.text = "$partnerName • $statusSuffix"
        }
    }

    override fun onRemoteVideoTrack(track: VideoTrack?) {
        if (track != null && !isLocalSharing) {
            isRemoteSharing = true
            updateStageUi()
        }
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
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // --- ScreenShareService.OverlayActionListener ---

    override fun onOverlayStopShareRequested() {
        runOnUiThread { stopLocalScreenShare() }
    }

    override fun onOverlayClearRequested() {
        runOnUiThread {
            binding.teachingCanvas.clearAll()
            signaling.send(JSONObject().apply { put("type", "clear-drawings") })
        }
    }

    override fun onDestroy() {
        ScreenShareService.onStopOrClearListener = null
        signaling.disconnect()
        webRtc.dispose()
        restoreAudioRouting()
        super.onDestroy()
    }
}
