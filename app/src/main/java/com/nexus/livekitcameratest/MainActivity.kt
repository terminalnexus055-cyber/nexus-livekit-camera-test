package com.nexus.livekitcameratest

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Button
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
import io.livekit.android.room.track.LocalVideoTrack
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
        private const val PARTICIPANT_NAME = "nexus-camera-test-device"
    }

    private lateinit var room: Room
    private lateinit var preview: SurfaceViewRenderer
    private lateinit var tvConnection: TextView
    private lateinit var tvPublishing: TextView
    private lateinit var tvMessage: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnDisconnect: Button

    // LiveKit Cloud Development Token Server. No API key or API secret is used.
    private val tokenSource = TokenSource.fromDevelopmentTokenServer(TOKEN_SERVER_ID)

    private var localVideoTrack: LocalVideoTrack? = null
    private var connectJob: Job? = null
    private var connecting = false
    private var connectAfterPermission = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startPreview()
                if (connectAfterPermission) {
                    connectAfterPermission = false
                    connectToRoom()
                }
            } else {
                connectAfterPermission = false
                setMessage("Camera permission denied. Allow Camera for this app in Android Settings, then press Connect again.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        preview = findViewById(R.id.preview)
        tvConnection = findViewById(R.id.tvConnection)
        tvPublishing = findViewById(R.id.tvPublishing)
        tvMessage = findViewById(R.id.tvMessage)
        btnConnect = findViewById(R.id.btnConnect)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        room = LiveKit.create(applicationContext)
        room.initVideoRenderer(preview)

        btnConnect.setOnClickListener { onConnectClicked() }
        btnDisconnect.setOnClickListener { onDisconnectClicked() }

        collectEvents()

        if (hasCameraPermission()) {
            startPreview()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun onConnectClicked() {
        if (connecting || room.state != Room.State.DISCONNECTED) {
            return
        }
        if (!hasCameraPermission()) {
            connectAfterPermission = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        startPreview()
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
        setConnection("Disconnected")
        setPublishing("Not publishing")
        setMessage("Disconnected.")
    }

    private fun startPreview() {
        if (localVideoTrack != null) {
            return
        }
        if (!hasCameraPermission()) {
            return
        }
        try {
            val track = room.localParticipant.createVideoTrack("camera")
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
        setConnection("Connecting…")
        setPublishing("Not publishing")
        setMessage("Requesting development token for room '$ROOM_NAME'…")

        connectJob = lifecycleScope.launch {
            var step = "Token request"
            try {
                val credentials = tokenSource.fetch(
                    TokenRequestOptions(
                        roomName = ROOM_NAME,
                        participantName = PARTICIPANT_NAME,
                        participantIdentity = PARTICIPANT_NAME,
                    )
                ).getOrThrow()

                Log.i(TAG, "Token received for room '$ROOM_NAME'. Server URL: ${credentials.serverUrl}")
                if (credentials.serverUrl != SERVER_URL) {
                    Log.w(TAG, "Token server returned ${credentials.serverUrl}; expected $SERVER_URL")
                }

                step = "Connection"
                setMessage("Token received. Connecting to ${credentials.serverUrl}…")
                room.connect(credentials.serverUrl, credentials.participantToken)
                setConnection("Connected")
                setMessage("Connected to room '$ROOM_NAME'. Publishing camera…")

                step = "Camera publish"
                startPreview()
                val track = localVideoTrack
                if (track == null) {
                    setPublishing("Not publishing")
                    setMessage("Camera is not available. Check camera permission and try again.")
                    return@launch
                }

                val published = room.localParticipant.publishVideoTrack(track)
                if (published) {
                    setPublishing("Publishing camera")
                    setMessage("Camera is published to room '$ROOM_NAME'.")
                } else {
                    setPublishing("Not publishing")
                    setMessage("Camera publish failed. Check the camera and network, then try again.")
                }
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
            }
        }
    }

    private fun collectEvents() {
        lifecycleScope.launch {
            room.events.collect { event ->
                when (event) {
                    is RoomEvent.Connected -> {
                        setConnection("Connected")
                        setMessage("Connected to room '$ROOM_NAME'. Publishing camera…")
                    }
                    is RoomEvent.Reconnecting -> setConnection("Reconnecting…")
                    is RoomEvent.Reconnected -> setConnection("Connected (reconnected)")
                    is RoomEvent.Disconnected -> {
                        setConnection("Disconnected")
                        setPublishing("Not publishing")
                        val error: Exception? = event.error
                        if (error != null) {
                            setMessage("Disconnected with error: ${describeError(error)}")
                        }
                        releasePreview()
                    }
                    is RoomEvent.FailedToConnect -> {
                        setPublishing("Not publishing")
                        setMessage("Connection failed: ${describeError(event.error)}")
                    }
                    is RoomEvent.TrackPublicationFailed -> {
                        setPublishing("Not publishing")
                        setMessage("Camera publish failed. Check the camera and network, then try again.")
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

    private fun setMessage(text: String) {
        tvMessage.text = text
    }

    override fun onDestroy() {
        super.onDestroy()
        connectJob?.cancel()
        if (::room.isInitialized) {
            runCatching { releasePreview() }
            runCatching { room.disconnect() }
            runCatching { room.release() }
        }
    }
}
