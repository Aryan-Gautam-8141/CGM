"use strict";

const fs = require("fs");
const path = require("path");
const { parseDevices } = require("./parser");
const {
  DEVICE_MASTER_URL,
  createPromptInterface,
  askQuestion,
  readMultilineFromTerminal,
  launchBrowser,
  ensureLoggedInAndAt,
  fillAndVerifyDeviceModal,
  submitOpenModal,
  cancelOpenModal,
  appendCsv,
} = require("./portal_helpers");

const DEFAULT_INPUT_FILE = path.join(__dirname, "devices.txt");
const RESULTS_CSV = path.join(__dirname, "results.csv");
const DEVICE_CSV_HEADERS = [
  "timestamp",
  "imei",
  "iccid",
  "billing_network",
  "esim1",
  "esim1_provider",
  "esim2",
  "esim2_provider",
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
  node device_automation.js [options]

Options:
  --file <path>   Read GPSBull AI device blocks from file (default: devices.txt)
  --paste         Paste GPSBull AI device blocks directly in the terminal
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

async function loadInputText(args, rl) {
  const fileExists = fs.existsSync(args.file);
  const fileContent = fileExists ? fs.readFileSync(args.file, "utf8").trim() : "";

  if (!args.paste && fileContent) {
    console.log(`Loaded input from: ${args.file}`);
    return fileContent;
  }

  if (!args.paste && !fileContent) {
    console.log(`No device blocks found in ${args.file}. Switching to interactive paste mode.`);
  }
  return readMultilineFromTerminal(rl, "Paste one or more GPSBull AI device blocks below.");
}

function logDeviceCsv(device, status, note) {
  appendCsv(RESULTS_CSV, DEVICE_CSV_HEADERS, [
    new Date().toISOString(),
    device.imei,
    device.iccid,
    device.billingNetwork,
    device.esim1Number,
    device.esim1ProviderName,
    device.esim2Number,
    device.esim2ProviderName,
    status,
    note,
  ]);
}

function printDeviceSummary(device, idx, total) {
  console.log(`\n--- Device ${idx + 1}/${total} ---`);
  console.log(`  Device Id : ${device.imei}`);
  console.log(`  ICCID     : ${device.iccid}`);
  console.log(`  Model     : ${device.modelName}`);
  console.log(`  Type      : ${device.typeName}`);
  console.log(`  Serial No : (blank)`);
  console.log(`  IMEI No.  : ${device.imei}`);
  console.log(`  Billing   : ${device.billingNetwork}`);
  console.log(`  E SIM 1   : ${device.esim1Number} (${device.esim1ProviderName})`);
  console.log(`  E SIM 2   : ${device.esim2Number} (${device.esim2ProviderName})`);
}

async function main() {
  const args = parseArgs(process.argv);
  const rl = createPromptInterface();
  let context;

  try {
    const rawText = await loadInputText(args, rl);
    const devices = parseDevices(rawText);
    console.log(`\nParsed ${devices.length} device(s) successfully.`);

    context = await launchBrowser();
    const page = context.pages()[0] || (await context.newPage());
    await ensureLoggedInAndAt(page, DEVICE_MASTER_URL, "/devicemaster/viewdevicelist");

    for (let i = 0; i < devices.length; i++) {
      const device = devices[i];
      printDeviceSummary(device, i, devices.length);

      try {
        await fillAndVerifyDeviceModal(page, device);

        if (args.autoSubmit) {
          const note = await submitOpenModal(page);
          console.log(`  [SUBMITTED] ${device.imei}: ${note}`);
          logDeviceCsv(device, "SUBMITTED", note);
        } else {
          const answer = (
            await askQuestion(rl, "  Form filled & verified. Press Enter/y to Submit, 's' to Skip, 'q' to Quit: ")
          )
            .trim()
            .toLowerCase();

          if (answer === "q") {
            await cancelOpenModal(page);
            logDeviceCsv(device, "ABORTED", "User quit before submit");
            console.log("Stopped by user.");
            break;
          } else if (answer === "s") {
            await cancelOpenModal(page);
            logDeviceCsv(device, "SKIPPED", "Skipped by user");
            console.log(`  [SKIPPED] ${device.imei}`);
          } else {
            const note = await submitOpenModal(page);
            console.log(`  [SUBMITTED] ${device.imei}: ${note}`);
            logDeviceCsv(device, "SUBMITTED", note);
          }
        }
      } catch (err) {
        const msg = err.message || "";
        if (err.code === "ALREADY_EXISTS" || /device already exists/i.test(msg)) {
          console.warn(`  [ALREADY EXISTS] ${device.imei}: ${msg}`);
          logDeviceCsv(device, "ALREADY_EXISTS", msg);
        } else {
          console.error(`  [ERROR] ${device.imei}: ${msg}`);
          logDeviceCsv(device, "ERROR", msg);
        }
        await cancelOpenModal(page);
      }
    }

    console.log(`\nDone. Audit log saved to: ${RESULTS_CSV}`);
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

module.exports = { DEVICE_CSV_HEADERS, logDeviceCsv, printDeviceSummary };
