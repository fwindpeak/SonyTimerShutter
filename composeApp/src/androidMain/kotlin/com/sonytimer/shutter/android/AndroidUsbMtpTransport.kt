package com.sonytimer.shutter.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import android.mtp.MtpObjectInfo
import android.os.Build
import androidx.core.content.ContextCompat
import com.sonytimer.shutter.controller.CameraPhotoItem
import com.sonytimer.shutter.controller.GalleryListResult
import com.sonytimer.shutter.controller.PtpEvent
import com.sonytimer.shutter.controller.PtpTransportMode
import com.sonytimer.shutter.controller.UsbConnectionState
import com.sonytimer.shutter.protocol.SonyPtpIpProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 室外有线模式：纯 Kotlin 零依赖 USB MTP/PTP 传输实现（基于 Android 原生 android.mtp.MtpDevice）。
 *
 * 特性：
 * 1. 自动识别索尼相机（VID = 0x054C / 1356），插线即连并申请 USB 权限。
 * 2. 毫秒级拉取全卡 JPG 句柄列表，按需调用 MtpDevice.getThumbnail() 零原图渲染缩略图。
 * 3. 原图下载直接走原生 MtpDevice.importFile() 底层流式导出，不占 JVM 堆内存。
 * 4. 后台协程监听 MtpDevice.readEvent()，新拍照片自动通过统一 Flow<PtpEvent> 推送给图库。
 */
class AndroidUsbMtpTransport(
    context: Context
) : AndroidPtpTransport {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mtpMutex = Mutex()
    private val lifecycleMutex = Mutex()

    override val mode: PtpTransportMode = PtpTransportMode.USB_MTP

    private val _usbState = MutableStateFlow<UsbConnectionState>(UsbConnectionState.Disconnected)
    val usbState: StateFlow<UsbConnectionState> = _usbState.asStateFlow()

    override val isConnected: Boolean
        get() = _usbState.value is UsbConnectionState.Connected && mtpDevice != null

    private val _events = MutableSharedFlow<PtpEvent>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<PtpEvent> = _events.asSharedFlow()

    @Volatile
    private var activeDevice: UsbDevice? = null
    @Volatile
    private var usbConnection: UsbDeviceConnection? = null
    @Volatile
    private var mtpDevice: MtpDevice? = null

    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device = extractUsbDevice(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (device != null && granted) {
                        openDeviceAsync(device)
                    } else if (device != null) {
                        _usbState.value = UsbConnectionState.Error("未授予 USB 访问权限，请重新插拔或在弹窗中点击允许")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val device = extractUsbDevice(intent)
                    if (device != null && isSonyCameraDevice(device)) {
                        requestOrOpenDevice(device)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = extractUsbDevice(intent)
                    val current = activeDevice
                    if (device != null && (current == null || device.deviceId == current.deviceId)) {
                        scope.launch {
                            lifecycleMutex.withLock {
                                closeSessionLocked(emitDisconnected = true, reason = "USB 数据线已断开")
                            }
                        }
                    }
                }
            }
        }
    }

    init {
        registerReceiver()
        // 启动时静默检查是否已经插着索尼相机（不主动弹权限框打扰，仅在已授权时自动建立会话）
        autoConnectIfAlreadyPermitted()
    }

    fun handleUsbAttachedIntent(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val device = extractUsbDevice(intent) ?: return
        if (isSonyCameraDevice(device)) {
            requestOrOpenDevice(device)
        }
    }

    fun scanAndConnect() {
        val manager = usbManager
        if (manager == null) {
            _usbState.value = UsbConnectionState.Error("当前设备不支持 USB Host (OTG)")
            return
        }
        val sonyDevice = manager.deviceList.values.firstOrNull(::isSonyCameraDevice)
        if (sonyDevice == null) {
            _usbState.value = UsbConnectionState.Error(
                "未检测到 USB 连接的索尼相机，请用 Type-C 线直连并将相机 USB 模式设为「MTP」或「电脑遥控」"
            )
            return
        }
        requestOrOpenDevice(sonyDevice)
    }

    fun disconnect() {
        scope.launch {
            lifecycleMutex.withLock {
                closeSessionLocked(emitDisconnected = false, reason = null)
            }
        }
    }

    override suspend fun listPhotos(maxItems: Int): Result<GalleryListResult> = withContext(Dispatchers.IO) {
        val device = mtpDevice ?: return@withContext Result.failure(IllegalStateException("USB 相机未连接"))
        runCatching {
            mtpMutex.withLock {
                // 索尼 A7C2 刚插入 USB 处于 MTP 初始化阶段时 storageIds 可能短暂为空，短暂重试等待存储卡挂载就绪
                var storageIds = device.storageIds ?: intArrayOf()
                var attempts = 0
                while (storageIds.isEmpty() && attempts < STORAGE_READY_RETRIES) {
                    delay(STORAGE_READY_RETRY_DELAY_MS)
                    storageIds = device.storageIds ?: intArrayOf()
                    attempts++
                }

                if (storageIds.isEmpty()) {
                    return@withLock GalleryListResult(
                        photos = emptyList(),
                        notice = "未检测到相机存储卡，请确认已插入存储卡且相机 USB 连接模式为「影像传输(MTP)」。"
                    )
                }

                val isDummyOnly = storageIds.all { it == SonyPtpIpProtocol.STORAGE_REMOTE_DUMMY }
                if (isDummyOnly) {
                    return@withLock GalleryListResult(
                        photos = emptyList(),
                        notice = "当前相机 USB 处于「电脑遥控」模式，无法直接读取存储卡照片。请在相机 MENU → 设置 → USB → USB连接模式 切换为「影像传输(MTP)」后重新插拔数据线。"
                    )
                }

                val realStorages = storageIds.filter { it != SonyPtpIpProtocol.STORAGE_REMOTE_DUMMY }
                val items = ArrayList<CameraPhotoItem>()
                val seenHandles = HashSet<Int>()

                // 阶段 1：标准 MTP 目录树遍历（根目录 -1 -> DCIM -> 100MSDCF/101MSDCF 倒序）
                // 索尼 A7C2 等新机身在 MTP 模式下，getObjectHandles(storageId, 0, 0) 可能返回空或仅返回顶层目录，
                // 通过根目录 (-1) 精确遍历 DCIM 可兼顾兼容性与速度，并跳过 PRIVATE/M4ROOT 等视频目录。
                for (storageId in realStorages) {
                    if (items.size >= maxItems) break
                    collectPhotosFromDirectoryTree(
                        device = device,
                        storageId = storageId,
                        maxItems = maxItems,
                        seenHandles = seenHandles,
                        out = items
                    )
                }

                // 阶段 2：兜底平面查询（兼容少数不支持 parent=-1 的机身）
                if (items.isEmpty()) {
                    val flatHandles = LinkedHashSet<Int>()
                    for (storageId in realStorages) {
                        device.getObjectHandles(storageId, MtpConstants.FORMAT_EXIF_JPEG, 0)?.forEach {
                            flatHandles.add(it)
                        }
                        device.getObjectHandles(storageId, SonyPtpIpProtocol.FORMAT_SONY_ARW, 0)?.forEach {
                            flatHandles.add(it)
                        }
                        if (flatHandles.isEmpty()) {
                            device.getObjectHandles(storageId, 0, 0)?.forEach {
                                flatHandles.add(it)
                            }
                        }
                    }

                    for (handle in flatHandles.toList().asReversed()) {
                        if (items.size >= maxItems) break
                        if (!seenHandles.add(handle)) continue
                        val info = runCatching { device.getObjectInfo(handle) }.getOrNull() ?: continue
                        val photo = toCameraPhotoItemOrNull(handle, info) ?: continue
                        items.add(photo)
                    }
                }

                val notice = if (items.isEmpty()) {
                    "存储卡中未找到可显示的 JPG/RAW 照片。请确认相机处于「影像传输(MTP)」模式，且存储卡 DCIM 目录内已有照片。"
                } else {
                    null
                }
                GalleryListResult(photos = items, notice = notice)
            }
        }
    }

    private fun collectPhotosFromDirectoryTree(
        device: MtpDevice,
        storageId: Int,
        maxItems: Int,
        seenHandles: MutableSet<Int>,
        out: MutableList<CameraPhotoItem>
    ) {
        val rootHandles = device.getObjectHandles(storageId, 0, MTP_PARENT_ROOT) ?: return
        if (rootHandles.isEmpty()) return

        data class FolderEntry(val handle: Int, val name: String)

        val priorityFolders = ArrayList<FolderEntry>()
        val otherFolders = ArrayList<FolderEntry>()

        for (handle in rootHandles) {
            val info = runCatching { device.getObjectInfo(handle) }.getOrNull() ?: continue
            val name = info.name.orEmpty()
            if (info.format == MtpConstants.FORMAT_ASSOCIATION) {
                val upper = name.uppercase(Locale.US)
                if (upper in IGNORED_ROOT_FOLDERS) continue
                if (upper == "DCIM") {
                    priorityFolders.add(FolderEntry(handle, name))
                } else {
                    otherFolders.add(FolderEntry(handle, name))
                }
            } else {
                if (out.size < maxItems && seenHandles.add(handle)) {
                    toCameraPhotoItemOrNull(handle, info)?.let(out::add)
                }
            }
        }

        // 先扫 DCIM，若 DCIM 内已有照片则不再扫描其他无关目录
        for (folder in priorityFolders) {
            if (out.size >= maxItems) return
            traverseFolderRecursive(
                device = device,
                storageId = storageId,
                folderHandle = folder.handle,
                depth = 1,
                maxItems = maxItems,
                seenHandles = seenHandles,
                out = out
            )
        }
        if (out.isNotEmpty()) return

        for (folder in otherFolders.sortedByDescending { it.name }) {
            if (out.size >= maxItems) return
            traverseFolderRecursive(
                device = device,
                storageId = storageId,
                folderHandle = folder.handle,
                depth = 1,
                maxItems = maxItems,
                seenHandles = seenHandles,
                out = out
            )
        }
    }

    private fun traverseFolderRecursive(
        device: MtpDevice,
        storageId: Int,
        folderHandle: Int,
        depth: Int,
        maxItems: Int,
        seenHandles: MutableSet<Int>,
        out: MutableList<CameraPhotoItem>
    ) {
        if (depth > MAX_FOLDER_DEPTH || out.size >= maxItems) return
        val children = device.getObjectHandles(storageId, 0, folderHandle) ?: return
        if (children.isEmpty()) return

        val subFolders = ArrayList<Pair<Int, String>>()
        // 句柄倒序（最新拍摄的文件通常具有更大的句柄）
        for (idx in children.lastIndex downTo 0) {
            if (out.size >= maxItems) return
            val handle = children[idx]
            val info = runCatching { device.getObjectInfo(handle) }.getOrNull() ?: continue
            if (info.format == MtpConstants.FORMAT_ASSOCIATION) {
                subFolders.add(handle to info.name.orEmpty())
            } else if (seenHandles.add(handle)) {
                toCameraPhotoItemOrNull(handle, info)?.let(out::add)
            }
        }

        // 子目录按名称倒序遍历（如 102MSDCF -> 101MSDCF -> 100MSDCF），最新拍摄排最前
        for ((subHandle, _) in subFolders.sortedByDescending { it.second }) {
            if (out.size >= maxItems) return
            traverseFolderRecursive(
                device = device,
                storageId = storageId,
                folderHandle = subHandle,
                depth = depth + 1,
                maxItems = maxItems,
                seenHandles = seenHandles,
                out = out
            )
        }
    }

    private fun toCameraPhotoItemOrNull(handle: Int, info: MtpObjectInfo): CameraPhotoItem? {
        if (info.format == MtpConstants.FORMAT_ASSOCIATION) return null
        val name = info.name.orEmpty()
        if (!SonyPtpIpProtocol.isImageFormat(info.format, name)) return null
        val size = resolveObjectSize(info)
        val captureDate = when {
            info.dateCreated > 0L -> formatEpochMillis(info.dateCreated)
            info.dateModified > 0L -> formatEpochMillis(info.dateModified)
            else -> ""
        }
        return CameraPhotoItem(
            handle = handle,
            transport = PtpTransportMode.USB_MTP,
            filename = name,
            formatCode = info.format,
            sizeBytes = size,
            width = info.imagePixWidth,
            height = info.imagePixHeight,
            captureDate = captureDate,
            isRaw = SonyPtpIpProtocol.isRawFormat(info.format, name),
            metadataLoaded = true
        )
    }

    private fun resolveObjectSize(info: MtpObjectInfo): Long {
        val longSize = info.compressedSizeLong
        if (longSize > 0L) return longSize
        return info.compressedSize.toLong() and 0xFFFFFFFFL
    }

    override suspend fun getObjectInfo(item: CameraPhotoItem): Result<CameraPhotoItem> = withContext(Dispatchers.IO) {
        val device = mtpDevice ?: return@withContext Result.failure(IllegalStateException("USB 相机未连接"))
        runCatching {
            mtpMutex.withLock {
                val info = device.getObjectInfo(item.handle)
                    ?: throw IOException("无法读取照片信息 (#${item.handle})")
                val name = info.name.orEmpty()
                val size = resolveObjectSize(info)
                val captureDate = if (info.dateCreated > 0L) {
                    formatEpochMillis(info.dateCreated)
                } else if (info.dateModified > 0L) {
                    formatEpochMillis(info.dateModified)
                } else {
                    ""
                }
                item.copy(
                    filename = name.ifBlank { item.filename },
                    formatCode = info.format,
                    sizeBytes = size.coerceAtLeast(0L),
                    width = info.imagePixWidth,
                    height = info.imagePixHeight,
                    captureDate = captureDate,
                    isRaw = SonyPtpIpProtocol.isRawFormat(info.format, name),
                    metadataLoaded = true
                )
            }
        }
    }

    override suspend fun getThumbnailBytes(item: CameraPhotoItem): Result<ByteArray> = withContext(Dispatchers.IO) {
        val device = mtpDevice ?: return@withContext Result.failure(IllegalStateException("USB 相机未连接"))
        runCatching {
            mtpMutex.withLock {
                val bytes = device.getThumbnail(item.handle)
                if (bytes == null || bytes.isEmpty()) {
                    throw IOException("该照片无内嵌缩略图")
                }
                bytes
            }
        }
    }

    override suspend fun readPartialObject(
        item: CameraPhotoItem,
        offset: Long,
        maxBytes: Int
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val device = mtpDevice ?: return@withContext Result.failure(IllegalStateException("USB 相机未连接"))
        runCatching {
            mtpMutex.withLock {
                val buffer = ByteArray(maxBytes)
                val read = device.getPartialObject(item.handle, offset, maxBytes.toLong(), buffer)
                if (read <= 0L) {
                    throw IOException("USB 分块读取返回空数据")
                }
                if (read.toInt() == buffer.size) buffer else buffer.copyOf(read.toInt())
            }
        }
    }

    override suspend fun exportOriginalToFile(
        item: CameraPhotoItem,
        destFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): Result<Long> = withContext(Dispatchers.IO) {
        val device = mtpDevice ?: return@withContext Result.failure(IllegalStateException("USB 相机未连接"))
        runCatching {
            mtpMutex.withLock {
                val expectedSize = item.sizeBytes.coerceAtLeast(0L)
                onProgress(0L, expectedSize)

                val imported = device.importFile(item.handle, destFile.absolutePath)
                if (imported && destFile.exists() && destFile.length() > 0L) {
                    val actualSize = destFile.length()
                    onProgress(actualSize, actualSize)
                    return@withLock actualSize
                }

                // 回退：部分机身/格式若 importFile 返回 false，则通过 getObject 读取
                val objInfo = device.getObjectInfo(item.handle)
                val objSizeLong = objInfo?.let(::resolveObjectSize) ?: item.sizeBytes
                if (objSizeLong <= 0L || objSizeLong > MAX_FALLBACK_IN_MEMORY_BYTES) {
                    throw IOException("USB 导入原图失败，请确认相机未进入休眠")
                }
                val bytes = device.getObject(item.handle, objSizeLong.toInt())
                    ?: throw IOException("USB 读取原图失败")
                FileOutputStream(destFile).use { it.write(bytes) }
                val actualSize = bytes.size.toLong()
                onProgress(actualSize, actualSize)
                actualSize
            }
        }.onFailure {
            runCatching { if (destFile.exists()) destFile.delete() }
        }
    }

    fun release() {
        unregisterReceiver()
        runCatching { mtpDevice?.close() }
        runCatching { usbConnection?.close() }
        mtpDevice = null
        usbConnection = null
        activeDevice = null
        scope.cancel()
    }

    private fun autoConnectIfAlreadyPermitted() {
        val manager = usbManager ?: return
        val sonyDevice = manager.deviceList.values.firstOrNull(::isSonyCameraDevice) ?: return
        if (manager.hasPermission(sonyDevice)) {
            openDeviceAsync(sonyDevice)
        } else {
            val label = sonyDevice.productName?.takeIf { it.isNotBlank() } ?: "Sony Camera"
            _usbState.value = UsbConnectionState.PermissionRequired(label)
        }
    }

    private fun requestOrOpenDevice(device: UsbDevice) {
        val manager = usbManager ?: return
        val label = device.productName?.takeIf { it.isNotBlank() } ?: "Sony Camera"
        if (manager.hasPermission(device)) {
            openDeviceAsync(device)
        } else {
            _usbState.value = UsbConnectionState.PermissionRequired(label)
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(appContext, 0, intent, flags)
            manager.requestPermission(device, pendingIntent)
        }
    }

    private fun openDeviceAsync(device: UsbDevice) {
        scope.launch {
            lifecycleMutex.withLock {
                val manager = usbManager ?: return@withLock
                val label = device.productName?.takeIf { it.isNotBlank() } ?: "Sony Camera"
                if (activeDevice?.deviceId == device.deviceId && mtpDevice != null) {
                    return@withLock
                }
                closeSessionLocked(emitDisconnected = false, reason = null)
                _usbState.value = UsbConnectionState.Connecting(label)

                if (!hasMtpOrPtpInterface(device)) {
                    _usbState.value = UsbConnectionState.Error(
                        "检测到索尼相机当前 USB 模式不是 MTP（可能为大容量存储 MSC 或 USB 流式传输）。" +
                            "请在相机 MENU → 设置 → USB → USB连接模式 设为「影像传输(MTP)」后重新插拔数据线。"
                    )
                    return@withLock
                }

                var openedConnection: UsbDeviceConnection? = null
                var openedMtp: MtpDevice? = null
                for (attempt in 1..MTP_OPEN_RETRIES) {
                    val connection = manager.openDevice(device)
                    if (connection == null) {
                        if (attempt < MTP_OPEN_RETRIES) {
                            delay(MTP_OPEN_RETRY_DELAY_MS)
                            continue
                        }
                        _usbState.value = UsbConnectionState.Error("无法打开 USB 设备连接，请重新插拔数据线")
                        return@withLock
                    }

                    val mtp = MtpDevice(device)
                    val opened = runCatching { mtp.open(connection) }.getOrDefault(false)
                    if (opened) {
                        openedConnection = connection
                        openedMtp = mtp
                        break
                    } else {
                        runCatching { mtp.close() }
                        runCatching { connection.close() }
                        if (attempt < MTP_OPEN_RETRIES) {
                            delay(MTP_OPEN_RETRY_DELAY_MS)
                        }
                    }
                }

                val finalConnection = openedConnection
                val finalMtp = openedMtp
                if (finalConnection == null || finalMtp == null) {
                    _usbState.value = UsbConnectionState.Error(
                        "MTP 会话打开失败。请确认相机 MENU → 设置 → USB → USB连接模式 为「影像传输(MTP)」，" +
                            "USB LUN 设置为「单一」，且未被系统相册或 Creators' App 占用后重新插拔。"
                    )
                    return@withLock
                }

                activeDevice = device
                usbConnection = finalConnection
                mtpDevice = finalMtp
                val productName = runCatching { finalMtp.deviceInfo?.model }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: label
                _usbState.value = UsbConnectionState.Connected(
                    deviceName = device.deviceName,
                    productName = productName
                )
            }
        }
    }

    private fun closeSessionLocked(emitDisconnected: Boolean, reason: String?) {
        runCatching { mtpDevice?.close() }
        runCatching { usbConnection?.close() }
        mtpDevice = null
        usbConnection = null
        activeDevice = null
        _usbState.value = UsbConnectionState.Disconnected

        if (emitDisconnected) {
            _events.tryEmit(PtpEvent.TransportDisconnected(PtpTransportMode.USB_MTP, reason))
        }
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            appContext,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
    }

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(usbReceiver) }
        receiverRegistered = false
    }

    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private fun isSonyCameraDevice(device: UsbDevice): Boolean {
        return device.vendorId == SONY_USB_VENDOR_ID
    }

    private fun hasMtpOrPtpInterface(device: UsbDevice): Boolean {
        if (device.interfaceCount == 0) return true
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE ||
                intf.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC
            ) {
                return true
            }
        }
        return false
    }

    private fun formatEpochMillis(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return sdf.format(Date(epochMs))
    }

    companion object {
        const val SONY_USB_VENDOR_ID: Int = 0x054C // 1356
        private const val ACTION_USB_PERMISSION = "com.sonytimer.shutter.USB_PERMISSION"
        private const val MAX_FALLBACK_IN_MEMORY_BYTES = 64 * 1024 * 1024
        private const val MTP_PARENT_ROOT = -1 // 0xFFFFFFFF: MTP 规范根目录句柄
        private const val MAX_FOLDER_DEPTH = 4
        private const val MTP_OPEN_RETRIES = 3
        private const val MTP_OPEN_RETRY_DELAY_MS = 450L
        private const val STORAGE_READY_RETRIES = 4
        private const val STORAGE_READY_RETRY_DELAY_MS = 500L
        private val IGNORED_ROOT_FOLDERS = setOf(
            "PRIVATE",
            "AVF_INFO",
            "M4ROOT",
            "MP_ROOT",
            "SYSTEM",
            "SONY",
            "MISC"
        )
    }
}
