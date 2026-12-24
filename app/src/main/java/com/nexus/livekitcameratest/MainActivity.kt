package com.nexus.livekitcameratest

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import io.livekit.android.LiveKit
import io.livekit.android.events.ParticipantEvent
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.renderer.SurfaceViewRenderer
import io.livekit.android.room.Room
import io.livekit.android.room.track.CameraPosition
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteVideoTrack
import io.livekit.android.token.TokenRequestOptions
import io.livekit.android.token.TokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "NexusCameraTest"
        private const val SERVER_URL = "wss://nexus-avatar-test-fnwytt24.livekit.cloud"
        private const val TOKEN_SERVER_ID = "nexusavatartest-2i545b"
        private const val ROOM_NAME = "nexus-camera-test"

        private const val IDENTITY_SPARK_10C = "nexus-spark10c"
        private const val IDENTITY_SPARK_40C = "nexus-spark40c"
        private const val PREFS_NAME = "nexus_camera_prefs"
        private const val PREF_IDENTITY = "participant_identity"
    }

    private lateinit var room: Room
    private lateinit var preview: SurfaceViewRenderer
    private lateinit var remotePreview: SurfaceViewRenderer
    private lateinit var tvRemotePlaceholder: TextView
    private lateinit var tvRemoteParticipant: TextView
    private lateinit var tvConnection: TextView
    private lateinit var tvPublishing: TextView
    private lateinit var tvSubscription: TextView
    private lateinit var tvMessage: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnDisconnect: Button
    private lateinit var identityGroup: RadioGroup
    private lateinit var localPreviewLabel: TextView
    private lateinit var btnSwitchCamera: Button

    // LiveKit Cloud Development Token Server. No API key or API secret is used.
    private val tokenSource = TokenSource.fromDevelopmentTokenServer(TOKEN_SERVER_ID)

    private var localVideoTrack: LocalVideoTrack? = null
    private var currentCameraPosition = CameraPosition.BACK
    private var remoteVideoTrack: RemoteVideoTrack? = null
    private var remoteParticipantIdentity: String? = null
    private var connectJob: Job? = null
    private var connecting = false
    private var connectAfterPermission = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (isCameraInput()) startPreview()
                if (connectAfterPermission) {
                    connectAfterPermission = false
                    connectToRoom()
                }
            } else {
                connectAfterPermission = false
                setMessage(if (isCameraInput()) "Camera permission denied. Allow Camera for this app in Android Settings, then press Connect again." else "Video Output mode does not need camera permission.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        preview = findViewById(R.id.preview)
        remotePreview = findViewById(R.id.remotePreview)
        tvRemotePlaceholder = findViewById(R.id.tvRemotePlaceholder)
        tvRemoteParticipant = findViewById(R.id.tvRemoteParticipant)
        tvConnection = findViewById(R.id.tvConnection)
        tvPublishing = findViewById(R.id.tvPublishing)
        tvSubscription = findViewById(R.id.tvSubscription)
        tvMessage = findViewById(R.id.tvMessage)
        btnConnect = findViewById(R.id.btnConnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)
        identityGroup = findViewById(R.id.identityGroup)
        localPreviewLabel = findViewById(R.id.tvLocalPreviewLabel)
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera)

        room = LiveKit.create(applicationContext)
        room.initVideoRenderer(preview)
        room.initVideoRenderer(remotePreview)

        setupIdentitySelector()
        applySelectedModeUi()

        btnConnect.setOnClickListener { onConnectClicked() }
        btnDisconnect.setOnClickListener { onDisconnectClicked() }
        btnSwitchCamera.setOnClickListener { switchCamera() }

        collectEvents()

        if (isCameraInput()) {
            if (hasCameraPermission()) startPreview()
            else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        } else {
            setMessage("Video Output mode. Press Connect to receive the live camera stream.")
        }
    }

    // ---- Participant identity ----

    private fun setupIdentitySelector() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(PREF_IDENTITY, null)
        val model = listOf(Build.MODEL, Build.DEVICE, Build.PRODUCT).joinToString(" ").uppercase()
        val defaultIdentity = when {
            saved == IDENTITY_SPARK_10C || saved == IDENTITY_SPARK_40C -> saved
            model.contains("40C") || model.contains("SPARK 40") || model.contains("KM4K") -> IDENTITY_SPARK_40C
            else -> IDENTITY_SPARK_10C
        }
        val checkedId = if (defaultIdentity == IDENTITY_SPARK_40C) {
            R.id.rbSpark40c
        } else {
            R.id.rbSpark10c
        }
        identityGroup.check(checkedId)

        identityGroup.setOnCheckedChangeListener { _, id ->
            val identity = if (id == R.id.rbSpark40c) IDENTITY_SPARK_40C else IDENTITY_SPARK_10C
            prefs.edit().putString(PREF_IDENTITY, identity).apply()
            Log.i(TAG, "Selected app mode: ${modeName()}")
            applySelectedModeUi()
        }
    }

    private fun isCameraInput(): Boolean = selectedIdentity() == IDENTITY_SPARK_10C

    private fun modeName(): String = if (isCameraInput()) "Camera Input" else "Video Output"

    private fun applySelectedModeUi() {
        val input = isCameraInput()
        preview.visibility = if (input) View.VISIBLE else View.GONE
        localPreviewLabel.visibility = if (input) View.VISIBLE else View.GONE
        btnSwitchCamera.visibility = if (input) View.VISIBLE else View.GONE
        val remoteParams = remotePreview.layoutParams
        if (remoteParams is android.widget.LinearLayout.LayoutParams) {
            remoteParams.weight = if (input) 2f else 1f
            remotePreview.layoutParams = remoteParams
        }
        if (!input) {
            releasePreview()
            setPublishing("Camera disabled (Video Output mode)")
            setMessage("Video Output mode. Press Connect to receive the live stream.")
        } else if (room.state == Room.State.DISCONNECTED) {
            setPublishing("Not publishing")
        }
    }

    private fun selectedIdentity(): String {
        return if (identityGroup.checkedRadioButtonId == R.id.rbSpark40c) {
            IDENTITY_SPARK_40C
        } else {
            IDENTITY_SPARK_10C
        }
    }

    private fun updateIdentityControls() {
        val enabled = !connecting && room.state == Room.State.DISCONNECTED
        for (i in 0 until identityGroup.childCount) {
            identityGroup.getChildAt(i).isEnabled = enabled
        }
    }

    // ---- Camera preview and publishing ----

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun onConnectClicked() {
        if (connecting || room.state != Room.State.DISCONNECTED) {
            return
        }
        if (isCameraInput()) {
            if (!hasCameraPermission()) {
                connectAfterPermission = true
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                return
            }
            startPreview()
        }
        connectToRoom()
    }

    private fun onDisconnectClicked() {
        if (connecting) {
            connectJob?.cancel()
            connecting = false
            btnConnect.isEnabled = true
        }
        if (room.state != Room.State.DISCONNECTED) {
            // The Disconnected event stops the preview after LiveKit cleans up the track.
            room.disconnect()
        } else {
            releasePreview()
        }
        detachRemoteVideo()
        setConnection("Disconnected")
        setPublishing(if (isCameraInput()) "Not publishing" else "Camera disabled (Video Output mode)")
        setSubscription("Not subscribed")
        setRemoteParticipant("None")
        setMessage("Disconnected.")
        updateIdentityControls()
    }

    private fun startPreview() {
        if (localVideoTrack != null) {
            return
        }
        if (!hasCameraPermission()) {
            return
        }
        try {
            currentCameraPosition = CameraPosition.BACK
            updateCameraButton()
            val track = room.localParticipant.createVideoTrack(
                name = "camera",
                options = LocalVideoTrackOptions(position = currentCameraPosition),
            )
            track.addRenderer(preview)
            track.start()
            track.startCapture()
            localVideoTrack = track
            setMessage("Camera preview is running. Press Connect to join room '$ROOM_NAME'.")
        } catch (e: Throwable) {
            Log.e(TAG, "Camera preview failed", e)
            setMessage("Camera preview failed: ${describeError(e)}")
        }
    }

    private fun switchCamera() {
        val track = localVideoTrack
        if (track == null) {
            setMessage("Camera is not running yet. Connect as Camera Input first.")
            return
        }
        val nextPosition = if (currentCameraPosition == CameraPosition.BACK) {
            CameraPosition.FRONT
        } else {
            CameraPosition.BACK
        }
        try {
            track.switchCamera(position = nextPosition)
            currentCameraPosition = nextPosition
            updateCameraButton()
            val label = if (nextPosition == CameraPosition.BACK) "Back" else "Front"
            setMessage("Switched to the $label camera.")
            Log.i(TAG, "Camera switched to $label")
        } catch (e: Throwable) {
            Log.e(TAG, "Camera switch failed", e)
            setMessage("Camera switch failed: ${describeError(e)}")
        }
    }

    private fun updateCameraButton() {
        if (!::btnSwitchCamera.isInitialized) return
        btnSwitchCamera.text = if (currentCameraPosition == CameraPosition.BACK) {
            "Switch to front"
        } else {
            "Switch to back"
        }
    }

    private fun releasePreview() {
        val track = localVideoTrack ?: return
        localVideoTrack = null
        runCatching { track.removeRenderer(preview) }
        runCatching { track.stopCapture() }
        runCatching { track.stop() }
        runCatching { track.dispose() }
    }

    private fun connectToRoom() {
        if (connecting) {
            return
        }
        connecting = true
        btnConnect.isEnabled = false
        updateIdentityControls()
        val identity = selectedIdentity()
        setConnection("Connecting…")
        setPublishing("Not publishing")
        setSubscription("Not subscribed")
        setRemoteParticipant("None")
        setMessage("Requesting development token for room '$ROOM_NAME' as $identity…")

        connectJob = lifecycleScope.launch {
            var step = "Token request"
            try {
                val credentials = tokenSource.fetch(
                    TokenRequestOptions(
                        roomName = ROOM_NAME,
                        participantName = identity,
                        participantIdentity = identity,
                    )
                ).getOrThrow()

                Log.i(TAG, "Token received for room '$ROOM_NAME' as $identity. Server URL: ${credentials.serverUrl}")
                if (credentials.serverUrl != SERVER_URL) {
                    Log.w(TAG, "Token server returned ${credentials.serverUrl}; expected $SERVER_URL")
                }

                step = "Connection"
                setMessage("Token received. Connecting to ${credentials.serverUrl}…")
                room.connect(credentials.serverUrl, credentials.participantToken)
                setConnection("Connected")
                if (isCameraInput()) {
                    setMessage("Connected as Camera Input. Publishing physical camera…")
                    step = "Camera publish"
                    startPreview()
                    val track = localVideoTrack
                    if (track == null) {
                        setPublishing("Not publishing")
                        setMessage("Camera is unavailable. Check permission and camera access, then reconnect.")
                        return@launch
                    }
                    val published = room.localParticipant.publishVideoTrack(track)
                    if (published) {
                        setPublishing("Publishing physical camera")
                        setMessage("Physical camera is live in room '$ROOM_NAME'.")
                    } else {
                        setPublishing("Not publishing")
                        setMessage("Camera publish failed. Check the camera and network, then try again.")
                    }
                } else {
                    releasePreview()
                    setPublishing("Camera disabled (Video Output mode)")
                    setMessage("Connected as Video Output. Waiting for incoming video…")
                }
                attachExistingRemoteVideo()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "$step failed", e)
                setMessage("$step failed: ${describeError(e)}")
                if (room.state == Room.State.DISCONNECTED) {
                    setConnection("Disconnected")
                }
                setPublishing("Not publishing")
            } finally {
                connecting = false
                btnConnect.isEnabled = true
                updateIdentityControls()
            }
        }
    }

    // ---- Remote video subscription and rendering ----

    private fun attachExistingRemoteVideo() {
        val candidates = room.remoteParticipants.values.flatMap { participant ->
            val identity = participant.identity?.value ?: "remote"
            participant.trackPublications.values.mapNotNull { publication ->
                (publication.track as? RemoteVideoTrack)?.let { identity to it }
            }
        }.sortedByDescending { (identity, _) -> if (identity == "nexus-cloud-worker") 1 else 0 }
        candidates.firstOrNull()?.let { (identity, track) ->
            Log.i(TAG, "Late join: attaching preferred remote video from $identity")
            attachRemoteVideo(track, identity)
        }
    }

    private fun shouldPreferRemote(identity: String): Boolean =
        remoteVideoTrack == null || identity == "nexus-cloud-worker" || remoteParticipantIdentity != "nexus-cloud-worker"

    private fun attachRemoteVideo(track: RemoteVideoTrack, identity: String) {
        if (remoteVideoTrack === track && remoteParticipantIdentity == identity) {
            return
        }
        detachRemoteVideo()
        try {
            track.addRenderer(remotePreview)
            remoteVideoTrack = track
            remoteParticipantIdentity = identity
            remotePreview.visibility = View.VISIBLE
            tvRemotePlaceholder.visibility = View.GONE
            setRemoteParticipant(identity)
            setSubscription("Subscribed to $identity")
            Log.i(TAG, "Subscribed to remote video from $identity")
        } catch (e: Throwable) {
            Log.e(TAG, "Remote video attach failed", e)
            setSubscription("Render failed")
            setMessage("Remote video failed: ${describeError(e)}")
        }
    }

    private fun detachRemoteVideo() {
        val track = remoteVideoTrack
        remoteVideoTrack = null
        remoteParticipantIdentity = null
        if (track != null) {
            runCatching { track.removeRenderer(remotePreview) }
        }
        remotePreview.visibility = View.INVISIBLE
        tvRemotePlaceholder.visibility = View.VISIBLE
    }

    // ---- Events ----

    private fun collectEvents() {
        lifecycleScope.launch {
            room.events.collect { event ->
                when (event) {
                    is RoomEvent.Connected -> {
                        setConnection("Connected")
                        setMessage(if (isCameraInput()) "Connected. Publishing physical camera…" else "Connected as Video Output. Waiting for incoming video…")
                        attachExistingRemoteVideo()
                    }
                    is RoomEvent.Reconnecting -> setConnection("Reconnecting…")
                    is RoomEvent.Reconnected -> {
                        setConnection("Connected (reconnected)")
                        setMessage(if (isCameraInput()) "Reconnected. Camera publishing is managed by LiveKit." else "Reconnected as Video Output. Waiting for incoming video…")
                        attachExistingRemoteVideo()
                    }
                    is RoomEvent.Disconnected -> {
                        setConnection("Disconnected")
                        setPublishing(if (isCameraInput()) "Not publishing" else "Camera disabled (Video Output mode)")
                        setSubscription("Not subscribed")
                        setRemoteParticipant("None")
                        detachRemoteVideo()
                        val error: Exception? = event.error
                        if (error != null) {
                            setMessage("Disconnected with error: ${describeError(error)}")
                        }
                        releasePreview()
                        updateIdentityControls()
                    }
                    is RoomEvent.FailedToConnect -> {
                        setPublishing("Not publishing")
                        setMessage("Connection failed: ${describeError(event.error)}")
                        updateIdentityControls()
                    }
                    is RoomEvent.TrackPublicationFailed -> {
                        setPublishing("Not publishing")
                        setMessage("Camera publish failed. Check the camera and network, then try again.")
                    }
                    is RoomEvent.ParticipantConnected -> {
                        val identity = event.participant.identity?.value ?: "remote"
                        Log.i(TAG, "Remote participant connected: $identity")
                        if (remoteVideoTrack == null) {
                            setRemoteParticipant("$identity (waiting for video)")
                        }
                    }
                    is RoomEvent.ParticipantDisconnected -> {
                        val identity = event.participant.identity?.value ?: "remote"
                        Log.i(TAG, "Remote participant disconnected: $identity")
                        if (remoteParticipantIdentity == identity) {
                            detachRemoteVideo()
                            setSubscription("Not subscribed")
                        }
                        if (remoteVideoTrack == null) {
                            setRemoteParticipant("None")
                        }
                    }
                    is RoomEvent.TrackSubscribed -> {
                        val track = event.track
                        if (track is RemoteVideoTrack) {
                            val identity = event.participant.identity?.value ?: "remote"
                            if (shouldPreferRemote(identity)) attachRemoteVideo(track, identity)
                        }
                    }
                    is RoomEvent.TrackUnsubscribed -> {
                        val track = event.track
                        if (track === remoteVideoTrack) {
                            val identity = remoteParticipantIdentity
                            detachRemoteVideo()
                            setSubscription("Not subscribed")
                            setRemoteParticipant(identity?.let { "$it (video stopped)" } ?: "None")
                        }
                    }
                    is RoomEvent.TrackSubscriptionFailed -> {
                        val identity = event.participant.identity?.value ?: "remote"
                        Log.w(TAG, "Track subscription failed for $identity: ${event.exception.message}")
                        setSubscription("Failed for $identity")
                        setMessage("Subscription failed: ${describeError(event.exception)}")
                    }
                    else -> Unit
                }
            }
        }

        lifecycleScope.launch {
            room.localParticipant.events.collect { event ->
                when (event) {
                    is ParticipantEvent.LocalTrackPublished -> {
                        setPublishing("Publishing camera")
                        setMessage("Camera is published to room '$ROOM_NAME'.")
                    }
                    is ParticipantEvent.LocalTrackPublicationFailed -> {
                        setPublishing("Not publishing")
                        setMessage("Camera publish failed: ${describeError(event.e)}")
                    }
                    is ParticipantEvent.LocalTrackUnpublished -> {
                        setPublishing("Not publishing")
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun describeError(error: Throwable): String {
        val name = error.javaClass.simpleName.ifBlank { "Error" }
        val detail = error.message?.takeIf { it.isNotBlank() } ?: "No details"
        return "$name: $detail"
    }

    private fun setConnection(text: String) {
        tvConnection.text = getString(R.string.status_connection, text)
    }

    private fun setPublishing(text: String) {
        tvPublishing.text = getString(R.string.status_publishing, text)
    }

    private fun setSubscription(text: String) {
        tvSubscription.text = getString(R.string.status_subscription, text)
    }

    private fun setRemoteParticipant(text: String) {
        tvRemoteParticipant.text = getString(R.string.status_remote_participant, text)
    }

    private fun setMessage(text: String) {
        tvMessage.text = text
    }

    override fun onDestroy() {
        super.onDestroy()
        connectJob?.cancel()
        if (::room.isInitialized) {
            runCatching { detachRemoteVideo() }
            runCatching { releasePreview() }
            runCatching { room.disconnect() }
            runCatching { room.release() }
        }
    }
}
