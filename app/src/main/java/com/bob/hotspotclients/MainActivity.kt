package com.bob.hotspotclients

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Lists devices connected to this phone's Wi-Fi hotspot.
 *
 * Ordinary LAN scanner apps fail on the hotspot host because they scan the
 * Wi-Fi/cellular subnet. This app instead enumerates every network
 * interface, finds the hotspot (SoftAP) interface, and probes its /24.
 */
class MainActivity : Activity() {

    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        output = TextView(this).apply {
            textSize = 15f
            setPadding(32, 32, 32, 32)
            text = "开着个人热点，点下面的按钮扫描。\n"
        }
        val scanButton = Button(this).apply {
            text = "扫描热点连接设备"
            setOnClickListener { scan() }
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scanButton)
            addView(ScrollView(this@MainActivity).apply { addView(output) })
        }
        setContentView(layout)
    }

    private data class Iface(val name: String, val address: Inet4Address)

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

    /** Hotspot interfaces are usually ap*, swlan*, wlan1; cellular is rmnet*/ccmni*. */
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
        output.text = "扫描中…\n"
        Thread {
            val ifaces = ipv4Interfaces()
            val sb = StringBuilder()
            sb.append("本机网卡：\n")
            ifaces.forEach { sb.append("  ${it.name}  ${it.address.hostAddress}\n") }

            val candidates = hotspotCandidates(ifaces)
            if (candidates.isEmpty()) {
                sb.append("\n没找到热点网卡。确认个人热点已开启且有设备连接。\n")
                show(sb.toString())
                return@Thread
            }

            for (candidate in candidates) {
                val gateway = candidate.address.hostAddress ?: continue
                val prefix = gateway.substringBeforeLast(".")
                sb.append("\n扫描 ${candidate.name} 网段 $prefix.0/24（本机 $gateway）…\n")
                show(sb.toString())

                val alive = probeSubnet(prefix)
                if (alive.isEmpty()) {
                    sb.append("  没扫到设备（系统可能隔离了热点网段）\n")
                } else {
                    alive.sorted().forEach { ip ->
                        val label = if (ip == gateway) "  ← 本机（热点网关）" else ""
                        sb.append("  $ip$label\n")
                    }
                }
                show(sb.toString())
            }
            sb.append("\n完成。排除本机网关和你自己的其他设备，剩下的就是目标设备。\n")
            show(sb.toString())
        }.start()
    }

    private fun probeSubnet(prefix: String): List<String> {
        val ports = intArrayOf(80, 443, 8080, 22, 23, 53, 1883, 8883, 8266, 3232)
        val pool = Executors.newFixedThreadPool(64)
        val alive = Collections.synchronizedList(mutableListOf<String>())
        for (host in 1..254) {
            val ip = "$prefix.$host"
            pool.execute {
                if (isAlive(ip, ports)) alive.add(ip)
            }
        }
        pool.shutdown()
        pool.awaitTermination(60, TimeUnit.SECONDS)
        return alive
    }

    private fun isAlive(ip: String, ports: IntArray): Boolean {
        try {
            if (InetAddress.getByName(ip).isReachable(400)) return true
        } catch (e: Exception) {
            // fall through to TCP probe
        }
        for (port in ports) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(ip, port), 250)
                    return true
                }
            } catch (e: Exception) {
                // connection refused also proves the host is up
                if (e.message?.contains("ECONNREFUSED") == true) return true
            }
        }
        return false
    }

    private fun show(text: String) {
        runOnUiThread { output.text = text }
    }
}
