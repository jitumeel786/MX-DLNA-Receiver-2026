package com.example.mxdlna

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.net.*
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class ReceiverService : Service() {
    private val running = AtomicBoolean(false)
    private var server: ReceiverHttp? = null
    private var ssdpThread: Thread? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val uuid = "uuid:${UUID.nameUUIDFromBytes("mx-dlna-receiver".toByteArray())}"
    @Volatile private var pendingUrl: String? = null
    @Volatile private var pendingMime: String = "video/*"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(7, notification())
        startReceiver()
        return START_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel("mxdlna", "MX DLNA Receiver", NotificationManager.IMPORTANCE_LOW))
        return if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, "mxdlna").setContentTitle("MX DLNA Receiver")
                .setContentText("Waiting for BubbleUPnP").setSmallIcon(android.R.drawable.ic_media_play).build()
        else @Suppress("DEPRECATION") (Notification.Builder(this).setContentTitle("MX DLNA Receiver")
            .setContentText("Waiting for BubbleUPnP").setSmallIcon(android.R.drawable.ic_media_play).build())
    }

    @Synchronized private fun startReceiver() {
        if (!running.compareAndSet(false, true)) return
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("mxdlna-ssdp").apply { setReferenceCounted(false); acquire() }
            server = ReceiverHttp().apply { start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
            ssdpThread = Thread { ssdpLoop() }.apply { name = "MXDLNA-SSDP"; start() }
            Log.i("MXDLNA", "Receiver started at ${localIp()}:8899")
        } catch (e: Exception) {
            Log.e("MXDLNA", "Start failed", e); running.set(false)
        }
    }

    private fun localIp(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addresses = ni.inetAddresses
                while (addresses.hasMoreElements()) {
                    val a = addresses.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress ?: "0.0.0.0"
                }
            }
        } catch (_: Exception) {}
        return "0.0.0.0"
    }

    private fun ssdpLoop() {
        var socket: MulticastSocket? = null
        try {
            socket = MulticastSocket(1900).apply { reuseAddress = true; soTimeout = 3000 }
            val group = InetAddress.getByName("239.255.255.250")
            socket.joinGroup(group)
            while (running.get()) {
                try {
                    val buf = ByteArray(4096)
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val request = String(packet.data, 0, packet.length, StandardCharsets.US_ASCII)
                    if (request.contains("M-SEARCH", true) &&
                        (request.contains("ssdp:discover", true))) {
                        val st = Regex("(?im)^ST:\\s*(.+)\\r?$").find(request)?.groupValues?.get(1)?.trim()
                            ?: "upnp:rootdevice"
                        val location = "http://${localIp()}:8899/description.xml"
                        val response = """HTTP/1.1 200 OK\r
CACHE-CONTROL: max-age=1800\r
EXT:\r
LOCATION: $location\r
SERVER: Android/14 UPnP/1.1 MXDLNA/1.0\r
ST: $st\r
USN: $uuid::${st}\r
\r
"""
                        val bytes = response.replace("\\r", "\r").replace("\\n", "\n").toByteArray(StandardCharsets.US_ASCII)
                        socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                    }
                } catch (_: SocketTimeoutException) {}
            }
            socket.leaveGroup(group)
        } catch (e: Exception) { Log.e("MXDLNA", "SSDP stopped", e) }
        finally { socket?.close() }
    }

    private fun launchMx() {
        val url = pendingUrl ?: return
        try {
            val uri = UriCompat.parse(url)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, pendingMime.ifBlank { "video/*" })
                setPackage("com.mxtech.videoplayer.ad")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) { Log.e("MXDLNA", "Could not launch MX Player", e) }
    }

    inner class ReceiverHttp : NanoHTTPD(8899) {
        override fun serve(session: IHTTPSession): Response {
            return when {
                session.method == Method.GET && session.uri == "/description.xml" ->
                    newFixedLengthResponse(Response.Status.OK, "text/xml; charset=utf-8", description())
                session.method == Method.GET && session.uri == "/avtransport.xml" ->
                    newFixedLengthResponse(Response.Status.OK, "text/xml; charset=utf-8", avTransportScpd)
                session.method == Method.GET && session.uri == "/connectionmanager.xml" ->
                    newFixedLengthResponse(Response.Status.OK, "text/xml; charset=utf-8", connectionScpd)
                session.method == Method.POST && session.uri == "/avtransport/control" -> handleSoap(session)
                session.method == Method.POST && session.uri == "/connectionmanager/control" -> soapResponse("GetProtocolInfo",
                    """<Source></Source><Sink>http-get:*:video/*:*</Sink>""", "urn:schemas-upnp-org:service:ConnectionManager:1")
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
            }
        }

        private fun handleSoap(session: IHTTPSession): Response {
            val files = HashMap<String, String>()
            try { session.parseBody(files) } catch (e: Exception) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "Bad request")
            }
            val body = files["postData"] ?: ""
            val soapAction = session.headers["soapaction"]?.trim()?.trim('"') ?: ""
            val action = soapAction.substringAfter("#", "").ifBlank {
                Regex("<(?:\\\\w+:)?(SetAVTransportURI|Play|Pause|Stop|Seek|GetTransportInfo|GetPositionInfo|GetDeviceCapabilities|GetTransportSettings)\\\\b")
                    .find(body)?.groupValues?.get(1) ?: ""
            }
            fun tag(name: String): String? = Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>(.*?)</(?:\\w+:)?$name>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(body)?.groupValues?.get(1)
                ?.replace("&amp;", "&")?.replace("&lt;", "<")?.replace("&gt;", ">")
            val service = "urn:schemas-upnp-org:service:AVTransport:1"
            return when (action) {
                "SetAVTransportURI" -> {
                    pendingUrl = tag("CurrentURI")?.trim()
                    pendingMime = tag("CurrentURIMetaData")?.let {
                        Regex("protocolInfo[^>]*>(?:[^:]*):(?:[^:]*):([^:;]+)", RegexOption.IGNORE_CASE)
                            .find(it)?.groupValues?.get(1)
                    }?.takeIf { it.contains("/") } ?: "video/*"
                    soapResponse(action, "", service)
                }
                "Play" -> {
                    launchMx()
                    soapResponse(action, "", service)
                }
                "Stop", "Pause", "Seek", "Next", "Previous" ->
                    soapResponse(action, "", service)
                "GetTransportInfo" ->
                    soapResponse(action, "<CurrentTransportState>PLAYING</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>", service)
                "GetPositionInfo" ->
                    soapResponse(action, "<Track>1</Track><TrackDuration>00:00:00</TrackDuration><TrackMetaData></TrackMetaData><TrackURI>${pendingUrl ?: ""}</TrackURI><RelTime>00:00:00</RelTime><AbsTime>00:00:00</AbsTime><RelCount>0</RelCount><AbsCount>0</AbsCount>", service)
                "GetDeviceCapabilities" ->
                    soapResponse(action, "<PlayMedia>NETWORK</PlayMedia><RecMedia>NOT_IMPLEMENTED</RecMedia><RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>", service)
                "GetTransportSettings" ->
                    soapResponse(action, "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>", service)
                else -> newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/xml", """<s:Fault><faultcode>s:Client</faultcode><faultstring>Action not supported: $action</faultstring></s:Fault>""")
            }
        }

        private fun soapResponse(action: String, inner: String, service: String): Response {
            val xml = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body><u:${action}Response xmlns:u="$service">$inner</u:${action}Response></s:Body></s:Envelope>"""
            return newFixedLengthResponse(Response.Status.OK, "text/xml; charset=utf-8", xml).apply {
                addHeader("EXT", "")
            }
        }

        private fun description() = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
<specVersion><major>1</major><minor>0</minor></specVersion>
<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
<friendlyName>MX DLNA Receiver</friendlyName><manufacturer>Custom</manufacturer><modelName>MX DLNA Receiver</modelName>
<UDN>$uuid</UDN><serviceList>
<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><serviceId>urn:upnp-org:serviceId:AVTransport</serviceId><SCPDURL>/avtransport.xml</SCPDURL><controlURL>/avtransport/control</controlURL><eventSubURL>/avtransport/event</eventSubURL></service>
<service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId><SCPDURL>/connectionmanager.xml</SCPDURL><controlURL>/connectionmanager/control</controlURL><eventSubURL>/connectionmanager/event</eventSubURL></service>
</serviceList></device></root>"""

        private val avTransportScpd = """<?xml version="1.0"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>
<actionList>
<action><name>SetAVTransportURI</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument><argument><name>CurrentURI</name><direction>in</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument><argument><name>CurrentURIMetaData</name><direction>in</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument></argumentList></action>
<action><name>Play</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument><argument><name>Speed</name><direction>in</direction><relatedStateVariable>TransportPlaySpeed</relatedStateVariable></argument></argumentList></action>
<action><name>Pause</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument></argumentList></action>
<action><name>Stop</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument></argumentList></action>
<action><name>Seek</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument><argument><name>Unit</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekMode</relatedStateVariable></argument><argument><name>Target</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekTarget</relatedStateVariable></argument></argumentList></action>
<action><name>GetTransportInfo</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument></argumentList></action>
<action><name>GetPositionInfo</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument></argumentList></action>
<action><name>GetDeviceCapabilities</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument></argumentList></action>
<action><name>GetTransportSettings</name><argumentList><argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument></argumentList></action>
</actionList><serviceStateTable>
<stateVariable sendEvents="no"><name>TransportState</name><dataType>string</dataType><defaultValue>STOPPED</defaultValue></stateVariable>
<stateVariable sendEvents="no"><name>TransportStatus</name><dataType>string</dataType><defaultValue>OK</defaultValue></stateVariable>
<stateVariable sendEvents="no"><name>AVTransportURI</name><dataType>string</dataType></stateVariable>
<stateVariable sendEvents="no"><name>AVTransportURIMetaData</name><dataType>string</dataType></stateVariable>
<stateVariable sendEvents="no"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>
<stateVariable sendEvents="no"><name>TransportPlaySpeed</name><dataType>string</dataType></stateVariable>
<stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType></stateVariable>
<stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekTarget</name><dataType>string</dataType></stateVariable>
</serviceStateTable></scpd>"""

        private val connectionScpd = """<?xml version="1.0"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>
<actionList><action><name>GetProtocolInfo</name><argumentList><argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument><argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument></argumentList></action></actionList>
<serviceStateTable><stateVariable sendEvents="no"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable><stateVariable sendEvents="no"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable></serviceStateTable></scpd>"""
    }

    override fun onDestroy() {
        running.set(false)
        try { server?.stop() } catch (_: Exception) {}
        try { multicastLock?.release() } catch (_: Exception) {}
        ssdpThread?.interrupt()
        super.onDestroy()
    }
}

private object UriCompat {
    fun parse(value: String): android.net.Uri = android.net.Uri.parse(value)
}
