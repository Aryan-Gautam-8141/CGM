"use strict";

const http = require("http");
const crypto = require("crypto");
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
if (!Number.isInteger(PORT) || PORT < 1 || PORT > 65535) {
  throw new Error(`Invalid CGM_BRIDGE_PORT: ${process.env.CGM_BRIDGE_PORT}`);
}
const HOST = process.env.CGM_BRIDGE_HOST || "0.0.0.0";
const BRIDGE_TOKEN = (process.env.CGM_BRIDGE_TOKEN || "").trim() || crypto.randomBytes(24).toString("hex");
const ALLOWED_ORIGIN = (process.env.CGM_BRIDGE_ALLOWED_ORIGIN || "").trim();
const MAX_BODY_BYTES = 1024 * 1024;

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

function isAuthorized(req) {
  const header = String(req.headers.authorization || "");
  if (!header.startsWith("Bearer ")) return false;
  const supplied = Buffer.from(header.slice(7).trim(), "utf8");
  const expected = Buffer.from(BRIDGE_TOKEN, "utf8");
  if (supplied.length !== expected.length) return false;
  return crypto.timingSafeEqual(supplied, expected);
}

function compareSemverNames(a, b) {
  const pa = (a.match(/(\d+)\.(\d+)\.(\d+)/) || []).slice(1).map(Number);
  const pb = (b.match(/(\d+)\.(\d+)\.(\d+)/) || []).slice(1).map(Number);
  for (let i = 0; i < 3; i++) {
    const diff = (pa[i] || 0) - (pb[i] || 0);
    if (diff !== 0) return diff;
  }
  return a.localeCompare(b);
}

function findLatestApk() {
  const apkDir = path.resolve(__dirname, "apk");
  if (!fs.existsSync(apkDir)) return null;
  const files = fs
    .readdirSync(apkDir)
    .filter((f) => f.toLowerCase().endsWith(".apk") && !f.includes("..") && !path.isAbsolute(f))
    .sort(compareSemverNames);
  if (files.length === 0) return null;
  const fileName = files[files.length - 1];
  const apkPath = path.resolve(apkDir, fileName);
  if (!apkPath.startsWith(apkDir + path.sep)) return null;
  const stat = fs.lstatSync(apkPath);
  if (!stat.isFile() || stat.isSymbolicLink()) return null;
  return { fileName: path.basename(fileName), apkPath, size: stat.size };
}

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    let totalBytes = 0;
    const chunks = [];
    let settled = false;
    const fail = (err) => {
      if (settled) return;
      settled = true;
      reject(err);
    };
    req.on("data", (chunk) => {
      if (settled) return;
      totalBytes += chunk.length;
      if (totalBytes > MAX_BODY_BYTES) {
        fail(new Error("Request body too large"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      if (settled) return;
      settled = true;
      const raw = Buffer.concat(chunks).toString("utf8");
      try {
        const parsed = raw ? JSON.parse(raw) : {};
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
          reject(new Error("JSON body must be an object"));
          return;
        }
        resolve(parsed);
      } catch {
        reject(new Error("Invalid JSON body"));
      }
    });
    req.on("error", fail);
  });
}

function baseHeaders(req) {
  const headers = {
    "X-Content-Type-Options": "nosniff",
    "Cache-Control": "no-store",
  };
  const origin = req && req.headers ? req.headers.origin : "";
  if (ALLOWED_ORIGIN && origin === ALLOWED_ORIGIN) {
    headers["Access-Control-Allow-Origin"] = ALLOWED_ORIGIN;
    headers["Vary"] = "Origin";
    headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS";
    headers["Access-Control-Allow-Headers"] = "Content-Type, Authorization";
  }
  return headers;
}

function sendJson(req, res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    ...baseHeaders(req),
    "Content-Type": "application/json; charset=utf-8",
  });
  res.end(body);
}

const server = http.createServer(async (req, res) => {
  if (req.method === "OPTIONS") {
    res.writeHead(ALLOWED_ORIGIN ? 204 : 403, baseHeaders(req));
    return res.end();
  }

  const urlPath = (req.url || "/").split("?")[0];

  try {
    if (req.method === "GET" && urlPath === "/health") {
      return sendJson(req, res, 200, { ok: true, service: "cgm-pc-bridge" });
    }

    if (!isAuthorized(req)) {
      return sendJson(req, res, 401, { ok: false, status: "UNAUTHORIZED", message: "Missing or invalid Bearer token." });
    }

    if (req.method === "GET" && urlPath === "/api/version") {
      const latest = findLatestApk();
      const latestFile = latest ? latest.fileName : "";
      const verMatch = latestFile.match(/v?(\d+\.\d+\.\d+)/i);
      return sendJson(req, res, 200, {
        ok: true,
        version: verMatch ? verMatch[1] : "0.0.0",
        fileName: latestFile,
        downloadPath: latestFile ? "/api/apk" : "",
      });
    }

    if (req.method === "GET" && urlPath === "/api/apk") {
      const latest = findLatestApk();
      if (!latest) {
        return sendJson(req, res, 404, { ok: false, message: "No APK built in apk/ folder" });
      }
      const safeHeaderName = latest.fileName.replace(/[^A-Za-z0-9._-]/g, "_");
      res.writeHead(200, {
        ...baseHeaders(req),
        "Content-Type": "application/vnd.android.package-archive",
        "Content-Length": latest.size,
        "Content-Disposition": `attachment; filename="${safeHeaderName}"`,
      });
      const stream = fs.createReadStream(latest.apkPath);
      stream.on("error", () => {
        if (!res.headersSent) {
          sendJson(req, res, 500, { ok: false, message: "Failed reading APK file" });
        } else {
          res.destroy();
        }
      });
      return stream.pipe(res);
    }

    if (req.method === "GET" && urlPath === "/api/status") {
      return sendJson(req, res, 200, { ok: true, busy, currentJob, recentJobs });
    }

    if (req.method === "POST" && urlPath === "/api/device") {
      const body = await readJsonBody(req);
      if (typeof body.rawText !== "string") {
        return sendJson(req, res, 400, { ok: false, status: "ERROR", message: "rawText must be a string" });
      }
      const devices = parseDevices(body.rawText);
      const autoSubmit = body.autoSubmit === true;
      const results = await enqueueJob(`Device (${devices.length})`, async () => {
        const out = [];
        for (const dev of devices) {
          out.push(await runDeviceStep(dev, autoSubmit));
        }
        return out;
      });
      const first = results[0];
      recordJob({ type: "DEVICE", status: first.status, imei: first.imei, message: first.message });
      return sendJson(req, res, 200, { ok: results.every((r) => r.ok), results, first });
    }

    if (req.method === "POST" && urlPath === "/api/vehicle") {
      const body = await readJsonBody(req);
      const vehicle = buildVehicleEntry(body.vehicleReg, body.imei);
      const autoSubmit = body.autoSubmit === true;
      const result = await enqueueJob(`Vehicle ${vehicle.vehicleReg}`, () => runVehicleStep(vehicle, autoSubmit));
      recordJob({
        type: "VEHICLE",
        status: result.status,
        imei: result.imei,
        vehicleReg: result.vehicleReg,
        message: result.message,
      });
      return sendJson(req, res, 200, result);
    }

    if (req.method === "POST" && urlPath === "/api/run-full") {
      const body = await readJsonBody(req);
      if (typeof body.rawText !== "string") {
        return sendJson(req, res, 400, { ok: false, status: "ERROR", message: "rawText must be a string" });
      }
      const [device] = parseDevices(body.rawText);
      const reg = String(body.vehicleReg || device.vehicleReg || "").trim();
      const vehicle = reg ? buildVehicleEntry(reg, device.imei) : null;
      const autoSubmit = body.autoSubmit === true;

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
      return sendJson(req, res, 200, result);
    }

    return sendJson(req, res, 404, { ok: false, message: "Not found" });
  } catch (err) {
    return sendJson(req, res, 400, { ok: false, status: "ERROR", message: err.message });
  }
});

server.requestTimeout = 30000;
server.headersTimeout = 15000;
server.keepAliveTimeout = 5000;

async function shutdown() {
  server.close();
  if (browserContext) {
    await browserContext.close().catch(() => {});
  }
  process.exit(0);
}
process.on("SIGINT", shutdown);
process.on("SIGTERM", shutdown);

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
  console.log(`CGM PC Bridge listening on ${HOST}:${PORT}`);
  console.log(`Authorization Bearer token: ${BRIDGE_TOKEN}`);
  const ips = getLocalAddresses();
  if (ips.length > 0 && HOST === "0.0.0.0") {
    for (const ip of ips) {
      console.log(`  http://${ip}:${PORT}`);
    }
  } else {
    console.log(`  http://${HOST === "0.0.0.0" ? "localhost" : HOST}:${PORT}`);
  }
  console.log("==========================================================");
});
