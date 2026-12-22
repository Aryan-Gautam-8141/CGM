"use strict";

const fs = require("fs");
const path = require("path");
const readline = require("readline");
const { chromium } = require("playwright-core");

const DEVICE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/ViewDeviceList";
const VEHICLE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/ViewVehicleMasterList";
const PROFILE_DIR = path.join(__dirname, ".browser-profile");

function createPromptInterface() {
  return readline.createInterface({
    input: process.stdin,
    output: process.stdout,
  });
}

function askQuestion(rl, promptText) {
  return new Promise((resolve) => rl.question(promptText, resolve));
}

async function readMultilineFromTerminal(rl, heading) {
  console.log(`\n${heading}`);
  console.log('When finished, type "GO" on a new line and press Enter:\n');

  const lines = [];
  while (true) {
    const line = await askQuestion(rl, "");
    if (line.trim().toUpperCase() === "GO") {
      break;
    }
    lines.push(line);
  }
  return lines.join("\n");
}

async function launchBrowser() {
  for (const channel of ["chrome", "msedge"]) {
    try {
      const context = await chromium.launchPersistentContext(PROFILE_DIR, {
        channel,
        headless: false,
        viewport: null,
        args: ["--start-maximized"],
      });
      console.log(`Launched ${channel} using persistent profile: ${PROFILE_DIR}`);
      return context;
    } catch (err) {
      console.warn(`Could not launch ${channel}: ${err.message}`);
    }
  }
  throw new Error("Neither Google Chrome nor Microsoft Edge could be launched.");
}

async function ensureLoggedInAndAt(page, targetUrl, targetFragment) {
  const isGridReady = () =>
    page
      .evaluate((frag) => {
        const url = (window.location.href || "").toLowerCase();
        const $ = window.jQuery;
        const grid = $
          ? $("#devicemasters_grid").data("kendoGrid") ||
            $("#bus").data("kendoGrid") ||
            $(".k-grid[data-role='grid']").first().data("kendoGrid")
          : null;
        return {
          atTarget: url.includes(frag),
          hasGrid: !!grid && !!document.querySelector("a.k-grid-add"),
          hasLoggedInMenu: !!document.querySelector(
            'a[href*="DeviceMaster"], a[href*="VehicleMaster"], a[href*="Logout"], a[href*="LogOff"]'
          ),
        };
      }, targetFragment)
      .catch(() => ({ atTarget: false, hasGrid: false, hasLoggedInMenu: false }));

  const firstCheck = await isGridReady();
  if (firstCheck.atTarget && firstCheck.hasGrid) {
    return;
  }

  await page.goto(targetUrl, { waitUntil: "domcontentloaded", timeout: 60000 });
  const afterGoto = await isGridReady();
  if (afterGoto.atTarget && afterGoto.hasGrid) {
    return;
  }

  if (!afterGoto.atTarget) {
    console.log("\n==========================================================");
    console.log("LOGIN / CAPTCHA REQUIRED");
    console.log("Please enter your credentials + CAPTCHA in the Chrome window");
    console.log("and click Login. Waiting automatically until logged in...");
    console.log("==========================================================\n");
  }

  let navigatedAfterLogin = afterGoto.atTarget;
  while (true) {
    if (page.isClosed()) {
      throw new Error("Browser window was closed while waiting for login.");
    }
    const snap = await isGridReady();
    if (snap.atTarget && snap.hasGrid) {
      break;
    }
    if (snap.hasLoggedInMenu && !snap.atTarget && !navigatedAfterLogin) {
      navigatedAfterLogin = true;
      await page.goto(targetUrl, { waitUntil: "domcontentloaded", timeout: 60000 });
      continue;
    }
    await page.waitForTimeout(180);
  }

  console.log(`Login verified! Ready at ${targetUrl}`);
}

async function fillAndVerifyDeviceModal(page, device) {
  if (!page.url().toLowerCase().includes("/devicemaster/viewdevicelist")) {
    await page.goto(DEVICE_MASTER_URL, { waitUntil: "domcontentloaded", timeout: 60000 });
  }

  await page.waitForFunction(
    () => {
      const $ = window.jQuery;
      const grid = $
        ? $("#devicemasters_grid").data("kendoGrid") || $(".k-grid[data-role='grid']").first().data("kendoGrid")
        : null;
      if (!grid) return false;
      if (!document.querySelector(".k-edit-form-container")) {
        grid.addRow();
        return false;
      }
      const m = $("#ModelId").data("kendoDropDownList");
      const t = $("#Type").data("kendoDropDownList");
      const sp1 = $("#ServiceProviderId").data("kendoDropDownList");
      const sp2 = $("#ServiceProviderId1").data("kendoDropDownList");
      return (
        $("#Device_Id").is(":visible") &&
        !!m &&
        m.dataSource.data().length > 0 &&
        !!t &&
        t.dataSource.data().length > 0 &&
        !!sp1 &&
        sp1.dataSource.data().length > 0 &&
        !!sp2 &&
        sp2.dataSource.data().length > 0
      );
    },
    { timeout: 20000, polling: 60 }
  );

  // Fill and verify all Device Master fields in one single in-page pass for speed.
  const result = await page.evaluate((cfg) => {
    const $ = window.jQuery;
    const setText = (sel, val) => {
      const el = document.querySelector(sel);
      if (!el) throw new Error(`Missing input ${sel}`);
      el.value = val;
      el.dispatchEvent(new Event("input", { bubbles: true }));
      el.dispatchEvent(new Event("change", { bubbles: true }));
      el.dispatchEvent(new Event("blur", { bubbles: true }));
    };
    const setDrop = (sel, val, label) => {
      const dd = $(sel).data("kendoDropDownList");
      if (!dd) throw new Error(`Missing dropdown ${sel}`);
      dd.value(String(val));
      dd.trigger("change");
      $(sel).trigger("change");
      const visibleText = $(sel).closest(".k-dropdown").find(".k-input").text().trim();
      if (String(dd.value()) !== String(val) || visibleText.toLowerCase() !== label.toLowerCase()) {
        throw new Error(`Dropdown ${sel} mismatch: visible="${visibleText}", val="${dd.value()}"`);
      }
    };

    setText("#Device_Id", cfg.imei);
    setText("#Iccid", cfg.iccid);
    setDrop("#ModelId", cfg.modelValue, cfg.modelName);
    setDrop("#Type", cfg.typeValue, cfg.typeName);
    setText("#SerialNo", "");
    setText("#IPAddress", cfg.imei);
    setText("#DeviceSIMNumber", cfg.esim1Number);
    setDrop("#ServiceProviderId", cfg.esim1ProviderValue, cfg.esim1ProviderName);
    setText("#DeviceSIMNumber1", cfg.esim2Number);
    setDrop("#ServiceProviderId1", cfg.esim2ProviderValue, cfg.esim2ProviderName);

    const grid = $("#devicemasters_grid").data("kendoGrid") || $(".k-grid[data-role='grid']").first().data("kendoGrid");
    const model = grid && grid.editable && grid.editable.options ? grid.editable.options.model : null;
    if (model && typeof model.set === "function") {
      model.set("Device_Id", cfg.imei);
      model.set("Iccid", cfg.iccid);
      model.set("ModelId", Number(cfg.modelValue));
      model.set("Type", cfg.typeValue);
      model.set("SerialNo", "");
      model.set("IPAddress", cfg.imei);
      model.set("DeviceSIMNumber", cfg.esim1Number);
      model.set("ServiceProviderId", Number(cfg.esim1ProviderValue));
      model.set("DeviceSIMNumber1", cfg.esim2Number);
      model.set("ServiceProviderId1", Number(cfg.esim2ProviderValue));
    }
    const isValid = grid && grid.editable && grid.editable.validatable ? grid.editable.validatable.validate() : true;
    const errors = [];
    $(".k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation").each((_, el) => {
      const t = $(el).text().trim();
      if (t) errors.push(t);
    });

    return {
      ok:
        isValid &&
        errors.length === 0 &&
        $("#Device_Id").val() === cfg.imei &&
        $("#Iccid").val() === cfg.iccid &&
        $("#SerialNo").val() === "" &&
        $("#IPAddress").val() === cfg.imei &&
        $("#DeviceSIMNumber").val() === cfg.esim1Number &&
        $("#DeviceSIMNumber1").val() === cfg.esim2Number,
      isValid,
      errors,
    };
  }, device);

  if (!result.ok) {
    throw new Error(`Device form verification failed before submit: ${JSON.stringify(result)}`);
  }
}

async function openVehicleModalAndPrefill(page, imei, cfg) {
  if (!page.url().toLowerCase().includes("/vehiclemaster/viewvehiclemasterlist")) {
    await page.goto(VEHICLE_MASTER_URL, { waitUntil: "domcontentloaded", timeout: 60000 });
  }

  await page.waitForFunction(
    () => {
      const $ = window.jQuery;
      const grid = $
        ? $("#bus").data("kendoGrid") || $(".k-grid[data-role='grid']").first().data("kendoGrid")
        : null;
      if (!grid) return false;
      if (!document.querySelector(".k-edit-form-container")) {
        grid.addRow();
        return false;
      }
      const depot = $("#DepotId").data("kendoDropDownList");
      const busType = $("#BusTypeID").data("kendoDropDownList");
      const maker = $("#MakerId").data("kendoDropDownList");
      const fuel = $("#Fule_type_id").data("kendoDropDownList");
      const svc = $("#ServiceTypeId").data("kendoDropDownList");
      return (
        $("#VehicleRegNo").is(":visible") &&
        !!$("#DeviceSrNo").data("kendoComboBox") &&
        !!depot &&
        depot.dataSource.data().length > 0 &&
        !!busType &&
        busType.dataSource.data().length > 0 &&
        !!maker &&
        maker.dataSource.data().length > 0 &&
        !!fuel &&
        fuel.dataSource.data().length > 0 &&
        !!svc &&
        svc.dataSource.data().length > 0
      );
    },
    { timeout: 20000, polling: 60 }
  );

  // Check Device Id (#DeviceSrNo) FIRST; if unassigned, immediately prefill Device Id + all fixed/date defaults.
  const prefillRes = await page.evaluate(async (p) => {
    const $ = window.jQuery;
    const combo = $("#DeviceSrNo").data("kendoComboBox");
    if (!combo) throw new Error("kendoComboBox not initialized on #DeviceSrNo");
    const cTextF = combo.options.dataTextField || "Text";
    const cValF = combo.options.dataValueField || "Value";

    const findDevice = () => {
      const data = combo.dataSource.data();
      for (let i = 0; i < data.length; i++) {
        if (String(data[i][cTextF] ?? "").trim() === p.imei) {
          return { idx: i, val: String(data[i][cValF] ?? "").trim() };
        }
      }
      return null;
    };

    if (combo.dataSource.data().length === 0) {
      try {
        await combo.dataSource.read();
      } catch (e) {
        throw new Error(`Failed to load Device Id dropdown: ${(e && e.message) || e}`);
      }
    }
    const devMatch = findDevice();
    if (!devMatch) {
      return { notFound: true, availableCount: combo.dataSource.data().length };
    }

    combo.select(devMatch.idx);
    combo.trigger("change");
    $("#DeviceSrNo").trigger("change");
    if (combo.input && combo.input.length) {
      combo.input.val(p.imei).trigger("change").trigger("blur");
    } else if (combo.element.attr("name")) {
      $(`input[name="${combo.element.attr("name")}_input"]`).val(p.imei).trigger("change").trigger("blur");
    }

    const setDrop = (sel, val, expectedLabel) => {
      const dd = $(sel).data("kendoDropDownList");
      if (!dd) throw new Error(`Missing dropdown ${sel}`);
      dd.value(String(val));
      dd.trigger("change");
      $(sel).trigger("change");
      const visibleText = $(sel).closest(".k-dropdown").find(".k-input").text().trim();
      if (String(dd.value()) !== String(val) || (expectedLabel && visibleText.toLowerCase() !== expectedLabel.toLowerCase())) {
        throw new Error(`Dropdown ${sel} mismatch: visible="${visibleText}", val="${dd.value()}"`);
      }
      return visibleText;
    };

    setDrop("#BusTypeID", p.vehicleTypeValue, p.vehicleTypeName);
    setDrop("#MakerId", p.makerValue, p.makerName);
    setDrop("#Fule_type_id", p.fuelTypeValue, p.fuelTypeName);
    setDrop("#ServiceTypeId", p.serviceTypeValue, p.serviceTypeName);

    $("#InstallDate, #WarrantyEndDate").removeAttr("data-val-date");
    const setDate = (sel, dt, expected) => {
      const picker = $(sel).data("kendoDatePicker");
      if (!picker) throw new Error(`Missing datepicker ${sel}`);
      picker.value(dt);
      picker.trigger("change");
      $(sel).trigger("change").trigger("blur");
      if (String($(sel).val() ?? "").trim() !== expected) {
        throw new Error(`Date mismatch on ${sel}: ${$(sel).val()}`);
      }
    };
    const installDt = new Date(p.installParts.year, p.installParts.month - 1, p.installParts.day);
    const warrantyDt = new Date(p.warrantyParts.year, p.warrantyParts.month - 1, p.warrantyParts.day);
    setDate("#InstallDate", installDt, p.installDate);
    setDate("#WarrantyEndDate", warrantyDt, p.warrantyEndDate);

    const grid = $("#bus").data("kendoGrid") || $(".k-grid[data-role='grid']").first().data("kendoGrid");
    const model = grid && grid.editable && grid.editable.options ? grid.editable.options.model : null;
    if (model && typeof model.set === "function") {
      model.set("DeviceSrNo", Number(devMatch.val));
      model.set("BusTypeID", Number(p.vehicleTypeValue));
      model.set("MakerId", Number(p.makerValue));
      model.set("Fule_type_id", Number(p.fuelTypeValue));
      model.set("InstallDate", installDt);
      model.set("WarrantyEndDate", warrantyDt);
      model.set("ServiceTypeId", Number(p.serviceTypeValue));
    }

    return { ok: true, devVal: devMatch.val };
  }, { imei, ...cfg });

  if (prefillRes.notFound) {
    await cancelOpenModal(page);
    const err = new Error(
      `Vehicle is already registered — IMEI "${imei}" is already assigned to another vehicle (not in ${prefillRes.availableCount} unassigned Device Id options). Stopped filling details.`
    );
    err.code = "ALREADY_REGISTERED";
    throw err;
  }
  return prefillRes.devVal;
}

async function finishAndVerifyVehicleModal(page, vehicle, devVal) {
  const result = await page.evaluate((cfg) => {
    const $ = window.jQuery;
    const regEl = document.querySelector("#VehicleRegNo");
    regEl.value = cfg.vehicleReg;
    regEl.dispatchEvent(new Event("input", { bubbles: true }));
    regEl.dispatchEvent(new Event("change", { bubbles: true }));
    regEl.dispatchEvent(new Event("blur", { bubbles: true }));

    const depot = $("#DepotId").data("kendoDropDownList");
    const dTextF = depot.options.dataTextField || "Text";
    const dValF = depot.options.dataValueField || "Value";
    const dItems = depot.dataSource.data().map((it) => ({
      text: String(it[dTextF] ?? "").trim(),
      val: String(it[dValF] ?? "").trim(),
    }));
    const norm = (s) => String(s || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
    let matchedDepot = null;
    for (const alias of cfg.districtAliases) {
      matchedDepot = dItems.find((it) => it.text.toUpperCase() === alias.toUpperCase());
      if (matchedDepot) break;
    }
    if (!matchedDepot) {
      for (const alias of cfg.districtAliases) {
        matchedDepot = dItems.find((it) => norm(it.text) === norm(alias));
        if (matchedDepot) break;
      }
    }
    if (!matchedDepot) {
      throw new Error(`District not found for aliases ${JSON.stringify(cfg.districtAliases)}`);
    }

    depot.value(String(matchedDepot.val));
    depot.trigger("change");
    $("#DepotId").trigger("change");
    const districtText = $("#DepotId").closest(".k-dropdown").find(".k-input").text().trim();

    $(".k-edit-form-container [data-val-date]").removeAttr("data-val-date");
    const svc = $("#ServiceTypeId").data("kendoDropDownList");
    if (svc) {
      svc.value(String(cfg.serviceTypeValue));
      svc.trigger("change");
      $("#ServiceTypeId").trigger("change");
    }

    const combo = $("#DeviceSrNo").data("kendoComboBox");
    const grid = $("#bus").data("kendoGrid") || $(".k-grid[data-role='grid']").first().data("kendoGrid");
    const model = grid && grid.editable && grid.editable.options ? grid.editable.options.model : null;
    if (model && typeof model.set === "function") {
      model.set("VehicleRegNo", cfg.vehicleReg);
      model.set("DepotId", Number(matchedDepot.val));
      model.set("ServiceTypeId", Number(cfg.serviceTypeValue));
      model.dirty = true;
    }
    const isValid = grid && grid.editable && grid.editable.validatable ? grid.editable.validatable.validate() : true;
    const errors = [];
    $(".k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation").each((_, el) => {
      const t = $(el).text().trim();
      if (t) errors.push(t);
    });

    return {
      ok:
        isValid &&
        errors.length === 0 &&
        $("#VehicleRegNo").val() === cfg.vehicleReg &&
        districtText.toUpperCase() === matchedDepot.text.toUpperCase() &&
        combo.text().trim() === cfg.imei &&
        (!cfg.devVal || String(combo.value()) === cfg.devVal),
      districtText,
      isValid,
      errors,
    };
  }, { ...vehicle, devVal });

  if (!result.ok) {
    throw new Error(`Vehicle form verification failed before submit: ${JSON.stringify(result)}`);
  }

  return result.districtText;
}

async function fillAndVerifyVehicleModal(page, vehicle) {
  const devVal = await openVehicleModalAndPrefill(page, vehicle.imei, vehicle);
  return finishAndVerifyVehicleModal(page, vehicle, devVal);
}

async function submitOpenModal(page) {
  let alertMessage = "";
  const isDevicePage = page.url().toLowerCase().includes("/devicemaster/");
  const dialogHandler = async (dialog) => {
    alertMessage = dialog.message();
    try {
      await dialog.accept();
    } catch {
      // Dialog may already be dismissed if page navigated or closed.
    }
  };
  page.on("dialog", dialogHandler);

  try {
    await page.evaluate(() => {
      const $ = window.jQuery;
      $(".k-edit-form-container [data-val-date]").removeAttr("data-val-date");
      $(".k-edit-form-container a.k-grid-update").prop("disabled", false).removeClass("k-state-disabled");
      const grid =
        $("#devicemasters_grid").data("kendoGrid") ||
        $("#bus").data("kendoGrid") ||
        $(".k-grid[data-role='grid']").first().data("kendoGrid");
      const model = grid && grid.editable && grid.editable.options ? grid.editable.options.model : null;
      if (model) {
        model.dirty = true;
      }
      window.__cgmSubmitState = { done: false, dataCode: null, errors: null, httpError: null };
      if (grid && grid.dataSource) {
        const ds = grid.dataSource;
        if (window.__cgmOnReqEnd && typeof ds.unbind === "function") ds.unbind("requestEnd", window.__cgmOnReqEnd);
        if (window.__cgmOnReqErr && typeof ds.unbind === "function") ds.unbind("error", window.__cgmOnReqErr);
        window.__cgmOnReqEnd = (e) => {
          if (!e || (e.type !== "create" && e.type !== "update")) return;
          if (typeof ds.unbind === "function") {
            ds.unbind("requestEnd", window.__cgmOnReqEnd);
            ds.unbind("error", window.__cgmOnReqErr);
          }
          const resp = e.response || {};
          const code = resp.Data && resp.Data.length ? resp.Data[0] : null;
          const hasErrObj =
            resp.Errors && (typeof resp.Errors !== "object" || Object.keys(resp.Errors).length > 0);
          window.__cgmSubmitState = {
            done: true,
            dataCode: code !== null && code !== undefined ? String(code) : null,
            errors: hasErrObj ? JSON.stringify(resp.Errors) : null,
            httpError: null,
          };
        };
        window.__cgmOnReqErr = (e) => {
          const xhr = (e && e.xhr) || {};
          if (typeof ds.unbind === "function") {
            ds.unbind("requestEnd", window.__cgmOnReqEnd);
            ds.unbind("error", window.__cgmOnReqErr);
          }
          window.__cgmSubmitState = {
            done: true,
            dataCode: null,
            errors: null,
            httpError: `HTTP ${xhr.status || "error"} ${e.errorThrown || ""}`,
          };
        };
        ds.bind("requestEnd", window.__cgmOnReqEnd);
        ds.bind("error", window.__cgmOnReqErr);
      }
    });

    await page.locator(".k-edit-form-container a.k-grid-update").click();

    let submitState = null;
    let closed = false;
    const deadline = Date.now() + 20000;
    while (Date.now() < deadline) {
      const snap = await page
        .evaluate(() => ({
          open: !!document.querySelector(".k-edit-form-container"),
          submitState: window.__cgmSubmitState || null,
        }))
        .catch(() => ({ open: false, submitState: null }));
      submitState = snap.submitState;
      closed = !snap.open;
      if (submitState?.done || closed || alertMessage) {
        if (!closed && alertMessage) {
          await page.waitForTimeout(100);
        }
        break;
      }
      await page.waitForTimeout(60);
    }
    if (!closed) {
      await page.waitForTimeout(150);
      submitState = await page.evaluate(() => window.__cgmSubmitState || null).catch(() => submitState);
      closed = await page
        .evaluate(() => !document.querySelector(".k-edit-form-container"))
        .catch(() => closed);
    }

    const code = submitState?.dataCode;
    const postUrl = page.url().toLowerCase();
    const redirectedToLogin =
      !postUrl.includes("/devicemaster/") &&
      !postUrl.includes("/vehiclemaster/") &&
      (postUrl.endsWith("vtmscgm.gujarat.gov.in/") || postUrl.includes("/login"));
    if (redirectedToLogin) {
      const err = new Error("Session expired during submit — please log in again.");
      err.code = "SESSION_EXPIRED";
      throw err;
    }
    if (submitState?.httpError || (submitState?.errors && submitState.errors !== "null")) {
      throw new Error(`Server error: ${submitState.httpError || submitState.errors}`);
    }
    if (isDevicePage) {
      if (code === "2" || /device already exists/i.test(alertMessage)) {
        const err = new Error(alertMessage || "Device already exists.");
        err.code = "ALREADY_EXISTS";
        throw err;
      }
      if (code === "5" || code === "3" || code === "0" || /sim no|could not|try again/i.test(alertMessage)) {
        throw new Error(alertMessage || `Device submission failed (code ${code})`);
      }
    } else {
      if (code === "2" || code === "4" || /already|mapped|used/i.test(alertMessage)) {
        const err = new Error(alertMessage || "Vehicle/Device already registered.");
        err.code = "ALREADY_REGISTERED";
        throw err;
      }
      if (code === "5" || code === "3" || code === "0" || /wrong|reason|try after/i.test(alertMessage)) {
        throw new Error(alertMessage || `Vehicle submission failed (code ${code})`);
      }
    }

    if (!closed && code !== "1") {
      const serverErrors = await page
        .evaluate(() => {
          const $ = window.jQuery;
          const msgs = [];
          $(
            ".k-edit-form-container .validation-summary-errors li, .k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation"
          ).each((_, el) => {
            const t = $(el).text().trim();
            if (t) msgs.push(t);
          });
          return msgs;
        })
        .catch(() => []);
      throw new Error(
        `Submit did not close modal. Alert="${alertMessage}", State=${JSON.stringify(submitState)}, Errors=${JSON.stringify(serverErrors)}`
      );
    }

    return alertMessage || "Submitted";
  } finally {
    page.off("dialog", dialogHandler);
  }
}

async function cancelOpenModal(page) {
  const cancelBtn = page.locator(".k-edit-form-container a.k-grid-cancel");
  if (await cancelBtn.isVisible().catch(() => false)) {
    await cancelBtn.click();
    await page.locator(".k-edit-form-container").waitFor({ state: "detached", timeout: 10000 }).catch(() => {});
  }
}

function sanitizeCsvCell(value) {
  let str = String(value ?? "");
  if (/^[=+\-@\t\r]/.test(str)) {
    str = "'" + str;
  }
  return `"${str.replace(/"/g, '""')}"`;
}

function appendCsv(filePath, headers, values) {
  if (!fs.existsSync(filePath)) {
    fs.writeFileSync(filePath, headers.map(sanitizeCsvCell).join(",") + "\n", "utf8");
  }
  fs.appendFileSync(filePath, values.map(sanitizeCsvCell).join(",") + "\n", "utf8");
}

module.exports = {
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
  sanitizeCsvCell,
  appendCsv,
};
