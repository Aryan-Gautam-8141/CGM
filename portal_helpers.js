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
  await page.goto(targetUrl, { waitUntil: "domcontentloaded", timeout: 60000 });

  const isAddButtonVisible = async () => {
    try {
      return await page.locator("a.k-grid-add").first().isVisible();
    } catch {
      return false;
    }
  };

  if (page.url().toLowerCase().includes(targetFragment) && (await isAddButtonVisible())) {
    return;
  }

  console.log("\n==========================================================");
  console.log("LOGIN / CAPTCHA REQUIRED");
  console.log("Please enter your credentials + CAPTCHA in the Chrome window");
  console.log("and click Login. Waiting automatically until logged in...");
  console.log("==========================================================\n");

  while (true) {
    await page.waitForTimeout(1500);
    const currentUrl = page.url().toLowerCase();

    if (currentUrl.includes(targetFragment) && (await isAddButtonVisible())) {
      break;
    }

    const isLoggedInMenuVisible = await page
      .locator('a[href*="DeviceMaster"], a[href*="VehicleMaster"], a[href*="Logout"], a[href*="LogOff"]')
      .first()
      .isVisible()
      .catch(() => false);

    if (isLoggedInMenuVisible && !currentUrl.includes(targetFragment)) {
      await page.goto(targetUrl, { waitUntil: "domcontentloaded", timeout: 60000 });
      if (await isAddButtonVisible()) {
        break;
      }
    }
  }

  console.log(`Login verified! Ready at ${targetUrl}`);
}

async function fillKendoTextbox(page, selector, value) {
  const input = page.locator(selector);
  await input.waitFor({ state: "visible", timeout: 15000 });
  await input.click();
  await input.fill(value);
  await input.evaluate((el, val) => {
    el.value = val;
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
    el.dispatchEvent(new Event("blur", { bubbles: true }));
  }, value);
}

async function selectKendoDropdown(page, inputSelector, optionText, expectedValue) {
  const inputId = inputSelector.replace(/^#/, "");
  const wrapper = page.locator(inputSelector).locator("xpath=ancestor::span[contains(@class,'k-dropdown')]");
  await wrapper.waitFor({ state: "visible", timeout: 15000 });
  await wrapper.click();

  const popup = page.locator(`#${inputId}_listbox`);
  await popup.waitFor({ state: "visible", timeout: 10000 });

  const escaped = optionText.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const item = popup.locator("li.k-item").filter({ hasText: new RegExp(`^\\s*${escaped}\\s*$`, "i") }).first();
  await item.scrollIntoViewIfNeeded();
  await item.click();

  const verification = await page.evaluate(
    ({ sel, expectedTxt, expectedVal }) => {
      const $el = window.jQuery(sel);
      const widget = $el.data("kendoDropDownList");
      const visibleText = $el.closest(".k-dropdown").find(".k-input").text().trim();
      const val = widget ? String(widget.value()) : String($el.val());
      return {
        visibleText,
        val,
        matches:
          visibleText.toLowerCase() === expectedTxt.toLowerCase() &&
          (expectedVal === undefined || val === String(expectedVal)),
      };
    },
    { sel: inputSelector, expectedTxt: optionText, expectedVal: expectedValue }
  );

  if (!verification.matches) {
    throw new Error(
      `Dropdown ${inputSelector} verification failed: visible="${verification.visibleText}", val="${verification.val}", expected="${optionText}" (${expectedValue})`
    );
  }
  return verification;
}

/**
 * Selects a Kendo DropDownList option by matching candidate aliases against the
 * live DataSource items (used for District Name #DepotId).
 */
async function selectKendoDropdownByAliases(page, inputSelector, aliases) {
  const match = await page.evaluate(
    ({ sel, candidates }) => {
      const normalize = (s) => String(s || "").toUpperCase().replace(/[^A-Z0-9]/g, "");
      const $el = window.jQuery(sel);
      const widget = $el.data("kendoDropDownList");
      if (!widget) {
        return { error: `kendoDropDownList not initialized on ${sel}` };
      }
      const textField = widget.options.dataTextField || "Text";
      const valueField = widget.options.dataValueField || "Value";
      const items = widget.dataSource.data().map((item, idx) => ({
        idx,
        text: String(item[textField] ?? "").trim(),
        value: String(item[valueField] ?? "").trim(),
      }));

      // 1. Exact case-insensitive match
      for (const alias of candidates) {
        const found = items.find((it) => it.text.toUpperCase() === alias.toUpperCase());
        if (found) return { found };
      }

      // 2. Normalized alphanumeric match (handles spaces/underscores like DEVBHUMI DWARKA vs DEVBHUMIDWARKA)
      for (const alias of candidates) {
        const normAlias = normalize(alias);
        const found = items.find((it) => normalize(it.text) === normAlias);
        if (found) return { found };
      }

      return { error: `No dropdown match for aliases ${JSON.stringify(candidates)}`, sampleCount: items.length };
    },
    { sel: inputSelector, candidates: aliases }
  );

  if (match.error || !match.found) {
    throw new Error(`Dropdown ${inputSelector}: ${match.error || "Option not found"}`);
  }

  return selectKendoDropdown(page, inputSelector, match.found.text, match.found.value);
}

/**
 * Selects an item in a Kendo ComboBox (used for Vehicle Master Device Id #DeviceSrNo)
 * by exact visible text (IMEI). Refreshes the DataSource once if needed.
 */
async function selectKendoComboBoxByText(page, inputSelector, targetText) {
  const inputId = inputSelector.replace(/^#/, "");

  // Wait briefly for initial DataSource read, and force one fresh read if targetText isn't present yet.
  const lookup = await page.evaluate(
    async ({ sel, target }) => {
      const $el = window.jQuery(sel);
      const combo = $el.data("kendoComboBox");
      if (!combo) {
        return { error: `kendoComboBox not initialized on ${sel}` };
      }
      const textField = combo.options.dataTextField || "Text";
      const valueField = combo.options.dataValueField || "Value";

      const findMatch = () => {
        const data = combo.dataSource.data();
        for (let i = 0; i < data.length; i++) {
          const itemText = String(data[i][textField] ?? "").trim();
          const itemVal = String(data[i][valueField] ?? "").trim();
          if (itemText === target) {
            return { idx: i, text: itemText, value: itemVal, total: data.length };
          }
        }
        return null;
      };

      let match = findMatch();
      if (!match) {
        await combo.dataSource.read();
        match = findMatch();
      }

      if (!match) {
        return {
          notFound: true,
          availableCount: combo.dataSource.data().length,
        };
      }

      combo.select(match.idx);
      combo.trigger("change");
      $el.trigger("change");

      const visibleInput = window.jQuery(`input[name="${combo.element.attr("name")}_input"]`);
      visibleInput.val(match.text).trigger("change").trigger("blur");

      return {
        selectedText: combo.text().trim(),
        selectedValue: String(combo.value() ?? "").trim(),
        visibleInputVal: visibleInput.val().trim(),
        expectedValue: match.value,
      };
    },
    { sel: inputSelector, target: targetText }
  );

  if (lookup.notFound) {
    const err = new Error(
      `Vehicle is already registered — IMEI "${targetText}" is already assigned to another vehicle (not in ${lookup.availableCount} unassigned Device Id options). Stopped filling details.`
    );
    err.code = "ALREADY_REGISTERED";
    throw err;
  }
  if (lookup.error) {
    throw new Error(lookup.error);
  }

  if (
    lookup.selectedText !== targetText ||
    lookup.visibleInputVal !== targetText ||
    !lookup.selectedValue ||
    lookup.selectedValue !== lookup.expectedValue
  ) {
    throw new Error(`ComboBox #${inputId} verification failed: ${JSON.stringify(lookup)}`);
  }

  return lookup;
}

/**
 * Sets a Kendo DatePicker (where typing is blocked via onkeydown="return false;")
 * and verifies both the input string (dd/MM/yyyy) and Kendo widget Date value.
 */
async function setKendoDatePicker(page, inputSelector, dateParts, expectedDDMMYYYY) {
  const result = await page.evaluate(
    ({ sel, parts, expected }) => {
      const $el = window.jQuery(sel);
      const picker = $el.data("kendoDatePicker");
      if (!picker) {
        return { error: `kendoDatePicker not initialized on ${sel}` };
      }
      const dt = new Date(parts.year, parts.month - 1, parts.day);
      picker.value(dt);
      picker.trigger("change");
      $el.trigger("change").trigger("blur");

      const actualVal = String($el.val() ?? "").trim();
      const widgetDate = picker.value();
      const matchesWidget =
        widgetDate instanceof Date &&
        widgetDate.getFullYear() === parts.year &&
        widgetDate.getMonth() + 1 === parts.month &&
        widgetDate.getDate() === parts.day;

      return {
        actualVal,
        matchesWidget,
        matches: actualVal === expected && matchesWidget,
      };
    },
    { sel: inputSelector, parts: dateParts, expected: expectedDDMMYYYY }
  );

  if (result.error || !result.matches) {
    throw new Error(`DatePicker ${inputSelector} verification failed: ${JSON.stringify(result)}, expected="${expectedDDMMYYYY}"`);
  }
  return result;
}

async function runModalValidationCheck(page) {
  return page.evaluate(() => {
    const $ = window.jQuery;
    const grid = $(".k-grid[data-role='grid']").first().data("kendoGrid");
    let isValid = true;
    if (grid && grid.editable && grid.editable.validatable) {
      isValid = grid.editable.validatable.validate();
    } else {
      const validator = $(".k-edit-form-container").data("kendoValidator");
      if (validator) {
        isValid = validator.validate();
      }
    }
    const errors = [];
    $(".k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation").each((_, el) => {
      const t = $(el).text().trim();
      if (t) errors.push(t);
    });
    return { isValid, errors };
  });
}

async function fillAndVerifyDeviceModal(page, device) {
  if (!page.url().toLowerCase().includes("/devicemaster/viewdevicelist")) {
    await page.goto(DEVICE_MASTER_URL, { waitUntil: "domcontentloaded", timeout: 60000 });
  }

  const addButton = page.locator("a.k-grid-add").first();
  await addButton.waitFor({ state: "visible", timeout: 15000 });
  await addButton.click();

  await page.locator(".k-window-title", { hasText: "Add device" }).waitFor({ state: "visible", timeout: 15000 });
  await page.locator("#Device_Id").waitFor({ state: "visible", timeout: 15000 });

  await fillKendoTextbox(page, "#Device_Id", device.imei);
  await fillKendoTextbox(page, "#Iccid", device.iccid);
  await selectKendoDropdown(page, "#ModelId", device.modelName, device.modelValue);
  await selectKendoDropdown(page, "#Type", device.typeName, device.typeValue);
  await fillKendoTextbox(page, "#SerialNo", "");
  await fillKendoTextbox(page, "#IPAddress", device.imei);
  await fillKendoTextbox(page, "#DeviceSIMNumber", device.esim1Number);
  await selectKendoDropdown(page, "#ServiceProviderId", device.esim1ProviderName, device.esim1ProviderValue);
  await fillKendoTextbox(page, "#DeviceSIMNumber1", device.esim2Number);
  await selectKendoDropdown(page, "#ServiceProviderId1", device.esim2ProviderName, device.esim2ProviderValue);

  const check = await page.evaluate(() => {
    const $ = window.jQuery;
    const readDrop = (sel) => ({
      text: $(sel).closest(".k-dropdown").find(".k-input").text().trim(),
      val: String($(sel).data("kendoDropDownList")?.value() ?? $(sel).val()),
    });
    return {
      deviceId: $("#Device_Id").val(),
      iccid: $("#Iccid").val(),
      model: readDrop("#ModelId"),
      type: readDrop("#Type"),
      serialNo: $("#SerialNo").val(),
      imeiNo: $("#IPAddress").val(),
      esim1: $("#DeviceSIMNumber").val(),
      provider1: readDrop("#ServiceProviderId"),
      esim2: $("#DeviceSIMNumber1").val(),
      provider2: readDrop("#ServiceProviderId1"),
    };
  });

  const validation = await runModalValidationCheck(page);

  if (
    check.deviceId !== device.imei ||
    check.iccid !== device.iccid ||
    check.serialNo !== "" ||
    check.imeiNo !== device.imei ||
    check.esim1 !== device.esim1Number ||
    check.esim2 !== device.esim2Number ||
    check.model.val !== device.modelValue ||
    check.type.val !== device.typeValue ||
    check.provider1.val !== device.esim1ProviderValue ||
    check.provider2.val !== device.esim2ProviderValue ||
    !validation.isValid ||
    validation.errors.length > 0
  ) {
    throw new Error(`Device form verification failed before submit: ${JSON.stringify({ check, validation })}`);
  }
}

async function fillAndVerifyVehicleModal(page, vehicle) {
  if (!page.url().toLowerCase().includes("/vehiclemaster/viewvehiclemasterlist")) {
    await page.goto(VEHICLE_MASTER_URL, { waitUntil: "domcontentloaded", timeout: 60000 });
  }

  const addButton = page.locator("a.k-grid-add").first();
  await addButton.waitFor({ state: "visible", timeout: 15000 });
  await addButton.click();

  await page.locator(".k-window-title", { hasText: "Add Vehicle" }).waitFor({ state: "visible", timeout: 15000 });
  await page.locator("#DeviceSrNo").waitFor({ state: "attached", timeout: 15000 });

  // Check Device Id (IMEI) availability FIRST: if already assigned, stop before filling any fields.
  await selectKendoComboBoxByText(page, "#DeviceSrNo", vehicle.imei);
  await fillKendoTextbox(page, "#VehicleRegNo", vehicle.vehicleReg);
  await selectKendoDropdown(page, "#BusTypeID", vehicle.vehicleTypeName, vehicle.vehicleTypeValue);
  await selectKendoDropdown(page, "#MakerId", vehicle.makerName, vehicle.makerValue);
  await selectKendoDropdown(page, "#Fule_type_id", vehicle.fuelTypeName, vehicle.fuelTypeValue);
  const districtSelected = await selectKendoDropdownByAliases(page, "#DepotId", vehicle.districtAliases);
  await setKendoDatePicker(page, "#InstallDate", vehicle.installParts, vehicle.installDate);
  await setKendoDatePicker(page, "#WarrantyEndDate", vehicle.warrantyParts, vehicle.warrantyEndDate);
  await selectKendoDropdown(page, "#ServiceTypeId", vehicle.serviceTypeName, vehicle.serviceTypeValue);

  const check = await page.evaluate(() => {
    const $ = window.jQuery;
    const readDrop = (sel) => ({
      text: $(sel).closest(".k-dropdown").find(".k-input").text().trim(),
      val: String($(sel).data("kendoDropDownList")?.value() ?? $(sel).val()),
    });
    const combo = $("#DeviceSrNo").data("kendoComboBox");
    return {
      vehicleReg: $("#VehicleRegNo").val(),
      vehicleType: readDrop("#BusTypeID"),
      deviceText: combo ? combo.text().trim() : "",
      deviceVal: combo ? String(combo.value() ?? "").trim() : "",
      maker: readDrop("#MakerId"),
      fuelType: readDrop("#Fule_type_id"),
      district: readDrop("#DepotId"),
      installDate: $("#InstallDate").val(),
      warrantyEndDate: $("#WarrantyEndDate").val(),
      serviceType: readDrop("#ServiceTypeId"),
    };
  });

  const validation = await runModalValidationCheck(page);

  if (
    check.vehicleReg !== vehicle.vehicleReg ||
    check.vehicleType.val !== vehicle.vehicleTypeValue ||
    check.deviceText !== vehicle.imei ||
    !check.deviceVal ||
    check.maker.val !== vehicle.makerValue ||
    check.fuelType.val !== vehicle.fuelTypeValue ||
    check.district.val !== districtSelected.val ||
    check.installDate !== vehicle.installDate ||
    check.warrantyEndDate !== vehicle.warrantyEndDate ||
    check.serviceType.val !== vehicle.serviceTypeValue ||
    !validation.isValid ||
    validation.errors.length > 0
  ) {
    throw new Error(`Vehicle form verification failed before submit: ${JSON.stringify({ check, validation })}`);
  }

  return districtSelected.visibleText;
}

async function submitOpenModal(page) {
  let alertMessage = "";
  const dialogHandler = async (dialog) => {
    alertMessage = dialog.message();
    await dialog.accept();
  };
  page.on("dialog", dialogHandler);

  try {
    await page.locator(".k-edit-form-container a.k-grid-update").click();

    const modal = page.locator(".k-edit-form-container");
    const closed = await modal
      .waitFor({ state: "detached", timeout: 20000 })
      .then(() => true)
      .catch(() => false);

    if (!closed) {
      const serverErrors = await page.evaluate(() => {
        const $ = window.jQuery;
        const msgs = [];
        $(
          ".k-edit-form-container .validation-summary-errors li, .k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation"
        ).each((_, el) => {
          const t = $(el).text().trim();
          if (t) msgs.push(t);
        });
        return msgs;
      });
      throw new Error(
        `Submit did not close modal. Alert="${alertMessage}", Errors=${JSON.stringify(serverErrors)}`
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

function appendCsv(filePath, headers, values) {
  if (!fs.existsSync(filePath)) {
    fs.writeFileSync(filePath, headers.join(",") + "\n", "utf8");
  }
  const safe = (v) => `"${String(v ?? "").replace(/"/g, '""')}"`;
  fs.appendFileSync(filePath, values.map(safe).join(",") + "\n", "utf8");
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
  fillAndVerifyVehicleModal,
  submitOpenModal,
  cancelOpenModal,
  appendCsv,
};
