package com.ddr.cgmautomation.model

enum class RunMode {
    PHONE_WEBVIEW,
    PC_BRIDGE
}

data class NetworkSlot(
    val providerName: String,
    val providerValue: String,
    val phoneField: String
)

data class DeviceEntry(
    val uid: String,
    val vahan: String,
    val imei: String,
    val iccid: String,
    val billingNetwork: String,
    val modelName: String = "GPSBULL-4G",
    val modelValue: String = "102",
    val typeName: String = "GPS",
    val typeValue: String = "3",
    val serialNo: String = "",
    val esim1Number: String,
    val esim1ProviderName: String,
    val esim1ProviderValue: String,
    val esim2Number: String,
    val esim2ProviderName: String,
    val esim2ProviderValue: String,
    val vehicleReg: String = "",
    val rawBlock: String = ""
)

data class DistrictInfo(
    val rtoCode: String,
    val rtoOffice: String,
    val district: String,
    val aliases: List<String>,
    val isOtherState: Boolean
)

data class DateParts(
    val year: Int,
    val month: Int,
    val day: Int
)

data class InstallWarrantyDates(
    val installDate: String,
    val warrantyEndDate: String,
    val installParts: DateParts,
    val warrantyParts: DateParts
)

data class VehicleEntry(
    val vehicleReg: String,
    val imei: String,
    val rtoCode: String,
    val rtoOffice: String,
    val districtName: String,
    val districtAliases: List<String>,
    val vehicleTypeName: String = "HGMV - Heavy Goods Motor Vehicle",
    val vehicleTypeValue: String = "36",
    val makerName: String = "TATA Motors Ltd",
    val makerValue: String = "46",
    val fuelTypeName: String = "Diesel",
    val fuelTypeValue: String = "8",
    val serviceTypeName: String = "Mineral Carrying",
    val serviceTypeValue: String = "1",
    val installDate: String,
    val warrantyEndDate: String,
    val installParts: DateParts,
    val warrantyParts: DateParts
)

data class BridgeResponse(
    val ok: Boolean,
    val status: String,
    val message: String,
    val district: String = ""
)
