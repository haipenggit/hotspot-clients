package com.bob.hotspotclients

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lists devices connected to this phone's Wi-Fi hotspot, with names.
 *
 * Ordinary LAN scanner apps fail on the hotspot host because they scan the
 * Wi-Fi/cellular subnet. This app instead enumerates every network
 * interface, finds the hotspot (SoftAP) interface, and probes its /24.
 * Device names come from mDNS (Bonjour), NetBIOS and reverse DNS;
 * Android does not let ordinary apps read other devices' MAC addresses.
 */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var selfSection: LinearLayout
    private lateinit var hotspotSection: LinearLayout
    private lateinit var wifiSection: LinearLayout
    private lateinit var scanButton: Button

    private val mdnsNames = ConcurrentHashMap<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setBackgroundColor(Color.rgb(245, 246, 248))
        }

        root.addView(TextView(this).apply {
            text = "热点连接设备"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(20, 20, 20))
        })
        status = TextView(this).apply {
            text = "开着个人热点，点下面按钮扫描"
            textSize = 14f
            setTextColor(Color.GRAY)
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(status)

        scanButton = Button(this).apply {
            text = "扫描"
            setOnClickListener { scan() }
        }
        root.addView(scanButton)

        progress = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = android.view.View.GONE
        }
        root.addView(progress)

        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        selfSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hotspotSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wifiSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollContent.addView(wifiSection)
        scrollContent.addView(hotspotSection)
        root.addView(ScrollView(this).apply { addView(scrollContent) })

        setContentView(root)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- UI helpers ----------

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.rgb(20, 20, 20))
        setPadding(0, dp(18), 0, dp(8))
    }

    private fun card(title: String, subtitle: String, accent: Boolean = false,
                     onClick: (() -> Unit)? = null): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (onClick != null) setOnClickListener { onClick() }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(if (accent) Color.rgb(232, 240, 254) else Color.WHITE)
                setStroke(dp(1), Color.rgb(220, 224, 230))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(20, 20, 20))
        })
        if (subtitle.isNotEmpty()) {
            card.addView(TextView(this).apply {
                text = subtitle
                textSize = 13f
                setTextColor(Color.GRAY)
                setPadding(0, dp(2), 0, 0)
            })
        }
        return card
    }

    private fun emptyHint(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(Color.GRAY)
        gravity = Gravity.CENTER
        setPadding(0, dp(12), 0, dp(12))
    }

    // ---------- Network ----------

    private enum class Kind { HOTSPOT, WIFI, OTHER }
    private data class Iface(val name: String, val address: Inet4Address,
                             val nif: NetworkInterface, val kind: Kind)
    private data class Device(val ip: String, val name: String?, val openPorts: List<Int>)

    private fun ipv4Interfaces(): List<Iface> {
        val result = mutableListOf<Iface>()
        val interfaces = try {
            Collections.list(NetworkInterface.getNetworkInterfaces())
        } catch (e: Exception) {
            return result
        }
        for (iface in interfaces) {
            val addrs = try {
                Collections.list(iface.inetAddresses)
            } catch (e: Exception) {
                continue
            }
            for (addr in addrs) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    // ColorOS/OnePlus often names the hotspot interface
                    // wlan1 (or ap_br_wlan2), not ap0. Heuristics: ap/swlan
                    // in the name, a wlan interface other than wlan0, or a
                    // private gateway address ending in .1 means hotspot.
                    val ipText = addr.hostAddress ?: ""
                    val kind = when {
                        iface.name.contains("ap") || iface.name.startsWith("swlan") ->
                            Kind.HOTSPOT
                        iface.name.startsWith("wlan") && iface.name != "wlan0" ->
                            Kind.HOTSPOT
                        ipText.endsWith(".1") && iface.name.startsWith("wlan") ->
                            Kind.HOTSPOT
                        iface.name.startsWith("wlan") -> Kind.WIFI
                        else -> Kind.OTHER
                    }
                    result.add(Iface(iface.name, addr, iface, kind))
                }
            }
        }
        return result
    }

    /** Hotspot interfaces are usually ap/swlan/wlan1; cellular is rmnet/ccmni. */
    private fun hotspotCandidates(ifaces: List<Iface>): List<Iface> {
        val cellularPrefixes = listOf("rmnet", "ccmni", "tun", "ppp", "clat")
        return ifaces.filter { iface ->
            val ip = iface.address.hostAddress ?: ""
            val isPrivate = ip.startsWith("192.168.") || ip.startsWith("10.") ||
                (ip.startsWith("172.") && ip.split(".").getOrNull(1)?.toIntOrNull() in 16..31)
            isPrivate && cellularPrefixes.none { iface.name.startsWith(it) }
        }.sortedByDescending { iface ->
            when {
                iface.name.startsWith("ap") -> 3
                iface.name.startsWith("swlan") -> 2
                iface.name.startsWith("wlan") -> 1
                else -> 0
            }
        }
    }

    private fun scan() {
        scanButton.isEnabled = false
        progress.visibility = android.view.View.VISIBLE
        status.text = "扫描中…"
        selfSection.removeAllViews()
        hotspotSection.removeAllViews()
        wifiSection.removeAllViews()
        mdnsNames.clear()
        startMdnsDiscovery()

        Thread {
            val ifaces = ipv4Interfaces()
            val candidates = hotspotCandidates(ifaces)
            val hotspotIfaces = candidates.filter { it.kind == Kind.HOTSPOT }
            val wifiIfaces = candidates.filter { it.kind == Kind.WIFI }
            val selfIps = candidates.mapNotNull { it.address.hostAddress }.toSet()

            runOnUiThread {
                wifiSection.addView(sectionTitle("WiFi组"))
                if (wifiIfaces.isEmpty()) {
                    wifiSection.addView(emptyHint("未连接WiFi"))
                } else {
                    wifiIfaces.forEach { iface ->
                        wifiSection.addView(card("本机IP（WiFi）",
                            "${iface.address.hostAddress} · 网卡 ${iface.name}", accent = true))
                    }
                    wifiSection.addView(emptyHint("扫描WiFi设备中…"))
                }
                hotspotSection.addView(sectionTitle("热点组"))
                if (hotspotIfaces.isEmpty()) {
                    hotspotSection.addView(emptyHint("热点未开启"))
                } else {
                    hotspotIfaces.forEach { iface ->
                        hotspotSection.addView(card("本机IP（热点网关）",
                            "${iface.address.hostAddress} · 网卡 ${iface.name}", accent = true))
                    }
                    hotspotSection.addView(emptyHint("扫描热点设备中…"))
                }
            }

            // Raw mDNS queries bound to each interface (NsdManager only
            // browses the default network, so hotspot clients are missed).
            val rawNames = ConcurrentHashMap<String, String>()
            val mdnsThreads = candidates.map { iface ->
                Thread { rawNames.putAll(mdnsQuery(iface)) }.apply { start() }
            }
            val ssdpNames = ConcurrentHashMap<String, String>()
            val ssdpThreads = candidates.map { iface ->
                Thread { ssdpNames.putAll(ssdpQuery(iface)) }.apply { start() }
            }

            fun scanGroup(group: List<Iface>): List<Device> {
                val devices = mutableListOf<Device>()
                for (iface in group) {
                    val self = iface.address.hostAddress ?: continue
                    val prefix = self.substringBeforeLast(".")
                    val alive = probeSubnet(prefix)
                    mdnsThreads.forEach { it.join(3000) }
                    ssdpThreads.forEach { it.join(3000) }
                    for (ip in alive.keys.sortedBy {
                        it.substringAfterLast(".").toIntOrNull() ?: 0 }) {
                        if (ip in selfIps) continue
                        val ports = alive[ip].orEmpty()
                        val name = savedLabel(ip) ?: rawNames[ip] ?: mdnsNames[ip] ?: ssdpNames[ip]
                            ?: mdnsUnicastName(ip) ?: netbiosName(ip) ?: reverseDns(ip)
                            ?: httpTitle(ip, ports) ?: guessByPorts(ports)
                        devices.add(Device(ip, name, ports))
                    }
                }
                return devices
            }

            var hotspotDevices: List<Device> = emptyList()
            var wifiDevices: List<Device> = emptyList()
            val t1 = Thread { hotspotDevices = scanGroup(hotspotIfaces) }
            val t2 = Thread { wifiDevices = scanGroup(wifiIfaces) }
            t1.start(); t2.start(); t1.join(); t2.join()

            runOnUiThread {
                wifiSection.removeAllViews()
                wifiSection.addView(sectionTitle("WiFi组（设备 ${wifiDevices.size} 台）"))
                if (wifiIfaces.isEmpty()) {
                    wifiSection.addView(emptyHint("未连接WiFi"))
                } else {
                    wifiIfaces.forEach { iface ->
                        wifiSection.addView(card("本机IP（WiFi）",
                            "${iface.address.hostAddress} · 网卡 ${iface.name}", accent = true))
                    }
                    if (wifiDevices.isEmpty()) {
                        wifiSection.addView(emptyHint("没扫到WiFi设备"))
                    } else {
                        wifiDevices.forEach { device ->
                            val ports = if (device.openPorts.isEmpty()) ""
                            else " · 开放端口 ${device.openPorts.joinToString(", ")}"
                            wifiSection.addView(
                                card(device.name ?: "未知设备", "${device.ip}$ports · 点按改名",
                                onClick = { renameDevice(device) }))
                        }
                    }
                }
                hotspotSection.removeAllViews()
                hotspotSection.addView(sectionTitle("热点组（设备 ${hotspotDevices.size} 台）"))
                if (hotspotIfaces.isEmpty()) {
                    hotspotSection.addView(emptyHint("热点未开启"))
                } else {
                    hotspotIfaces.forEach { iface ->
                        hotspotSection.addView(card("本机IP（热点网关）",
                            "${iface.address.hostAddress} · 网卡 ${iface.name}", accent = true))
                    }
                    if (hotspotDevices.isEmpty()) {
                        hotspotSection.addView(emptyHint("没扫到设备，确认有设备连着热点"))
                    } else {
                        hotspotDevices.forEach { device ->
                            val ports = if (device.openPorts.isEmpty()) ""
                            else " · 开放端口 ${device.openPorts.joinToString(", ")}"
                            hotspotSection.addView(
                                card(device.name ?: "未知设备", "${device.ip}$ports · 点按改名",
                                onClick = { renameDevice(device) }))
                        }
                    }
                }
            }
            finishScan("扫描完成：热点 ${hotspotDevices.size} 台，WiFi ${wifiDevices.size} 台")
        }.start()
    }

    private fun savedLabel(ip: String): String? =
        getSharedPreferences("labels", MODE_PRIVATE).getString(ip, null)

    private fun renameDevice(device: Device) {
        val input = android.widget.EditText(this).apply {
            hint = "给 ${device.ip} 起个名字"
            setText(savedLabel(device.ip) ?: "")
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("设备备注名")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val label = input.text.toString().trim()
                val editor = getSharedPreferences("labels", MODE_PRIVATE).edit()
                if (label.isEmpty()) editor.remove(device.ip)
                else editor.putString(device.ip, label)
                editor.apply()
                scan()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun finishScan(message: String) {
        runOnUiThread {
            status.text = message
            progress.visibility = android.view.View.GONE
            scanButton.isEnabled = true
        }
    }

    private fun probeSubnet(prefix: String): Map<String, List<Int>> {
        val ports = intArrayOf(80, 443, 8080, 22, 23, 53, 1883, 8883, 8266, 3232,
            62078, 7000, 5000, 554, 8008, 8009, 5555, 9100, 445, 139, 3389, 5900)
        val alive = ConcurrentHashMap<String, MutableList<Int>>()
        fun markUp(ip: String) {
            alive.putIfAbsent(ip, java.util.Collections.synchronizedList(mutableListOf()))
        }
        // All host/port probes run in parallel: 254 hosts x 22 ports would
        // take minutes sequentially, seconds this way.
        val pool = Executors.newFixedThreadPool(192)
        for (host in 1..254) {
            val ip = "$prefix.$host"
            pool.execute {
                try {
                    if (InetAddress.getByName(ip).isReachable(700)) markUp(ip)
                } catch (e: Exception) {
                    // TCP/UDP probes below may still find it
                }
            }
            for (port in ports) {
                pool.execute {
                    try {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(ip, port), 400)
                            markUp(ip)
                            alive[ip]?.add(port)
                        }
                    } catch (e: Exception) {
                        if (e.message?.contains("ECONNREFUSED") == true) markUp(ip)
                    }
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(60, TimeUnit.SECONDS)
        // UDP second chance for hosts that answered nothing above.
        val pool2 = Executors.newFixedThreadPool(96)
        for (host in 1..254) {
            val ip = "$prefix.$host"
            if (alive.containsKey(ip)) continue
            pool2.execute { if (udpProbe(ip)) markUp(ip) }
        }
        pool2.shutdown()
        pool2.awaitTermination(30, TimeUnit.SECONDS)
        return alive.mapValues { it.value.sorted() }
    }

    /** Any UDP response (mDNS/NetBIOS/DNS) proves the host is up. */
    private fun udpProbe(ip: String): Boolean {
        val queries = listOf(
            5353 to buildDnsQuery("_services._dns-sd._udp.local"),
            53 to buildDnsQuery("local")
        )
        for ((port, query) in queries) {
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 500
                    socket.send(DatagramPacket(query, query.size,
                        InetAddress.getByName(ip), port))
                    val buffer = ByteArray(2048)
                    socket.receive(DatagramPacket(buffer, buffer.size))
                    return true
                }
            } catch (e: Exception) {
                // no answer on this port
            }
        }
        return false
    }

    // ---------- Device names ----------

    private fun reverseDns(ip: String): String? {
        return try {
            val host = InetAddress.getByName(ip).canonicalHostName
            if (host == ip) null else host.removeSuffix(".local").removeSuffix(".lan")
        } catch (e: Exception) {
            null
        }
    }

    /** NetBIOS node status query (UDP 137); many Windows/IoT devices answer. */
    private fun netbiosName(ip: String): String? {
        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 600
                val query = byteArrayOf(
                    0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00,
                    0x00, 0x00, 0x00, 0x00, 0x20,
                    0x43, 0x4b, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                    0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                    0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                    0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                    0x00, 0x00, 0x21, 0x00, 0x01
                )
                socket.send(DatagramPacket(query, query.size, InetAddress.getByName(ip), 137))
                val buffer = ByteArray(1024)
                val response = DatagramPacket(buffer, buffer.size)
                socket.receive(response)
                parseNetbiosName(buffer, response.length)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun parseNetbiosName(data: ByteArray, length: Int): String? {
        // Header 12 + encoded name 34 + type/class 4 + ttl 4 + rdlen 2 = 56,
        // then 1 byte name count, then 18-byte name entries.
        if (length < 57) return null
        val count = data[56].toInt() and 0xFF
        var offset = 57
        for (i in 0 until count) {
            if (offset + 18 > length) break
            val name = String(data, offset, 15, Charsets.US_ASCII).trim()
            val suffix = data[offset + 15].toInt() and 0xFF
            val flags = ((data[offset + 16].toInt() and 0xFF) shl 8) or
                (data[offset + 17].toInt() and 0xFF)
            val isGroup = flags and 0x8000 != 0
            if (name.isNotEmpty() && suffix == 0x00 && !isGroup) return name
            offset += 18
        }
        return null
    }

    /** Unicast mDNS PTR query straight to one device (port 5353). */
    private fun mdnsUnicastName(ip: String): String? {
        val names = mutableMapOf<String, String>()
        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 700
                val types = listOf("_services._dns-sd._udp.local",
                    "_http._tcp.local", "_airplay._tcp.local",
                    "_companion-link._tcp.local", "_esphomelib._tcp.local")
                for (type in types) {
                    val query = buildDnsQuery(type)
                    // set QU bit (unicast response) in QCLASS
                    query[query.size - 1] = 0x01
                    query[query.size - 2] = 0x80.toByte()
                    socket.send(DatagramPacket(query, query.size,
                        InetAddress.getByName(ip), 5353))
                }
                val deadline = System.currentTimeMillis() + 900
                while (System.currentTimeMillis() < deadline) {
                    val buffer = ByteArray(8192)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try { socket.receive(packet) } catch (e: Exception) { break }
                    parseMdnsResponse(buffer, packet.length, names)
                }
            }
        } catch (e: Exception) {
            // device may not answer mDNS
        }
        return names[ip] ?: names.values.firstOrNull()
    }

    private fun guessByPorts(ports: List<Int>): String? = when {
        62078 in ports -> "疑似iPhone/iPad"
        7000 in ports -> "疑似AirPlay设备（Apple）"
        8266 in ports || 3232 in ports -> "疑似ESP设备"
        1883 in ports || 8883 in ports -> "疑似MQTT设备"
        8008 in ports || 8009 in ports -> "疑似Chromecast/电视"
        5555 in ports -> "疑似安卓设备（ADB）"
        9100 in ports -> "疑似打印机"
        445 in ports || 139 in ports -> "疑似Windows/共享设备"
        3389 in ports -> "疑似Windows（远程桌面）"
        5900 in ports -> "疑似VNC设备"
        554 in ports -> "疑似摄像头（RTSP）"
        22 in ports -> "疑似Linux/SSH设备"
        53 in ports -> "疑似路由器/DNS设备"
        80 in ports || 8080 in ports -> "带Web界面的设备"
        else -> null
    }

    private fun httpTitle(ip: String, ports: List<Int>): String? {
        val port = when {
            80 in ports -> 80
            8080 in ports -> 8080
            else -> return null
        }
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), 800)
                socket.soTimeout = 1200
                socket.getOutputStream().write(
                    "GET / HTTP/1.0\r\nHost: $ip\r\n\r\n".toByteArray())
                val text = socket.getInputStream().bufferedReader()
                    .readText().take(8192)
                Regex("(?is)<title>(.*?)</title>").find(text)
                    ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: Regex("(?im)^Server:\\s*(.+)$").find(text)
                        ?.groupValues?.get(1)?.trim()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** SSDP/UPnP discovery bound to one interface; returns ip -> friendly name. */
    private fun ssdpQuery(iface: Iface): Map<String, String> {
        val names = mutableMapOf<String, String>()
        try {
            java.net.MulticastSocket().use { socket ->
                socket.networkInterface = iface.nif
                socket.soTimeout = 2500
                val request = ("M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ssdp:all\r\n\r\n")
                    .toByteArray()
                val group = InetAddress.getByName("239.255.255.250")
                socket.send(DatagramPacket(request, request.size, group, 1900))
                val deadline = System.currentTimeMillis() + 2800
                while (System.currentTimeMillis() < deadline) {
                    val buffer = ByteArray(4096)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: Exception) {
                        break
                    }
                    val ip = packet.address.hostAddress ?: continue
                    if (names.containsKey(ip)) continue
                    val text = String(buffer, 0, packet.length, Charsets.US_ASCII)
                    val location = Regex("(?im)^LOCATION:\\s*(\\S+)").find(text)
                        ?.groupValues?.get(1)
                    val friendly = location?.let { fetchFriendlyName(it) }
                    val server = Regex("(?im)^SERVER:\\s*(.+)$").find(text)
                        ?.groupValues?.get(1)?.trim()
                    val name = friendly ?: server
                    if (!name.isNullOrBlank()) names[ip] = name
                }
            }
        } catch (e: Exception) {
            // interface may not support multicast
        }
        return names
    }

    private fun fetchFriendlyName(url: String): String? {
        return try {
            val match = Regex("http://([0-9.]+)(?::(\\d+))?(/\\S*)?").find(url)
                ?: return null
            val host = match.groupValues[1]
            val port = match.groupValues[2].toIntOrNull() ?: 80
            val path = match.groupValues[3].ifEmpty { "/" }
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 800)
                socket.soTimeout = 1200
                socket.getOutputStream().write(
                    "GET $path HTTP/1.0\r\nHost: $host\r\n\r\n".toByteArray())
                val text = socket.getInputStream().bufferedReader()
                    .readText().take(16384)
                Regex("(?is)<friendlyName>(.*?)</friendlyName>").find(text)
                    ?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Raw mDNS PTR queries sent on a specific interface. Parses PTR/SRV/A
     * records to map device IP -> advertised name. This reaches hotspot
     * clients, which NsdManager (default network only) cannot.
     */
    private fun mdnsQuery(iface: Iface): Map<String, String> {
        val names = mutableMapOf<String, String>()
        val serviceTypes = listOf(
            "_services._dns-sd._udp.local", "_http._tcp.local",
            "_airplay._tcp.local", "_raop._tcp.local",
            "_companion-link._tcp.local", "_esphomelib._tcp.local",
            "_arduino._tcp.local", "_smb._tcp.local", "_ssh._tcp.local",
            "_ipp._tcp.local", "_googlecast._tcp.local", "_hap._tcp.local"
        )
        try {
            java.net.MulticastSocket().use { socket ->
                socket.networkInterface = iface.nif
                socket.soTimeout = 2500
                val group = InetAddress.getByName("224.0.0.251")
                for (type in serviceTypes) {
                    val query = buildDnsQuery(type)
                    socket.send(DatagramPacket(query, query.size, group, 5353))
                }
                val deadline = System.currentTimeMillis() + 2800
                while (System.currentTimeMillis() < deadline) {
                    val buffer = ByteArray(8192)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: Exception) {
                        break
                    }
                    parseMdnsResponse(buffer, packet.length, names)
                }
            }
        } catch (e: Exception) {
            // interface may not support multicast
        }
        return names
    }

    private fun buildDnsQuery(name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in name.split(".")) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(0)
        out.write(byteArrayOf(0, 12, 0, 1)) // PTR, IN
        return out.toByteArray()
    }

    private fun parseMdnsResponse(data: ByteArray, length: Int,
                                  names: MutableMap<String, String>) {
        try {
            if (length < 12) return
            fun u16(offset: Int): Int =
                ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            val qd = u16(4)
            val total = u16(6) + u16(8) + u16(10)
            var offset = 12
            repeat(qd) {
                offset = skipDnsName(data, offset, length) + 4
            }
            val hostToIp = mutableMapOf<String, String>()
            val instanceToHost = mutableMapOf<String, String>()
            repeat(total) {
                if (offset + 10 > length) return
                val nameEnd = skipDnsName(data, offset, length)
                val owner = readDnsName(data, offset, length)
                val type = u16(nameEnd)
                val rdlen = u16(nameEnd + 8)
                val rdata = nameEnd + 10
                if (rdata + rdlen > length) return
                when (type) {
                    1 -> if (rdlen == 4) { // A
                        val ip = (0..3).joinToString(".") {
                            (data[rdata + it].toInt() and 0xFF).toString()
                        }
                        hostToIp[owner.lowercase()] = ip
                    }
                    12 -> { // PTR: service type -> instance name
                        val instance = readDnsName(data, rdata, length)
                        val short = instance.substringBefore("._")
                        if (short.isNotBlank() && !short.startsWith("_")) {
                            instanceToHost[instance.lowercase()] = short
                        }
                    }
                    33 -> { // SRV: instance -> host
                        if (rdlen > 6) {
                            val host = readDnsName(data, rdata + 6, length)
                            val short = owner.substringBefore("._")
                            if (short.isNotBlank()) {
                                instanceToHost[host.lowercase()] = short
                            }
                        }
                    }
                }
                offset = rdata + rdlen
            }
            for ((host, ip) in hostToIp) {
                val name = instanceToHost[host]
                    ?: host.removeSuffix(".local").takeIf { it.isNotBlank() }
                if (!name.isNullOrBlank()) names.putIfAbsent(ip, name)
            }
        } catch (e: Exception) {
            // malformed packet; ignore
        }
    }

    private fun skipDnsName(data: ByteArray, start: Int, length: Int): Int {
        var offset = start
        while (offset < length) {
            val len = data[offset].toInt() and 0xFF
            if (len == 0) return offset + 1
            if (len and 0xC0 == 0xC0) return offset + 2
            offset += len + 1
        }
        return length
    }

    private fun readDnsName(data: ByteArray, start: Int, length: Int): String {
        val labels = mutableListOf<String>()
        var offset = start
        var jumps = 0
        while (offset < length && jumps < 10) {
            val len = data[offset].toInt() and 0xFF
            if (len == 0) break
            if (len and 0xC0 == 0xC0) {
                if (offset + 1 >= length) break
                offset = ((len and 0x3F) shl 8) or (data[offset + 1].toInt() and 0xFF)
                jumps++
                continue
            }
            if (offset + 1 + len > length) break
            labels.add(String(data, offset + 1, len, Charsets.UTF_8))
            offset += len + 1
        }
        return labels.joinToString(".")
    }

    /** mDNS/Bonjour: Apple devices and ESPHome/ESP32 often advertise names. */
    private fun startMdnsDiscovery() {
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifi.createMulticastLock("hotspot-clients").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            // mDNS may still work without the lock on some devices
        }
        val nsd = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val serviceTypes = listOf(
            "_http._tcp", "_https._tcp", "_airplay._tcp", "_raop._tcp",
            "_companion-link._tcp", "_esphomelib._tcp", "_arduino._tcp",
            "_smb._tcp", "_ssh._tcp", "_ipp._tcp"
        )
        for (type in serviceTypes) {
            try {
                nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD,
                    object : NsdManager.DiscoveryListener {
                        override fun onServiceFound(service: NsdServiceInfo) {
                            try {
                                nsd.resolveService(service,
                                    object : NsdManager.ResolveListener {
                                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                                            val host = resolved.host?.hostAddress ?: return
                                            val name = resolved.serviceName
                                            if (!name.isNullOrBlank()) {
                                                mdnsNames.putIfAbsent(host, name)
                                            }
                                        }
                                        override fun onResolveFailed(s: NsdServiceInfo, e: Int) {}
                                    })
                            } catch (e: Exception) {
                                // resolve can fail when too many are in flight
                            }
                        }
                        override fun onServiceLost(service: NsdServiceInfo) {}
                        override fun onDiscoveryStarted(t: String) {}
                        override fun onDiscoveryStopped(t: String) {}
                        override fun onStartDiscoveryFailed(t: String, e: Int) {}
                        override fun onStopDiscoveryFailed(t: String, e: Int) {}
                    })
            } catch (e: Exception) {
                // ignore unsupported service types
            }
        }
    }
}
