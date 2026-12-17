"use strict";

const http = require("http");
const fs = require("fs");
const path = require("path");
const os = require("os");
const { parseDevices, buildVehicleEntry } = require("./parser");
const {
  DEVICE_MASTER_URL,
  VEHICLE_MASTER_URL,
  launchBrowser,
  ensureLoggedInAndAt,
  fillAndVerifyDeviceModal,
  fillAndVerifyVehicleModal,
  submitOpenModal,
  cancelOpenModal,
} = require("./portal_helpers");
const { logDeviceCsv } = require("./device_automation");
const { logVehicleCsv } = require("./vehicle_automation");

const PORT = Number(process.env.CGM_BRIDGE_PORT || 8787);
const HOST = process.env.CGM_BRIDGE_HOST || "0.0.0.0";

let browserContext = null;
let activePage = null;
let jobQueue = Promise.resolve();
let busy = false;
let currentJob = null;
const recentJobs = [];

function recordJob(entry) {
  recentJobs.unshift({ ...entry, timestamp: new Date().toISOString() });
  if (recentJobs.length > 50) {
    recentJobs.length = 50;
  }
}

async function getPage() {
  if (!browserContext) {
    browserContext = await launchBrowser();
    browserContext.on("close", () => {
      browserContext = null;
      activePage = null;
    });
  }
  const pages = browserContext.pages();
  if (!activePage || activePage.isClosed()) {
    activePage = pages[0] || (await browserContext.newPage());
  }
  return activePage;
}

function enqueueJob(label, fn) {
  const run = async () => {
    busy = true;
    currentJob = label;
    try {
      return await fn();
    } finally {
      busy = false;
      currentJob = null;
    }
  };
  const next = jobQueue.then(run, run);
  jobQueue = next.catch(() => {});
  return next;
}

async function runDeviceStep(device, autoSubmit) {
  const page = await getPage();
  await ensureLoggedInAndAt(page, DEVICE_MASTER_URL, "/devicemaster/viewdevicelist");

  try {
    await fillAndVerifyDeviceModal(page, device);
    if (!autoSubmit) {
      return {
        ok: true,
        status: "FILLED_REVIEW",
        imei: device.imei,
        iccid: device.iccid,
        billingNetwork: device.billingNetwork,
        esim1: `${device.esim1Number} (${device.esim1ProviderName})`,
        esim2: `${device.esim2Number} (${device.esim2ProviderName})`,
        message: "Device form filled & verified in PC Chrome. Review and click Submit on PC.",
      };
    }

    const note = await submitOpenModal(page);
    logDeviceCsv(device, "SUBMITTED", note);
    return {
      ok: true,
      status: "SUBMITTED",
      imei: device.imei,
      message: note,
    };
  } catch (err) {
    const msg = err.message || "Unknown error";
    await cancelOpenModal(page);
    if (err.code === "ALREADY_EXISTS" || /device already exists/i.test(msg)) {
      logDeviceCsv(device, "ALREADY_EXISTS", msg);
      return {
        ok: true,
        status: "ALREADY_EXISTS",
        imei: device.imei,
        message: "Device already exists in Device Masters.",
      };
    }
    logDeviceCsv(device, "ERROR", msg);
    return {
      ok: false,
      status: "ERROR",
      imei: device.imei,
      message: msg,
    };
  }
}

async function runVehicleStep(vehicle, autoSubmit) {
  const page = await getPage();
  await ensureLoggedInAndAt(page, VEHICLE_MASTER_URL, "/vehiclemaster/viewvehiclemasterlist");

  let matchedDistrict = vehicle.districtName;
  try {
    matchedDistrict = await fillAndVerifyVehicleModal(page, vehicle);
    if (!autoSubmit) {
      return {
        ok: true,
        status: "FILLED_REVIEW",
        vehicleReg: vehicle.vehicleReg,
        imei: vehicle.imei,
        district: matchedDistrict,
        installDate: vehicle.installDate,
        warrantyEndDate: vehicle.warrantyEndDate,
        message: "Vehicle form filled & verified in PC Chrome. Review and click Submit on PC.",
      };
    }

    const note = await submitOpenModal(page);
    logVehicleCsv(vehicle, matchedDistrict, "SUBMITTED", note);
    return {
      ok: true,
      status: "SUBMITTED",
      vehicleReg: vehicle.vehicleReg,
      imei: vehicle.imei,
      district: matchedDistrict,
      installDate: vehicle.installDate,
      warrantyEndDate: vehicle.warrantyEndDate,
      message: note,
    };
  } catch (err) {
    await cancelOpenModal(page);
    if (err.code === "ALREADY_REGISTERED") {
      logVehicleCsv(vehicle, matchedDistrict, "ALREADY_REGISTERED", err.message);
      return {
        ok: false,
        status: "ALREADY_REGISTERED",
        vehicleReg: vehicle.vehicleReg,
        imei: vehicle.imei,
        message: err.message,
      };
    }
    logVehicleCsv(vehicle, matchedDistrict, "ERROR", err.message);
    return {
      ok: false,
      status: "ERROR",
      vehicleReg: vehicle.vehicleReg,
      imei: vehicle.imei,
      message: err.message,
    };
  }
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    let raw = "";
    req.on("data", (chunk) => {
      raw += chunk;
      if (raw.length > 1024 * 1024) {
        reject(new Error("Request body too large"));
      }
    });
    req.on("end", () => {
      try {
        resolve(raw ? JSON.parse(raw) : {});
      } catch {
        reject(new Error("Invalid JSON body"));
      }
    });
    req.on("error", reject);
  });
}

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    "Content-Type": "application/json; charset=utf-8",
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type",
  });
  res.end(body);
}

const server = http.createServer(async (req, res) => {
  if (req.method === "OPTIONS") {
    return sendJson(res, 204, {});
  }

  const urlPath = (req.url || "/").split("?")[0];

  try {
    if (req.method === "GET" && urlPath === "/health") {
      return sendJson(res, 200, { ok: true, service: "cgm-pc-bridge", busy, currentJob });
    }

    if (req.method === "GET" && urlPath === "/api/version") {
      const apkDir = path.join(__dirname, "apk");
      const files = fs.existsSync(apkDir)
        ? fs.readdirSync(apkDir).filter((f) => f.toLowerCase().endsWith(".apk")).sort()
        : [];
      const latestFile = files.length > 0 ? files[files.length - 1] : "";
      const verMatch = latestFile.match(/v?(\d+\.\d+\.\d+)/i);
      return sendJson(res, 200, {
        ok: true,
        version: verMatch ? verMatch[1] : "0.0.0",
        fileName: latestFile,
        downloadPath: latestFile ? "/api/apk" : "",
      });
    }

    if (req.method === "GET" && urlPath === "/api/apk") {
      const apkDir = path.join(__dirname, "apk");
      const files = fs.existsSync(apkDir)
        ? fs.readdirSync(apkDir).filter((f) => f.toLowerCase().endsWith(".apk")).sort()
        : [];
      if (files.length === 0) {
        return sendJson(res, 404, { ok: false, message: "No APK built in apk/ folder" });
      }
      const apkPath = path.join(apkDir, files[files.length - 1]);
      const stat = fs.statSync(apkPath);
      res.writeHead(200, {
        "Content-Type": "application/vnd.android.package-archive",
        "Content-Length": stat.size,
        "Content-Disposition": `attachment; filename="${files[files.length - 1]}"`,
      });
      return fs.createReadStream(apkPath).pipe(res);
    }

    if (req.method === "GET" && urlPath === "/api/status") {
      return sendJson(res, 200, { ok: true, busy, currentJob, recentJobs });
    }

    if (req.method === "POST" && urlPath === "/api/device") {
      const body = await readJsonBody(req);
      const devices = parseDevices(body.rawText || "");
      const autoSubmit = body.autoSubmit !== false;
      const results = await enqueueJob(`Device (${devices.length})`, async () => {
        const out = [];
        for (const dev of devices) {
          out.push(await runDeviceStep(dev, autoSubmit));
        }
        return out;
      });
      const first = results[0];
      recordJob({ type: "DEVICE", status: first.status, imei: first.imei, message: first.message });
      return sendJson(res, 200, { ok: results.every((r) => r.ok), results, first });
    }

    if (req.method === "POST" && urlPath === "/api/vehicle") {
      const body = await readJsonBody(req);
      const vehicle = buildVehicleEntry(body.vehicleReg, body.imei);
      const autoSubmit = body.autoSubmit !== false;
      const result = await enqueueJob(`Vehicle ${vehicle.vehicleReg}`, () => runVehicleStep(vehicle, autoSubmit));
      recordJob({
        type: "VEHICLE",
        status: result.status,
        imei: result.imei,
        vehicleReg: result.vehicleReg,
        message: result.message,
      });
      return sendJson(res, 200, result);
    }

    if (req.method === "POST" && urlPath === "/api/run-full") {
      const body = await readJsonBody(req);
      const [device] = parseDevices(body.rawText || "");
      const reg = String(body.vehicleReg || device.vehicleReg || "").trim();
      const vehicle = reg ? buildVehicleEntry(reg, device.imei) : null;
      const autoSubmit = body.autoSubmit !== false;

      const result = await enqueueJob(`Full ${device.imei}`, async () => {
        const deviceResult = await runDeviceStep(device, autoSubmit);
        if (!deviceResult.ok || !vehicle) {
          return { ok: deviceResult.ok, deviceResult, vehicleResult: null };
        }
        const vehicleResult = await runVehicleStep(vehicle, autoSubmit);
        return {
          ok: deviceResult.ok && vehicleResult.ok,
          deviceResult,
          vehicleResult,
        };
      });

      recordJob({
        type: "FULL",
        status: result.vehicleResult ? result.vehicleResult.status : result.deviceResult.status,
        imei: device.imei,
        vehicleReg: vehicle ? vehicle.vehicleReg : "",
        message: result.vehicleResult ? result.vehicleResult.message : result.deviceResult.message,
      });
      return sendJson(res, 200, result);
    }

    return sendJson(res, 404, { ok: false, message: "Not found" });
  } catch (err) {
    return sendJson(res, 400, { ok: false, status: "ERROR", message: err.message });
  }
});

function getLocalAddresses() {
  const ifaces = os.networkInterfaces();
  const addrs = [];
  for (const list of Object.values(ifaces)) {
    for (const info of list || []) {
      if (info.family === "IPv4" && !info.internal) {
        addrs.push(info.address);
      }
    }
  }
  return addrs;
}

server.listen(PORT, HOST, () => {
  console.log("==========================================================");
  console.log(`CGM PC Bridge listening on port ${PORT}`);
  const ips = getLocalAddresses();
  if (ips.length > 0) {
    console.log("Enter one of these URLs in your Android app (PC Settings):");
    for (const ip of ips) {
      console.log(`  http://${ip}:${PORT}`);
    }
  } else {
    console.log(`  http://localhost:${PORT}`);
  }
  console.log("==========================================================");
});
