package com.ddr.cgmautomation

import com.ddr.cgmautomation.browser.PortalScripts
import com.ddr.cgmautomation.network.CgmPortalClient
import com.ddr.cgmautomation.network.DetectedPortalProfile
import com.ddr.cgmautomation.network.PortalSubmitResult
import com.ddr.cgmautomation.network.ProfileRouteKind
import com.ddr.cgmautomation.network.VentelClient
import com.ddr.cgmautomation.network.VentelTokenCache
import com.ddr.cgmautomation.parser.GpsBullParser
import com.ddr.cgmautomation.parser.RtoMapping
import com.ddr.cgmautomation.parser.TraxSmartParser
import com.ddr.cgmautomation.scanner.LiveScanAccumulator
import com.ddr.cgmautomation.security.KillSwitchDecision
import com.ddr.cgmautomation.security.KillSwitchManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.util.Base64

class TraxSmartVentelTest {

    private fun loadRtoMapping(): RtoMapping {
        val candidates = listOf(
            File("src/main/assets/rto_districts.json"),
            File("app/src/main/assets/rto_districts.json")
        )
        return RtoMapping(candidates.first { it.exists() }.readText())
    }

    @Test
    fun extractsImeiAndIccidFromBarcodesAndOcrLabels() {
        val qrText = """
            TraxSmart TSINDIA140-4G
            IMEI NO: 862567075896006
            ICCID: 89911026066651519830F
        """.trimIndent()
        val parsed = TraxSmartParser.extractImeiAndIccid(listOf(qrText))
        assertEquals("862567075896006", parsed.imei)
        assertEquals("89911026066651519830F", parsed.iccid)

        // Separate 1D barcode payloads without labels
        val unlabeled = TraxSmartParser.extractImeiAndIccid(
            listOf("89914909100031449990", "864000080673168")
        )
        assertEquals("864000080673168", unlabeled.imei)
        assertEquals("89914909100031449990", unlabeled.iccid)

        // Ignores ICCID substring as IMEI when only ICCID is present
        val onlyIccid = TraxSmartParser.extractImeiAndIccid(listOf("89914909100031449990"))
        assertEquals("", onlyIccid.imei)
        assertEquals("89914909100031449990", onlyIccid.iccid)
    }

    @Test
    fun mapsVentelSimResponseIgnoringProvisionedArray() {
        val operationalJson = """
            {
              "success": true,
              "data": {
                "simCount": 1,
                "sims": [
                  {
                    "status": "ACTIVE",
                    "activationStatus": "OPERATIONAL",
                    "primary": {
                      "ICCID": "89911026066651519830",
                      "MSISDN": "5754343400111",
                      "MNO": "AIRTEL"
                    },
                    "fallback": {
                      "ICCID": "89917310000000000002",
                      "MSISDN": "5752172500222",
                      "MNO": "BSNL"
                    },
                    "provisioned": [
                      {
                        "ICCID": "89919999999999999999",
                        "MSISDN": "5755171199999",
                        "MNO": "VI"
                      }
                    ],
                    "device": { "imei": "862567075896006" }
                  }
                ]
              }
            }
        """.trimIndent()

        val opRes = VentelClient.parseSimLookupResponse(operationalJson, "Account 2 (2G)", "", "")
        assertTrue(opRes.ok)
        assertTrue(opRes.isActive)
        assertEquals("5754343400111", opRes.primaryMsisdn)
        assertEquals("Airtel", opRes.primaryProviderName)
        assertEquals("1", opRes.primaryProviderValue)
        // Must use fallback (BSNL / 9), NOT provisioned (VI / 2)
        assertEquals("5752172500222", opRes.fallbackMsisdn)
        assertEquals("BSNL", opRes.fallbackProviderName)
        assertEquals("9", opRes.fallbackProviderValue)
        assertEquals("862567075896006", opRes.imei)

        val dev = opRes.toDeviceEntry("", "", "gj16az1673")
        assertEquals("129", dev.modelValue)
        assertEquals("TSINDIA140-4G", dev.modelName)
        assertEquals("3", dev.typeValue)
        assertEquals("", dev.serialNo)
        assertEquals("GJ16AZ1673", dev.vehicleReg)

        val encodedDev = CgmPortalClient.buildDeviceFormEncoded(dev)
        assertTrue(encodedDev.contains("ModelId=129"))
        assertTrue(encodedDev.contains("Type=3"))
        assertTrue(encodedDev.contains("SerialNo=&"))
        assertTrue(encodedDev.contains("IPAddress=862567075896006"))
        assertTrue(encodedDev.contains("ServiceProviderId=1"))
        assertTrue(encodedDev.contains("ServiceProviderId1=9"))

        // Inactive SIM must trigger non-active warning flag
        val inactiveJson = operationalJson
            .replace("\"status\": \"ACTIVE\"", "\"status\": \"INACTIVE\"")
            .replace("\"activationStatus\": \"OPERATIONAL\"", "\"activationStatus\": \"INACTIVE\"")
        val inactiveRes = VentelClient.parseSimLookupResponse(inactiveJson, "Account 1 (4G)", "", "")
        assertTrue(inactiveRes.ok)
        assertFalse(inactiveRes.isActive)
        assertEquals("INACTIVE", inactiveRes.displayStatus)
    }

    @Test
    fun mapsOperatorsAndStatusesProperly() {
        assertEquals("Airtel" to "1", TraxSmartParser.mapVentelOperator("AIRTEL"))
        assertEquals("Vodafone" to "2", TraxSmartParser.mapVentelOperator("VI"))
        assertEquals("Vodafone" to "2", TraxSmartParser.mapVentelOperator("Vodafone Idea"))
        assertEquals("JIO" to "6", TraxSmartParser.mapVentelOperator("Reliance Jio"))
        assertEquals("BSNL" to "9", TraxSmartParser.mapVentelOperator("BSNL"))
        assertNull(TraxSmartParser.mapVentelOperator("UNKNOWN_OP"))

        assertTrue(TraxSmartParser.isSimStatusActive("ACTIVE", "OPERATIONAL"))
        assertTrue(TraxSmartParser.isSimStatusActive("INACTIVE", "BOOTSTRAP"))
        assertTrue(TraxSmartParser.isSimStatusActive("ACTIVE", ""))
        assertFalse(TraxSmartParser.isSimStatusActive("INACTIVE", "INACTIVE"))
        assertFalse(TraxSmartParser.isSimStatusActive("SUSPENDED", "SUSPENDED"))
        assertFalse(TraxSmartParser.isSimStatusActive("TERMINATED", "DEACTIVATED"))
        assertFalse(TraxSmartParser.isSimStatusActive("PERMANENT_DISCONNECT", "PERMANENT_DISCONNECT"))
    }

    @Test
    fun validatesVentelAuthHelpersAndVehicleOptionalFields() {
        assertEquals("+917016478441", VentelClient.normalizeVentelUsername("7016478441"))
        assertEquals("+917046124159", VentelClient.normalizeVentelUsername("+91 70461 24159"))
        assertEquals("+917046124159", VentelClient.normalizeVentelUsername("07046124159"))
        assertTrue(VentelClient.isAllowedVentelUrl("https://api.ventel.in/v1/sim?number=8991"))
        assertFalse(VentelClient.isAllowedVentelUrl("http://api.ventel.in/v1/sim?number=8991"))
        assertFalse(VentelClient.isAllowedVentelUrl("https://evil.example.com/v1/sim"))

        // Deterministic AES-256-ECB hex encryption check (32-char hex block for short password)
        val enc = VentelClient.encryptPasswordHex("secret123")
        assertEquals(32, enc.length)
        assertTrue(enc.matches(Regex("^[0-9a-f]{32}$")))

        // JWT exp decoding & VentelTokenCache round-trip
        val futureExp = (System.currentTimeMillis() / 1000L) + 3600L
        val payloadB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"exp":$futureExp}""".toByteArray())
        val fakeJwt = "hdr.$payloadB64.sig"
        val parsedToken = VentelClient.parseTokenBundle(
            """{"success":true,"data":{"access":{"token":"$fakeJwt"},"refresh":{"token":"$fakeJwt"}}}""",
            fallbackRefresh = ""
        )
        assertNotNull(parsedToken)
        assertTrue(parsedToken!!.isAccessValid())
        assertTrue(parsedToken.isRefreshValid())
        val restored = VentelTokenCache.fromJson(parsedToken.toJson())
        assertEquals(fakeJwt, restored.accessToken)

        // TraxSmart Vehicle Master leaves optional ServiceTypeId and BusOwnerID blank
        val rto = loadRtoMapping()
        val traxVehicle = GpsBullParser.buildVehicleEntry(
            "GJ16AZ1673",
            "862567075896006",
            rto,
            LocalDate.of(2026, 12, 23),
            includeOptionalServiceType = false
        )
        assertEquals("", traxVehicle.serviceTypeValue)
        assertEquals("(blank)", traxVehicle.serviceTypeName)
        val encodedVeh = CgmPortalClient.buildVehicleFormEncoded(traxVehicle, "132151", "135")
        assertTrue(encodedVeh.contains("BusTypeID=36"))
        assertTrue(encodedVeh.contains("MakerId=46"))
        assertTrue(encodedVeh.contains("Fule_type_id=8"))
        assertTrue(encodedVeh.contains("ServiceTypeId=&"))
        assertTrue(encodedVeh.contains("BusOwnerID=&"))

        // Vehicle create code 6 ("selected device has been deleted")
        val v6 = CgmPortalClient.parseVehicleResponse("""{"Data":["6"],"Errors":null}""")
        assertEquals(PortalSubmitResult.Status.ERROR, v6.status)
        assertTrue(v6.message.contains("deleted"))
    }

    @Test
    fun detectsPortalAccountMismatchForTraxSmartAndGpsBull() {
        val traxHtml = """<script>jQuery("\\#ModelId").kendoDropDownList({"dataSource":[{"Text":"TSINDIA 140","Value":"76"},{"Text":"TSINDIA140-4G","Value":"129"}]})</script>"""
        val traxModels = CgmPortalClient.extractModelOptionsFromHtml(traxHtml)
        assertEquals("TSINDIA140-4G", traxModels["129"])
        assertEquals("TSINDIA 140", traxModels["76"])

        val bullHtml = """<script>jQuery("#ModelId").kendoDropDownList({"dataSource":[{"Value":"102","Text":"GPSBULL-4G"}]})</script>"""
        val bullModels = CgmPortalClient.extractModelOptionsFromHtml(bullHtml)
        assertEquals("GPSBULL-4G", bullModels["102"])

        // TraxSmart device on GPSBull ID -> BLOCKED
        val traxInBull = CgmPortalClient.evaluateAccountModelMatch("129", "TSINDIA140-4G", bullModels, "Proprietorship")
        assertFalse(traxInBull.matches)
        assertTrue(traxInBull.message.contains("GPSBull"))
        assertTrue(traxInBull.message.contains("Proprietorship"))
        assertTrue(traxInBull.message.contains("Nothing was submitted"))

        // GPSBull device on TraxSmart ID -> BLOCKED
        val bullInTrax = CgmPortalClient.evaluateAccountModelMatch("102", "GPSBULL-4G", traxModels, "Sparkle")
        assertFalse(bullInTrax.matches)
        assertTrue(bullInTrax.message.contains("TraxSmart"))
        assertTrue(bullInTrax.message.contains("Sparkle"))
        assertTrue(bullInTrax.message.contains("Nothing was submitted"))

        // Correct pairs -> ALLOWED
        assertTrue(CgmPortalClient.evaluateAccountModelMatch("129", "TSINDIA140-4G", traxModels, "Sparkle").matches)
        assertTrue(CgmPortalClient.evaluateAccountModelMatch("102", "GPSBULL-4G", bullModels, "Proprietorship").matches)

        // Empty models (HTML fallback) -> do not false-block
        assertTrue(CgmPortalClient.evaluateAccountModelMatch("129", "TSINDIA140-4G", emptyMap()).matches)

        // Cached account models clear cleanly on logout/session reset
        val cached = CgmPortalClient.cacheAccountModelsFromJsonArray(
            """[{"Text":"TSINDIA140-4G","Value":"129"}]""",
            accountUser = "Sparkle"
        )
        assertEquals("TSINDIA140-4G", cached["129"])
        assertEquals("Sparkle", CgmPortalClient.getCachedAccountModelsOrNull()?.second)
        CgmPortalClient.clearSessionCaches()
        assertNull(CgmPortalClient.getCachedAccountModelsOrNull())
    }

    @Test
    fun handlesSingleLineLabelsTrailingFAndMultiRowVentelResults() {
        val oneLine1 = TraxSmartParser.extractImeiAndIccid(
            listOf("ICCID: 89911026066651519830F IMEI: 862567075896006")
        )
        assertEquals("89911026066651519830F", oneLine1.iccid)
        assertEquals("862567075896006", oneLine1.imei)

        val oneLine2 = TraxSmartParser.extractImeiAndIccid(
            listOf("IMEI: 862567075896006 ICCID: 89911026066651519830F")
        )
        assertEquals("89911026066651519830F", oneLine2.iccid)
        assertEquals("862567075896006", oneLine2.imei)

        val queries = VentelClient.buildLookupQueries("89911026066651519830F", "862567075896006")
        assertEquals(
            listOf("89911026066651519830F", "89911026066651519830", "862567075896006"),
            queries
        )

        val multiJson = """
            {
              "success": true,
              "data": {
                "simCount": 2,
                "sims": [
                  {
                    "status": "INACTIVE",
                    "activationStatus": "INACTIVE",
                    "primary": {"ICCID": "89910000000000000001", "MSISDN": "5750000000001", "MNO": "AIRTEL"},
                    "fallback": {"ICCID": "89910000000000000002", "MSISDN": "5750000000002", "MNO": "BSNL"}
                  },
                  {
                    "status": "ACTIVE",
                    "activationStatus": "OPERATIONAL",
                    "primary": {"ICCID": "89911026066651519830", "MSISDN": "5754343400999", "MNO": "AIRTEL"},
                    "fallback": {"ICCID": "89917310000000000888", "MSISDN": "5752172500888", "MNO": "VI"}
                  }
                ]
              }
            }
        """.trimIndent()
        val exactMatch = VentelClient.parseSimLookupResponse(
            multiJson,
            "Account 2 (2G)",
            "89911026066651519830F",
            "",
            searchQuery = "89911026066651519830F"
        )
        assertTrue(exactMatch.ok)
        assertTrue(exactMatch.isActive)
        assertEquals("5754343400999", exactMatch.primaryMsisdn)
        assertEquals("Vodafone", exactMatch.fallbackProviderName)

        val ambiguous = VentelClient.parseSimLookupResponse(
            multiJson,
            "Account 2 (2G)",
            "89919999999999999999",
            "",
            searchQuery = "89919999999999999999"
        )
        assertFalse(ambiguous.ok)
        assertTrue(ambiguous.error.contains("Multiple SIMs"))
    }

    @Test
    fun parsesExactVentelLoginAndRefreshTokenShapes() {
        val futureIso = java.time.Instant.now().plusSeconds(3600).toString()
        val refreshIso = java.time.Instant.now().plusSeconds(86400 * 30L).toString()

        // Exact POST /v1/auth/login response shape: data.token.{access,refresh}
        val loginJson = """
            {
              "success": true,
              "message": "Login successful",
              "data": {
                "user": {"id": "u1"},
                "role": {"name": "ADMIN"},
                "token": {
                  "access": {"token": "hdr.access.sig", "expires": "$futureIso"},
                  "refresh": {"token": "hdr.refresh.sig", "expires": "$refreshIso"}
                }
              }
            }
        """.trimIndent()
        val loginParsed = VentelClient.parseTokenBundle(loginJson, fallbackRefresh = "")
        assertNotNull(loginParsed)
        assertEquals("hdr.access.sig", loginParsed!!.accessToken)
        assertEquals("hdr.refresh.sig", loginParsed.refreshToken)
        assertTrue(loginParsed.isAccessValid())
        assertTrue(loginParsed.isRefreshValid())

        // Exact POST /v1/auth/refresh-tokens response shape: data.{access,refresh?}
        val refreshWithoutNewRefresh = """
            {
              "success": true,
              "data": {
                "access": {"token": "hdr.newaccess.sig", "expires": "$futureIso"}
              }
            }
        """.trimIndent()
        val refreshParsed = VentelClient.parseTokenBundle(refreshWithoutNewRefresh, fallbackRefresh = "old.refresh.sig")
        assertNotNull(refreshParsed)
        assertEquals("hdr.newaccess.sig", refreshParsed!!.accessToken)
        assertEquals("old.refresh.sig", refreshParsed.refreshToken)
        assertTrue(refreshParsed.isAccessValid())

        // Rejected when success=false even on HTTP 200
        assertNull(
            VentelClient.parseTokenBundle(
                """{"success":false,"message":"Bad creds","data":{"token":{"access":{"token":"x"}}}}""",
                fallbackRefresh = ""
            )
        )

        // Safe diagnostic key summary exposes only key names, never values
        val diag = VentelClient.describeTokenStructureKeys(
            """{"success":true,"data":{"weirdSecretField":"SUPER_SECRET_VALUE","nested":{"secret":"NOPE"}}}"""
        )
        assertTrue(diag.contains("root=[data,success]"))
        assertTrue(diag.contains("data=[nested,weirdSecretField]"))
        assertFalse(diag.contains("SUPER_SECRET_VALUE"))
        assertFalse(diag.contains("NOPE"))
    }

    @Test
    fun accumulatesLiveQrSplitBarcodesAndRequiresTwoOcrMatches() {
        // Single QR containing both IDs completes in one read
        val qrAcc = LiveScanAccumulator()
        assertTrue(qrAcc.recordBarcodeTexts(listOf("IMEI: 862567075896006\nICCID: 89911026066651519830F")))
        assertTrue(qrAcc.isComplete())
        assertEquals("862567075896006", qrAcc.snapshot().imei)
        assertEquals("89911026066651519830F", qrAcc.snapshot().iccid)

        // Separate 1D barcodes accumulate across frames
        val splitAcc = LiveScanAccumulator()
        assertTrue(splitAcc.recordBarcodeTexts(listOf("89911026066651519830F")))
        assertFalse(splitAcc.isComplete())
        assertTrue(splitAcc.hasAny())
        assertTrue(splitAcc.recordBarcodeTexts(listOf("862567075896006")))
        assertTrue(splitAcc.isComplete())
        assertEquals("862567075896006", splitAcc.snapshot().imei)

        // OCR requires 2 matching reads before locking to guard against blurry frames
        val ocrAcc = LiveScanAccumulator()
        assertFalse(ocrAcc.recordOcrTexts(listOf("IMEI: 862567075896006")))
        assertEquals("", ocrAcc.lockedImei)
        assertEquals("862567075896006", ocrAcc.pendingOcrImei)
        assertTrue(ocrAcc.recordOcrTexts(listOf("IMEI: 862567075896006")))
        assertEquals("862567075896006", ocrAcc.lockedImei)
    }

    @Test
    fun buildsSafePortalLoginAutofillJsWithoutTouchingCaptcha() {
        val js = PortalScripts.fillLoginCredentialsJs("Sparkle\"User", "P@ss\\word'123")
        assertTrue(js.contains(""""Sparkle\"User""""))
        assertTrue(js.contains(""""P@ss\\word'123""""))
        assertTrue(js.contains("#UserName"))
        assertTrue(js.contains("#Password"))
        assertTrue(js.contains("cap.focus()"))
        // Must never read/solve CaptchaCode or auto-submit the login button
        assertFalse(js.contains("CaptchaCode"))
        assertFalse(js.contains("btnlogin"))
        assertFalse(js.contains(".click("))
    }

    @Test
    fun regressionChecksForAuditFixes() {
        // 1. Login page containing ReturnUrl=/DeviceMaster/ViewDeviceList must STILL classify as expired
        val loginWithReturnUrl = """<form action="/?ReturnUrl=/DeviceMaster/ViewDeviceList"><input id="txtCaptcha"/><button id="btnlogin">Login</button></form>"""
        assertTrue(CgmPortalClient.classifySessionExpired(200, "", loginWithReturnUrl, ajax = false))

        // 2. isLoginRedirectUrl handles blank, http://, :443, and authenticated routes properly
        assertFalse(CgmPortalClient.isLoginRedirectUrl(""))
        assertTrue(CgmPortalClient.isLoginRedirectUrl("http://vtmscgm.gujarat.gov.in/"))
        assertTrue(CgmPortalClient.isLoginRedirectUrl("https://vtmscgm.gujarat.gov.in:443/"))
        assertTrue(CgmPortalClient.isLoginRedirectUrl("https://vtmscgm.gujarat.gov.in/Account/Login?ReturnUrl=/Dashboard"))
        assertFalse(CgmPortalClient.isLoginRedirectUrl("https://vtmscgm.gujarat.gov.in/Dashboard/FleetOverview"))

        // 3. Dropdown parser targets kendoDropDownList initializer and does not leak sibling dropdowns
        val htmlWithSibling = """
            <input id="ModelId" />
            <script>
                jQuery("#OtherDrop").kendoDropDownList({"dataSource":[{"Text":"WRONG","Value":"999"}]});
                jQuery("#ModelId").kendoDropDownList({"dataSource":[{"Text":"TSINDIA140-4G","Value":"129"},{"Text":"--Select--","Value":null}]});
                jQuery("#AfterDrop").kendoDropDownList({"dataSource":[{"Text":"LEAKED","Value":"888"}]});
            </script>
        """.trimIndent()
        val parsedModels = CgmPortalClient.extractModelOptionsFromHtml(htmlWithSibling)
        assertEquals(mapOf("129" to "TSINDIA140-4G"), parsedModels)

        // 4. Ventel JSON nulls must not become literal "null" or clobber fallbackRefresh / expiry
        val existingExpiryMs = System.currentTimeMillis() + 123_456_789L
        val refreshWithNull = """{"success":true,"data":{"access":{"token":"new.acc.sig"},"refresh":{"token":null}}}"""
        val bundle = VentelClient.parseTokenBundle(
            refreshWithNull,
            fallbackRefresh = "orig.ref.sig",
            fallbackRefreshExpiresAtMs = existingExpiryMs
        )
        assertNotNull(bundle)
        assertEquals("new.acc.sig", bundle!!.accessToken)
        assertEquals("orig.ref.sig", bundle.refreshToken)
        assertEquals(existingExpiryMs, bundle.refreshExpiresAtMs)

        val simWithNulls = """
            {
              "success": true,
              "data": {
                "sims": [{
                  "status": "ACTIVE",
                  "activationStatus": null,
                  "primary": {"ICCID": "89911026066651519830", "MSISDN": "5754343400111", "MNO": "AIRTEL"},
                  "fallback": {"ICCID": "89917310000000000002", "MSISDN": "5752172500222", "MNO": "BSNL"},
                  "device": {"imei": null}
                }]
              }
            }
        """.trimIndent()
        val simRes = VentelClient.parseSimLookupResponse(simWithNulls, "Account 1 (4G)", "", "")
        assertTrue(simRes.ok)
        assertTrue(simRes.isActive)
        assertEquals("", simRes.imei)
        assertEquals("", simRes.activationStatus)

        // 5. Truncated ICCID labeled as IMEI must not be accepted when ICCID is known
        val confused = TraxSmartParser.extractImeiAndIccid(
            listOf("ICCID: 89911026066651519830F\nIMEI: 89911026066651519830")
        )
        assertEquals("89911026066651519830F", confused.iccid)
        assertEquals("", confused.imei)

        // 6. PortalScripts checkLoginState uses pathname; startSameOriginFetchJs includes pending sentinel & bridge
        val checkJs = PortalScripts.checkLoginStateJs()
        assertTrue(checkJs.contains("window.location.pathname"))
        assertFalse(checkJs.contains("url.indexOf('/devicemaster/')"))
        val fetchJs = PortalScripts.startSameOriginFetchJs("req-1", "/VehicleMaster/GetDeviceIdList", "GET", null, ajax = true)
        assertTrue(fetchJs.contains("__PENDING__"))
        assertTrue(fetchJs.contains("__cgmBridge"))
        assertTrue(fetchJs.contains("catch (syncErr)"))
        val readJs = PortalScripts.readAndClearFetchResultJs("req-1")
        assertTrue(readJs.contains("Page navigated during request"))
    }

    @Test
    fun isolatesDualSessionCachesAndCookieSnapshotsByMode() {
        // Model caches for GPSBull and TraxSmart must never overwrite each other
        CgmPortalClient.cacheAccountModelsFromJsonArray(
            """[{"Text":"GPSBULL-4G","Value":"102"}]""",
            accountUser = "Proprietorship",
            mode = CgmPortalClient.MODE_GPSBULL
        )
        CgmPortalClient.cacheAccountModelsFromJsonArray(
            """[{"Text":"TSINDIA140-4G","Value":"129"}]""",
            accountUser = "Sparkle",
            mode = CgmPortalClient.MODE_TRAXSMART
        )

        val bullCached = CgmPortalClient.getCachedAccountModelsOrNull(CgmPortalClient.MODE_GPSBULL)
        val traxCached = CgmPortalClient.getCachedAccountModelsOrNull(CgmPortalClient.MODE_TRAXSMART)
        assertNotNull(bullCached)
        assertNotNull(traxCached)
        assertEquals("GPSBULL-4G", bullCached!!.first["102"])
        assertEquals("Proprietorship", bullCached.second)
        assertEquals("TSINDIA140-4G", traxCached!!.first["129"])
        assertEquals("Sparkle", traxCached.second)

        // Cookie snapshots for fallback mode stay completely separate per account
        CgmPortalClient.saveCookieSnapshot(
            CgmPortalClient.MODE_GPSBULL,
            listOf("ASP.NET_SessionId=bull123; .ASPXAUTH=bullauth")
        )
        CgmPortalClient.saveCookieSnapshot(
            CgmPortalClient.MODE_TRAXSMART,
            listOf("ASP.NET_SessionId=trax999; __RequestVerificationToken=csrf999")
        )
        val bullPairs = CgmPortalClient.getCookieSnapshotPairs(CgmPortalClient.MODE_GPSBULL)
        val traxPairs = CgmPortalClient.getCookieSnapshotPairs(CgmPortalClient.MODE_TRAXSMART)
        assertTrue(bullPairs.contains("ASP.NET_SessionId=bull123"))
        assertTrue(bullPairs.contains(".ASPXAUTH=bullauth"))
        assertTrue(traxPairs.contains("ASP.NET_SessionId=trax999"))
        assertFalse(traxPairs.contains("ASP.NET_SessionId=bull123"))
        assertTrue(CgmPortalClient.hasSessionLikeCookie(bullPairs))
        assertTrue(CgmPortalClient.formatCookieForRestore("ASP.NET_SessionId=bull123").contains("HttpOnly"))
        assertFalse(CgmPortalClient.formatCookieForRestore("__RequestVerificationToken=abc").contains("HttpOnly"))

        // Clearing GPSBull session cache must NOT clear TraxSmart cache or cookies
        CgmPortalClient.clearSessionCaches(CgmPortalClient.MODE_GPSBULL)
        assertNull(CgmPortalClient.getCachedAccountModelsOrNull(CgmPortalClient.MODE_GPSBULL))
        assertTrue(CgmPortalClient.getCookieSnapshotPairs(CgmPortalClient.MODE_GPSBULL).isEmpty())
        assertNotNull(CgmPortalClient.getCachedAccountModelsOrNull(CgmPortalClient.MODE_TRAXSMART))
        assertTrue(CgmPortalClient.getCookieSnapshotPairs(CgmPortalClient.MODE_TRAXSMART).contains("ASP.NET_SessionId=trax999"))

        // Cleanup
        CgmPortalClient.clearSessionCaches(CgmPortalClient.MODE_TRAXSMART)
        assertNull(CgmPortalClient.getCachedAccountModelsOrNull(CgmPortalClient.MODE_TRAXSMART))
    }

    @Test
    fun detectsPortalIdentityFromBannerAgencyAndModelsAndRoutesStrictly() {
        // 1. Escaped Kendo Device Master template extracts Agency Name accurately
        val escapedTraxTemplate = """template:"<div class=\"editor-label\">   Agency Name   </div><div class=\"editor-field nk-readonly\">   Sparkle   </div>""""
        assertEquals("Sparkle", CgmPortalClient.extractAgencyNameFromHtml(escapedTraxTemplate))
        val plainBullTemplate = """<div class="editor-label">Agency Name</div><div class="editor-field nk-readonly">Proprietorship</div>"""
        assertEquals("Proprietorship", CgmPortalClient.extractAgencyNameFromHtml(plainBullTemplate))

        // 2. checkLoginStateJs uses live CGM banner selector (case-insensitive Change password link)
        val checkJs = PortalScripts.checkLoginStateJs()
        assertTrue(checkJs.contains("""a[title*="Change password" i]"""))
        assertTrue(checkJs.contains("accountUser"))

        // 3. classifyAccountIdentity combinations
        val bullId = CgmPortalClient.classifyAccountIdentity(
            models = mapOf("102" to "GPSBULL-4G"),
            bannerUser = "Proprietorship",
            agencyName = "Proprietorship"
        )
        assertEquals(DetectedPortalProfile.GPSBULL, bullId.detectedProfile)

        val traxId = CgmPortalClient.classifyAccountIdentity(
            models = mapOf("129" to "TSINDIA140-4G"),
            bannerUser = "Sparkle",
            agencyName = "Sparkle"
        )
        assertEquals(DetectedPortalProfile.TRAXSMART, traxId.detectedProfile)

        // Conflicting model vs banner/agency must classify as CONFLICT
        val conflictId = CgmPortalClient.classifyAccountIdentity(
            models = mapOf("102" to "GPSBULL-4G"),
            bannerUser = "Sparkle",
            agencyName = "Sparkle"
        )
        assertEquals(DetectedPortalProfile.CONFLICT, conflictId.detectedProfile)

        // Unknown third agency sharing model 102 must also classify as CONFLICT
        val thirdPartyId = CgmPortalClient.classifyAccountIdentity(
            models = mapOf("102" to "GPSBULL-4G"),
            bannerUser = "OtherVendor",
            agencyName = "OtherVendor"
        )
        assertEquals(DetectedPortalProfile.CONFLICT, thirdPartyId.detectedProfile)

        // Empty signals -> UNKNOWN
        val unknownId = CgmPortalClient.classifyAccountIdentity(emptyMap(), "", "")
        assertEquals(DetectedPortalProfile.UNKNOWN, unknownId.detectedProfile)

        // 4. Fail-closed evaluateAccountModelMatch blocks empty/unknown & conflicting agency
        val failClosed = CgmPortalClient.evaluateAccountModelMatch(
            expectedModelValue = "102",
            expectedModelName = "GPSBULL-4G",
            availableModels = emptyMap(),
            failClosedWhenUnknown = true
        )
        assertFalse(failClosed.matches)
        assertTrue(failClosed.message.contains("Nothing was submitted"))

        val wrongAgency = CgmPortalClient.evaluateAccountModelMatch(
            expectedModelValue = "102",
            expectedModelName = "GPSBULL-4G",
            availableModels = mapOf("102" to "GPSBULL-4G"),
            accountUser = "Sparkle",
            agencyName = "Sparkle",
            expectedUser = "Proprietorship",
            otherExpectedUser = "Sparkle",
            failClosedWhenUnknown = true
        )
        assertFalse(wrongAgency.matches)
        assertTrue(wrongAgency.message.contains("TraxSmart"))

        // 5. decideProfileRoute enforces strict Proprietorship / Sparkle routing
        assertEquals(
            ProfileRouteKind.PROCEED_CURRENT,
            CgmPortalClient.decideProfileRoute(
                CgmPortalClient.MODE_GPSBULL,
                targetSlotLoggedIn = true,
                targetSlotIdentity = bullId,
                otherSlotLoggedIn = false,
                otherSlotIdentity = null
            ).kind
        )
        // Bull slot accidentally logged into Sparkle -> Option A mismatch dialog!
        val mismatchRoute = CgmPortalClient.decideProfileRoute(
            CgmPortalClient.MODE_GPSBULL,
            targetSlotLoggedIn = true,
            targetSlotIdentity = traxId,
            otherSlotLoggedIn = false,
            otherSlotIdentity = null
        )
        assertEquals(ProfileRouteKind.SHOW_MISMATCH_DIALOG, mismatchRoute.kind)
        assertTrue(mismatchRoute.message.contains("Re-Login as Proprietorship"))

        // Target slot logged out, OTHER slot already holds verified Sparkle -> auto-switch
        assertEquals(
            ProfileRouteKind.AUTO_SWITCH_TO_OTHER_SLOT,
            CgmPortalClient.decideProfileRoute(
                CgmPortalClient.MODE_TRAXSMART,
                targetSlotLoggedIn = false,
                targetSlotIdentity = null,
                otherSlotLoggedIn = true,
                otherSlotIdentity = traxId
            ).kind
        )

        // Target slot logged out, other slot holds Bull -> require TraxSmart login (never submit into Bull!)
        assertEquals(
            ProfileRouteKind.REQUIRE_LOGIN_FOR_TARGET,
            CgmPortalClient.decideProfileRoute(
                CgmPortalClient.MODE_TRAXSMART,
                targetSlotLoggedIn = false,
                targetSlotIdentity = null,
                otherSlotLoggedIn = true,
                otherSlotIdentity = bullId
            ).kind
        )

        // Target slot logged in, identity unknown -> fail-closed BLOCK_UNVERIFIED
        assertEquals(
            ProfileRouteKind.BLOCK_UNVERIFIED,
            CgmPortalClient.decideProfileRoute(
                CgmPortalClient.MODE_GPSBULL,
                targetSlotLoggedIn = true,
                targetSlotIdentity = unknownId,
                otherSlotLoggedIn = false,
                otherSlotIdentity = null
            ).kind
        )
    }

    @Test
    fun parsesEscapedLiveKendoPopupTemplateForModelsAndDepots() {
        // Exact markup captured from live https://vtmscgm.gujarat.gov.in/DeviceMaster/ViewDeviceList
        val liveEscapedTraxHtml = """
            "editable":{"mode":"popup","template":"<form action=\"/DeviceMaster/ViewDeviceList\" method=\"post\"><div class=\"editor-label\">Agency Name</div><div class=\"editor-field nk-readonly\">Sparkle</div><input id=\"ModelId\" name=\"ModelId\" type=\"text\" /><script>\tjQuery(function(){jQuery(\"\\\\\\#ModelId\").kendoDropDownList({\"dataSource\":[{\"Text\":\"TSINDIA 140\",\"Value\":\"76\"},{\"Text\":\"TSINDIA140-4G\",\"Value\":\"129\"}],\"dataTextField\":\"Text\",\"filter\":\"contains\",\"dataValueField\":\"Value\",\"optionLabel\":\"Select Model\"});});<\/script><input id=\"Type\" name=\"Type\" type=\"text\" /><script>\tjQuery(function(){jQuery(\"\\\\\\#Type\").kendoDropDownList({\"dataSource\":[{\"Text\":\"GPS\",\"Value\":\"3\"},{\"Text\":\"Pointer\",\"Value\":\"4\"}]});});<\/script></form>"}
        """.trimIndent()

        val traxModels = CgmPortalClient.extractModelOptionsFromHtml(liveEscapedTraxHtml)
        assertEquals(mapOf("76" to "TSINDIA 140", "129" to "TSINDIA140-4G"), traxModels)
        assertEquals("Sparkle", CgmPortalClient.extractAgencyNameFromHtml(liveEscapedTraxHtml))

        val check = CgmPortalClient.evaluateAccountModelMatch(
            expectedModelValue = "129",
            expectedModelName = "TSINDIA140-4G",
            availableModels = traxModels,
            accountUser = "Sparkle",
            agencyName = "Sparkle",
            expectedUser = "Sparkle",
            otherExpectedUser = "Proprietorship",
            failClosedWhenUnknown = true
        )
        assertTrue(check.matches)

        // Exact GPSBull escaped popup template (with sibling #Type dropdown excluded)
        val liveEscapedBullHtml = """
            "template":"<div class=\"editor-field nk-readonly\">Proprietorship</div><script>jQuery(\"\\\\\\#ModelId\").kendoDropDownList({\"dataSource\":[{\"Text\":\"GPSBULL-4G\",\"Value\":\"102\"}],\"dataTextField\":\"Text\",\"dataValueField\":\"Value\"});jQuery(\"\\\\\\#Type\").kendoDropDownList({\"dataSource\":[{\"Text\":\"GPS\",\"Value\":\"3\"}]});<\/script>"
        """.trimIndent()
        val bullModels = CgmPortalClient.extractModelOptionsFromHtml(liveEscapedBullHtml)
        assertEquals(mapOf("102" to "GPSBULL-4G"), bullModels)

        // Also verifies Unicode-escaped Kendo template (\u0022) and escaped DepotId parsing
        val unicodeEscapedDepotHtml = """
            "template":"<script>jQuery(\u0022\\\\\\#DepotId\u0022).kendoDropDownList({\u0022dataSource\u0022:[{\u0022Text\u0022:\u0022BHARUCH\u0022,\u0022Value\u0022:\u0022135\u0022},{\u0022Text\u0022:\u0022Other State\u0022,\u0022Value\u0022:\u002220407\u0022}],\u0022dataTextField\u0022:\u0022Text\u0022});jQuery(\u0022\\\\\\#Other\u0022).kendoDropDownList({\u0022dataSource\u0022:[{\u0022Text\u0022:\u0022LEAK\u0022,\u0022Value\u0022:\u0022999\u0022}]});</script>"
        """.trimIndent()
        val depots = CgmPortalClient.extractDepotMapFromHtml(unicodeEscapedDepotHtml)
        assertEquals("135" to "BHARUCH", depots["EXACT:BHARUCH"])
        assertEquals("20407" to "Other State", depots["EXACT:OTHER STATE"])
        assertNull(depots["EXACT:LEAK"])

        // Verifies sibling isolation when target widget has no inline array dataSource
        val noInlineArrayHtml = """
            <script>
                jQuery("#ModelId").kendoDropDownList({"dataTextField":"Text","dataValueField":"Value"});
                jQuery("#Type").kendoDropDownList({"dataSource":[{"Text":"GPS","Value":"3"}]});
            </script>
        """.trimIndent()
        assertTrue(CgmPortalClient.extractModelOptionsFromHtml(noInlineArrayHtml).isEmpty())
    }

    @Test
    fun resolvesAll39GujaratRtoDistrictsIncludingVadodaraAndUnambiguousVariants() {
        val rto = loadRtoMapping()
        // Simulated live portal HTML with escaped template containing all Gujarat districts (including Vadodara)
        val allPortalDistricts = listOf(
            "1001" to "AHMEDABAD",
            "1002" to "MAHESANA",
            "1003" to "RAJKOT",
            "1004" to "BHAVNAGAR",
            "1005" to "SURAT",
            "1006" to "VADODARA",
            "1007" to "KHEDA",
            "1008" to "BANASKANTHA",
            "1009" to "SABARKANTHA",
            "1010" to "JAMNAGAR",
            "1011" to "JUNAGADH",
            "1012" to "KACHCHH_WEST",
            "1013" to "SURENDRANAGAR",
            "1014" to "AMRELI",
            "1015" to "VALSAD",
            "1016" to "BHARUCH",
            "1017" to "PANCHMAHAL",
            "1018" to "GANDHINAGAR",
            "1020" to "DAHOD",
            "1021" to "NAVSARI",
            "1022" to "NARMADA",
            "1023" to "ANAND",
            "1024" to "PATAN",
            "1025" to "PORBANDAR",
            "1026" to "TAPI",
            "1030" to "THE DANGS",
            "1031" to "ARVALLI",
            "1032" to "GIR SOMNATH",
            "1033" to "BOTAD",
            "1034" to "CHHOTA UDAIPUR",
            "1035" to "MAHISAGAR",
            "1036" to "MORBI",
            "1037" to "DEVBHOOMI DWARKA",
            "1039" to "KACHCHH_EAST",
            "20407" to "Other State"
        )
        val jsonItems = allPortalDistricts.joinToString(",") { (v, t) -> """{\"Text\":\"$t\",\"Value\":\"$v\"}""" }
        val escapedHtml = """"template":"<script>jQuery(\"\\\\\\#DepotId\").kendoDropDownList({\"dataSource\":[$jsonItems]});<\/script>""""
        val depotRes = CgmPortalClient.parseDepotMapFromResponse(escapedHtml, CgmPortalClient.MODE_GPSBULL)
        assertTrue(depotRes.ok)
        assertFalse(depotRes.fromFallback)

        val today = LocalDate.of(2026, 12, 24)
        for (code in 1..39) {
            val reg = String.format("GJ%02dBT6715", code)
            val entry = GpsBullParser.buildVehicleEntry(reg, "864000080673168", rto, today)
            val resolved = CgmPortalClient.resolveDepot(entry, depotRes.depotMap)
            assertNotNull("Expected district match for $reg (${entry.districtName})", resolved)
        }
        // Specific Vadodara checks (GJ06 & GJ29)
        assertEquals("1006" to "VADODARA", CgmPortalClient.resolveDepot(GpsBullParser.buildVehicleEntry("GJ06BT6715", "864000080673168", rto, today), depotRes.depotMap))
        assertEquals("1006" to "VADODARA", CgmPortalClient.resolveDepot(GpsBullParser.buildVehicleEntry("GJ29AB1234", "864000080673168", rto, today), depotRes.depotMap))
        // Non-Gujarat -> Other State
        assertEquals("20407" to "Other State", CgmPortalClient.resolveDepot(GpsBullParser.buildVehicleEntry("MH12AB1234", "864000080673168", rto, today), depotRes.depotMap))

        // Unambiguous word-match handles extra suffix like "VADODARA (EAST)"
        val suffixMap = CgmPortalClient.cacheDepotJsonArray("""[{"Text":"VADODARA (EAST)","Value":"777"}]""", CgmPortalClient.MODE_TRAXSMART)
        val vadEntry = GpsBullParser.buildVehicleEntry("GJ06BT6715", "864000080673168", rto, today)
        assertEquals("777" to "VADODARA (EAST)", CgmPortalClient.resolveDepot(vadEntry, suffixMap))

        // Empty HTML falls back with fromFallback=true and does NOT cache fallback map
        CgmPortalClient.clearSessionCaches(CgmPortalClient.MODE_TRAXSMART)
        val fb = CgmPortalClient.parseDepotMapFromResponse("<html>no depot here</html>", CgmPortalClient.MODE_TRAXSMART)
        assertTrue(fb.ok)
        assertTrue(fb.fromFallback)
        assertNull(CgmPortalClient.getCachedDepotMapOrNull(CgmPortalClient.MODE_TRAXSMART))

        // Ventel rejects leading-0 MSISDN (CGM portal requires ^[1-9][0-9]*$)
        val leadingZeroSim = """{"success":true,"data":{"sims":[{"status":"ACTIVE","activationStatus":"OPERATIONAL","primary":{"ICCID":"89911026066651519830","MSISDN":"0575434340011","MNO":"AIRTEL"},"fallback":{"ICCID":"89917310000000000002","MSISDN":"5752172500222","MNO":"BSNL"}}]}}"""
        assertFalse(VentelClient.parseSimLookupResponse(leadingZeroSim, "Account 1 (4G)", "", "").ok)
    }

    @Test
    fun verifiesV370AuditHardeningRegressions() {
        // 1. PortalScripts login check ignores ReturnUrl links & excludes generic Change/Profile labels
        val checkJs = PortalScripts.checkLoginStateJs()
        assertTrue(checkJs.contains("ReturnUrl"))
        assertTrue(checkJs.contains("hasCaptchaOrLoginBtn || (!hasLoggedInMenu && hasPassword)"))
        assertFalse(checkJs.contains("""a[title*="Change"]"""))
        assertTrue(checkJs.contains("change\\s*password"))
        assertTrue(checkJs.contains("my\\s*profile"))

        val userJs = PortalScripts.extractAccountUserJs()
        assertFalse(userJs.contains("""a[title*="Change"]"""))
        assertTrue(userJs.contains("my\\s*profile"))

        // 2. Fetch bridge script emits explicit error instead of silently hanging past size limit
        val fetchJs = PortalScripts.startSameOriginFetchJs("req-99", "/DeviceMaster/ViewDeviceList", "GET", null, ajax = false)
        assertTrue(fetchJs.contains("payload.length > 2400000"))
        assertTrue(fetchJs.contains("Portal response exceeded bridge size limit"))

        // 3. saveCookieSnapshot preserves existing cookies on empty read unless allowEmpty=true
        CgmPortalClient.clearSessionCaches(CgmPortalClient.MODE_GPSBULL)
        CgmPortalClient.saveCookieSnapshot(CgmPortalClient.MODE_GPSBULL, listOf("ASP.NET_SessionId=keepme"))
        CgmPortalClient.saveCookieSnapshot(CgmPortalClient.MODE_GPSBULL, emptyList())
        assertTrue(CgmPortalClient.getCookieSnapshotPairs(CgmPortalClient.MODE_GPSBULL).contains("ASP.NET_SessionId=keepme"))
        CgmPortalClient.clearSessionCaches(CgmPortalClient.MODE_GPSBULL)

        // 4. Agency name HTML entity decoding & double-unescaping
        val entityAgency = """<div class="editor-label">Agency Name</div><div class="editor-field nk-readonly">Foo &amp;&nbsp;Co&#39;s</div>"""
        assertEquals("Foo & Co's", CgmPortalClient.extractAgencyNameFromHtml(entityAgency))

        // 5. Dropdown parser skips earlier empty #ModelId widget & handles &quot; inside JSON text
        val multiWidgetHtml = """
            <script>
                jQuery("#ModelId").kendoDropDownList({"dataSource":[]});
                jQuery("#ModelId").kendoDropDownList({"dataSource":[{"Text":"TSINDIA &quot;PRO&quot;","Value":"129"}]});
            </script>
        """.trimIndent()
        assertEquals(mapOf("129" to "TSINDIA \"PRO\""), CgmPortalClient.extractModelOptionsFromHtml(multiWidgetHtml))

        // 6. Fallback dropdown object parsing handles intermediate fields like "Selected":false
        val fallbackObjHtml = """
            <script>
                jQuery("#ModelId").kendoDropDownList({dataSource:[{Text:'GPSBULL-4G',Selected:false,Value:'102'}]});
            </script>
        """.trimIndent()
        assertEquals(mapOf("102" to "GPSBULL-4G"), CgmPortalClient.extractModelOptionsFromHtml(fallbackObjHtml))

        // 7. TraxSmartParser stops at adjacent trailing numeric token and rejects 8991... as labeled IMEI
        val adjacentNum = TraxSmartParser.extractImeiAndIccid(listOf("IMEI: 862567075896006 12345"))
        assertEquals("862567075896006", adjacentNum.imei)
        val labeledIccidAsImei = TraxSmartParser.extractImeiAndIccid(listOf("IMEI: 89911026066651519830"))
        assertEquals("", labeledIccidAsImei.imei)
    }

    @Test
    fun enforcesRemoteKillSwitchPoliciesAndOfflineGrace() {
        // 1. Trusted config URL validation
        assertTrue(KillSwitchManager.isTrustedConfigUrl(KillSwitchManager.DEFAULT_CONFIG_URL))
        assertFalse(KillSwitchManager.isTrustedConfigUrl("http://gist.githubusercontent.com/a/b/raw/c.json"))
        assertFalse(KillSwitchManager.isTrustedConfigUrl("https://evil.example.com/kill.json"))
        assertFalse(KillSwitchManager.isTrustedConfigUrl("https://user:pass@gist.githubusercontent.com/a.json"))
        assertFalse(KillSwitchManager.isTrustedConfigUrl("https://gist.githubusercontent.com/a\\b.json"))

        // 2. Strips UTF-8 BOM & allows enabled=true config
        val okPolicy = KillSwitchManager.parsePolicyJson(
            "\uFEFF{\"enabled\":true,\"wipeData\":false,\"minVersion\":\"3.8.0\",\"offlineGraceHours\":0}"
        )
        assertNotNull(okPolicy)
        val okDec = KillSwitchManager.evaluatePolicy(okPolicy!!, "3.8.0")
        assertEquals(KillSwitchDecision.Status.ALLOWED, okDec.status)
        assertFalse(okDec.wipeData)

        // 3. enabled=false defaults wipeData=true unless explicitly false
        val disabledPolicy = KillSwitchManager.parsePolicyJson("""{"enabled":false,"title":"Stopped","message":"Contact admin"}""")!!
        val disabledDec = KillSwitchManager.evaluatePolicy(disabledPolicy, "3.8.0")
        assertEquals(KillSwitchDecision.Status.LOCKED, disabledDec.status)
        assertTrue(disabledDec.wipeData)
        assertEquals("Stopped", disabledDec.title)

        // 4. disabled=true / revoked=true with explicit wipeData=false locks without wiping
        val revokedNoWipe = KillSwitchManager.parsePolicyJson("""{"revoked":true,"wipeData":false}""")!!
        val revokedDec = KillSwitchManager.evaluatePolicy(revokedNoWipe, "3.8.0")
        assertEquals(KillSwitchDecision.Status.LOCKED, revokedDec.status)
        assertFalse(revokedDec.wipeData)

        // 5. minVersion locks without wiping credentials by default
        val minVerPolicy = KillSwitchManager.parsePolicyJson("""{"enabled":true,"minVersion":"3.9.0"}""")!!
        val minVerDec = KillSwitchManager.evaluatePolicy(minVerPolicy, "3.8.0")
        assertEquals(KillSwitchDecision.Status.LOCKED, minVerDec.status)
        assertFalse(minVerDec.wipeData)
        assertEquals("Update Required", minVerDec.title)

        // 6. expiresAt supports ISO-8601 instant & YYYY-MM-DD (end of UTC day)
        val expPolicy = KillSwitchManager.parsePolicyJson("""{"enabled":true,"expiresAt":"2026-12-20"}""")!!
        val afterExp = java.time.Instant.parse("2026-12-21T00:00:01Z").toEpochMilli()
        val duringExp = java.time.Instant.parse("2026-12-20T23:59:59Z").toEpochMilli()
        assertEquals(KillSwitchDecision.Status.ALLOWED, KillSwitchManager.evaluatePolicy(expPolicy, "3.8.0", duringExp).status)
        assertEquals(KillSwitchDecision.Status.LOCKED, KillSwitchManager.evaluatePolicy(expPolicy, "3.8.0", afterExp).status)

        // 7. Offline fallback: persisted lock stays locked; graceHours=0 allows; graceHours>0 locks without wiping
        val now = 100L * 3_600_000L
        assertEquals(
            KillSwitchDecision.Status.LOCKED,
            KillSwitchManager.evaluateOfflineFallback(true, "Locked", "Msg", true, 0, now).status
        )
        assertEquals(
            KillSwitchDecision.Status.ALLOWED,
            KillSwitchManager.evaluateOfflineFallback(false, "", "", true, 0, 1L, now).status
        )
        val graceLocked = KillSwitchManager.evaluateOfflineFallback(
            false, "", "", true, offlineGraceHours = 24, lastOkCheckMs = now - (25L * 3_600_000L), nowMs = now
        )
        assertEquals(KillSwitchDecision.Status.OFFLINE_LOCKED, graceLocked.status)
        assertFalse(graceLocked.wipeData)
    }
}
