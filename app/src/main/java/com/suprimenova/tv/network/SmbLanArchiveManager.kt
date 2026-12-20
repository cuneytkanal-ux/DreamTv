package com.suprimenova.tv.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.PipeShare
import com.suprimenova.tv.model.DiscoveredNasDevice
import com.suprimenova.tv.model.MusicTrack
import com.suprimenova.tv.model.NasFolderNode
import com.suprimenova.tv.model.SmbShareConfig
import com.suprimenova.tv.model.StreamSource
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.util.concurrent.atomic.AtomicBoolean
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class SmbLanArchiveManager(private val proxyPort: Int = 18995) {
    private val smbConfig = SmbConfig.builder()
        .withTimeout(8, TimeUnit.SECONDS)
        .withSoTimeout(12, TimeUnit.SECONDS)
        .build()
    private val smbClient = SMBClient(smbConfig)
    private var proxyServer: SmbHttpBridge? = null
    private var sharesRegistry: List<SmbShareConfig> = emptyList()

    private val videoExts = setOf("mkv", "mp4", "avi", "ts", "webm", "m4v", "mov", "m2ts")
    private val audioExts = setOf("flac", "mp3", "wav", "m4a", "ogg", "aac")

    fun ensureBridgeRunning(shares: List<SmbShareConfig>) {
        sharesRegistry = shares
        if (proxyServer == null) {
            proxyServer = SmbHttpBridge(proxyPort)
            runCatching { proxyServer?.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        }
    }

    suspend fun discoverNetworkDevices(context: Context): List<DiscoveredNasDevice> = withContext(Dispatchers.IO) {
        val foundMap = ConcurrentHashMap<String, DiscoveredNasDevice>()

        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        val nsdStarted = AtomicBoolean(false)
        val resolvingBusy = AtomicBoolean(false)
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) { nsdStarted.set(true) }
            override fun onServiceFound(service: NsdServiceInfo) {
                if (resolvingBusy.compareAndSet(false, true)) {
                    runCatching {
                        nsdManager?.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                                resolvingBusy.set(false)
                            }
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                resolvingBusy.set(false)
                                val hostIp = resolved.host?.hostAddress ?: return
                                if (!hostIp.contains(":")) {
                                    val cleanName = resolved.serviceName.ifBlank { hostIp }
                                    foundMap[hostIp] = DiscoveredNasDevice(hostIp, cleanName, "Ağ NAS / SMB Sunucusu")
                                }
                            }
                        })
                    }.onFailure { resolvingBusy.set(false) }
                }
            }
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) { nsdStarted.set(false) }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { nsdStarted.set(false) }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        runCatching { nsdManager?.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener) }

        val localIps = findLocalIpv4Addresses()
        val prefixes = localIps.mapNotNull { ip ->
            val parts = ip.split(".")
            if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}" else null
        }.distinct()

        val semaphore = Semaphore(48)
        coroutineScope {
            val scanJobs = prefixes.flatMap { prefix ->
                (1..254).map { hostNum ->
                    val candidateIp = "$prefix.$hostNum"
                    async {
                        if (candidateIp in localIps) return@async
                        semaphore.withPermit {
                            val open445 = isTcpPortOpen(candidateIp, 445, 340)
                            val open139 = if (!open445) isTcpPortOpen(candidateIp, 139, 250) else false
                            if (open445 || open139) {
                                val existing = foundMap[candidateIp]
                                val netbiosName = queryNetBiosName(candidateIp)
                                val revDns = runCatching {
                                    InetAddress.getByName(candidateIp).canonicalHostName
                                        .takeIf { it != candidateIp && !it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) }
                                        ?.substringBefore(".")
                                }.getOrNull()

                                val friendly = existing?.displayName?.takeIf { it != candidateIp }
                                    ?: netbiosName
                                    ?: revDns
                                    ?: if (hostNum == 1) "Modem / Router USB ($candidateIp)" else "NAS / PC ($candidateIp)"

                                val kind = when {
                                    hostNum == 1 -> "Modem / Router USB Arşivi"
                                    friendly.contains("NAS", true) || friendly.contains("DISKSTATION", true) || friendly.contains("QNAP", true) -> "NAS Depolama Sunucusu"
                                    else -> "Yerel Ağ Bilgisayarı / NAS"
                                }
                                foundMap[candidateIp] = DiscoveredNasDevice(candidateIp, friendly, kind)
                            }
                        }
                    }
                }
            }
            scanJobs.forEach { it.await() }
        }

        delay(250)
        if (nsdStarted.get()) { runCatching { nsdManager?.stopServiceDiscovery(discoveryListener) } }

        foundMap.values.sortedWith(compareBy({ !it.deviceType.contains("NAS") }, { it.displayName }))
    }

    suspend fun authenticateAndDiscoverShares(
        host: String,
        username: String,
        password: String
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            smbClient.connect(host).use { conn ->
                val session = authenticateWithFallback(conn, username, password)
                val discovered = LinkedHashSet<String>()

                runCatching { discovered.addAll(rpcEnumShares(session, host)) }

                if (discovered.isEmpty()) {
                    val commonNames = listOf(
                        "Media", "Video", "Videos", "Movies", "Filmler", "Diziler", "Public",
                        "Multimedia", "Shared", "Share", "USB", "USB_Storage", "Disk1", "Downloads",
                        "Music", "Arsiv", "Archive", "Cinema", "Data", "Storage", "Home", "Users",
                        "sda1", "sdb1", "usb1_1", "hdd", "nas", "film"
                    )
                    for (cand in commonNames) {
                        runCatching {
                            val sh = session.connectShare(cand)
                            if (sh is DiskShare) discovered.add(cand)
                            sh.close()
                        }
                    }
                }

                discovered.filterNot { it.endsWith("$") || it.equals("IPC$", true) || it.equals("print$", true) }
            }
        }
    }

    suspend fun browseShareDirectory(
        cfg: SmbShareConfig,
        shareIndex: Int,
        subPath: String,
        allShares: List<SmbShareConfig>
    ): Result<List<NasFolderNode>> = withContext(Dispatchers.IO) {
        ensureBridgeRunning(allShares)
        runCatching {
            smbClient.connect(cfg.host).use { conn ->
                val session = authenticateWithFallback(conn, cfg.username, cfg.password)
                val share = session.connectShare(cfg.shareName) as? DiskShare
                    ?: throw IllegalStateException("'${cfg.shareName}' paylaşımına erişilemedi.")

                val cleanBase = cfg.folderPath.trim('/', '\\')
                val cleanSub = subPath.trim('/', '\\')
                val targetPath = listOf(cleanBase, cleanSub).filter { it.isNotEmpty() }.joinToString("\\")

                val nodes = mutableListOf<NasFolderNode>()
                for (item in share.list(targetPath)) {
                    val name = item.fileName
                    if (name == "." || name == ".." || name.startsWith("._")) continue

                    val isDir = EnumWithValue.EnumUtils.isSet(item.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)
                    val nextSub = if (cleanSub.isEmpty()) name else "$cleanSub\\$name"
                    val fullRel = if (targetPath.isEmpty()) name else "$targetPath\\$name"

                    if (isDir) {
                        nodes.add(NasFolderNode(name, true, nextSub, mediaKind = "FOLDER"))
                    } else {
                        val ext = name.substringAfterLast('.', "").lowercase()
                        if (ext in videoExts || ext in audioExts) {
                            val encoded = URLEncoder.encode(fullRel, "UTF-8")
                            val url = "http://127.0.0.1:$proxyPort/smb?idx=$shareIndex&path=$encoded"
                            val sizeMb = item.endOfFile / (1024.0 * 1024.0)
                            val sizeText = if (sizeMb >= 1024.0) String.format("%.2f GB", sizeMb / 1024.0) else String.format("%.0f MB", sizeMb)
                            nodes.add(
                                NasFolderNode(
                                    name = name,
                                    isDirectory = false,
                                    relativePath = nextSub,
                                    streamUrl = url,
                                    sizeLabel = sizeText,
                                    mediaKind = if (ext in videoExts) "VIDEO" else "AUDIO"
                                )
                            )
                        }
                    }
                }
                nodes.sortedWith(compareBy<NasFolderNode> { !it.isDirectory }.thenBy { it.name.lowercase() })
            }
        }
    }

    suspend fun scanLanArchive(shares: List<SmbShareConfig>): Pair<List<StreamSource>, List<MusicTrack>> =
        withContext(Dispatchers.IO) {
            ensureBridgeRunning(shares)
            val videos = mutableListOf<StreamSource>()
            val tracks = mutableListOf<MusicTrack>()

            shares.forEachIndexed { shareIndex, cfg ->
                runCatching {
                    smbClient.connect(cfg.host).use { conn ->
                        val session = authenticateWithFallback(conn, cfg.username, cfg.password)
                        val share = session.connectShare(cfg.shareName) as? DiskShare ?: return@use
                        val rootPath = cfg.folderPath.trim('/', '\\')

                        fun walkDirectory(currentPath: String, depth: Int) {
                            if (depth > 3 || videos.size + tracks.size > 400) return
                            val listing = runCatching { share.list(currentPath) }.getOrNull() ?: return
                            for (item in listing) {
                                val fileName = item.fileName
                                if (fileName == "." || fileName == ".." || fileName.startsWith("._") || fileName.startsWith("@eaDir") || fileName.startsWith("#recycle")) continue
                                val relPath = if (currentPath.isEmpty()) fileName else "$currentPath\\$fileName"
                                val isDir = EnumWithValue.EnumUtils.isSet(item.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)

                                if (isDir) {
                                    walkDirectory(relPath, depth + 1)
                                } else {
                                    val ext = fileName.substringAfterLast('.', "").lowercase()
                                    val encoded = URLEncoder.encode(relPath, "UTF-8")
                                    val streamUrl = "http://127.0.0.1:$proxyPort/smb?idx=$shareIndex&path=$encoded"

                                    if (ext in videoExts) {
                                        videos.add(StreamSource("[${cfg.name}] $fileName", streamUrl, badge = "EV ARŞİVİ", priority = 1))
                                    } else if (ext in audioExts) {
                                        tracks.add(
                                            MusicTrack(
                                                id = "smb_${shareIndex}_${relPath.hashCode()}",
                                                title = fileName.substringBeforeLast('.'),
                                                artist = "NAS (${cfg.name})",
                                                album = ext.uppercase(),
                                                streamUrl = streamUrl,
                                                sourceType = "LAN"
                                            )
                                        )
                                    }
                                }
                            }
                        }

                        walkDirectory(rootPath, 0)
                    }
                }
            }
            videos to tracks
        }

    private fun authenticateWithFallback(
        conn: com.hierynomus.smbj.connection.Connection,
        username: String,
        password: String
    ): Session {
        val cleanUser = username.trim()
        if (cleanUser.isNotEmpty()) {
            val domain = if ("\\" in cleanUser) cleanUser.substringBefore("\\") else ""
            val shortUser = if ("\\" in cleanUser) cleanUser.substringAfter("\\") else cleanUser
            return conn.authenticate(AuthenticationContext(shortUser, password.toCharArray(), domain))
        }
        return runCatching { conn.authenticate(AuthenticationContext.guest()) }
            .getOrElse { conn.authenticate(AuthenticationContext.anonymous()) }
    }

    private fun rpcEnumShares(session: Session, host: String): List<String> {
        val pipeShare = session.connectShare("IPC$") as? PipeShare ?: return emptyList()
        pipeShare.use { ipc ->
            val pipe = ipc.open(
                "srvsvc",
                SMB2ImpersonationLevel.Impersonation,
                EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            )
            pipe.use { namedPipe ->
                val bindPdu = byteArrayOf(
                    0x05, 0x00, 0x0b, 0x03, 0x10, 0x00, 0x00, 0x00,
                    0x48, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00,
                    0xb8.toByte(), 0x10, 0xb8.toByte(), 0x10, 0x00, 0x00, 0x00, 0x00,
                    0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00,
                    0xc8.toByte(), 0x4f, 0x32, 0x4b, 0x70, 0x16, 0xd3.toByte(), 0x01,
                    0x12, 0x78, 0x5a, 0x47, 0xbf.toByte(), 0x6e, 0xe1.toByte(), 0x88.toByte(),
                    0x03, 0x00, 0x00, 0x00,
                    0x04, 0x5d, 0x88.toByte(), 0x8a.toByte(), 0xeb.toByte(), 0x1c, 0xc9.toByte(), 0x11,
                    0x9f.toByte(), 0xe8.toByte(), 0x08, 0x00, 0x2b, 0x10, 0x48, 0x60,
                    0x02, 0x00, 0x00, 0x00
                )
                val bindAck = namedPipe.transact(bindPdu)
                if (bindAck.size < 16 || bindAck[2].toInt() != 0x0c) return emptyList()

                val serverUnc = "\\\\$host\u0000"
                val serverUtf16 = serverUnc.toByteArray(Charsets.UTF_16LE)
                val charCount = serverUnc.length
                val padLen = (4 - (serverUtf16.size % 4)) % 4

                val stubBuf = ByteBuffer.allocate(64 + serverUtf16.size + padLen).order(ByteOrder.LITTLE_ENDIAN)
                stubBuf.putInt(0x00020000)
                stubBuf.putInt(charCount)
                stubBuf.putInt(0)
                stubBuf.putInt(charCount)
                stubBuf.put(serverUtf16)
                repeat(padLen) { stubBuf.put(0) }

                stubBuf.putInt(1)
                stubBuf.putInt(1)
                stubBuf.putInt(0x00020004)
                stubBuf.putInt(0)
                stubBuf.putInt(0)
                stubBuf.putInt(-1)
                stubBuf.putInt(0x00020008)
                stubBuf.putInt(0)

                val stubBytes = stubBuf.array().copyOf(stubBuf.position())
                val totalFragLen = 24 + stubBytes.size
                val reqBuf = ByteBuffer.allocate(totalFragLen).order(ByteOrder.LITTLE_ENDIAN)
                reqBuf.put(byteArrayOf(0x05, 0x00, 0x00, 0x03, 0x10, 0x00, 0x00, 0x00))
                reqBuf.putShort(totalFragLen.toShort())
                reqBuf.putShort(0)
                reqBuf.putInt(2)
                reqBuf.putInt(stubBytes.size)
                reqBuf.putShort(0)
                reqBuf.putShort(15)
                reqBuf.put(stubBytes)

                val resp = namedPipe.transact(reqBuf.array())
                if (resp.size <= 36) return emptyList()
                return parseNdrShareInfo1Stub(resp)
            }
        }
    }

    private fun parseNdrShareInfo1Stub(resp: ByteArray): List<String> {
        return runCatching {
            val buf = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(24)
            val level = buf.int
            val switchVal = buf.int
            if (level != 1 || switchVal != 1) return emptyList()
            val containerPtr = buf.int
            if (containerPtr == 0) return emptyList()
            val entriesRead = buf.int
            val arrayPtr = buf.int
            if (entriesRead <= 0 || entriesRead > 512 || arrayPtr == 0) return emptyList()

            val maxCount = buf.int
            if (maxCount < entriesRead) return emptyList()

            data class RawShareHeader(val namePtr: Int, val type: Int, val remarkPtr: Int)
            val headers = (0 until entriesRead).map { RawShareHeader(buf.int, buf.int, buf.int) }

            fun readConformantVaryingString(): String {
                val rem = buf.position() % 4
                if (rem != 0) buf.position(buf.position() + (4 - rem))
                val maxChars = buf.int
                val offsetChars = buf.int
                val actualChars = buf.int
                if (actualChars <= 0 || actualChars > 1024 || buf.remaining() < actualChars * 2) return ""
                val strBytes = ByteArray(actualChars * 2)
                buf.get(strBytes)
                if (offsetChars == 0 && maxChars >= actualChars) {
                    return String(strBytes, Charsets.UTF_16LE).trimEnd('\u0000')
                }
                return String(strBytes, Charsets.UTF_16LE).trimEnd('\u0000')
            }

            val names = mutableListOf<String>()
            for (h in headers) {
                val shareName = if (h.namePtr != 0) readConformantVaryingString() else ""
                if (h.remarkPtr != 0) readConformantVaryingString()
                val baseType = h.type and 0x0FFFFFFF
                if (baseType == 0 && shareName.isNotBlank() && !shareName.endsWith("$")) {
                    names.add(shareName)
                }
            }
            names
        }.getOrDefault(emptyList())
    }

    private fun isTcpPortOpen(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun queryNetBiosName(ip: String): String? {
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 280
                val query = byteArrayOf(
                    0x82.toByte(), 0x28, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                    0x20, 0x43, 0x4b, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                    0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                    0x41, 0x41, 0x41, 0x41, 0x41, 0x00, 0x00, 0x21, 0x00, 0x01
                )
                val addr = InetAddress.getByName(ip)
                socket.send(DatagramPacket(query, query.size, addr, 137))
                val respBuf = ByteArray(512)
                val respPkt = DatagramPacket(respBuf, respBuf.size)
                socket.receive(respPkt)
                if (respPkt.length > 57) {
                    val numNames = respBuf[56].toInt() and 0xFF
                    var offset = 57
                    repeat(numNames) {
                        if (offset + 18 <= respPkt.length) {
                            val rawName = String(respBuf, offset, 15, Charsets.US_ASCII).trim()
                            val suffix = respBuf[offset + 15].toInt() and 0xFF
                            val flags = ((respBuf[offset + 16].toInt() and 0xFF) shl 8) or (respBuf[offset + 17].toInt() and 0xFF)
                            val isGroup = (flags and 0x8000) != 0
                            if (!isGroup && (suffix == 0x20 || suffix == 0x00) && rawName.isNotEmpty()) {
                                return rawName
                            }
                            offset += 18
                        }
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findLocalIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { result.add(it) }
                    }
                }
            }
        }
        return result
    }

    private inner class SmbHttpBridge(port: Int) : NanoHTTPD("127.0.0.1", port) {
        override fun serve(session: IHTTPSession): Response {
            if (session.uri != "/smb") return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
            val idx = session.parms["idx"]?.toIntOrNull() ?: return newFixedLengthResponse("Invalid share")
            val filePath = session.parms["path"] ?: return newFixedLengthResponse("Missing path")
            val cfg = sharesRegistry.getOrNull(idx) ?: return newFixedLengthResponse("Share missing")

            val ext = filePath.substringAfterLast('.', "").lowercase()
            val mimeType = when (ext) {
                "mkv" -> "video/x-matroska"
                "mp4", "m4v" -> "video/mp4"
                "avi" -> "video/x-msvideo"
                "ts", "m2ts" -> "video/mp2t"
                "webm" -> "video/webm"
                "flac" -> "audio/flac"
                "mp3" -> "audio/mpeg"
                else -> "application/octet-stream"
            }

            return try {
                val conn = smbClient.connect(cfg.host)
                val smbSession = authenticateWithFallback(conn, cfg.username, cfg.password)
                val diskShare = smbSession.connectShare(cfg.shareName) as DiskShare
                val smbFile = diskShare.openFile(
                    filePath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
                val totalSize = smbFile.fileInformation.standardInformation.endOfFile
                val rawStream: InputStream = smbFile.inputStream
                val safeStream = object : FilterInputStream(rawStream) {
                    private val closed = AtomicBoolean(false)
                    override fun close() {
                        if (closed.compareAndSet(false, true)) {
                            runCatching { super.close() }
                            runCatching { smbFile.close() }
                            runCatching { diskShare.close() }
                            runCatching { smbSession.close() }
                            runCatching { conn.close() }
                        }
                    }
                }
                val rangeHeader = session.headers["range"]
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val start = rangeHeader.removePrefix("bytes=").substringBefore("-").toLongOrNull() ?: 0L
                    safeStream.skip(start)
                    newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mimeType, safeStream, totalSize - start).apply {
                        addHeader("Accept-Ranges", "bytes")
                        addHeader("Content-Range", "bytes $start-${totalSize - 1}/$totalSize")
                    }
                } else {
                    newFixedLengthResponse(Response.Status.OK, mimeType, safeStream, totalSize).apply {
                        addHeader("Accept-Ranges", "bytes")
                    }
                }
            } catch (e: Exception) {
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "SMB Error")
            }
        }
    }
}
