package com.togetherscreen.app

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoCapturer
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.math.roundToInt

class WebRtcManager(
    private val context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onSignalMessage(json: JSONObject)
        fun onIceConnectionStateChanged(state: PeerConnection.IceConnectionState)
        fun onRemoteVideoTrack(track: VideoTrack?)
        fun onScreenShareStoppedBySystem()
        fun onWebRtcError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    val eglBase: EglBase = EglBase.create()

    private val factory: PeerConnectionFactory
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var screenCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var videoTransceiver: RtpTransceiver? = null
    private var videoSender: RtpSender? = null

    private var remoteRenderer: SurfaceViewRenderer? = null
    private var currentRemoteVideoTrack: VideoTrack? = null
    private var relayVideoSink: VideoSink? = null

    private var isPolite: Boolean = false
    private var makingOffer: Boolean = false
    private var ignoreOffer: Boolean = false
    private var hasPartner: Boolean = false
    private var isDisposed: Boolean = false
    private val pendingIceCandidates = mutableListOf<IceCandidate>()

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
        )
        val audioDeviceModule = JavaAudioDeviceModule.builder(context.applicationContext)
            .createAudioDeviceModule()
        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        audioDeviceModule.release()
    }

    fun attachRemoteRenderer(renderer: SurfaceViewRenderer, events: RendererCommon.RendererEvents) {
        remoteRenderer = renderer
        renderer.init(eglBase.eglBaseContext, events)
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(true)
        renderer.setMirror(false)
    }

    fun startSession(
        isHost: Boolean,
        turnUrl: String,
        turnUser: String,
        turnPass: String
    ) {
        closeSession()
        isPolite = !isHost
        hasPartner = true

        val iceServers = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer()
        )
        if (turnUrl.isNotBlank()) {
            val builder = PeerConnection.IceServer.builder(turnUrl.trim())
            if (turnUser.isNotBlank()) {
                builder.setUsername(turnUser.trim())
                builder.setPassword(turnPass)
            }
            iceServers.add(builder.createIceServer())
        }

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        peerConnection = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState) {}

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                mainHandler.post { listener.onIceConnectionStateChanged(newState) }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}

            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}

            override fun onIceCandidate(candidate: IceCandidate) {
                val json = JSONObject().apply {
                    put("type", "ice-candidate")
                    put("sdpMid", candidate.sdpMid)
                    put("sdpMLineIndex", candidate.sdpMLineIndex)
                    put("candidate", candidate.sdp)
                }
                mainHandler.post { listener.onSignalMessage(json) }
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}

            override fun onAddStream(stream: MediaStream) {}

            override fun onRemoveStream(stream: MediaStream) {}

            override fun onDataChannel(dataChannel: DataChannel) {}

            override fun onRenegotiationNeeded() {
                // Intentionally managed explicitly during session start and track setup
                // to prevent dual-offer glare between host and joiner.
            }

            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {
                val track = receiver.track()
                if (track is VideoTrack) {
                    mainHandler.post { bindRemoteVideoTrack(track) }
                }
            }

            override fun onTrack(transceiver: RtpTransceiver) {
                val track = transceiver.receiver.track()
                if (track is VideoTrack) {
                    mainHandler.post { bindRemoteVideoTrack(track) }
                }
            }
        })

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        }
        audioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("audio0", audioSource).apply {
            setEnabled(true)
        }
        peerConnection?.addTrack(localAudioTrack, listOf("voice"))

        if (isHost) {
            val init = RtpTransceiver.RtpTransceiverInit(
                RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
                listOf("screen")
            )
            videoTransceiver = peerConnection?.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                init
            )
            videoSender = videoTransceiver?.sender
            createAndSendOffer()
        }
    }

    private fun bindRemoteVideoTrack(track: VideoTrack) {
        if (currentRemoteVideoTrack === track) return
        currentRemoteVideoTrack?.let { prev ->
            remoteRenderer?.let { prev.removeSink(it) }
        }
        currentRemoteVideoTrack = track
        track.setEnabled(true)
        remoteRenderer?.let { renderer ->
            track.addSink(renderer)
            renderer.requestLayout()
        }
        listener.onRemoteVideoTrack(track)
    }

    fun clearRemoteVideoView() {
        remoteRenderer?.clearImage()
    }

    fun setMicEnabled(enabled: Boolean) {
        localAudioTrack?.setEnabled(enabled)
    }

    fun setRelayVideoSink(sink: VideoSink?) {
        val prev = relayVideoSink
        if (prev != null) {
            try {
                localVideoTrack?.removeSink(prev)
            } catch (_: Exception) {
            }
        }
        relayVideoSink = sink
        if (sink != null) {
            try {
                localVideoTrack?.addSink(sink)
            } catch (_: Exception) {
            }
        }
    }

    fun startScreenShare(permissionData: Intent): Boolean {
        val pc = peerConnection ?: run {
            listener.onWebRtcError("Not connected to partner yet")
            return false
        }
        stopScreenShare()

        val (captureW, captureH) = computeCaptureDimensions()
        surfaceTextureHelper = SurfaceTextureHelper.create("ScreenCaptureThread", eglBase.eglBaseContext)
        videoSource = factory.createVideoSource(true)

        val capturer = ScreenCapturerAndroid(permissionData, object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    stopScreenShare()
                    listener.onScreenShareStoppedBySystem()
                }
            }
        })
        screenCapturer = capturer

        try {
            capturer.initialize(surfaceTextureHelper, context.applicationContext, videoSource?.capturerObserver)
            capturer.startCapture(captureW, captureH, 20)
        } catch (e: Exception) {
            stopScreenShare()
            listener.onWebRtcError("Screen capture failed: ${e.message}")
            return false
        }

        localVideoTrack = factory.createVideoTrack("screen0", videoSource).apply {
            setEnabled(true)
            relayVideoSink?.let { addSink(it) }
        }

        val sender = videoSender
        if (sender != null) {
            videoTransceiver?.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV
            sender.setTrack(localVideoTrack, false)
        } else {
            val init = RtpTransceiver.RtpTransceiverInit(
                RtpTransceiver.RtpTransceiverDirection.SEND_RECV,
                listOf("screen")
            )
            videoTransceiver = pc.addTransceiver(localVideoTrack, init)
            videoSender = videoTransceiver?.sender
            createAndSendOffer()
        }
        return true
    }

    fun stopScreenShare() {
        try {
            screenCapturer?.stopCapture()
        } catch (_: Exception) {
        }
        screenCapturer?.dispose()
        screenCapturer = null

        try {
            videoSender?.setTrack(null, false)
        } catch (_: Exception) {
        }

        relayVideoSink?.let { sink ->
            try {
                localVideoTrack?.removeSink(sink)
            } catch (_: Exception) {
            }
        }
        localVideoTrack?.dispose()
        localVideoTrack = null

        videoSource?.dispose()
        videoSource = null

        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null
    }

    private fun computeCaptureDimensions(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val rawW = metrics.widthPixels.coerceAtLeast(720)
        val rawH = metrics.heightPixels.coerceAtLeast(1280)
        val maxLongSide = 1280f
        val longSide = maxOf(rawW, rawH).toFloat()
        val scale = if (longSide > maxLongSide) maxLongSide / longSide else 1f
        // Align to 16px boundaries for hardware MediaCodec encoder compatibility.
        val w = (((rawW * scale).roundToInt()) / 16) * 16
        val h = (((rawH * scale).roundToInt()) / 16) * 16
        return w.coerceAtLeast(368) to h.coerceAtLeast(640)
    }

    private fun createAndSendOffer() {
        val pc = peerConnection ?: return
        if (makingOffer) return
        makingOffer = true
        val constraints = MediaConstraints()
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        makingOffer = false
                        val payload = JSONObject().apply {
                            put("type", "offer")
                            put("sdp", sdp.description)
                        }
                        mainHandler.post { listener.onSignalMessage(payload) }
                    }

                    override fun onSetFailure(error: String) {
                        makingOffer = false
                        mainHandler.post { listener.onWebRtcError("Offer local SDP failed: $error") }
                    }
                }, sdp)
            }

            override fun onCreateFailure(error: String) {
                makingOffer = false
                mainHandler.post { listener.onWebRtcError("Create offer failed: $error") }
            }
        }, constraints)
    }

    fun handleRemoteOffer(sdpText: String) {
        val pc = peerConnection ?: return
        val offerCollision = makingOffer || pc.signalingState() != PeerConnection.SignalingState.STABLE
        ignoreOffer = !isPolite && offerCollision
        if (ignoreOffer) return

        val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdpText)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                flushPendingIceCandidates(pc)

                val existingVideo = pc.transceivers.firstOrNull {
                    it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
                }
                if (existingVideo != null) {
                    existingVideo.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV
                    videoTransceiver = existingVideo
                    videoSender = existingVideo.sender
                    val remoteTrack = existingVideo.receiver.track()
                    if (remoteTrack is VideoTrack) {
                        mainHandler.post { bindRemoteVideoTrack(remoteTrack) }
                    }
                }

                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(sdp: SessionDescription) {
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                val payload = JSONObject().apply {
                                    put("type", "answer")
                                    put("sdp", sdp.description)
                                }
                                mainHandler.post { listener.onSignalMessage(payload) }
                            }

                            override fun onSetFailure(error: String) {
                                mainHandler.post { listener.onWebRtcError("Answer local SDP failed: $error") }
                            }
                        }, sdp)
                    }

                    override fun onCreateFailure(error: String) {
                        mainHandler.post { listener.onWebRtcError("Create answer failed: $error") }
                    }
                }, MediaConstraints())
            }

            override fun onSetFailure(error: String) {
                mainHandler.post { listener.onWebRtcError("Set remote offer failed: $error") }
            }
        }, remoteDesc)
    }

    fun handleRemoteAnswer(sdpText: String) {
        val pc = peerConnection ?: return
        if (pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) return
        val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, sdpText)
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                flushPendingIceCandidates(pc)
            }

            override fun onSetFailure(error: String) {
                mainHandler.post { listener.onWebRtcError("Set remote answer failed: $error") }
            }
        }, remoteDesc)
    }

    fun handleRemoteIceCandidate(sdpMid: String, sdpMLineIndex: Int, candidateSdp: String) {
        if (ignoreOffer) return
        val pc = peerConnection ?: return
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, candidateSdp)
        if (pc.remoteDescription == null) {
            pendingIceCandidates.add(candidate)
        } else {
            pc.addIceCandidate(candidate)
        }
    }

    private fun flushPendingIceCandidates(pc: PeerConnection) {
        if (pendingIceCandidates.isEmpty()) return
        for (candidate in pendingIceCandidates) {
            pc.addIceCandidate(candidate)
        }
        pendingIceCandidates.clear()
    }

    fun closeSession() {
        hasPartner = false
        makingOffer = false
        ignoreOffer = false
        pendingIceCandidates.clear()
        stopScreenShare()

        currentRemoteVideoTrack?.let { prev ->
            remoteRenderer?.let { prev.removeSink(it) }
        }
        currentRemoteVideoTrack = null
        remoteRenderer?.clearImage()
        videoSender = null
        videoTransceiver = null

        localAudioTrack?.dispose()
        localAudioTrack = null
        audioSource?.dispose()
        audioSource = null

        peerConnection?.close()
        peerConnection?.dispose()
        peerConnection = null
    }

    fun dispose() {
        if (isDisposed) return
        isDisposed = true
        closeSession()
        remoteRenderer?.release()
        remoteRenderer = null
        factory.dispose()
        eglBase.release()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) {}
        override fun onSetFailure(error: String) {}
    }
}
