"use strict";

const fs = require("fs");
const path = require("path");
const {
  VEHICLE_DEFAULTS,
  parseDevices,
  buildVehicleEntry,
  computeInstallAndWarrantyDates,
} = require("./parser");
const {
  DEVICE_MASTER_URL,
  VEHICLE_MASTER_URL,
  createPromptInterface,
  askQuestion,
  readMultilineFromTerminal,
  launchBrowser,
  ensureLoggedInAndAt,
  fillAndVerifyDeviceModal,
  openVehicleModalAndPrefill,
  finishAndVerifyVehicleModal,
  fillAndVerifyVehicleModal,
  submitOpenModal,
  cancelOpenModal,
} = require("./portal_helpers");
const { logDeviceCsv, printDeviceSummary } = require("./device_automation");
const { logVehicleCsv, printVehicleSummary } = require("./vehicle_automation");

const DEFAULT_INPUT_FILE = path.join(__dirname, "devices.txt");

function parseArgs(argv) {
  const args = { autoSubmit: false, paste: false, file: DEFAULT_INPUT_FILE };
  for (let i = 2; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--auto-submit") {
      args.autoSubmit = true;
    } else if (arg === "--paste") {
      args.paste = true;
    } else if (arg === "--file") {
      if (!argv[i + 1]) {
        throw new Error("Missing file path after --file.");
      }
      args.file = path.resolve(argv[++i]);
    } else if (arg === "--help" || arg === "-h") {
      console.log(`Usage:
  node cgm_automation.js [options]

Unified two-step workflow for each device:
  1. Fills Device Masters from GPSBull AI details.
  2. Automatically asks for Vehicle Reg No (or uses "Vehicle:" if provided)
     and fills Vehicle Master using the same IMEI.

Options:
  --file <path>   Read GPSBull AI blocks from file (default: devices.txt)
  --paste         Paste GPSBull AI device blocks directly in the terminal
  --auto-submit   Automatically submit forms after verification
  --help, -h      Show this help message
`);
      process.exit(0);
    } else {
      throw new Error(`Unknown option: ${arg}`);
    }
  }
  return args;
}

async function loadInputText(args, rl) {
  const fileExists = fs.existsSync(args.file);
  const fileContent = fileExists ? fs.readFileSync(args.file, "utf8").trim() : "";

  if (!args.paste && fileContent) {
    console.log(`Loaded input from: ${args.file}`);
    return { rawText: fileContent, fromFile: true };
  }

  if (!args.paste && !fileContent) {
    console.log(`No device blocks found in ${args.file}. Switching to interactive paste mode.`);
  }
  const rawText = await readMultilineFromTerminal(rl, "Paste GPSBull AI device block(s) below.");
  return { rawText, fromFile: false };
}

async function confirmAndSubmit(rl, autoSubmit, promptLabel) {
  if (autoSubmit) {
    return { action: "submit" };
  }
  const answer = (await askQuestion(rl, promptLabel)).trim().toLowerCase();
  if (answer === "q") return { action: "quit" };
  if (answer === "s") return { action: "skip" };
  return { action: "submit" };
}

async function processDeviceAndVehicleBatch(page, rl, devices, autoSubmit) {
  for (let i = 0; i < devices.length; i++) {
    const device = devices[i];

    // Step 1: Device Masters
    printDeviceSummary(device, i, devices.length);
    let deviceReadyForVehicle = false;
    let deviceAborted = false;

    try {
      await ensureLoggedInAndAt(page, DEVICE_MASTER_URL, "/devicemaster/viewdevicelist");
      await fillAndVerifyDeviceModal(page, device);

      const decision = await confirmAndSubmit(
        rl,
        autoSubmit,
        "  [Device Master] Press Enter/y to Submit, 's' to Skip, 'q' to Quit: "
      );

      if (decision.action === "quit") {
        await cancelOpenModal(page);
        logDeviceCsv(device, "ABORTED", "User quit before submit");
        console.log("Stopped by user.");
        deviceAborted = true;
      } else if (decision.action === "skip") {
        await cancelOpenModal(page);
        logDeviceCsv(device, "SKIPPED", "Skipped by user");
        console.log(`  [SKIPPED DEVICE] ${device.imei}`);
      } else {
        const note = await submitOpenModal(page);
        console.log(`  [SUBMITTED DEVICE] ${device.imei}: ${note}`);
        logDeviceCsv(device, "SUBMITTED", note);
        deviceReadyForVehicle = true;
      }
    } catch (err) {
      const msg = err.message || "";
      if (err.code === "ALREADY_EXISTS" || /device already exists/i.test(msg)) {
        console.warn(`  [DEVICE ALREADY EXISTS] ${device.imei} — proceeding to Vehicle Master.`);
        logDeviceCsv(device, "ALREADY_EXISTS", msg);
        deviceReadyForVehicle = true;
      } else {
        console.error(`  [DEVICE ERROR] ${device.imei}: ${msg}`);
        logDeviceCsv(device, "ERROR", msg);
      }
      await cancelOpenModal(page);
    }

    if (deviceAborted) {
      return false;
    }

    if (!deviceReadyForVehicle) {
      const proceedAnyway = autoSubmit
        ? false
        : ["y", "yes"].includes(
            (await askQuestion(rl, `  Device ${device.imei} was skipped/errored. Still add Vehicle? (y/N): `))
              .trim()
              .toLowerCase()
          );
      if (!proceedAnyway) {
        continue;
      }
    }

    // Step 2: Immediately open Vehicle Master, check IMEI, and prefill fixed fields BEFORE asking Vehicle Reg
    let reg = device.vehicleReg;
    let prefilledDevVal = null;
    let vehicle = null;

    if (!reg) {
      try {
        await ensureLoggedInAndAt(page, VEHICLE_MASTER_URL, "/vehiclemaster/viewvehiclemasterlist");
        const prefillCfg = { ...VEHICLE_DEFAULTS, ...computeInstallAndWarrantyDates() };
        prefilledDevVal = await openVehicleModalAndPrefill(page, device.imei, prefillCfg);
        console.log(`  [PRE-FILLED] Device Id (${device.imei}) + fixed Vehicle Master fields are ready.`);
      } catch (err) {
        if (err.code === "ALREADY_REGISTERED") {
          console.warn(`  [ALREADY REGISTERED] ${err.message}`);
          logVehicleCsv(
            {
              vehicleReg: "",
              imei: device.imei,
              rtoCode: "",
              districtName: "",
              ...VEHICLE_DEFAULTS,
              ...computeInstallAndWarrantyDates(),
            },
            "",
            "ALREADY_REGISTERED",
            err.message
          );
        } else {
          console.error(`  [VEHICLE PREFILL ERROR] ${device.imei}: ${err.message}`);
          logVehicleCsv(
            {
              vehicleReg: "",
              imei: device.imei,
              rtoCode: "",
              districtName: "",
              ...VEHICLE_DEFAULTS,
              ...computeInstallAndWarrantyDates(),
            },
            "",
            "ERROR",
            err.message
          );
        }
        await cancelOpenModal(page);
        continue;
      }

      while (true) {
        reg = await askQuestion(
          rl,
          `\n  Now add Vehicle for IMEI ${device.imei} — enter Vehicle Reg No (e.g., GJ16UU5529, or press Enter to skip): `
        );
        if (!reg.trim()) {
          await cancelOpenModal(page);
          console.log(`  [SKIPPED VEHICLE] No Vehicle Reg entered for ${device.imei}.`);
          vehicle = null;
          break;
        }
        try {
          vehicle = buildVehicleEntry(reg.trim(), device.imei);
          break;
        } catch (err) {
          console.error(`  Invalid Vehicle Reg: ${err.message}`);
        }
      }
      if (!vehicle) {
        continue;
      }
    } else {
      try {
        vehicle = buildVehicleEntry(reg.trim(), device.imei);
      } catch (err) {
        console.error(`  [VEHICLE ERROR] ${reg}: ${err.message}`);
        continue;
      }
    }

    printVehicleSummary(vehicle, i, devices.length);

    let matchedDistrict = vehicle.districtName;
    try {
      if (prefilledDevVal !== null) {
        matchedDistrict = await finishAndVerifyVehicleModal(page, vehicle, prefilledDevVal);
      } else {
        await ensureLoggedInAndAt(page, VEHICLE_MASTER_URL, "/vehiclemaster/viewvehiclemasterlist");
        matchedDistrict = await fillAndVerifyVehicleModal(page, vehicle);
      }

      const decision = await confirmAndSubmit(
        rl,
        autoSubmit,
        `  [Vehicle Master] District=${matchedDistrict}. Press Enter/y to Submit, 's' to Skip, 'q' to Quit: `
      );

      if (decision.action === "quit") {
        await cancelOpenModal(page);
        logVehicleCsv(vehicle, matchedDistrict, "ABORTED", "User quit before submit");
        console.log("Stopped by user.");
        return false;
      } else if (decision.action === "skip") {
        await cancelOpenModal(page);
        logVehicleCsv(vehicle, matchedDistrict, "SKIPPED", "Skipped by user");
        console.log(`  [SKIPPED VEHICLE] ${vehicle.vehicleReg}`);
      } else {
        const note = await submitOpenModal(page);
        console.log(`  [SUBMITTED VEHICLE] ${vehicle.vehicleReg}: ${note}`);
        logVehicleCsv(vehicle, matchedDistrict, "SUBMITTED", note);
      }
    } catch (err) {
      if (err.code === "ALREADY_REGISTERED") {
        console.warn(`  [ALREADY REGISTERED] ${vehicle.vehicleReg}: ${err.message}`);
        logVehicleCsv(vehicle, matchedDistrict, "ALREADY_REGISTERED", err.message);
      } else {
        console.error(`  [VEHICLE ERROR] ${vehicle.vehicleReg}: ${err.message}`);
        logVehicleCsv(vehicle, matchedDistrict, "ERROR", err.message);
      }
      await cancelOpenModal(page);
    }
  }
  return true;
}

async function main() {
  const args = parseArgs(process.argv);
  const rl = createPromptInterface();
  let context;

  try {
    const firstBatch = await loadInputText(args, rl);
    let devices = parseDevices(firstBatch.rawText);
    console.log(`\nParsed ${devices.length} device(s).`);

    context = await launchBrowser();
    const page = context.pages()[0] || (await context.newPage());
    await ensureLoggedInAndAt(page, DEVICE_MASTER_URL, "/devicemaster/viewdevicelist");

    let keepRunning = await processDeviceAndVehicleBatch(page, rl, devices, args.autoSubmit);

    // In interactive paste mode, allow adding another device+vehicle immediately without restarting Chrome.
    while (keepRunning && !firstBatch.fromFile) {
      const again = (await askQuestion(rl, "\nAdd another device + vehicle? (y/N): ")).trim().toLowerCase();
      if (again !== "y" && again !== "yes") {
        break;
      }
      const nextRaw = await readMultilineFromTerminal(rl, "Paste next GPSBull AI device block(s) below.");
      if (!nextRaw.trim()) {
        break;
      }
      try {
        devices = parseDevices(nextRaw);
      } catch (err) {
        console.error(`\n  Invalid GPSBull block: ${err.message}`);
        continue;
      }
      keepRunning = await processDeviceAndVehicleBatch(page, rl, devices, args.autoSubmit);
    }

    console.log("\nAll done.");
  } finally {
    rl.close();
    if (context) {
      await context.close().catch(() => {});
    }
  }
}

main().catch((err) => {
  console.error(`\nFatal error: ${err.message}`);
  process.exit(1);
});
