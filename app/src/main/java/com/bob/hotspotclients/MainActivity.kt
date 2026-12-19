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
    private lateinit var deviceSection: LinearLayout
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
        deviceSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollContent.addView(selfSection)
        scrollContent.addView(deviceSection)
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

    private fun card(title: String, subtitle: String, accent: Boolean = false): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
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

    private data class Iface(val name: String, val address: Inet4Address)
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
                    result.add(Iface(iface.name, addr))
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
        deviceSection.removeAllViews()
        mdnsNames.clear()
        startMdnsDiscovery()

        Thread {
            val ifaces = ipv4Interfaces()
            val candidates = hotspotCandidates(ifaces)
            val gatewayIps = candidates.mapNotNull { it.address.hostAddress }.toSet()

            runOnUiThread {
                selfSection.addView(sectionTitle("本机"))
                if (candidates.isEmpty()) {
                    selfSection.addView(emptyHint("没找到热点网卡，确认个人热点已开启"))
                } else {
                    candidates.forEach { iface ->
                        selfSection.addView(
                            card(
                                "本机（热点网关）",
                                "${iface.address.hostAddress} · 网卡 ${iface.name}",
                                accent = true
                            )
                        )
                    }
                }
                deviceSection.addView(sectionTitle("连接设备"))
                deviceSection.addView(emptyHint("扫描中…"))
            }

            if (candidates.isEmpty()) {
                finishScan("没找到热点网卡")
                return@Thread
            }

            val devices = mutableListOf<Device>()
            for (candidate in candidates) {
                val gateway = candidate.address.hostAddress ?: continue
                val prefix = gateway.substringBeforeLast(".")
                val alive = probeSubnet(prefix)
                // Give mDNS a moment to report names before resolving.
                Thread.sleep(1500)
                for (ip in alive.keys.sortedBy { it.substringAfterLast(".").toIntOrNull() ?: 0 }) {
                    if (ip in gatewayIps) continue
                    val name = mdnsNames[ip] ?: netbiosName(ip) ?: reverseDns(ip)
                    devices.add(Device(ip, name, alive[ip].orEmpty()))
                }
            }

            runOnUiThread {
                deviceSection.removeAllViews()
                deviceSection.addView(sectionTitle("连接设备（${devices.size} 台）"))
                if (devices.isEmpty()) {
                    deviceSection.addView(emptyHint("没扫到设备，确认有设备连着热点"))
                } else {
                    devices.forEach { device ->
                        val ports = if (device.openPorts.isEmpty()) ""
                        else " · 开放端口 ${device.openPorts.joinToString(", ")}"
                        deviceSection.addView(
                            card(device.name ?: "未知设备", "${device.ip}$ports")
                        )
                    }
                }
            }
            finishScan("扫描完成，共 ${devices.size} 台连接设备")
        }.start()
    }

    private fun finishScan(message: String) {
        runOnUiThread {
            status.text = message
            progress.visibility = android.view.View.GONE
            scanButton.isEnabled = true
        }
    }

    private fun probeSubnet(prefix: String): Map<String, List<Int>> {
        val ports = intArrayOf(80, 443, 8080, 22, 23, 53, 1883, 8883, 8266, 3232)
        val pool = Executors.newFixedThreadPool(64)
        val alive = ConcurrentHashMap<String, List<Int>>()
        for (host in 1..254) {
            val ip = "$prefix.$host"
            pool.execute {
                val open = probeHost(ip, ports)
                if (open != null) alive[ip] = open
            }
        }
        pool.shutdown()
        pool.awaitTermination(60, TimeUnit.SECONDS)
        return alive
    }

    /** Returns open ports if the host is up (possibly empty), null if down. */
    private fun probeHost(ip: String, ports: IntArray): List<Int>? {
        var up = false
        try {
            if (InetAddress.getByName(ip).isReachable(400)) up = true
        } catch (e: Exception) {
            // fall through to TCP probe
        }
        val open = mutableListOf<Int>()
        for (port in ports) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(ip, port), 250)
                    open.add(port)
                    up = true
                }
            } catch (e: Exception) {
                if (e.message?.contains("ECONNREFUSED") == true) up = true
            }
        }
        return if (up) open else null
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
