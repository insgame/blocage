package com.example.gardefou

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * VPN local qui n'intercepte QUE les requêtes DNS (route vers un faux serveur DNS 10.111.0.2).
 * - domaine bloqué  -> réponse NXDOMAIN
 * - sinon           -> transmis à 1.1.1.1 (ou 1.1.1.3 « famille » si la catégorie adulte est activée)
 */
class DnsVpnService : VpnService() {
    companion object {
        const val STOP = "com.example.gardefou.STOP"
        private const val FAKE_DNS = "10.111.0.2"
    }

    private lateinit var store: Store
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var running = false
    @Volatile private var blockedDomains: Set<String> = emptySet()
    @Volatile private var upstream = "1.1.1.1"
    private val pool = Executors.newFixedThreadPool(4)
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> reload() }

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        store.prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        val n = notification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
        if (!running) start()
        return START_STICKY
    }

    override fun onDestroy() {
        store.prefs.unregisterOnSharedPreferenceChangeListener(listener)
        shutdown()
        pool.shutdownNow()
        super.onDestroy()
    }

    override fun onRevoke() {
        shutdown()
        stopSelf()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("guard", "Garde-Fou", NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(this, "guard")
            .setContentTitle("Garde-Fou")
            .setContentText("Filtrage des sites actif")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()
    }

    private fun reload() {
        val cats = store.categories
        blockedDomains = Categories.domainsFor(cats) + store.domains
        upstream = if ("adult" in cats) "1.1.1.3" else "1.1.1.1"
    }

    private fun start() {
        reload()
        val fd = Builder()
            .setSession("Garde-Fou")
            .addAddress("10.111.0.1", 32)
            .addDnsServer(FAKE_DNS)
            .addRoute(FAKE_DNS, 32)
            .setBlocking(true)
            .establish()
        if (fd == null) {
            stopSelf()
            return
        }
        tun = fd
        running = true
        Thread { loop(fd) }.start()
    }

    private fun shutdown() {
        running = false
        try { tun?.close() } catch (_: Exception) {}
        tun = null
    }

    private fun loop(fd: ParcelFileDescriptor) {
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val buf = ByteArray(32767)
        try {
            while (running) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) handle(buf.copyOf(n), output)
            }
        } catch (_: Exception) {
        }
    }

    private fun handle(p: ByteArray, out: FileOutputStream) {
        if (p.size < 28 || (p[0].toInt() shr 4) != 4 || p[9].toInt() != 17) return // IPv4 + UDP seulement
        val ihl = (p[0].toInt() and 0x0F) * 4
        val total = minOf(((p[2].toInt() and 0xFF) shl 8) or (p[3].toInt() and 0xFF), p.size)
        if (total < ihl + 8 + 12) return
        val dstPort = ((p[ihl + 2].toInt() and 0xFF) shl 8) or (p[ihl + 3].toInt() and 0xFF)
        if (dstPort != 53) return

        val query = p.copyOfRange(ihl + 8, total)
        val name = qname(query)
        val up = upstream
        pool.execute {
            val reply = if (isBlocked(name)) nxdomain(query) else forward(query, up)
            if (reply != null) {
                synchronized(out) {
                    try { out.write(wrap(p, ihl, reply)) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun isBlocked(name: String): Boolean {
        var d = name
        val set = blockedDomains
        while (d.isNotEmpty()) {
            if (d in set) return true
            val i = d.indexOf('.')
            if (i < 0) return false
            d = d.substring(i + 1)
        }
        return false
    }

    private fun qname(q: ByteArray): String {
        val sb = StringBuilder()
        var i = 12
        while (i < q.size) {
            val l = q[i].toInt() and 0xFF
            if (l == 0 || l >= 0xC0 || i + 1 + l > q.size) break
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(q, i + 1, l, Charsets.US_ASCII))
            i += l + 1
        }
        return sb.toString().lowercase()
    }

    private fun questionEnd(q: ByteArray): Int {
        var i = 12
        while (i < q.size && q[i].toInt() != 0) i += (q[i].toInt() and 0xFF) + 1
        return minOf(i + 5, q.size) // octet nul + QTYPE (2) + QCLASS (2)
    }

    private fun nxdomain(q: ByteArray): ByteArray {
        val r = q.copyOf(questionEnd(q))
        r[2] = 0x81.toByte() // QR=1, RD=1
        r[3] = 0x83.toByte() // RA=1, RCODE=3 (NXDOMAIN)
        for (i in 6..11) r[i] = 0 // ANCOUNT, NSCOUNT, ARCOUNT = 0
        return r
    }

    private fun forward(q: ByteArray, server: String): ByteArray? = try {
        DatagramSocket().use { s ->
            protect(s) // ce socket ne doit pas repasser par le VPN
            s.soTimeout = 4000
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(server), 53))
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            s.receive(pkt)
            buf.copyOf(pkt.length)
        }
    } catch (e: Exception) {
        null
    }

    /** Emballe la réponse DNS dans un paquet IPv4/UDP à destination de l'app qui a posé la question. */
    private fun wrap(req: ByteArray, ihl: Int, dns: ByteArray): ByteArray {
        val total = 20 + 8 + dns.size
        val b = ByteBuffer.allocate(total)
        b.put(0x45.toByte()); b.put(0.toByte())
        b.putShort(total.toShort())
        b.putShort(0.toShort()); b.putShort(0x4000.toShort())
        b.put(64.toByte()); b.put(17.toByte())
        b.putShort(0.toShort())
        b.put(req, 16, 4) // source = ancienne destination
        b.put(req, 12, 4) // destination = ancienne source
        b.putShort(53.toShort())
        b.put(req, ihl, 2) // port destination = ancien port source
        b.putShort((8 + dns.size).toShort())
        b.putShort(0.toShort()) // checksum UDP facultatif en IPv4
        b.put(dns)
        val a = b.array()
        val ck = checksum(a, 20)
        a[10] = (ck shr 8).toByte()
        a[11] = ck.toByte()
        return a
    }

    private fun checksum(d: ByteArray, len: Int): Int {
        var sum = 0
        var i = 0
        while (i < len) {
            sum += ((d[i].toInt() and 0xFF) shl 8) or (d[i + 1].toInt() and 0xFF)
            i += 2
        }
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }
}
