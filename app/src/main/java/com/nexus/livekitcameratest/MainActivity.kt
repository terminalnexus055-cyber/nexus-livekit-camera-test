package com.nexus.livekitcameratest

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.SurfaceView
import android.view.SurfaceHolder
import android.util.Size
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.agora.rtc2.*
import io.agora.rtc2.video.CameraCapturerConfiguration
import io.agora.rtc2.video.VideoCanvas
import io.agora.rtc2.video.VideoEncoderConfiguration

class MainActivity : AppCompatActivity() {
    companion object {
        private const val CHANNEL = "nexus-camera-test"
        private const val AI_WORKER_UID = 10020
        private const val AGORA_APP_ID = "dfbcd0c49e134b98913d00763ca124a4"
        private const val PREFS = "nexus_agora_settings"
        private const val PREF_APP_ID = "agora_app_id"
    }

    private var engine: RtcEngine? = null
    private var connected = false
    private var connecting = false
    private var pendingConnect = false
    private var remoteUid: Int? = null

    private lateinit var appIdInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var roleGroup: RadioGroup
    private lateinit var localContainer: FrameLayout
    private lateinit var remoteContainer: FrameLayout
    private lateinit var localStatus: TextView
    private lateinit var remoteStatus: TextView
    private lateinit var connectionStatus: TextView
    private lateinit var publishingStatus: TextView
    private lateinit var message: TextView
    private lateinit var connectButton: Button
    private lateinit var switchButton: Button
    private lateinit var fpsButton: Button
    private lateinit var videoStatsStatus: TextView
    private lateinit var captureFpsLabel: TextView
    private lateinit var sentFpsLabel: TextView
    private lateinit var captureFpsBar: ProgressBar
    private lateinit var sentFpsBar: ProgressBar
    private lateinit var cameraCapabilitiesStatus: TextView
    private lateinit var scanCameraButton: Button
    private var requestedFps = 24

    private fun isCameraInput() = roleGroup.checkedRadioButtonId == 1

    private val cameraScanPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanCameraCapabilities() else showMessage("Camera permission is required to inspect camera capabilities.")
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && pendingConnect) {
                pendingConnect = false
                connectAgora()
            } else if (!granted) {
                pendingConnect = false
                showMessage("Camera permission is required for Camera Input mode.")
            }
        }

    private val eventHandler = object : IRtcEngineEventHandler() {
        override fun onJoinChannelSuccess(channel: String?, uid: Int, elapsed: Int) {
            runOnUiThread {
                connected = true
                connecting = false
                connectionStatus.text = "Connection: Connected"
                connectButton.isEnabled = true
                publishingStatus.text = if (isCameraInput()) "Publishing: Joined; waiting for Agora publish confirmation" else "Publishing: Disabled (Video Output)"
                if (::fpsButton.isInitialized) fpsButton.isEnabled = false
                showMessage("Joined channel '$CHANNEL' (UID $uid).")
            }
        }

        override fun onUserJoined(uid: Int, elapsed: Int) {
            runOnUiThread {
                if (uid != AI_WORKER_UID) {
                    showMessage("Remote UID $uid joined; waiting for AI worker UID $AI_WORKER_UID.")
                    return@runOnUiThread
                }
                remoteUid = uid
                remoteStatus.text = "AI return: Lightning UID $uid joined; waiting for processed frames"
                val view = SurfaceView(this@MainActivity)
                remoteContainer.removeAllViews()
                remoteContainer.addView(view, FrameLayout.LayoutParams(-1, -1))
                engine?.setupRemoteVideo(VideoCanvas(view, VideoCanvas.RENDER_MODE_HIDDEN, uid))
            }
        }

        override fun onFirstRemoteVideoFrame(uid: Int, width: Int, height: Int, elapsed: Int) {
            runOnUiThread {
                if (uid == AI_WORKER_UID) {
                    remoteStatus.text = "AI return: Receiving processed ${width}x${height} from Lightning UID $uid"
                    showMessage("AI-processed remote video frames are arriving.")
                }
            }
        }

        override fun onUserOffline(uid: Int, reason: Int) {
            runOnUiThread {
                if (uid == AI_WORKER_UID) {
                    if (remoteUid == uid) remoteUid = null
                    remoteContainer.removeAllViews()
                    remoteStatus.text = "AI return: Lightning worker disconnected"
                }
            }
        }

        override fun onLocalVideoStateChanged(source: Constants.VideoSourceType, state: Int, reason: Int) {
            runOnUiThread {
                localStatus.text = "Camera state: $state · reason: $reason"
                if (state == 3) publishingStatus.text = "Publishing: Camera failed (reason $reason)"
            }
        }

        override fun onVideoPublishStateChanged(
            source: Constants.VideoSourceType,
            channel: String?,
            oldState: Int,
            newState: Int,
            elapseSinceLastState: Int
        ) {
            runOnUiThread {
                publishingStatus.text = "Agora publish state: $newState (from $oldState)"
                showMessage("Video publish state changed after ${elapseSinceLastState} ms.")
            }
        }

        override fun onLocalVideoStats(source: Constants.VideoSourceType, stats: LocalVideoStats) {
            val line = "Capture: ${stats.captureFrameRate} FPS · Sent: ${stats.sentFrameRate} FPS · Encoder: ${stats.encoderOutputFrameRate} FPS\n" +
                "Capture size: ${stats.captureFrameWidth}×${stats.captureFrameHeight} · Target: ${stats.targetFrameRate} FPS · Loss: ${stats.txPacketLossRate}% · HW encoder: ${stats.hwEncoderAccelerating == 1}"
            runOnUiThread {
                videoStatsStatus.text = line
                captureFpsLabel.text = "Camera capture: ${stats.captureFrameRate} / ${requestedFps} FPS target"
                sentFpsLabel.text = "Agora sending: ${stats.sentFrameRate} / ${requestedFps} FPS target"
                captureFpsBar.progress = stats.captureFrameRate.coerceIn(0, 30)
                sentFpsBar.progress = stats.sentFrameRate.coerceIn(0, 30)
            }
        }

        override fun onConnectionStateChanged(state: Int, reason: Int) {
            runOnUiThread { connectionStatus.text = "Connection state: $state · reason: $reason" }
        }

        override fun onError(err: Int) {
            runOnUiThread {
                showMessage("Agora error $err. Check App ID, token, network and channel settings.")
                if (connecting) {
                    connecting = false
                    connectionStatus.text = "Connection: Error $err"
                    connectButton.isEnabled = true
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        appIdInput.setText(getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_APP_ID, AGORA_APP_ID))
        updateModeUi()
    }

    private fun buildInterface() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(18))
            setBackgroundColor(Color.rgb(17, 24, 39))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(label("Nexus Agora Camera Test", 22f, true))
        root.addView(label("Agora RTC · Channel: $CHANNEL", 13f, false))

        root.addView(label("Agora App ID", 14f, true, 12))
        appIdInput = EditText(this).apply {
            hint = "Paste your Agora App ID"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(45, 55, 72))
            setPadding(dp(10), 0, dp(10), 0)
        }
        root.addView(appIdInput, matchWrap(50))

        root.addView(label("Temporary RTC Token (leave blank only if token security is disabled)", 13f, true, 8))
        tokenInput = EditText(this).apply {
            hint = "Paste temporary token"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(45, 55, 72))
            setPadding(dp(10), 0, dp(10), 0)
        }
        root.addView(tokenInput, matchWrap(50))

        root.addView(label("Choose this phone's role", 15f, true, 12))
        roleGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        roleGroup.addView(RadioButton(this).apply {
            id = 1
            text = "Spark 10C — Camera Input"
            setTextColor(Color.WHITE)
            minHeight = dp(46)
        })
        roleGroup.addView(RadioButton(this).apply {
            id = 2
            text = "Spark 40C — Video Output"
            setTextColor(Color.WHITE)
            minHeight = dp(46)
        })
        roleGroup.check(1)
        roleGroup.setOnCheckedChangeListener { _, _ -> updateModeUi() }
        root.addView(roleGroup)

        fpsButton = Button(this).apply {
            text = "Camera target locked: 24 FPS"
            isEnabled = false
        }
        root.addView(fpsButton, matchWrap(52))

        scanCameraButton = Button(this).apply {
            text = "Scan Spark 10C camera capabilities"
            setOnClickListener {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    scanCameraCapabilities()
                } else {
                    cameraScanPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }
        root.addView(scanCameraButton, matchWrap(52))
        cameraCapabilitiesStatus = label("Camera2 capabilities: Not scanned", 12f, false, 6)
        root.addView(cameraCapabilitiesStatus)

        root.addView(label("SPARK 10C — CAMERA + AI RETURN MONITOR", 16f, true, 12))
        root.addView(label("Use Spark 10C UID 10010 to publish the original camera. Lightning UID 10020 returns the AI-processed video to this same phone. Spark 40C UID 10040 is not required for this test.", 13f, false))
        captureFpsLabel = label("Camera capture: waiting for stats", 14f, true, 8)
        root.addView(captureFpsLabel)
        captureFpsBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 30; progress = 0 }
        root.addView(captureFpsBar, matchWrap(18))
        sentFpsLabel = label("Agora sending: waiting for stats", 14f, true, 8)
        root.addView(sentFpsLabel)
        sentFpsBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 30; progress = 0 }
        root.addView(sentFpsBar, matchWrap(18))
        root.addView(label("AI-PROCESSED RETURN FROM LIGHTNING (UID 10020)", 14f, true, 10))
        remoteContainer = videoBox(root, 220)
        remoteStatus = label("AI return: Waiting for Lightning UID 10020", 13f, false)

        root.addView(label("ORIGINAL SPARK 10C CAMERA PREVIEW", 14f, true, 10))
        localContainer = videoBox(root, 150)

        connectionStatus = label("Connection: Disconnected", 15f, true, 10)
        publishingStatus = label("Publishing: Not publishing", 15f, true)
        localStatus = label("Camera: Not started", 13f, false)
        root.addView(connectionStatus)
        root.addView(publishingStatus)
        root.addView(localStatus)
        root.addView(remoteStatus)
        videoStatsStatus = label("Capture: waiting for Agora statistics", 13f, false, 6)
        root.addView(videoStatsStatus)

        switchButton = Button(this).apply {
            text = "Switch camera"
            setOnClickListener { engine?.switchCamera() }
        }
        root.addView(switchButton, matchWrap(52))

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        connectButton = Button(this).apply {
            text = "Start Camera + AI Return"
            setOnClickListener { onConnectPressed() }
        }
        buttons.addView(connectButton, LinearLayout.LayoutParams(0, dp(56), 1f))
        buttons.addView(Button(this).apply {
            text = "Disconnect"
            setOnClickListener { disconnectAgora() }
        }, LinearLayout.LayoutParams(0, dp(56), 1f))
        root.addView(buttons)

        message = label("Enter your Agora App ID and temporary token to begin.", 13f, false, 8)
        root.addView(message)
    }

    private fun scanCameraCapabilities() {
        if (!::cameraCapabilitiesStatus.isInitialized) return
        cameraCapabilitiesStatus.text = "Camera2 capabilities: Scanning…"
        try {
            val manager = getSystemService(CAMERA_SERVICE) as CameraManager
            val report = StringBuilder("Camera2 static capability report\n")
            for (cameraId in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(cameraId)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                    else -> "UNKNOWN"
                }
                report.append("\nCamera ID: ").append(cameraId).append(" (").append(facing).append(")\n")
                val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                report.append("AE FPS ranges: ").append(ranges?.joinToString() ?: "unavailable").append("\n")
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val surfaceSizes = map?.getOutputSizes(SurfaceHolder::class.java)
                val supports640x360 = surfaceSizes?.any { it.width == 640 && it.height == 360 } == true
                report.append("640x360 Surface output: ").append(if (supports640x360) "listed" else "not listed").append("\n")
                if (supports640x360 && map != null) {
                    val durationNs = map.getOutputMinFrameDuration(SurfaceHolder::class.java, Size(640, 360))
                    val theoreticalFps = if (durationNs > 0) String.format(java.util.Locale.US, "%.1f", 1_000_000_000.0 / durationNs) else "unknown"
                    report.append("640x360 minimum frame duration: ").append(durationNs).append(" ns (~").append(theoreticalFps).append(" FPS ceiling for this output alone)\n")
                }
                report.append("Hardware level: ").append(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)).append("\n")
            }
            cameraCapabilitiesStatus.text = report.toString()
        } catch (e: Exception) {
            cameraCapabilitiesStatus.text = "Camera2 scan failed: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun videoBox(root: LinearLayout, height: Int): FrameLayout {
        val box = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(box, matchWrap(height))
        return box
    }

    private fun label(value: String, size: Float, bold: Boolean, top: Int = 3): TextView =
        TextView(this).apply {
            text = value
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(top), 0, dp(3))
        }

    private fun matchWrap(height: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(height)).apply {
            bottomMargin = dp(3)
        }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun updateModeUi() {
        if (!::localContainer.isInitialized) return
        val input = isCameraInput()
        localContainer.visibility = if (input) View.VISIBLE else View.GONE
        switchButton.visibility = if (input) View.VISIBLE else View.GONE
        localStatus.visibility = if (input) View.VISIBLE else View.GONE
        publishingStatus.text = if (input) "Publishing: Not publishing" else "Publishing: Disabled (Video Output)"
    }

    private fun onConnectPressed() {
        if (connected || connecting) return
        if (isCameraInput() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingConnect = true
            permissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        connectAgora()
    }

    private fun connectAgora() {
        val appId = appIdInput.text.toString().trim()
        val token = tokenInput.text.toString().trim()
        if (appId.isBlank()) {
            showMessage("Agora App ID is missing. Create a project in Agora Console and paste its App ID here.")
            return
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_APP_ID, appId).apply()

        try {
            connecting = true
            connectButton.isEnabled = false
            connectionStatus.text = "Connection: Initializing Agora…"
            showMessage("Starting Agora RTC engine.")
            val config = RtcEngineConfig().apply {
                mContext = applicationContext
                mAppId = appId
                mEventHandler = eventHandler
            }
            val rtc = RtcEngine.create(config)
            engine = rtc
            rtc.setChannelProfile(Constants.CHANNEL_PROFILE_COMMUNICATION)
            val selectedFrameRate = VideoEncoderConfiguration.FRAME_RATE.FRAME_RATE_FPS_24
            // Configure capture and encoding BEFORE enabling video so Agora initializes
            // the camera with the requested format rather than changing it after startup.
            if (isCameraInput()) {
                val captureConfig = CameraCapturerConfiguration(
                    CameraCapturerConfiguration.CAMERA_DIRECTION.CAMERA_FRONT,
                    CameraCapturerConfiguration.CaptureFormat(640, 360, 24)
                )
                val captureConfigResult = rtc.setCameraCapturerConfiguration(captureConfig)
                if (captureConfigResult < 0) {
                    throw IllegalStateException("setCameraCapturerConfiguration failed: $captureConfigResult")
                }
            }

            val encoderConfigResult = rtc.setVideoEncoderConfiguration(
                VideoEncoderConfiguration(
                    640, 360,
                    selectedFrameRate,
                    VideoEncoderConfiguration.STANDARD_BITRATE,
                    VideoEncoderConfiguration.ORIENTATION_MODE.ORIENTATION_MODE_ADAPTIVE
                )
            )
            if (encoderConfigResult < 0) {
                throw IllegalStateException("setVideoEncoderConfiguration failed: $encoderConfigResult")
            }

            // Enable video only after the camera capturer and encoder are configured.
            rtc.enableVideo()

            if (isCameraInput()) {
                val view = SurfaceView(this)
                localContainer.removeAllViews()
                localContainer.addView(view, FrameLayout.LayoutParams(-1, -1))
                rtc.setupLocalVideo(VideoCanvas(view, VideoCanvas.RENDER_MODE_HIDDEN, 0))
                rtc.startPreview()
                localStatus.text = "Camera: Preview requested; waiting for first frame"
            }

            val options = ChannelMediaOptions().apply {
                clientRoleType = Constants.CLIENT_ROLE_BROADCASTER
                channelProfile = Constants.CHANNEL_PROFILE_COMMUNICATION
                publishCameraTrack = isCameraInput()
                publishMicrophoneTrack = false
                autoSubscribeVideo = true
                autoSubscribeAudio = false
            }
            connectionStatus.text = "Connection: Joining channel…"
            val assignedUid = if (isCameraInput()) 10010 else 10040
            val result = rtc.joinChannel(token, CHANNEL, assignedUid, options)
            if (result != 0) {
                connecting = false
                connectButton.isEnabled = true
                connectionStatus.text = "Connection: Join error $result"
                showMessage("Agora joinChannel returned error $result.")
            }
        } catch (e: Exception) {
            connecting = false
            connectButton.isEnabled = true
            connectionStatus.text = "Connection: Initialization failed"
            showMessage("Agora startup failed: ${e.message ?: e.javaClass.simpleName}")
            runCatching { RtcEngine.destroy() }
            engine = null
        }
    }

    private fun disconnectAgora() {
        runCatching { engine?.stopPreview() }
        runCatching { engine?.leaveChannel() }
        runCatching { RtcEngine.destroy() }
        engine = null
        connected = false
        connecting = false
        remoteUid = null
        if (::connectButton.isInitialized) connectButton.isEnabled = true
        if (::fpsButton.isInitialized) fpsButton.isEnabled = true
        if (::connectionStatus.isInitialized) connectionStatus.text = "Connection: Disconnected"
        if (::videoStatsStatus.isInitialized) videoStatsStatus.text = "Capture: waiting for Agora statistics"
        if (::captureFpsLabel.isInitialized) captureFpsLabel.text = "Camera capture: waiting for stats"
        if (::sentFpsLabel.isInitialized) sentFpsLabel.text = "Agora sending: waiting for stats"
        if (::captureFpsBar.isInitialized) captureFpsBar.progress = 0
        if (::sentFpsBar.isInitialized) sentFpsBar.progress = 0
        if (::publishingStatus.isInitialized) publishingStatus.text =
            if (isCameraInput()) "Publishing: Not publishing" else "Publishing: Disabled (Video Output)"
        if (::localStatus.isInitialized) localStatus.text = "Camera: Stopped"
        if (::remoteStatus.isInitialized) remoteStatus.text = "AI return: Waiting for Lightning UID 10020"
        if (::localContainer.isInitialized) localContainer.removeAllViews()
        if (::remoteContainer.isInitialized) remoteContainer.removeAllViews()
        showMessage("Disconnected.")
    }

    private fun showMessage(value: String) {
        if (::message.isInitialized) message.text = value
    }

    override fun onDestroy() {
        disconnectAgora()
        super.onDestroy()
    }
}
