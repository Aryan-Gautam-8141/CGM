"use strict";

const fs = require("fs");
const path = require("path");
const { parseVehicleListText, buildVehicleEntry } = require("./parser");
const {
  VEHICLE_MASTER_URL,
  createPromptInterface,
  askQuestion,
  readMultilineFromTerminal,
  launchBrowser,
  ensureLoggedInAndAt,
  fillAndVerifyVehicleModal,
  submitOpenModal,
  cancelOpenModal,
  appendCsv,
} = require("./portal_helpers");

const DEFAULT_INPUT_FILE = path.join(__dirname, "vehicles.txt");
const VEHICLE_RESULTS_CSV = path.join(__dirname, "vehicle_results.csv");
const VEHICLE_CSV_HEADERS = [
  "timestamp",
  "vehicle_reg",
  "imei",
  "rto_code",
  "district",
  "vehicle_type",
  "maker",
  "fuel_type",
  "install_date",
  "warranty_end_date",
  "service_type",
  "status",
  "note",
];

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
  node vehicle_automation.js [options]

Options:
  --file <path>   Read "<VehicleReg> <IMEI>" lines from file (default: vehicles.txt)
  --paste         Enter "<VehicleReg> <IMEI>" pairs interactively in the terminal
  --auto-submit   Automatically click Submit after verification (default: pause for review)
  --help, -h      Show this help message
`);
      process.exit(0);
    } else {
      throw new Error(`Unknown option: ${arg}`);
    }
  }
  return args;
}

async function loadVehicles(args, rl) {
  const fileExists = fs.existsSync(args.file);
  const fileContent = fileExists ? fs.readFileSync(args.file, "utf8").trim() : "";

  if (!args.paste && fileContent) {
    console.log(`Loaded vehicle list from: ${args.file}`);
    return parseVehicleListText(fileContent);
  }

  if (!args.paste && !fileContent) {
    console.log(`No entries found in ${args.file}. Switching to interactive entry mode.`);
  }

  const raw = await readMultilineFromTerminal(
    rl,
    'Enter one or more "<VehicleReg> <IMEI>" lines (e.g., GJ16UU5529 864000082472320).'
  );
  if (raw.trim()) {
    return parseVehicleListText(raw);
  }

  const reg = await askQuestion(rl, "Vehicle Reg No (e.g., GJ16UU5529): ");
  const imei = await askQuestion(rl, "Device IMEI: ");
  return [buildVehicleEntry(reg, imei)];
}

function logVehicleCsv(vehicle, districtSelected, status, note) {
  appendCsv(VEHICLE_RESULTS_CSV, VEHICLE_CSV_HEADERS, [
    new Date().toISOString(),
    vehicle.vehicleReg,
    vehicle.imei,
    vehicle.rtoCode,
    districtSelected || vehicle.districtName,
    vehicle.vehicleTypeName,
    vehicle.makerName,
    vehicle.fuelTypeName,
    vehicle.installDate,
    vehicle.warrantyEndDate,
    vehicle.serviceTypeName,
    status,
    note,
  ]);
}

function printVehicleSummary(vehicle, idx, total) {
  console.log(`\n--- Vehicle ${idx + 1}/${total} ---`);
  console.log(`  Vehicle Reg      : ${vehicle.vehicleReg} (${vehicle.rtoCode} -> ${vehicle.districtName})`);
  console.log(`  Device Id (IMEI) : ${vehicle.imei}`);
  console.log(`  Vehicle Type     : ${vehicle.vehicleTypeName}`);
  console.log(`  Maker Name       : ${vehicle.makerName}`);
  console.log(`  Fuel Type        : ${vehicle.fuelTypeName}`);
  console.log(`  Install Date     : ${vehicle.installDate}`);
  console.log(`  Warranty End     : ${vehicle.warrantyEndDate}`);
  console.log(`  Service Type     : ${vehicle.serviceTypeName}`);
}

async function main() {
  const args = parseArgs(process.argv);
  const rl = createPromptInterface();
  let context;

  try {
    const vehicles = await loadVehicles(args, rl);
    console.log(`\nParsed ${vehicles.length} vehicle(s) successfully.`);

    context = await launchBrowser();
    const page = context.pages()[0] || (await context.newPage());
    await ensureLoggedInAndAt(page, VEHICLE_MASTER_URL, "/vehiclemaster/viewvehiclemasterlist");

    for (let i = 0; i < vehicles.length; i++) {
      const vehicle = vehicles[i];
      printVehicleSummary(vehicle, i, vehicles.length);

      let matchedDistrict = vehicle.districtName;
      try {
        matchedDistrict = await fillAndVerifyVehicleModal(page, vehicle);

        if (args.autoSubmit) {
          const note = await submitOpenModal(page);
          console.log(`  [SUBMITTED] ${vehicle.vehicleReg}: ${note}`);
          logVehicleCsv(vehicle, matchedDistrict, "SUBMITTED", note);
        } else {
          const answer = (
            await askQuestion(
              rl,
              `  Vehicle form filled (District: ${matchedDistrict}). Press Enter/y to Submit, 's' to Skip, 'q' to Quit: `
            )
          )
            .trim()
            .toLowerCase();

          if (answer === "q") {
            await cancelOpenModal(page);
            logVehicleCsv(vehicle, matchedDistrict, "ABORTED", "User quit before submit");
            console.log("Stopped by user.");
            break;
          } else if (answer === "s") {
            await cancelOpenModal(page);
            logVehicleCsv(vehicle, matchedDistrict, "SKIPPED", "Skipped by user");
            console.log(`  [SKIPPED] ${vehicle.vehicleReg}`);
          } else {
            const note = await submitOpenModal(page);
            console.log(`  [SUBMITTED] ${vehicle.vehicleReg}: ${note}`);
            logVehicleCsv(vehicle, matchedDistrict, "SUBMITTED", note);
          }
        }
      } catch (err) {
        if (err.code === "ALREADY_REGISTERED") {
          console.warn(`  [ALREADY REGISTERED] ${vehicle.vehicleReg}: ${err.message}`);
          logVehicleCsv(vehicle, matchedDistrict, "ALREADY_REGISTERED", err.message);
        } else {
          console.error(`  [ERROR] ${vehicle.vehicleReg}: ${err.message}`);
          logVehicleCsv(vehicle, matchedDistrict, "ERROR", err.message);
        }
        await cancelOpenModal(page);
      }
    }

    console.log(`\nDone. Vehicle audit log saved to: ${VEHICLE_RESULTS_CSV}`);
  } finally {
    rl.close();
    if (context) {
      await context.close().catch(() => {});
    }
  }
}

if (require.main === module) {
  main().catch((err) => {
    console.error(`\nFatal error: ${err.message}`);
    process.exit(1);
  });
}

module.exports = { VEHICLE_CSV_HEADERS, logVehicleCsv, printVehicleSummary };
