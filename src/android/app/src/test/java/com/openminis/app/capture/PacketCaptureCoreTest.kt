package com.openminis.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class PacketCaptureCoreTest {

    // -------------------------------------------------------------------------
    // MitmCaManager
    // -------------------------------------------------------------------------

    @Test
    fun mitmCaManager_generatesValidRootCaAndSignedDnsAndIpLeafCerts() {
        val (caPair, caCert) = MitmCaManager.generateSelfSignedRootCa("OpenMinis Next Test Root CA")

        assertTrue("Root CA must have basicConstraints >= 0", caCert.basicConstraints >= 0)
        caCert.verify(caCert.publicKey)

        val hash1 = MitmCaManager.computeSubjectHashOld(caCert.subjectX500Principal.encoded)
        val hash2 = MitmCaManager.computeSubjectHashOld(caCert.subjectX500Principal.encoded)
        assertTrue("subject_hash_old must be 8 lowercase hex chars, got $hash1", Regex("^[0-9a-f]{8}$").matches(hash1))
        assertEquals(hash1, hash2)

        // DNS leaf certificate
        val (_, dnsLeaf) = MitmCaManager.generateLeafCertificate(
            hostname = "api.example.com",
            caKey = caPair.private,
            caCert = caCert,
        )
        assertEquals(-1, dnsLeaf.basicConstraints)
        dnsLeaf.verify(caCert.publicKey)
        val dnsSans = dnsLeaf.subjectAlternativeNames
        assertNotNull(dnsSans)
        assertTrue(
            "Expected dNSName SAN (type 2) for api.example.com, got $dnsSans",
            dnsSans.any { entry -> entry.size >= 2 && entry[0] == 2 && entry[1] == "api.example.com" },
        )

        // IPv4 leaf certificate
        val (_, ipLeaf) = MitmCaManager.generateLeafCertificate(
            hostname = "1.2.3.4",
            caKey = caPair.private,
            caCert = caCert,
        )
        assertEquals(-1, ipLeaf.basicConstraints)
        ipLeaf.verify(caCert.publicKey)
        val ipSans = ipLeaf.subjectAlternativeNames
        assertNotNull(ipSans)
        assertTrue(
            "Expected iPAddress SAN (type 7) for 1.2.3.4, got $ipSans",
            ipSans.any { entry -> entry.size >= 2 && entry[0] == 7 && entry[1] == "1.2.3.4" },
        )
    }

    @Test
    fun mitmCaManager_installAndUninstallScriptsPreserveSelinuxAndRollbackSafely() {
        val installScript = MitmCaManager.buildInstallCaScript(
            sourcePath = "/data/user/0/com.openminis.app/files/capture/ca/12345678.0",
            fileName = "12345678.0",
            preferApex = true,
            appPid = 4321,
        )
        // Must recursively relabel ALL copied stock CAs (not just OpenMinis's single CA file)
        assertTrue(installScript.contains("chcon -R"))
        assertTrue(installScript.contains("chmod 644"))
        assertTrue(installScript.contains("u:object_r:system_security_cacerts_file:s0"))
        // Must refuse to mount tmpfs if fewer than 20 stock CAs were staged, and rollback on verification failure
        assertTrue(installScript.contains("-lt 20"))
        assertTrue(installScript.contains("umount -l"))
        assertTrue(installScript.contains("APP_PID=\"4321\""))

        val uninstallScript = MitmCaManager.buildUninstallCaScript(
            fileName = "12345678.0",
            appPid = 4321,
        )
        assertTrue(uninstallScript.contains("umount -l"))
        assertTrue(uninstallScript.contains("/apex/com.android.conscrypt/cacerts"))
        assertTrue(uninstallScript.contains("/system/etc/security/cacerts"))
    }

    // -------------------------------------------------------------------------
    // TlsSniParser
    // -------------------------------------------------------------------------

    @Test
    fun tlsSniParser_extractsSniFromSyntheticClientHelloAndRejectsNonTls() {
        val clientHello = buildSyntheticClientHello("api.openminis.dev")

        assertTrue(TlsSniParser.looksLikeTlsClientHello(clientHello, clientHello.size))
        assertEquals("api.openminis.dev", TlsSniParser.extractSni(clientHello, clientHello.size))

        val plainHttp = "GET /v1/health HTTP/1.1\r\nHost: api.openminis.dev\r\n\r\n".toByteArray(Charsets.US_ASCII)
        assertFalse(TlsSniParser.looksLikeTlsClientHello(plainHttp, plainHttp.size))
        assertNull(TlsSniParser.extractSni(plainHttp, plainHttp.size))

        val truncated = byteArrayOf(0x16, 0x03, 0x01, 0x00)
        assertFalse(TlsSniParser.looksLikeTlsClientHello(truncated, truncated.size))
        assertNull(TlsSniParser.extractSni(truncated, truncated.size))
    }

    private fun buildSyntheticClientHello(hostname: String): ByteArray {
        val hostBytes = hostname.toByteArray(Charsets.US_ASCII)

        // Build SNI extension (type 0x0000)
        val sniListLen = 1 + 2 + hostBytes.size
        val sniExtData = ByteArrayOutputStream().apply {
            write((sniListLen shr 8) and 0xFF)
            write(sniListLen and 0xFF)
            write(0x00) // host_name
            write((hostBytes.size shr 8) and 0xFF)
            write(hostBytes.size and 0xFF)
            write(hostBytes)
        }.toByteArray()

        // Include a dummy extension before SNI to verify extension traversal
        val extensionsBytes = ByteArrayOutputStream().apply {
            // Dummy extension 0x0017 (extended_master_secret), len 0
            write(0x00); write(0x17); write(0x00); write(0x00)
            // SNI extension 0x0000
            write(0x00); write(0x00)
            write((sniExtData.size shr 8) and 0xFF)
            write(sniExtData.size and 0xFF)
            write(sniExtData)
        }.toByteArray()

        // ClientHello handshake body
        val body = ByteArrayOutputStream().apply {
            write(0x03); write(0x03) // TLS 1.2 legacy_version (used in TLS 1.2 & 1.3)
            write(ByteArray(32) { it.toByte() }) // random
            write(0x00) // session_id length = 0
            write(0x00); write(0x04) // cipher_suites length = 4
            write(0x13); write(0x01) // TLS_AES_128_GCM_SHA256
            write(0x13); write(0x02) // TLS_AES_256_GCM_SHA384
            write(0x01); write(0x00) // compression_methods: 1 byte (null)
            write((extensionsBytes.size shr 8) and 0xFF)
            write(extensionsBytes.size and 0xFF)
            write(extensionsBytes)
        }.toByteArray()

        // Handshake header (type 0x01 + u24 length)
        val handshake = ByteArrayOutputStream().apply {
            write(0x01)
            write((body.size shr 16) and 0xFF)
            write((body.size shr 8) and 0xFF)
            write(body.size and 0xFF)
            write(body)
        }.toByteArray()

        // TLS record header (0x16, 0x03, 0x01, u16 length)
        return ByteArrayOutputStream().apply {
            write(0x16)
            write(0x03); write(0x01)
            write((handshake.size shr 8) and 0xFF)
            write(handshake.size and 0xFF)
            write(handshake)
        }.toByteArray()
    }

    // -------------------------------------------------------------------------
    // IptablesRedirector
    // -------------------------------------------------------------------------

    @Test
    fun iptablesRedirector_buildsLoopSafeInstallScriptWithUidFiltersAndCleanupScript() {
        val targeted = IptablesRedirector.buildInstallScript(
            proxyPort = 18443,
            myUid = 10123,
            ports = listOf(80, 443),
            targetUid = 10456,
        )

        assertTrue(targeted.contains("OPENMINIS_MITM"))
        assertTrue(targeted.contains("-d 127.0.0.0/8 -j RETURN"))
        assertTrue(targeted.contains("-m owner --uid-owner 10123 -j RETURN"))
        assertTrue(targeted.contains("-p tcp -m owner --uid-owner 10456 --dport 80 -j REDIRECT --to-ports 18443"))
        assertTrue(targeted.contains("-p tcp -m owner --uid-owner 10456 --dport 443 -j REDIRECT --to-ports 18443"))
        assertTrue(targeted.contains("-I OUTPUT 1 -j OPENMINIS_MITM"))

        val global = IptablesRedirector.buildInstallScript(
            proxyPort = 18443,
            myUid = 10123,
            ports = listOf(80, 443),
            targetUid = -1,
        )
        assertTrue(global.contains("-p tcp --dport 80 -j REDIRECT --to-ports 18443"))
        assertTrue(global.contains("-p tcp --dport 443 -j REDIRECT --to-ports 18443"))

        val cleanup = IptablesRedirector.buildCleanupScript()
        assertTrue(cleanup.contains("-D OUTPUT -j OPENMINIS_MITM"))
        assertTrue(cleanup.contains("-F OPENMINIS_MITM"))
        assertTrue(cleanup.contains("-X OPENMINIS_MITM"))
        assertTrue(cleanup.contains("-D OUTPUT -j OPENMINIS_MITM_QUIC"))
        assertTrue(cleanup.contains("-F OPENMINIS_MITM_QUIC"))
        assertTrue(cleanup.contains("-X OPENMINIS_MITM_QUIC"))

        // QUIC UDP/443 downgrade rule present when port 443 is intercepted, absent otherwise
        assertTrue(targeted.contains("OPENMINIS_MITM_QUIC"))
        assertTrue(targeted.contains("-p udp -m owner --uid-owner 10456 --dport 443 -j REJECT"))
        val httpOnly = IptablesRedirector.buildInstallScript(
            proxyPort = 18443,
            myUid = 10123,
            ports = listOf(80, 8080),
            targetUid = -1,
        )
        assertFalse(httpOnly.contains("--dport 443 -j REJECT"))
    }

    // -------------------------------------------------------------------------
    // CaptureSocketBridge & SocketUidResolver
    // -------------------------------------------------------------------------

    @Test
    fun captureSocketBridge_parseHostPortHandlesIpv4BracketedIpv6AndInvalidInputs() {
        assertEquals("93.184.216.34" to 443, CaptureSocketBridge.parseHostPort("93.184.216.34:443"))
        assertEquals("2001:db8::1" to 8443, CaptureSocketBridge.parseHostPort("[2001:db8::1]:8443"))
        assertEquals("::1" to 80, CaptureSocketBridge.parseHostPort("[::1]:80"))

        assertNull(CaptureSocketBridge.parseHostPort(null))
        assertNull(CaptureSocketBridge.parseHostPort(""))
        assertNull(CaptureSocketBridge.parseHostPort("example.com"))
        assertNull(CaptureSocketBridge.parseHostPort("1.2.3.4:0"))
        assertNull(CaptureSocketBridge.parseHostPort("1.2.3.4:70000"))
        assertNull(CaptureSocketBridge.parseHostPort("2001:db8::1:443"))
        assertNull(CaptureSocketBridge.parseHostPort("[::1]"))
    }

    @Test
    fun socketUidResolver_parseProcNetLineExtractsHexPortAndUid() {
        val header = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"
        assertNull(SocketUidResolver.parseProcNetLine(header))

        // 0xC350 == 50000, uid == 10234
        val tcpLine = "   0: 0100007F:C350 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10234 0 12345 1 0000000000000000 100 0 0 10 0"
        assertEquals(50000 to 10234, SocketUidResolver.parseProcNetLine(tcpLine))

        // 0x01BB == 443, uid == 10088
        val tcp6Line = "   3: 0000000000000000FFFF00000100007F:01BB 00000000000000000000000000000000:0000 01 00000000:00000000 00:00000000 00000000 10088 0 98765"
        assertEquals(443 to 10088, SocketUidResolver.parseProcNetLine(tcp6Line))

        assertNull(SocketUidResolver.parseProcNetLine("malformed line"))
    }

    // -------------------------------------------------------------------------
    // MitmProxyServer helpers
    // -------------------------------------------------------------------------

    @Test
    fun mitmProxyServer_parsesStartLinesDecodesPlainAndGzipBodiesAndFormatsCurl() {
        assertEquals(
            Triple("GET", "/v1/items?limit=10", "HTTP/1.1"),
            MitmProxyServer.parseHttpStartLine("GET /v1/items?limit=10 HTTP/1.1"),
        )
        assertEquals(
            Triple("HTTP/1.1", "200", "OK"),
            MitmProxyServer.parseHttpStartLine("HTTP/1.1 200 OK"),
        )
        assertEquals(
            Triple("HTTP/1.1", "204", ""),
            MitmProxyServer.parseHttpStartLine("HTTP/1.1 204"),
        )
        assertNull(MitmProxyServer.parseHttpStartLine(""))
        assertNull(MitmProxyServer.parseHttpStartLine("ONLYONE"))

        // Plaintext body preview
        val json = """{"ok":true,"msg":"hello"}"""
        assertEquals(
            json,
            MitmProxyServer.decodeBodyPreview(
                raw = json.toByteArray(Charsets.UTF_8),
                contentEncoding = null,
                contentType = "application/json",
            ),
        )

        // Real GZIP compressed body preview
        val gzipped = ByteArrayOutputStream().use { baos ->
            GZIPOutputStream(baos).use { gos -> gos.write(json.toByteArray(Charsets.UTF_8)) }
            baos.toByteArray()
        }
        assertEquals(
            json,
            MitmProxyServer.decodeBodyPreview(
                raw = gzipped,
                contentEncoding = "gzip",
                contentType = "application/json",
            ),
        )

        // Binary payload preview
        val binaryPreview = MitmProxyServer.decodeBodyPreview(
            raw = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01),
            contentEncoding = null,
            contentType = "image/png",
        )
        assertTrue(binaryPreview.startsWith("[binary "))

        // formatAsCurl
        val flow = CapturedHttpFlow(
            id = 1L,
            timestampMs = 1_700_000_000_000L,
            scheme = "https",
            method = "POST",
            host = "api.openminis.dev",
            port = 443,
            path = "/v1/chat",
            url = "https://api.openminis.dev/v1/chat",
            statusCode = 200,
            statusReason = "OK",
            durationMs = 45L,
            requestHeaders = linkedMapOf(
                "Host" to "api.openminis.dev",
                "Content-Length" to "18",
                "Content-Type" to "application/json",
                "Authorization" to "Bearer secret'token",
            ),
            requestBodyPreview = """{"hello":"world"}""",
            responseHeaders = emptyMap(),
            responseBodyPreview = """{"ok":true}""",
            requestBytes = 128,
            responseBytes = 64,
        )
        val curl = MitmProxyServer.formatAsCurl(flow)
        assertTrue(curl.startsWith("curl -X 'POST'"))
        assertFalse(curl.contains("Host:"))
        assertFalse(curl.contains("Content-Length:"))
        assertTrue(curl.contains("-H 'Content-Type: application/json'"))
        assertTrue(curl.contains("Bearer secret'\\''token"))
        assertTrue(curl.contains("--data-raw '{\"hello\":\"world\"}'"))
        assertTrue(curl.endsWith("'https://api.openminis.dev/v1/chat'"))
    }

    // -------------------------------------------------------------------------
    // PcapCaptureRunner parsers
    // -------------------------------------------------------------------------

    @Test
    fun pcapCaptureRunner_parsesJsonLinesAndTcpdumpLines() {
        val jsonLine = """{"seq":42,"tsMs":1700000000123,"iface":"wlan0","dir":"out","proto":"TCP","srcIp":"10.0.0.2","srcPort":54321,"dstIp":"93.184.216.34","dstPort":443,"len":74,"flags":"SYN","preview":"GET /"}"""
        val parsedJson = PcapCaptureRunner.parsePcapJsonLine(jsonLine)
        assertNotNull(parsedJson)
        assertEquals(42L, parsedJson!!.seq)
        assertEquals(1_700_000_000_123L, parsedJson.timestampMs)
        assertEquals("wlan0", parsedJson.iface)
        assertEquals("out", parsedJson.direction)
        assertEquals("TCP", parsedJson.protocol)
        assertEquals("10.0.0.2", parsedJson.srcIp)
        assertEquals(54321, parsedJson.srcPort)
        assertEquals("93.184.216.34", parsedJson.dstIp)
        assertEquals(443, parsedJson.dstPort)
        assertEquals(74, parsedJson.length)
        assertEquals("SYN", parsedJson.flags)
        assertEquals("GET /", parsedJson.preview)

        assertNull(PcapCaptureRunner.parsePcapJsonLine("not json"))
        assertNull(PcapCaptureRunner.parsePcapJsonLine("""{"seq":-1}"""))

        val tcpdumpTcp = "1700000000.123456 wlan0 Out IP 192.168.1.10.54321 > 93.184.216.34.443: Flags [S.], seq 123, ack 1, win 65535, length 0"
        val parsedTcp = PcapCaptureRunner.parseTcpdumpLine(tcpdumpTcp, seq = 7L)
        assertNotNull(parsedTcp)
        assertEquals(7L, parsedTcp!!.seq)
        assertEquals("wlan0", parsedTcp.iface)
        assertEquals("out", parsedTcp.direction)
        assertEquals("TCP", parsedTcp.protocol)
        assertEquals("192.168.1.10", parsedTcp.srcIp)
        assertEquals(54321, parsedTcp.srcPort)
        assertEquals("93.184.216.34", parsedTcp.dstIp)
        assertEquals(443, parsedTcp.dstPort)
        assertEquals("SYN,ACK", parsedTcp.flags)
        assertEquals(0, parsedTcp.length)

        val tcpdumpUdp = "1700000001.500000 IP 10.0.0.5.53000 > 8.8.8.8.53: UDP, length 42"
        val parsedUdp = PcapCaptureRunner.parseTcpdumpLine(tcpdumpUdp, seq = 8L)
        assertNotNull(parsedUdp)
        assertEquals("UDP", parsedUdp!!.protocol)
        assertEquals("10.0.0.5", parsedUdp.srcIp)
        assertEquals(53000, parsedUdp.srcPort)
        assertEquals("8.8.8.8", parsedUdp.dstIp)
        assertEquals(53, parsedUdp.dstPort)
        assertEquals(42, parsedUdp.length)

        assertNull(PcapCaptureRunner.parseTcpdumpLine("listening on any, link-type LINUX_SLL", seq = 9L))
    }

    @Test
    fun pcapCaptureRunner_translatesSimpleBpfAndRejectsComplexBpf() {
        assertEquals(
            PcapCaptureRunner.SimpleBpfTranslation(protocol = "tcp", port = 443, host = ""),
            PcapCaptureRunner.translateSimpleBpfToFilters("tcp port 443"),
        )
        assertEquals(
            PcapCaptureRunner.SimpleBpfTranslation(protocol = "udp", port = 53, host = "8.8.8.8"),
            PcapCaptureRunner.translateSimpleBpfToFilters("(udp and dst port 53 and host 8.8.8.8)"),
        )
        assertEquals(
            PcapCaptureRunner.SimpleBpfTranslation(protocol = "icmp", port = 0, host = ""),
            PcapCaptureRunner.translateSimpleBpfToFilters("icmp6"),
        )
        assertNull(PcapCaptureRunner.translateSimpleBpfToFilters("port 80 or port 443"))
        assertNull(PcapCaptureRunner.translateSimpleBpfToFilters("not port 22"))
        assertNull(PcapCaptureRunner.translateSimpleBpfToFilters("net 10.0.0.0/8"))
    }

    // -------------------------------------------------------------------------
    // PacketCaptureTool action & argument compatibility parsers
    // -------------------------------------------------------------------------

    @Test
    fun packetCaptureTool_normalizesActionAliasesAndInfersMissingAction() {
        val t = com.openminis.app.tools.PacketCaptureTool
        assertEquals("capture", t.normalizeAction(org.json.JSONObject("""{"action":"capture"}""")).action)
        assertEquals("capture", t.normalizeAction(org.json.JSONObject("""{"action":"one-shot"}""")).action)
        assertEquals("pcap", t.normalizeAction(org.json.JSONObject("""{"action":"capture_pcap"}""")).implicitMode)
        assertEquals("mitm", t.normalizeAction(org.json.JSONObject("""{"action":"capture_https"}""")).implicitMode)
        assertEquals("start", t.normalizeAction(org.json.JSONObject("""{"action":"start_capture"}""")).action)
        assertEquals("start_mitm", t.normalizeAction(org.json.JSONObject("""{"action":"https"}""")).action)
        assertEquals("start_pcap", t.normalizeAction(org.json.JSONObject("""{"action":"tcpdump"}""")).action)

        val stopMitm = t.normalizeAction(org.json.JSONObject("""{"action":"stop_mitm"}"""))
        assertEquals("stop", stopMitm.action)
        assertEquals("mitm", stopMitm.implicitMode)

        val flowsAlias = t.normalizeAction(org.json.JSONObject("""{"action":"get_flows"}"""))
        assertEquals("inspect", flowsAlias.action)
        assertEquals("flows", flowsAlias.implicitTarget)

        val packetsAlias = t.normalizeAction(org.json.JSONObject("""{"action":"list_packets"}"""))
        assertEquals("inspect", packetsAlias.action)
        assertEquals("packets", packetsAlias.implicitTarget)

        val inferredFlowDetail = t.normalizeAction(org.json.JSONObject("""{"flow_id":"12"}"""))
        assertEquals("inspect", inferredFlowDetail.action)
        assertEquals("flow_detail", inferredFlowDetail.implicitTarget)

        val inferredCapture = t.normalizeAction(org.json.JSONObject("""{"duration":"10s"}"""))
        assertEquals("capture", inferredCapture.action)

        val inferredStatus = t.normalizeAction(org.json.JSONObject("""{}"""))
        assertEquals("status", inferredStatus.action)
    }

    @Test
    fun packetCaptureTool_parsesFlexibleNumericStringAndPortVariants() {
        val t = com.openminis.app.tools.PacketCaptureTool
        val args = org.json.JSONObject(
            """{"duration":"12s","id":"#42","ports":"80, 443, 8443","wait":"true","interface":"wlan0"}""",
        )
        assertEquals(12, t.parseIntFlexible(args, listOf("duration_sec", "duration"), 0))
        assertEquals(42L, t.parseLongFlexible(args, listOf("flow_id", "id"), -1L))
        assertEquals(listOf(80, 443, 8443), t.parsePortsFlexible(args))
        assertTrue(t.parseBoolFlexible(args, listOf("wait"), false))
        assertEquals("wlan0", t.parseStringFlexible(args, listOf("iface", "interface"), "any"))

        val singlePortArgs = org.json.JSONObject("""{"ports": 8080}""")
        assertEquals(listOf(8080), t.parsePortsFlexible(singlePortArgs))

        val stringArrayPorts = org.json.JSONObject("""{"ports": ["80", "443", "9090"]}""")
        assertEquals(listOf(80, 443, 9090), t.parsePortsFlexible(stringArrayPorts))

        assertEquals("udp" to 53, t.normalizeProtocol("dns"))
        assertEquals("icmp" to 0, t.normalizeProtocol("ping"))
        assertEquals("mitm", t.normalizeMode("https"))
        assertEquals("pcap", t.normalizeMode("raw"))
    }

    // -------------------------------------------------------------------------
    // PacketCapturePrefs
    // -------------------------------------------------------------------------

    @Test
    fun packetCapturePrefs_parsePortsCsvHandlesDelimitersDedupAndInvalidValues() {
        assertEquals(listOf(80, 443), PacketCapturePrefs.parsePortsCsv("80,443"))
        assertEquals(listOf(80, 443, 8080, 8443), PacketCapturePrefs.parsePortsCsv(" 80, 443; 8080 8443 "))
        assertEquals(listOf(443, 80, 8080), PacketCapturePrefs.parsePortsCsv("443,80,443,8080;80"))
        assertEquals(
            listOf(1, 443, 65535),
            PacketCapturePrefs.parsePortsCsv("0, -1, 1, abc, 443, 65536, 99999, 65535, , ;"),
        )
        assertEquals(emptyList<Int>(), PacketCapturePrefs.parsePortsCsv("   , ; invalid 0 70000 "))
    }

    @Test
    fun packetCapturePrefs_buildAiCaptureStarterPromptIncludesDefaultsForZhAndEn() {
        val baseSettings = PacketCaptureSettings(
            defaultMode = CaptureMode.BOTH,
            defaultInterface = "wlan0",
            defaultMitmPorts = listOf(80, 443, 8080),
            defaultPackageFilter = "",
        )

        val zhNoPkg = PacketCapturePrefs.buildAiCaptureStarterPrompt(baseSettings, isZh = true)
        assertTrue(zhNoPkg.contains("packet_capture"))
        assertTrue(zhNoPkg.contains("BOTH"))
        assertTrue(zhNoPkg.contains("wlan0"))
        assertTrue(zhNoPkg.contains("80,443,8080"))
        assertFalse(zhNoPkg.contains("默认目标包名"))

        val enNoPkg = PacketCapturePrefs.buildAiCaptureStarterPrompt(baseSettings, isZh = false)
        assertTrue(enNoPkg.contains("packet_capture"))
        assertTrue(enNoPkg.contains("mode=BOTH"))
        assertTrue(enNoPkg.contains("iface=wlan0"))
        assertTrue(enNoPkg.contains("MITM ports=80,443,8080"))
        assertFalse(enNoPkg.contains("target package="))

        val targetedSettings = baseSettings.copy(
            defaultMode = CaptureMode.MITM,
            defaultInterface = "tun0",
            defaultPackageFilter = "com.example.target",
        )
        val zhWithPkg = PacketCapturePrefs.buildAiCaptureStarterPrompt(targetedSettings, isZh = true)
        assertTrue(zhWithPkg.contains("MITM"))
        assertTrue(zhWithPkg.contains("tun0"))
        assertTrue(zhWithPkg.contains("默认目标包名：com.example.target"))

        val enWithPkg = PacketCapturePrefs.buildAiCaptureStarterPrompt(targetedSettings, isZh = false)
        assertTrue(enWithPkg.contains("mode=MITM"))
        assertTrue(enWithPkg.contains("iface=tun0"))
        assertTrue(enWithPkg.contains("target package=com.example.target"))
    }
}
