package com.ddr.cgmautomation

import com.ddr.cgmautomation.model.DateParts
import com.ddr.cgmautomation.network.CgmPortalClient
import com.ddr.cgmautomation.network.Ipv4TunnelProxy
import com.ddr.cgmautomation.network.PortalSubmitResult
import com.ddr.cgmautomation.parser.GpsBullParser
import com.ddr.cgmautomation.parser.RtoMapping
import com.ddr.cgmautomation.service.BotCandidateMessage
import com.ddr.cgmautomation.service.GpsBullBotMatcher
import com.ddr.cgmautomation.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.time.LocalDate

class GpsBullParserTest {

    private fun loadRtoMapping(): RtoMapping {
        val candidates = listOf(
            File("src/main/assets/rto_districts.json"),
            File("app/src/main/assets/rto_districts.json")
        )
        val file = candidates.first { it.exists() }
        return RtoMapping(file.readText())
    }

    private val sampleAV = """
        *Details* ✓
        UID: 261103174653636
        Vahan: GPSB4GA112674653636
        IMEI: 864000080673168
        ICCID: 89914909100031449990
        Device Type: Growspace
        Phone 1: 5754343438897
        Phone 2: 5752172601435
        Phone 3: 5755171161488

        *Billing Info:*
        Billing Network: A+V
        Active Network: A+V
    """.trimIndent()

    private val sampleVB = """
        *Details* ✓
        IMEI: 864000082406385
        ICCID: 89914909100031161371
        Phone 1: 5754343410035
        Phone 2: 5752172571018
        Phone 3: 5755171136126

        *Billing Info:*
        Billing Network: V+B
        Active Network: B+V
    """.trimIndent()

    @Test
    fun parsesBillingNetworkAndIgnoresActiveNetwork() {
        val devices = GpsBullParser.parseDevices("$sampleAV\n\n$sampleVB")
        assertEquals(2, devices.size)

        assertEquals("864000080673168", devices[0].imei)
        assertEquals("5754343438897", devices[0].esim1Number)
        assertEquals("Airtel", devices[0].esim1ProviderName)
        assertEquals("5755171161488", devices[0].esim2Number)
        assertEquals("Vodafone", devices[0].esim2ProviderName)

        assertEquals("5755171136126", devices[1].esim1Number)
        assertEquals("Vodafone", devices[1].esim1ProviderName)
        assertEquals("5752172571018", devices[1].esim2Number)
        assertEquals("BSNL", devices[1].esim2ProviderName)
    }

    @Test
    fun resolvesGujaratRtoDistrictsAndWarrantyDates() {
        val rto = loadRtoMapping()
        val entry = GpsBullParser.buildVehicleEntry(
            "gj16 az 1673",
            "864000082287660",
            rto,
            LocalDate.of(2026, 12, 17)
        )
        assertEquals("GJ16AZ1673", entry.vehicleReg)
        assertEquals("BHARUCH", entry.districtName)
        assertEquals("HGMV - Heavy Goods Motor Vehicle", entry.vehicleTypeName)
        assertEquals("TATA Motors Ltd", entry.makerName)
        assertEquals("Diesel", entry.fuelTypeName)
        assertEquals("Mineral Carrying", entry.serviceTypeName)
        assertEquals("17/12/2026", entry.installDate)
        assertEquals("17/12/2027", entry.warrantyEndDate)

        assertEquals("DEVBHUMIDWARKA", rto.resolveFromReg("GJ37AA1234").district)
        assertEquals("KACHCHH_WEST", rto.resolveFromReg("GJ12AA1234").district)
        assertEquals("Other State", rto.resolveFromReg("MH04AB1234").district)

        for (partial in listOf("", "G", "GJ", "GJ1", "GJ16")) {
            val res = runCatching { GpsBullParser.normalizeVehicleReg(partial) }
            assertTrue("Expected incomplete plate '$partial' to be rejected", res.isFailure)
        }
        assertEquals("GJ1A1", GpsBullParser.normalizeVehicleReg("GJ1A1"))
    }

    @Test
    fun handlesLeapYearWarrantyAndInvalidNetwork() {
        val leap = GpsBullParser.computeInstallAndWarrantyDates(LocalDate.of(2028, 2, 29))
        assertEquals("29/02/2028", leap.installDate)
        assertEquals("28/02/2029", leap.warrantyEndDate)

        val bad = sampleAV.replace("Billing Network: A+V", "Billing Network: J+V")
        assertThrows(IllegalArgumentException::class.java) {
            GpsBullParser.parseDeviceBlock(bad)
        }
    }

    @Test
    fun comparesSemanticVersionsForUpdates() {
        assertTrue(UpdateManager.compareVersions("1.5.0", "1.4.0") > 0)
        assertTrue(UpdateManager.compareVersions("v1.5.0", "1.5.0") == 0)
        assertTrue(UpdateManager.compareVersions("1.4.2", "1.5.0") < 0)
    }

    @Test
    fun parsesPortalResponsesAndExtractsDepotMap() {
        val d1 = CgmPortalClient.parseDeviceResponse("""{"Data":["1"],"Errors":null}""")
        assertEquals(PortalSubmitResult.Status.SUBMITTED, d1.status)
        val d2 = CgmPortalClient.parseDeviceResponse("""{"Data":["2"],"Errors":null}""")
        assertEquals(PortalSubmitResult.Status.ALREADY_EXISTS, d2.status)
        val d5 = CgmPortalClient.parseDeviceResponse("""{"Data":["5"],"Errors":null}""")
        assertEquals(PortalSubmitResult.Status.ERROR, d5.status)

        val v1 = CgmPortalClient.parseVehicleResponse("""{"Data":["1"],"Errors":null}""")
        assertEquals(PortalSubmitResult.Status.SUBMITTED, v1.status)
        val v2 = CgmPortalClient.parseVehicleResponse("""{"Data":["2"],"Errors":null}""")
        assertEquals(PortalSubmitResult.Status.ALREADY_REGISTERED, v2.status)
        val v4 = CgmPortalClient.parseVehicleResponse("""{"Data":["4"],"Errors":null}""")
        assertEquals(PortalSubmitResult.Status.ALREADY_REGISTERED, v4.status)

        assertEquals("12/18/2026 12:00:00 AM", CgmPortalClient.formatPortalDate(DateParts(2026, 12, 18)))

        val escapedHtml = """<script>jQuery("#DepotId").kendoDropDownList({"dataSource":[{"Selected":false,"Text":"BHARUCH","Value":"135"},{"Text":"AHMEDABAD","Value":"147"}]})</script>"""
        val map = CgmPortalClient.extractDepotMapFromHtml(escapedHtml)
        assertEquals("135" to "BHARUCH", map["EXACT:BHARUCH"])
        assertEquals("147" to "AHMEDABAD", map["NORM:AHMEDABAD"])

        assertEquals("vtmscgm.gujarat.gov.in" to 443, Ipv4TunnelProxy.parseConnectTarget("CONNECT vtmscgm.gujarat.gov.in:443 HTTP/1.1"))
        assertEquals(null, Ipv4TunnelProxy.parseConnectTarget("CONNECT bad host:443 HTTP/1.1"))
        assertEquals(null, Ipv4TunnelProxy.parseConnectTarget("CONNECT vtmscgm.gujarat.gov.in:99999 HTTP/1.1"))

        assertTrue(CgmPortalClient.isAllowedPortalUrl("https://vtmscgm.gujarat.gov.in/DeviceMaster/AddData"))
        assertTrue(!CgmPortalClient.isAllowedPortalUrl("http://vtmscgm.gujarat.gov.in/DeviceMaster/AddData"))
        assertTrue(!CgmPortalClient.isAllowedPortalUrl("https://evil.example.com/DeviceMaster/AddData"))

        assertTrue(UpdateManager.isTrustedDownloadUrl("https://github.com/ddrchromebook-tech/CGM/releases/download/v2.4.0/app.apk"))
        assertTrue(UpdateManager.isTrustedDownloadUrl("https://api.github.com/repos/ddrchromebook-tech/CGM/releases/assets/123"))
        assertTrue(!UpdateManager.isTrustedDownloadUrl("http://github.com/ddrchromebook-tech/CGM/releases/download/v2.4.0/app.apk"))
        assertTrue(!UpdateManager.isTrustedDownloadUrl("https://evil.example.com/app.apk"))

        assertTrue(GpsBullParser.isValidImei("864000082287660"))
        assertTrue(!GpsBullParser.isValidImei("012345678901234"))
        assertTrue(!GpsBullParser.isValidImei("12345"))

        val publicIp = java.net.InetAddress.getByAddress(byteArrayOf(103.toByte(), 234.toByte(), 162.toByte(), 150.toByte()))
        val privateIp = java.net.InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1.toByte(), 1.toByte()))
        val loopbackIp = java.net.InetAddress.getLoopbackAddress()
        val cgnatIp = java.net.InetAddress.getByAddress(byteArrayOf(100.toByte(), 64.toByte(), 0.toByte(), 1.toByte()))
        assertTrue(Ipv4TunnelProxy.isAllowedUpstream(publicIp, 443, null))
        assertTrue(!Ipv4TunnelProxy.isAllowedUpstream(publicIp, 80, null))
        assertTrue(!Ipv4TunnelProxy.isAllowedUpstream(privateIp, 443, null))
        assertTrue(!Ipv4TunnelProxy.isAllowedUpstream(loopbackIp, 443, null))
        assertTrue(!Ipv4TunnelProxy.isAllowedUpstream(cgnatIp, 443, null))

        val tmpZip = File.createTempFile("apktest", ".bin")
        val tmpBad = File.createTempFile("apkbad", ".bin")
        try {
            tmpZip.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00))
            tmpBad.writeBytes("<html>not an apk</html>".toByteArray())
            assertTrue(UpdateManager.hasZipMagicHeader(tmpZip))
            assertTrue(!UpdateManager.hasZipMagicHeader(tmpBad))
        } finally {
            tmpZip.delete()
            tmpBad.delete()
        }
    }

    @Test
    fun ipv4TunnelProxyRelaysAndClosesCleanly() {
        val echoServer = java.net.ServerSocket(0, 4, java.net.InetAddress.getLoopbackAddress())
        val serverThread = Thread {
            runCatching {
                echoServer.accept().use { sock ->
                    val input = sock.getInputStream()
                    val out = sock.getOutputStream()
                    val req = ByteArray(4)
                    val n = input.read(req)
                    if (n > 0) {
                        out.write(req, 0, n)
                        out.flush()
                    }
                    // Immediately close upstream without reading more — tests that client read does not deadlock.
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val proxyPort = Ipv4TunnelProxy.ensureStarted()
        try {
            // Confirm disallowed non-443 loopback target is blocked with 403 by default.
            java.net.Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val input = client.getInputStream()
                out.write("CONNECT 127.0.0.1:${echoServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                out.flush()
                val hdrBuf = ByteArray(64)
                val hdrLen = input.read(hdrBuf)
                assertTrue(String(hdrBuf, 0, hdrLen).startsWith("HTTP/1.1 403"))
            }

            // Confirm plaintext HTTP proxying is rejected with 405.
            java.net.Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val input = client.getInputStream()
                out.write("GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\n\r\n".toByteArray())
                out.flush()
                val hdrBuf = ByteArray(64)
                val hdrLen = input.read(hdrBuf)
                assertTrue(String(hdrBuf, 0, hdrLen).startsWith("HTTP/1.1 405"))
            }

            // Allow strictly the echo server port for the tunnel relay verification.
            Ipv4TunnelProxy.testAllowedLoopbackPort = echoServer.localPort
            java.net.Socket("127.0.0.1", proxyPort).use { client ->
                client.soTimeout = 5000
                val out = client.getOutputStream()
                val input = client.getInputStream()
                out.write("CONNECT 127.0.0.1:${echoServer.localPort} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray())
                out.flush()

                val hdrBuf = ByteArray(64)
                val hdrLen = input.read(hdrBuf)
                val hdrStr = String(hdrBuf, 0, hdrLen)
                assertTrue(hdrStr.startsWith("HTTP/1.1 200"))

                out.write("PING".toByteArray())
                out.flush()

                val replyBuf = ByteArray(16)
                val replyLen = input.read(replyBuf)
                assertEquals("PING", String(replyBuf, 0, replyLen))
            }
        } finally {
            Ipv4TunnelProxy.testAllowedLoopbackPort = null
            runCatching { echoServer.close() }
            Ipv4TunnelProxy.stop()
        }
    }

    @Test
    fun matchesGpsBullWhatsAppBusinessNotifications() {
        assertTrue(GpsBullBotMatcher.isAllowedPackage("com.whatsapp.w4b"))
        assertTrue(GpsBullBotMatcher.isAllowedPackage("com.whatsapp"))
        assertTrue(!GpsBullBotMatcher.isAllowedPackage("com.telegram.messenger"))
        assertEquals("WhatsApp Business", GpsBullBotMatcher.formatBotDisplaySource("com.whatsapp.w4b"))
        assertEquals("WhatsApp", GpsBullBotMatcher.formatBotDisplaySource("com.whatsapp"))

        assertTrue(GpsBullBotMatcher.isGpsBullSender(listOf("+91 87961 64767")))
        assertTrue(GpsBullBotMatcher.isGpsBullSender(listOf("918796164767")))
        assertTrue(GpsBullBotMatcher.isGpsBullSender(listOf("GPSBull AI")))
        assertTrue(!GpsBullBotMatcher.isGpsBullSender(listOf("+91 99999 88888", "John Doe")))

        assertEquals(
            "https://wa.me/918796164767?text=864000080673168",
            GpsBullBotMatcher.buildWhatsAppLookupUrl("864000080673168")
        )
        assertThrows(IllegalArgumentException::class.java) {
            GpsBullBotMatcher.buildWhatsAppLookupUrl("12345")
        }

        // Rejects non-WhatsApp package even with valid payload
        assertEquals(
            null,
            GpsBullBotMatcher.extractMatchingBlock(
                packageName = "com.android.mms",
                globalSenderHints = listOf("+91 8796164767"),
                candidates = listOf(BotCandidateMessage(emptyList(), sampleAV))
            )
        )

        // Rejects unknown sender even inside WhatsApp Business
        assertEquals(
            null,
            GpsBullBotMatcher.extractMatchingBlock(
                packageName = "com.whatsapp.w4b",
                globalSenderHints = listOf("+91 9876543210"),
                candidates = listOf(BotCandidateMessage(emptyList(), sampleAV))
            )
        )

        // Captures valid reply from WhatsApp Business and prefers pending IMEI when multiple blocks appear
        val captured = GpsBullBotMatcher.extractMatchingBlock(
            packageName = "com.whatsapp.w4b",
            globalSenderHints = listOf("+91 87961 64767"),
            candidates = listOf(
                BotCandidateMessage(emptyList(), "Please wait..."),
                BotCandidateMessage(emptyList(), "$sampleAV\n\n$sampleVB")
            ),
            pendingImei = "864000082406385"
        )
        assertEquals("864000082406385", captured?.imei)
        assertEquals("89914909100031161371", captured?.iccid)
        assertEquals("WhatsApp Business", captured?.sourceLabel)

        assertTrue(GpsBullBotMatcher.isDuplicateWithinWindow("a:b", 1000L, "a:b", 5000L))
        assertTrue(!GpsBullBotMatcher.isDuplicateWithinWindow("a:b", 1000L, "a:b", 15000L))
        assertTrue(!GpsBullBotMatcher.isDuplicateWithinWindow("a:b", 1000L, "a:c", 2000L))
    }

    @Test
    fun formatsSimSequenceInBillingOrder() {
        val devices = GpsBullParser.parseDevices("$sampleAV\n\n$sampleVB")
        assertEquals(
            "5754343438897\n5755171161488",
            GpsBullParser.formatSimSequence(listOf(devices[0]))
        )
        assertEquals(
            "5754343438897\n5755171161488\n5755171136126\n5752172571018",
            GpsBullParser.formatSimSequence(devices)
        )
    }

    @Test
    fun classifiesSessionExpiredAccurately() {
        assertTrue(CgmPortalClient.classifySessionExpired(302, "/", "", ajax = true))
        assertTrue(CgmPortalClient.classifySessionExpired(302, "https://vtmscgm.gujarat.gov.in/", "", ajax = false))
        assertTrue(CgmPortalClient.classifySessionExpired(302, "/Account/Login?ReturnUrl=%2FVehicleMaster", "", ajax = true))
        assertTrue(CgmPortalClient.classifySessionExpired(401, "", "", ajax = true))
        assertFalse(CgmPortalClient.classifySessionExpired(403, "", "", ajax = true))
        assertFalse(CgmPortalClient.classifySessionExpired(403, "", "<html><body>Access denied</body></html>", ajax = true))
        assertTrue(CgmPortalClient.classifySessionExpired(403, "", "<html><body>Session expired. Please login.</body></html>", ajax = true))
        assertTrue(CgmPortalClient.classifySessionExpired(200, "", "<input id=\"txtCaptcha\" />", ajax = true))
        assertEquals(
            "Forbidden by WAF",
            CgmPortalClient.summarizeHttpErrorBody("<html><style>body{color:red}</style><script>alert(1)</script><body><b>Forbidden</b> by WAF</body></html>")
        )
        assertTrue(CgmPortalClient.classifySessionExpired(200, "", "<html><form><input type=\"password\" /></form></html>", ajax = true))

        assertFalse(CgmPortalClient.classifySessionExpired(302, "/Home/Error", "", ajax = true))
        assertFalse(CgmPortalClient.classifySessionExpired(500, "", "<html><body>Web Page Blocked!</body></html>", ajax = true))
        assertFalse(CgmPortalClient.classifySessionExpired(503, "", "<html>Service Unavailable</html>", ajax = true))
        assertFalse(CgmPortalClient.classifySessionExpired(200, "", "<div>Transient server message</div>", ajax = true))
        assertFalse(CgmPortalClient.classifySessionExpired(200, "", """{"Data":["1"],"Errors":null}""", ajax = true))
    }

    @Test
    fun enforcesSecurityHardeningAndParserEdgeCases() {
        // Duplicate Billing Network symbols rejected
        val dup = sampleAV.replace("Billing Network: A+V", "Billing Network: A+A")
        assertThrows(IllegalArgumentException::class.java) { GpsBullParser.parseDeviceBlock(dup) }

        // Invisible Unicode chars + NBSP sanitized
        val invisible = "\u200B\uFEFF" + sampleAV.replace("IMEI: ", "IMEI:\u00A0")
        assertEquals("864000080673168", GpsBullParser.parseDevices(invisible).first().imei)

        // Repeated IMEI blocks split even without *Details* / UID headers
        val bareBlocks = """
            IMEI: 864000080673168
            ICCID: 89914909100031449990
            Phone 1: 5754343438897
            Phone 3: 5755171161488
            Billing Network: A+V
            IMEI: 864000082406385
            ICCID: 89914909100031161371
            Phone 2: 5752172571018
            Phone 3: 5755171136126
            Billing Network: V+B
        """.trimIndent()
        assertEquals(2, GpsBullParser.parseDevices(bareBlocks).size)

        // Oversized input rejected
        assertThrows(IllegalArgumentException::class.java) { GpsBullParser.parseDevices("A".repeat(50_001)) }

        // IPv6 ULA and IPv4-mapped private/loopback/CGNAT blocked by proxy
        assertFalse(Ipv4TunnelProxy.isAllowedUpstream(java.net.InetAddress.getByName("fd00::1"), 443, null))
        assertFalse(Ipv4TunnelProxy.isAllowedUpstream(java.net.InetAddress.getByName("fc00::1"), 443, null))
        assertFalse(
            Ipv4TunnelProxy.isAllowedUpstream(
                java.net.InetAddress.getByAddress(
                    byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1)
                ),
                443,
                null
            )
        )
        assertFalse(
            Ipv4TunnelProxy.isAllowedUpstream(
                java.net.InetAddress.getByAddress(
                    byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 100, 64, 0, 1)
                ),
                443,
                null
            )
        )
        assertFalse(Ipv4TunnelProxy.isAllowedUpstream(java.net.InetAddress.getByName("10.0.0.5"), 443, null))
        assertFalse(Ipv4TunnelProxy.isAllowedUpstream(java.net.InetAddress.getByName("172.16.1.1"), 443, null))

        // Portal URL and Update URL userInfo / backslash hardening
        assertFalse(CgmPortalClient.isAllowedPortalUrl("https://user:pass@vtmscgm.gujarat.gov.in/"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https://user:pass@github.com/a.apk"))
        assertFalse(UpdateManager.isTrustedDownloadUrl("https://github.com/a\\b.apk"))
        assertTrue(UpdateManager.compareVersions("V2.8.0", "2.7.0") > 0)

        // Strict WhatsApp sender matching + no group title spoofing
        assertFalse(GpsBullBotMatcher.isGpsBullSender(listOf("+91 9987961647670")))
        assertEquals(
            null,
            GpsBullBotMatcher.extractMatchingBlock(
                packageName = "com.whatsapp.w4b",
                globalSenderHints = listOf("GPSBull Dealers Group"),
                candidates = listOf(BotCandidateMessage(listOf("John Doe"), sampleAV))
            )
        )

        // WebView same-origin helpers
        assertTrue(CgmPortalClient.isLoginRedirectUrl("/"))
        assertTrue(CgmPortalClient.isLoginRedirectUrl("https://vtmscgm.gujarat.gov.in/Account/Login?ReturnUrl=%2F"))
        assertFalse(CgmPortalClient.isLoginRedirectUrl("https://vtmscgm.gujarat.gov.in/VehicleMaster/ViewVehicleMasterList"))
        val okList = CgmPortalClient.parseUnassignedDevicesJson(200, """[{"Text":"864000080673168","Value":"42"}]""")
        assertTrue(okList.ok)
        assertEquals("42", okList.imeiToDeviceSrNo["864000080673168"])
        assertFalse(CgmPortalClient.parseUnassignedDevicesJson(200, "<html>error</html>").ok)

        // Depot HTML parsing beyond old 25k char limit
        val padding = " ".repeat(30_000)
        val bigDepotHtml = """<script>jQuery("#DepotId").kendoDropDownList({"dataSource":[$padding{"Text":"BHARUCH","Value":"135"}]})</script>"""
        assertEquals("135" to "BHARUCH", CgmPortalClient.extractDepotMapFromHtml(bigDepotHtml)["EXACT:BHARUCH"])

        // Authenticated pages containing hidden password modal must NOT be classified as session expired
        val authHtmlWithPasswordModal = """
            <html><body>
              <a href="/DeviceMaster/ViewDeviceList">Devices</a>
              <div id="changePwd"><input type="password" /></div>
            </body></html>
        """.trimIndent()
        assertFalse(CgmPortalClient.classifySessionExpired(200, "", authHtmlWithPasswordModal, ajax = false))
        assertFalse(CgmPortalClient.classifySessionExpired(200, "", authHtmlWithPasswordModal, ajax = true))

        // DOM depot JSON array caching
        val cached = CgmPortalClient.cacheDepotJsonArray("""[{"Text":"SURAT","Value":"136"}]""")
        assertEquals("136" to "SURAT", cached["EXACT:SURAT"])
        CgmPortalClient.clearSessionCaches()
    }
}
