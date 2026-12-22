"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const {
  parseDevices,
  parseDeviceBlock,
  normalizeVehicleReg,
  resolveDistrictFromReg,
  computeInstallAndWarrantyDates,
  buildVehicleEntry,
  parseVehicleListText,
} = require("./parser");
const { sanitizeCsvCell } = require("./portal_helpers");

const SAMPLE_A_V = `*Details* ✓
UID: 261103174653636
Vahan: GPSB4GA112674653636
IMEI: 864000080673168
ICCID: 89914909100031449990
Device Type: Growspace
Phone 1: 5754343438897
Phone 2: 5752172601435
Phone 3: 5755171161488

*Status:*
Sale Status: Activated
Backend: CGM (BOX-2026-1336)
SIM Status: Active
Online: Offline (Never connected)

*Billing Info:*
Dealer Name: Ddr Electronics
Billing Network: A+V
Billing Tenure: 1
Active Network: A+V
Activation Date: 2026-12-16
Expiry Date: Not set`;

const SAMPLE_V_B_DIFF_ACTIVE = `*Details* ✓
UID: 261029140352338
Vahan: GPSB4GA102640352338
IMEI: 864000082406385
ICCID: 89914909100031161371
Device Type: Growspace
Phone 1: 5754343410035
Phone 2: 5752172571018
Phone 3: 5755171136126

*Status:*
Sale Status: Activated
Backend: CL (BOX-2026-1168)
SIM Status: Active
Online: Offline (Last seen: 30-11-2026 15:01 IST)

*Billing Info:*
Dealer Name: Ddr Electronics
Billing Network: V+B
Billing Tenure: 2
Active Network: B+V
Activation Date: 30-11-2026
Expiry Date: 30-11-2028
Tenure: 2 yr 1d`;

const SAMPLE_PENDING_ACTIVE = `*Details* ✓
UID: 261110111055162
Vahan: GPSB4GA112611055162
IMEI: 864000082472320
ICCID: 89914909100031458207
Device Type: Growspace
Phone 1: 5754343439718
Phone 2: 5752172602297
Phone 3: 5755171162309

*Status:*
Sale Status: Dispatched
Backend: CGM (BOX-2026-1335)
SIM Status: Provisioned
Online: Offline (Never connected)

*Billing Info:*
Dealer Name: Ddr Electronics
Billing Network: A+V
Billing Tenure: 1
Active Network: Not set
Activation: Pending`;

test("parses A+V Billing Network correctly", () => {
  const [dev] = parseDevices(SAMPLE_A_V);
  assert.equal(dev.imei, "864000080673168");
  assert.equal(dev.iccid, "89914909100031449990");
  assert.equal(dev.modelName, "GPSBULL-4G");
  assert.equal(dev.typeName, "GPS");
  assert.equal(dev.serialNo, "");
  assert.equal(dev.esim1Number, "5754343438897");
  assert.equal(dev.esim1ProviderName, "Airtel");
  assert.equal(dev.esim2Number, "5755171161488");
  assert.equal(dev.esim2ProviderName, "Vodafone");
});

test("uses Billing Network (V+B) and ignores Active Network (B+V)", () => {
  const [dev] = parseDevices(SAMPLE_V_B_DIFF_ACTIVE);
  assert.equal(dev.billingNetwork, "V+B");
  assert.equal(dev.esim1Number, "5755171136126");
  assert.equal(dev.esim1ProviderName, "Vodafone");
  assert.equal(dev.esim1ProviderValue, "2");
  assert.equal(dev.esim2Number, "5752172571018");
  assert.equal(dev.esim2ProviderName, "BSNL");
  assert.equal(dev.esim2ProviderValue, "9");
});

test("parses multiple pasted blocks even when Active Network is Not set", () => {
  const devices = parseDevices(`${SAMPLE_A_V}\n\n${SAMPLE_V_B_DIFF_ACTIVE}\n\n${SAMPLE_PENDING_ACTIVE}`);
  assert.equal(devices.length, 3);
  assert.equal(devices[2].imei, "864000082472320");
  assert.equal(devices[2].esim1Number, "5754343439718");
  assert.equal(devices[2].esim1ProviderName, "Airtel");
  assert.equal(devices[2].esim2Number, "5755171162309");
  assert.equal(devices[2].esim2ProviderName, "Vodafone");
});

test("throws descriptive error on unsupported network symbol", () => {
  const bad = SAMPLE_A_V.replace("Billing Network: A+V", "Billing Network: J+V");
  assert.throws(() => parseDeviceBlock(bad, 0), /Unsupported Billing Network symbol "J"/);
});

test("resolves Gujarat RTO codes to exact district names", () => {
  assert.equal(resolveDistrictFromReg("GJ16UU5529").district, "BHARUCH");
  assert.equal(resolveDistrictFromReg("gj 11 vv 9681").district, "JUNAGADH");
  assert.equal(resolveDistrictFromReg("GJ12AB1234").district, "KACHCHH_WEST");
  assert.equal(resolveDistrictFromReg("GJ37CD5678").district, "DEVBHUMIDWARKA");
  assert.equal(resolveDistrictFromReg("GJ31EF9012").district, "ARVALLI");
  assert.equal(resolveDistrictFromReg("MH04XY1234").district, "Other State");
  assert.throws(() => resolveDistrictFromReg("GJ99ZZ0001"), /Unknown Gujarat RTO code/);
});

test("computes Install Date (today) and Warranty End Date (+1 year)", () => {
  const d1 = computeInstallAndWarrantyDates(new Date(2026, 11, 16));
  assert.equal(d1.installDate, "16/12/2026");
  assert.equal(d1.warrantyEndDate, "16/12/2027");

  const d2 = computeInstallAndWarrantyDates(new Date(2026, 11, 17));
  assert.equal(d2.installDate, "17/12/2026");
  assert.equal(d2.warrantyEndDate, "17/12/2027");

  const leap = computeInstallAndWarrantyDates(new Date(2028, 1, 29));
  assert.equal(leap.installDate, "29/02/2028");
  assert.equal(leap.warrantyEndDate, "28/02/2029");
});

test("builds Vehicle Master entry with compulsory defaults", () => {
  const entry = buildVehicleEntry("gj16 uu 5529", "864000082472320", new Date(2026, 11, 16));
  assert.equal(entry.vehicleReg, "GJ16UU5529");
  assert.equal(entry.imei, "864000082472320");
  assert.equal(entry.districtName, "BHARUCH");
  assert.equal(entry.vehicleTypeName, "HGMV - Heavy Goods Motor Vehicle");
  assert.equal(entry.vehicleTypeValue, "36");
  assert.equal(entry.makerName, "TATA Motors Ltd");
  assert.equal(entry.makerValue, "46");
  assert.equal(entry.fuelTypeName, "Diesel");
  assert.equal(entry.fuelTypeValue, "8");
  assert.equal(entry.serviceTypeName, "Mineral Carrying");
  assert.equal(entry.serviceTypeValue, "1");
  assert.equal(entry.installDate, "16/12/2026");
  assert.equal(entry.warrantyEndDate, "16/12/2027");
});

test("parses vehicle list text and optional Vehicle line inside GPSBull block", () => {
  const list = parseVehicleListText(
    "# comment\nGJ16UU5529 864000082472320\n864000082406385, GJ11VV9681",
    new Date(2026, 11, 16)
  );
  assert.equal(list.length, 2);
  assert.equal(list[0].vehicleReg, "GJ16UU5529");
  assert.equal(list[0].districtName, "BHARUCH");
  assert.equal(list[1].vehicleReg, "GJ11VV9681");
  assert.equal(list[1].districtName, "JUNAGADH");

  const [combined] = parseDevices(`${SAMPLE_A_V}\nVehicle: GJ16UU5529`);
  assert.equal(combined.vehicleReg, "GJ16UU5529");
});

test("blocks duplicate networks, invisible chars, repeated IMEIs, short plates, and oversized input", () => {
  const dup = SAMPLE_A_V.replace("Billing Network: A+V", "Billing Network: A+A");
  assert.throws(() => parseDeviceBlock(dup, 0), /Duplicate Billing Network symbol/);

  const invisible = `\u200B\uFEFF${SAMPLE_A_V.replace("IMEI: ", "IMEI:\u00A0")}`;
  const [clean] = parseDevices(invisible);
  assert.equal(clean.imei, "864000080673168");

  const bareBlocks = `IMEI: 864000080673168
ICCID: 89914909100031449990
Phone 1: 5754343438897
Phone 3: 5755171161488
Billing Network: A+V
IMEI: 864000082406385
ICCID: 89914909100031161371
Phone 2: 5752172571018
Phone 3: 5755171136126
Billing Network: V+B`;
  const split = parseDevices(bareBlocks);
  assert.equal(split.length, 2);
  assert.equal(split[1].imei, "864000082406385");

  assert.throws(() => normalizeVehicleReg("GJ16"), /Invalid Vehicle Reg/);
  assert.throws(() => parseDevices("A".repeat(50001)), /Input too large/);
});

test("neutralizes CSV formula injection payloads", () => {
  assert.equal(sanitizeCsvCell("=CMD|' /C calc'!A0"), `"'=CMD|' /C calc'!A0"`);
  assert.equal(sanitizeCsvCell("+1+2"), `"'+1+2"`);
  assert.equal(sanitizeCsvCell("-10"), `"'-10"`);
  assert.equal(sanitizeCsvCell("@SUM(A1:A2)"), `"'@SUM(A1:A2)"`);
  assert.equal(sanitizeCsvCell("\t=1"), `"'\t=1"`);
  assert.equal(sanitizeCsvCell("\r=1"), `"'\r=1"`);
  assert.equal(sanitizeCsvCell('normal "text"'), `"normal ""text"""`);
});
