package com.ddr.cgmautomation

import com.ddr.cgmautomation.model.DateParts
import com.ddr.cgmautomation.network.CgmPortalClient
import com.ddr.cgmautomation.network.Ipv4TunnelProxy
import com.ddr.cgmautomation.network.PortalSubmitResult
import com.ddr.cgmautomation.parser.GpsBullParser
import com.ddr.cgmautomation.parser.RtoMapping
import com.ddr.cgmautomation.update.UpdateManager
import org.junit.Assert.assertEquals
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
    }
}
