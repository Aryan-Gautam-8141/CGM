"use strict";

const rtoDistrictsData = require("./rto_districts.json");

/**
 * Mapping from GPSBull Billing Network symbol to CGM Service Provider and Phone slot.
 * Phone 1 = Airtel (A), Phone 2 = BSNL (B), Phone 3 = Vodafone (V).
 */
const NETWORK_MAP = Object.freeze({
  A: { providerName: "Airtel", providerValue: "1", phoneField: "phone1" },
  B: { providerName: "BSNL", providerValue: "9", phoneField: "phone2" },
  V: { providerName: "Vodafone", providerValue: "2", phoneField: "phone3" },
});

/**
 * Compulsory fixed defaults for Vehicle Master (Add Vehicle).
 */
const VEHICLE_DEFAULTS = Object.freeze({
  vehicleTypeName: "HGMV - Heavy Goods Motor Vehicle",
  vehicleTypeValue: "36",
  makerName: "TATA Motors Ltd",
  makerValue: "46",
  fuelTypeName: "Diesel",
  fuelTypeValue: "8",
  serviceTypeName: "Mineral Carrying",
  serviceTypeValue: "1",
});

const MAX_INPUT_LENGTH = 50000;
const INVISIBLE_CHARS_REGEX = /[\u200B-\u200F\u202A-\u202E\uFEFF]/g;

function sanitizeInputText(rawText) {
  if (typeof rawText !== "string") return "";
  return rawText.replace(INVISIBLE_CHARS_REGEX, "").replace(/\u00A0/g, " ");
}

/**
 * Splits raw pasted text containing one or more GPSBull AI device blocks into
 * individual block strings.
 */
function splitDeviceBlocks(rawText) {
  const sanitized = sanitizeInputText(rawText);
  if (!sanitized.trim()) {
    return [];
  }

  const normalized = sanitized.replace(/\r\n/g, "\n").trim();
  const lines = normalized.split("\n");
  const blocks = [];
  let current = [];

  for (const line of lines) {
    const trimmed = line.trim();
    const isDetailsHeader = /^\*?Details\*?/i.test(trimmed);
    const isUidLine = /^UID\s*:/i.test(trimmed);
    const isImeiLine = /^IMEI\s*:/i.test(trimmed);

    const hasImeiAlready = current.some((l) => /^IMEI\s*:/i.test(l.trim()));
    if ((isDetailsHeader && current.length > 0) || ((isUidLine || isImeiLine) && hasImeiAlready)) {
      blocks.push(current.join("\n").trim());
      current = [];
    }

    current.push(line);
  }

  if (current.length > 0) {
    const joined = current.join("\n").trim();
    if (joined) {
      blocks.push(joined);
    }
  }

  return blocks.filter((b) => /IMEI\s*:/i.test(b) || /ICCID\s*:/i.test(b));
}

function extractField(block, label) {
  const regex = new RegExp(`^\\s*${label}\\s*:\\s*(.+?)\\s*$`, "im");
  const match = block.match(regex);
  return match ? match[1].trim() : "";
}

/**
 * Parses a single GPSBull AI device block into validated CGM Device Master fields.
 * Always uses "Billing Network" (never "Active Network") to assign E SIM 1 and E SIM 2.
 */
function parseDeviceBlock(block, index = 0) {
  const cleanBlock = sanitizeInputText(block);
  const label = `Device #${index + 1}`;
  const imei = extractField(cleanBlock, "IMEI").replace(/\s+/g, "");
  const iccid = extractField(cleanBlock, "ICCID").replace(/\s+/g, "").toUpperCase();
  const phone1 = extractField(cleanBlock, "Phone\\s*1").replace(/\D+/g, "");
  const phone2 = extractField(cleanBlock, "Phone\\s*2").replace(/\D+/g, "");
  const phone3 = extractField(cleanBlock, "Phone\\s*3").replace(/\D+/g, "");
  const billingNetworkRaw = extractField(cleanBlock, "Billing\\s*Network");

  if (!/^[1-9][0-9]{6,21}$/.test(imei)) {
    throw new Error(`${label}: Invalid or missing IMEI ("${imei}"). Must be 7-22 digits.`);
  }
  if (!/^[A-Z0-9]{18,22}$/.test(iccid)) {
    throw new Error(`${label} (IMEI ${imei}): Invalid or missing ICCID ("${iccid}"). Must be 18-22 alphanumeric characters.`);
  }

  const symbols = billingNetworkRaw
    .toUpperCase()
    .split("+")
    .map((s) => s.trim())
    .filter(Boolean);

  if (symbols.length !== 2) {
    throw new Error(
      `${label} (IMEI ${imei}): Expected 2 symbols in "Billing Network" (e.g., A+V, V+B), got "${billingNetworkRaw}".`
    );
  }
  if (symbols[0] === symbols[1]) {
    throw new Error(
      `${label} (IMEI ${imei}): Duplicate Billing Network symbol "${symbols[0]}" in "${billingNetworkRaw}". E SIM 1 and E SIM 2 must be different operators.`
    );
  }

  const phones = { phone1, phone2, phone3 };
  const resolved = symbols.map((sym, slotIdx) => {
    const mapping = NETWORK_MAP[sym];
    if (!mapping) {
      throw new Error(
        `${label} (IMEI ${imei}): Unsupported Billing Network symbol "${sym}" in "${billingNetworkRaw}". Supported: A (Airtel), B (BSNL), V (Vodafone).`
      );
    }
    const simNumber = phones[mapping.phoneField];
    if (!/^[1-9][0-9]{9,29}$/.test(simNumber)) {
      throw new Error(
        `${label} (IMEI ${imei}): Missing or invalid ${mapping.phoneField} for E SIM ${slotIdx + 1} (${mapping.providerName}): "${simNumber}".`
      );
    }
    return {
      symbol: sym,
      simNumber,
      providerName: mapping.providerName,
      providerValue: mapping.providerValue,
    };
  });

  const vehicleRegRaw = extractField(cleanBlock, "Vehicle(?:\\s*Reg(?:\\s*No\\.?)?|\\s*No\\.?)?");

  return {
    uid: extractField(cleanBlock, "UID"),
    vahan: extractField(cleanBlock, "Vahan"),
    imei,
    iccid,
    billingNetwork: symbols.join("+"),
    modelName: "GPSBULL-4G",
    modelValue: "102",
    typeName: "GPS",
    typeValue: "3",
    serialNo: "",
    esim1Number: resolved[0].simNumber,
    esim1ProviderName: resolved[0].providerName,
    esim1ProviderValue: resolved[0].providerValue,
    esim2Number: resolved[1].simNumber,
    esim2ProviderName: resolved[1].providerName,
    esim2ProviderValue: resolved[1].providerValue,
    vehicleReg: vehicleRegRaw ? normalizeVehicleReg(vehicleRegRaw) : "",
  };
}

/**
 * Parses one or more GPSBull AI device blocks from raw text.
 */
function parseDevices(rawText) {
  const sanitized = sanitizeInputText(rawText);
  if (sanitized.length > MAX_INPUT_LENGTH) {
    throw new Error(`Input too large (max ${MAX_INPUT_LENGTH} characters).`);
  }
  const blocks = splitDeviceBlocks(sanitized);
  if (blocks.length === 0) {
    throw new Error("No GPSBull device blocks found (missing IMEI / ICCID fields).");
  }
  return blocks.map((block, idx) => parseDeviceBlock(block, idx));
}

/**
 * Normalizes and validates a vehicle registration number (capital letters + digits only, length 5-29).
 */
function normalizeVehicleReg(rawReg) {
  const cleaned = sanitizeInputText(String(rawReg ?? ""))
    .toUpperCase()
    .replace(/[^A-Z0-9]/g, "");
  if (!/^[A-Z]{2}[0-9]{1,2}[A-Z0-9]{1,25}$/.test(cleaned) || cleaned.length < 5 || cleaned.length > 29) {
    throw new Error(
      `Invalid Vehicle Reg "${rawReg}". Expected full plate like GJ16UU5529 (5-29 alphanumeric chars).`
    );
  }
  return cleaned;
}

/**
 * Resolves the CGM District Name from a vehicle registration number's RTO prefix
 * using rto_districts.json (e.g., GJ16UU5529 -> GJ16 -> BHARUCH).
 */
function resolveDistrictFromReg(rawReg, rtoData = rtoDistrictsData) {
  const vehicleReg = normalizeVehicleReg(rawReg);
  const twoDigitMatch = vehicleReg.match(/^([A-Z]{2})([0-9]{2})/);
  const oneDigitMatch = vehicleReg.match(/^([A-Z]{2})([0-9])(?=[A-Z])/);

  let stateCode;
  let rtoCode;
  if (twoDigitMatch) {
    stateCode = twoDigitMatch[1];
    rtoCode = `${stateCode}${twoDigitMatch[2]}`;
  } else if (oneDigitMatch) {
    stateCode = oneDigitMatch[1];
    rtoCode = `${stateCode}0${oneDigitMatch[2]}`;
  } else {
    throw new Error(`Cannot extract RTO code from Vehicle Reg "${vehicleReg}".`);
  }

  if (stateCode === "GJ") {
    const entry = rtoData.rtoCodes[rtoCode];
    if (!entry) {
      throw new Error(
        `Unknown Gujarat RTO code "${rtoCode}" from "${vehicleReg}". Check rto_districts.json.`
      );
    }
    return {
      rtoCode,
      rtoOffice: entry.rtoOffice,
      district: entry.district,
      aliases: entry.aliases && entry.aliases.length > 0 ? entry.aliases : [entry.district],
      isOtherState: false,
    };
  }

  return {
    rtoCode,
    rtoOffice: "Other State",
    district: rtoData.fallbackOtherState.district,
    aliases: rtoData.fallbackOtherState.aliases,
    isOtherState: true,
  };
}

function pad2(n) {
  return String(n).padStart(2, "0");
}

function isLeapYear(year) {
  return (year % 4 === 0 && year % 100 !== 0) || year % 400 === 0;
}

/**
 * Formats a date as dd/MM/yyyy using local calendar components.
 */
function formatDateDDMMYYYY(year, month1Based, day) {
  return `${pad2(day)}/${pad2(month1Based)}/${year}`;
}

/**
 * Computes Install Date (current local date) and Warranty End Date (+1 year).
 * Clamps Feb 29 -> Feb 28 in non-leap target years.
 */
function computeInstallAndWarrantyDates(now = new Date()) {
  const year = now.getFullYear();
  const month = now.getMonth() + 1;
  const day = now.getDate();

  const warrantyYear = year + 1;
  const warrantyDay = month === 2 && day === 29 && !isLeapYear(warrantyYear) ? 28 : day;

  return {
    installDate: formatDateDDMMYYYY(year, month, day),
    warrantyEndDate: formatDateDDMMYYYY(warrantyYear, month, warrantyDay),
    installParts: { year, month, day },
    warrantyParts: { year: warrantyYear, month, day: warrantyDay },
  };
}

/**
 * Builds a complete, validated Vehicle Master entry from Vehicle Reg + Device IMEI.
 */
function buildVehicleEntry(rawReg, rawImei, now = new Date()) {
  const vehicleReg = normalizeVehicleReg(rawReg);
  const imei = String(rawImei ?? "").replace(/\s+/g, "");
  if (!/^[1-9][0-9]{6,21}$/.test(imei)) {
    throw new Error(`Invalid Device IMEI "${rawImei}" for vehicle ${vehicleReg}.`);
  }

  const districtInfo = resolveDistrictFromReg(vehicleReg);
  const dates = computeInstallAndWarrantyDates(now);

  return {
    vehicleReg,
    imei,
    rtoCode: districtInfo.rtoCode,
    rtoOffice: districtInfo.rtoOffice,
    districtName: districtInfo.district,
    districtAliases: districtInfo.aliases,
    ...VEHICLE_DEFAULTS,
    installDate: dates.installDate,
    warrantyEndDate: dates.warrantyEndDate,
    installParts: dates.installParts,
    warrantyParts: dates.warrantyParts,
  };
}

/**
 * Parses lines or labeled entries of Vehicle Reg + Device IMEI pairs, e.g.:
 *   GJ16UU5529 864000082472320
 *   GJ16UU5529, 864000082472320
 */
function parseVehicleListText(rawText, now = new Date()) {
  if (!rawText || !rawText.trim()) {
    throw new Error("No vehicle entries provided.");
  }

  const lines = rawText
    .replace(/\r\n/g, "\n")
    .split("\n")
    .map((l) => l.trim())
    .filter((l) => l && !l.startsWith("#"));

  const entries = [];
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const parts = line.split(/[\s,|;\t]+/).filter(Boolean);
    if (parts.length !== 2) {
      throw new Error(
        `Line ${i + 1} ("${line}") must contain "<VehicleReg> <IMEI>", e.g. "GJ16UU5529 864000082472320".`
      );
    }

    // Accept either order if user puts IMEI first and Vehicle Reg second.
    const [first, second] = parts;
    if (/^[0-9]{7,22}$/.test(first) && /^[A-Za-z]{2}/.test(second)) {
      entries.push(buildVehicleEntry(second, first, now));
    } else {
      entries.push(buildVehicleEntry(first, second, now));
    }
  }

  if (entries.length === 0) {
    throw new Error("No vehicle entries found.");
  }
  return entries;
}

module.exports = {
  NETWORK_MAP,
  VEHICLE_DEFAULTS,
  splitDeviceBlocks,
  parseDeviceBlock,
  parseDevices,
  normalizeVehicleReg,
  resolveDistrictFromReg,
  formatDateDDMMYYYY,
  computeInstallAndWarrantyDates,
  buildVehicleEntry,
  parseVehicleListText,
};
