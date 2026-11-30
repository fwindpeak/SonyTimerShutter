package com.sonytimer.shutter.controller

import androidx.compose.ui.graphics.ImageBitmap
import com.sonytimer.shutter.protocol.SonyPtpIpProtocol
import kotlinx.coroutines.flow.StateFlow

data class WifiCameraConfig(
    val host: String = SonyPtpIpProtocol.DEFAULT_CAMERA_IP,
    val useSsh: Boolean = false,
    val sshUsername: String = "",
    val sshPassword: String = ""
)

sealed interface LiveViewConnectionState {
    data object Disconnected : LiveViewConnectionState
    data class Searching(
        val hint: String = "正在自动搜索相机...",
        val elapsedSeconds: Int = 0
    ) : LiveViewConnectionState
    data class WaitingForConfirm(
        val host: String,
        val remainingSeconds: Int = 60
    ) : LiveViewConnectionState
    data class Connecting(val stage: String) : LiveViewConnectionState
    data class Connected(
        val cameraName: String,
        val host: String,
        val viaSsh: Boolean
    ) : LiveViewConnectionState
    data class Error(val message: String) : LiveViewConnectionState
}

interface CameraLiveViewController {
    val connectionState: StateFlow<LiveViewConnectionState>
    val latestFrame: StateFlow<ImageBitmap?>
    val fps: StateFlow<Int>

    fun detectWifiGatewayIp(): String?
    fun autoConnect(preferredHost: String? = null)
    fun autoConnectQuietly(preferredHost: String? = null) {}
    fun connect(config: WifiCameraConfig)
    fun disconnect()
    fun setLiveViewPaused(paused: Boolean) {}
    suspend fun triggerShutter(): Result<Unit>
    suspend fun triggerFocus(): Result<Unit>
    fun release()
}
