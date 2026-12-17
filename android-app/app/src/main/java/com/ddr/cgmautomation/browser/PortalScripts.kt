package com.ddr.cgmautomation.browser

import com.ddr.cgmautomation.model.DeviceEntry
import com.ddr.cgmautomation.model.InstallWarrantyDates
import com.ddr.cgmautomation.model.VehicleEntry
import org.json.JSONArray
import org.json.JSONObject

object PortalScripts {
    const val BASE_URL = "https://vtmscgm.gujarat.gov.in/"
    const val DEVICE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/ViewDeviceList"
    const val VEHICLE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/ViewVehicleMasterList"

    fun checkPageStateJs(): String = """
        (function() {
            var url = (window.location.href || '').toLowerCase();
            var hasLogin = !!document.querySelector('input[type="password"], #CaptchaInputText, img[src*="Captcha"]');
            var hasAddBtn = !!document.querySelector('a.k-grid-add');
            var hasModal = !!document.querySelector('.k-edit-form-container');
            var hasLoggedInMenu = !!document.querySelector('a[href*="DeviceMaster"], a[href*="VehicleMaster"], a[href*="Logout"], a[href*="LogOff"]');
            return JSON.stringify({
                url: url,
                hasLogin: hasLogin,
                hasAddBtn: hasAddBtn,
                hasModal: hasModal,
                hasLoggedInMenu: hasLoggedInMenu
            });
        })();
    """.trimIndent()

    fun clickAddNewButtonJs(skipManualHook: Boolean = true): String = """
        (function() {
            window.__cgmSkipManualHook = $skipManualHook;
            var $ = window.jQuery;
            var oldCancel = document.querySelector('.k-edit-form-container a.k-grid-cancel');
            if (oldCancel) oldCancel.click();
            var grid = $ ? $('.k-grid[data-role="grid"]').first().data('kendoGrid') : null;
            if (grid) {
                grid.addRow();
                return JSON.stringify({ ok: true });
            }
            var btn = document.querySelector('a.k-grid-add');
            if (!btn) return JSON.stringify({ ok: false, error: 'Add button not found' });
            btn.click();
            return JSON.stringify({ ok: true });
        })();
    """.trimIndent()

    fun keepSessionAliveJs(): String = """
        (function() {
            try {
                if (document.querySelector('a[href*="DeviceMaster"], a[href*="VehicleMaster"], a[href*="Logout"], a[href*="LogOff"]')) {
                    fetch('/DeviceMaster/ViewDeviceList', { method: 'GET', credentials: 'same-origin', cache: 'no-store' }).catch(function(){});
                }
            } catch (e) {}
        })();
    """.trimIndent()

    fun checkDeviceModalReadyJs(): String = """
        (function() {
            var $ = window.jQuery;
            if (!$) return JSON.stringify({ ready: false });
            var modal = $('.k-edit-form-container');
            var el = $('#Device_Id');
            var m = $('#ModelId').data('kendoDropDownList');
            var t = $('#Type').data('kendoDropDownList');
            var sp1 = $('#ServiceProviderId').data('kendoDropDownList');
            var sp2 = $('#ServiceProviderId1').data('kendoDropDownList');
            var ready = modal.length > 0 && modal.is(':visible') &&
                el.length > 0 && el.is(':visible') &&
                $('#Iccid').length > 0 && $('#IPAddress').length > 0 &&
                $('#DeviceSIMNumber').length > 0 && $('#DeviceSIMNumber1').length > 0 &&
                !!m && !!t && !!sp1 && !!sp2 &&
                m.dataSource.data().length > 0 &&
                sp1.dataSource.data().length > 0 &&
                sp2.dataSource.data().length > 0;
            return JSON.stringify({ ready: ready });
        })();
    """.trimIndent()

    fun fillDeviceModalJs(device: DeviceEntry): String {
        val payload = JSONObject().apply {
            put("imei", device.imei)
            put("iccid", device.iccid)
            put("modelValue", device.modelValue)
            put("typeValue", device.typeValue)
            put("esim1Number", device.esim1Number)
            put("esim1ProviderValue", device.esim1ProviderValue)
            put("esim2Number", device.esim2Number)
            put("esim2ProviderValue", device.esim2ProviderValue)
        }.toString()

        return """
            (function() {
                try {
                    var cfg = $payload;
                    var $ = window.jQuery;
                    if (!$ || !$('#Device_Id').length || !$('#ModelId').data('kendoDropDownList') ||
                        !$('#Type').data('kendoDropDownList') || !$('#ServiceProviderId').data('kendoDropDownList') ||
                        !$('#ServiceProviderId1').data('kendoDropDownList')) {
                        return JSON.stringify({ ok: false, retry: true });
                    }
                    function setText(sel, val) {
                        var el = document.querySelector(sel);
                        if (!el) return false;
                        el.value = val;
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true }));
                        el.dispatchEvent(new Event('blur', { bubbles: true }));
                        return true;
                    }
                    function setDrop(sel, val) {
                        var dd = $(sel).data('kendoDropDownList');
                        if (!dd) return false;
                        dd.value(String(val));
                        dd.trigger('change');
                        $(sel).trigger('change');
                        return true;
                    }
                    setText('#Device_Id', cfg.imei);
                    setText('#Iccid', cfg.iccid);
                    setDrop('#ModelId', cfg.modelValue);
                    setDrop('#Type', cfg.typeValue);
                    setText('#SerialNo', '');
                    setText('#IPAddress', cfg.imei);
                    setText('#DeviceSIMNumber', cfg.esim1Number);
                    setDrop('#ServiceProviderId', cfg.esim1ProviderValue);
                    setText('#DeviceSIMNumber1', cfg.esim2Number);
                    setDrop('#ServiceProviderId1', cfg.esim2ProviderValue);

                    var grid = $('.k-grid[data-role="grid"]').first().data('kendoGrid');
                    var model = (grid && grid.editable && grid.editable.options) ? grid.editable.options.model : null;
                    if (model && typeof model.set === 'function') {
                        model.set('Device_Id', cfg.imei);
                        model.set('Iccid', cfg.iccid);
                        model.set('ModelId', Number(cfg.modelValue));
                        model.set('Type', cfg.typeValue);
                        model.set('SerialNo', '');
                        model.set('IPAddress', cfg.imei);
                        model.set('DeviceSIMNumber', cfg.esim1Number);
                        model.set('ServiceProviderId', Number(cfg.esim1ProviderValue));
                        model.set('DeviceSIMNumber1', cfg.esim2Number);
                        model.set('ServiceProviderId1', Number(cfg.esim2ProviderValue));
                    }
                    var valid = (grid && grid.editable && grid.editable.validatable)
                        ? grid.editable.validatable.validate() : true;
                    var errs = [];
                    $('.k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation').each(function(_, el) {
                        var t = $(el).text().trim();
                        if (t) errs.push(t);
                    });
                    var ok = !!valid && errs.length === 0 && $('#Device_Id').val() === cfg.imei &&
                        $('#Iccid').val() === cfg.iccid &&
                        $('#IPAddress').val() === cfg.imei &&
                        $('#DeviceSIMNumber').val() === cfg.esim1Number &&
                        $('#DeviceSIMNumber1').val() === cfg.esim2Number &&
                        String($('#ServiceProviderId').data('kendoDropDownList').value()) === cfg.esim1ProviderValue &&
                        String($('#ServiceProviderId1').data('kendoDropDownList').value()) === cfg.esim2ProviderValue;
                    return JSON.stringify({
                        ok: ok,
                        valid: valid,
                        error: ok ? '' : (errs.join('; ') || 'Device validation failed')
                    });
                } catch (e) {
                    return JSON.stringify({ ok: false, error: e.message || String(e) });
                }
            })();
        """.trimIndent()
    }

    fun checkVehicleModalReadyJs(): String = """
        (function() {
            var $ = window.jQuery;
            if (!$) return JSON.stringify({ ready: false });
            var reg = $('#VehicleRegNo');
            var combo = $('#DeviceSrNo').data('kendoComboBox');
            var depot = $('#DepotId').data('kendoDropDownList');
            if (combo && combo.dataSource.data().length === 0 && !window.__cgmComboReadStarted) {
                window.__cgmComboReadStarted = true;
                window.__cgmComboReadDone = false;
                combo.dataSource.one('requestEnd', function() {
                    window.__cgmComboReadDone = true;
                });
                combo.dataSource.read();
            }
            var comboReady = !!combo && (combo.dataSource.data().length > 0 || window.__cgmComboReadDone === true || combo.dataSource._total !== undefined);
            var ready = reg.length > 0 && reg.is(':visible') && comboReady && !!depot &&
                !!$('#BusTypeID').data('kendoDropDownList') &&
                !!$('#MakerId').data('kendoDropDownList') &&
                !!$('#Fule_type_id').data('kendoDropDownList') &&
                !!$('#ServiceTypeId').data('kendoDropDownList') &&
                !!$('#InstallDate').data('kendoDatePicker') &&
                !!$('#WarrantyEndDate').data('kendoDatePicker') &&
                depot.dataSource.data().length > 0;
            return JSON.stringify({ ready: ready });
        })();
    """.trimIndent()

    fun checkAndFillVehicleModalJs(vehicle: VehicleEntry): String {
        val aliasesArr = JSONArray(vehicle.districtAliases)
        val payload = JSONObject().apply {
            put("vehicleReg", vehicle.vehicleReg)
            put("imei", vehicle.imei)
            put("vehicleTypeValue", vehicle.vehicleTypeValue)
            put("makerValue", vehicle.makerValue)
            put("fuelTypeValue", vehicle.fuelTypeValue)
            put("serviceTypeValue", vehicle.serviceTypeValue)
            put("districtAliases", aliasesArr)
            put("installDate", vehicle.installDate)
            put("installYear", vehicle.installParts.year)
            put("installMonth", vehicle.installParts.month)
            put("installDay", vehicle.installParts.day)
            put("warrantyEndDate", vehicle.warrantyEndDate)
            put("warrantyYear", vehicle.warrantyParts.year)
            put("warrantyMonth", vehicle.warrantyParts.month)
            put("warrantyDay", vehicle.warrantyParts.day)
        }.toString()

        return """
            (function() {
                try {
                    window.__cgmComboReadStarted = false;
                    window.__cgmComboReadDone = false;
                    var cfg = $payload;
                    var $ = window.jQuery;
                    var combo = $ ? $('#DeviceSrNo').data('kendoComboBox') : null;
                    if (!combo || !$('#BusTypeID').data('kendoDropDownList') || !$('#DepotId').data('kendoDropDownList')) {
                        return JSON.stringify({ ok: false, retry: true });
                    }
                    var textField = combo.options.dataTextField || 'Text';
                    var valueField = combo.options.dataValueField || 'Value';
                    var items = combo.dataSource.data();
                    var foundIdx = -1;
                    var foundVal = '';
                    for (var i = 0; i < items.length; i++) {
                        if (String(items[i][textField] || '').trim() === cfg.imei) {
                            foundIdx = i;
                            foundVal = String(items[i][valueField] || '').trim();
                            break;
                        }
                    }
                    if (foundIdx < 0) {
                        var cancelBtn = document.querySelector('.k-edit-form-container a.k-grid-cancel');
                        if (cancelBtn) cancelBtn.click();
                        return JSON.stringify({
                            ok: false,
                            alreadyRegistered: true,
                            availableCount: items.length
                        });
                    }

                    // Device is unassigned -> proceed filling Vehicle Master fields
                    combo.select(foundIdx);
                    combo.trigger('change');
                    $('#DeviceSrNo').trigger('change');
                    $('input[name="' + combo.element.attr('name') + '_input"]').val(cfg.imei).trigger('change').trigger('blur');

                    var regEl = document.querySelector('#VehicleRegNo');
                    regEl.value = cfg.vehicleReg;
                    regEl.dispatchEvent(new Event('input', { bubbles: true }));
                    regEl.dispatchEvent(new Event('change', { bubbles: true }));
                    regEl.dispatchEvent(new Event('blur', { bubbles: true }));

                    function setDrop(sel, val) {
                        var dd = $(sel).data('kendoDropDownList');
                        if (!dd) throw new Error('Missing dropdown ' + sel);
                        dd.value(String(val));
                        dd.trigger('change');
                        $(sel).trigger('change');
                    }
                    setDrop('#BusTypeID', cfg.vehicleTypeValue);
                    setDrop('#MakerId', cfg.makerValue);
                    setDrop('#Fule_type_id', cfg.fuelTypeValue);
                    setDrop('#ServiceTypeId', cfg.serviceTypeValue);

                    // Resolve District (#DepotId) using aliases
                    var depot = $('#DepotId').data('kendoDropDownList');
                    var dTextF = depot.options.dataTextField || 'Text';
                    var dValF = depot.options.dataValueField || 'Value';
                    var dItems = depot.dataSource.data();
                    var norm = function(s) { return String(s || '').toUpperCase().replace(/[^A-Z0-9]/g, ''); };
                    var matchedDepot = null;
                    for (var a = 0; a < cfg.districtAliases.length && !matchedDepot; a++) {
                        var target = cfg.districtAliases[a].toUpperCase();
                        for (var j = 0; j < dItems.length; j++) {
                            if (String(dItems[j][dTextF] || '').trim().toUpperCase() === target) {
                                matchedDepot = { val: String(dItems[j][dValF]), text: String(dItems[j][dTextF]).trim() };
                                break;
                            }
                        }
                    }
                    for (var a2 = 0; a2 < cfg.districtAliases.length && !matchedDepot; a2++) {
                        var nTarget = norm(cfg.districtAliases[a2]);
                        for (var j2 = 0; j2 < dItems.length; j2++) {
                            if (norm(dItems[j2][dTextF]) === nTarget) {
                                matchedDepot = { val: String(dItems[j2][dValF]), text: String(dItems[j2][dTextF]).trim() };
                                break;
                            }
                        }
                    }
                    if (!matchedDepot) {
                        throw new Error('District not found in dropdown for aliases ' + JSON.stringify(cfg.districtAliases));
                    }
                    setDrop('#DepotId', matchedDepot.val);

                    $('#InstallDate, #WarrantyEndDate').removeAttr('data-val-date');
                    function setDate(sel, dt, expectedStr) {
                        var picker = $(sel).data('kendoDatePicker');
                        if (!picker) throw new Error('Missing datepicker ' + sel);
                        picker.value(dt);
                        picker.trigger('change');
                        $(sel).trigger('change').trigger('blur');
                        if (String($(sel).val() || '').trim() !== expectedStr) {
                            throw new Error('Date mismatch on ' + sel + ': ' + $(sel).val());
                        }
                    }
                    var installDt = new Date(cfg.installYear, cfg.installMonth - 1, cfg.installDay);
                    var warrantyDt = new Date(cfg.warrantyYear, cfg.warrantyMonth - 1, cfg.warrantyDay);
                    setDate('#InstallDate', installDt, cfg.installDate);
                    setDate('#WarrantyEndDate', warrantyDt, cfg.warrantyEndDate);

                    var grid = $('.k-grid[data-role="grid"]').first().data('kendoGrid');
                    var model = (grid && grid.editable && grid.editable.options) ? grid.editable.options.model : null;
                    if (model && typeof model.set === 'function') {
                        model.set('VehicleRegNo', cfg.vehicleReg);
                        model.set('BusTypeID', Number(cfg.vehicleTypeValue));
                        model.set('DeviceSrNo', Number(foundVal));
                        model.set('MakerId', Number(cfg.makerValue));
                        model.set('Fule_type_id', Number(cfg.fuelTypeValue));
                        model.set('DepotId', Number(matchedDepot.val));
                        model.set('InstallDate', installDt);
                        model.set('WarrantyEndDate', warrantyDt);
                        model.set('ServiceTypeId', Number(cfg.serviceTypeValue));
                    }
                    var valid = (grid && grid.editable && grid.editable.validatable)
                        ? grid.editable.validatable.validate() : true;
                    var errs = [];
                    $('.k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation').each(function(_, el) {
                        var t = $(el).text().trim();
                        if (t) errs.push(t);
                    });
                    var ok = !!valid && errs.length === 0 && $('#VehicleRegNo').val() === cfg.vehicleReg &&
                        String(combo.value()) === foundVal;

                    return JSON.stringify({
                        ok: ok,
                        district: matchedDepot.text,
                        valid: valid,
                        error: ok ? '' : (errs.join('; ') || 'Vehicle validation failed')
                    });
                } catch (e) {
                    return JSON.stringify({ ok: false, error: e.message || String(e) });
                }
            })();
        """.trimIndent()
    }

    fun installManualAutoDefaultsHookJs(dates: InstallWarrantyDates): String {
        val cfg = JSONObject().apply {
            put("installDate", dates.installDate)
            put("installYear", dates.installParts.year)
            put("installMonth", dates.installParts.month)
            put("installDay", dates.installParts.day)
            put("warrantyEndDate", dates.warrantyEndDate)
            put("warrantyYear", dates.warrantyParts.year)
            put("warrantyMonth", dates.warrantyParts.month)
            put("warrantyDay", dates.warrantyParts.day)
        }.toString()

        return """
            (function() {
                if (window.__cgmDefaultsHookInstalled) return;
                window.__cgmDefaultsHookInstalled = true;
                var dCfg = $cfg;

                function tryPrefillStaticModal() {
                    if (window.__cgmSkipManualHook) return;
                    var $ = window.jQuery;
                    if (!$) return;
                    var modal = document.querySelector('.k-edit-form-container');
                    if (!modal || modal.dataset.cgmPrefilled === '1') return;

                    var setDrop = function(sel, val) {
                        var dd = $(sel).data('kendoDropDownList');
                        if (!dd) return false;
                        dd.value(String(val));
                        dd.trigger('change');
                        $(sel).trigger('change');
                        return true;
                    };
                    var setDate = function(sel, y, m, d) {
                        var picker = $(sel).data('kendoDatePicker');
                        if (!picker) return false;
                        picker.value(new Date(y, m - 1, d));
                        picker.trigger('change');
                        $(sel).trigger('change').trigger('blur');
                        return true;
                    };

                    if ($('#Device_Id').length && $('#ModelId').data('kendoDropDownList') && $('#Type').data('kendoDropDownList')) {
                        setDrop('#ModelId', '102');
                        setDrop('#Type', '3');
                        var s = document.querySelector('#SerialNo');
                        if (s) {
                            s.value = '';
                            s.dispatchEvent(new Event('change', { bubbles: true }));
                        }
                        modal.dataset.cgmPrefilled = '1';
                    } else if ($('#VehicleRegNo').length && $('#BusTypeID').data('kendoDropDownList') && $('#InstallDate').data('kendoDatePicker')) {
                        setDrop('#BusTypeID', '36');
                        setDrop('#MakerId', '46');
                        setDrop('#Fule_type_id', '8');
                        setDrop('#ServiceTypeId', '1');
                    var grid = $('.k-grid[data-role="grid"]').first().data('kendoGrid');
                    var model = (grid && grid.editable && grid.editable.options) ? grid.editable.options.model : null;
                    if (model && typeof model.set === 'function') {
                        model.set('DeviceSrNo', Number(foundVal));
                        model.set('BusTypeID', 36);
                        model.set('MakerId', 46);
                        model.set('Fule_type_id', 8);
                        model.set('ServiceTypeId', 1);
                    }
                        setDate('#InstallDate', dCfg.installYear, dCfg.installMonth, dCfg.installDay);
                        setDate('#WarrantyEndDate', dCfg.warrantyYear, dCfg.warrantyMonth, dCfg.warrantyDay);
                        modal.dataset.cgmPrefilled = '1';
                    }
                }

                var observer = new MutationObserver(function() {
                    setTimeout(tryPrefillStaticModal, 60);
                });
                observer.observe(document.body, { childList: true, subtree: true });
                tryPrefillStaticModal();
            })();
        """.trimIndent()
    }

    fun checkImeiAndPrefillVehicleJs(imei: String, dates: InstallWarrantyDates): String {
        val payload = JSONObject().apply {
            put("imei", imei)
            put("installDate", dates.installDate)
            put("installYear", dates.installParts.year)
            put("installMonth", dates.installParts.month)
            put("installDay", dates.installParts.day)
            put("warrantyEndDate", dates.warrantyEndDate)
            put("warrantyYear", dates.warrantyParts.year)
            put("warrantyMonth", dates.warrantyParts.month)
            put("warrantyDay", dates.warrantyParts.day)
        }.toString()

        return """
            (function() {
                try {
                    window.__cgmComboReadStarted = false;
                    window.__cgmComboReadDone = false;
                    var cfg = $payload;
                    var $ = window.jQuery;
                    var combo = $ ? $('#DeviceSrNo').data('kendoComboBox') : null;
                    if (!combo || !$('#BusTypeID').data('kendoDropDownList') || !$('#ServiceTypeId').data('kendoDropDownList')) {
                        return JSON.stringify({ ok: false, retry: true });
                    }
                    var textField = combo.options.dataTextField || 'Text';
                    var valueField = combo.options.dataValueField || 'Value';
                    var items = combo.dataSource.data();
                    var foundIdx = -1;
                    var foundVal = '';
                    for (var i = 0; i < items.length; i++) {
                        if (String(items[i][textField] || '').trim() === cfg.imei) {
                            foundIdx = i;
                            foundVal = String(items[i][valueField] || '').trim();
                            break;
                        }
                    }
                    if (foundIdx < 0) {
                        var cancelBtn = document.querySelector('.k-edit-form-container a.k-grid-cancel');
                        if (cancelBtn) cancelBtn.click();
                        return JSON.stringify({ ok: false, alreadyRegistered: true, availableCount: items.length });
                    }

                    combo.select(foundIdx);
                    combo.trigger('change');
                    $('#DeviceSrNo').trigger('change');
                    $('input[name="' + combo.element.attr('name') + '_input"]').val(cfg.imei).trigger('change').trigger('blur');

                    function setDrop(sel, val) {
                        var dd = $(sel).data('kendoDropDownList');
                        if (!dd) throw new Error('Missing dropdown ' + sel);
                        dd.value(String(val));
                        dd.trigger('change');
                        $(sel).trigger('change');
                    }
                    setDrop('#BusTypeID', '36');
                    setDrop('#MakerId', '46');
                    setDrop('#Fule_type_id', '8');
                    setDrop('#ServiceTypeId', '1');
                    $('#InstallDate, #WarrantyEndDate').removeAttr('data-val-date');
                    function setDate(sel, dt, expectedStr) {
                        var picker = $(sel).data('kendoDatePicker');
                        if (!picker) throw new Error('Missing datepicker ' + sel);
                        picker.value(dt);
                        picker.trigger('change');
                        $(sel).trigger('change').trigger('blur');
                        if (String($(sel).val() || '').trim() !== expectedStr) {
                            throw new Error('Date mismatch on ' + sel + ': ' + $(sel).val());
                        }
                    }
                    var installDt = new Date(cfg.installYear, cfg.installMonth - 1, cfg.installDay);
                    var warrantyDt = new Date(cfg.warrantyYear, cfg.warrantyMonth - 1, cfg.warrantyDay);
                    setDate('#InstallDate', installDt, cfg.installDate);
                    setDate('#WarrantyEndDate', warrantyDt, cfg.warrantyEndDate);

                    var grid = $('.k-grid[data-role="grid"]').first().data('kendoGrid');
                    var model = (grid && grid.editable && grid.editable.options) ? grid.editable.options.model : null;
                    if (model && typeof model.set === 'function') {
                        model.set('DeviceSrNo', Number(foundVal));
                        model.set('BusTypeID', 36);
                        model.set('MakerId', 46);
                        model.set('Fule_type_id', 8);
                        model.set('InstallDate', installDt);
                        model.set('WarrantyEndDate', warrantyDt);
                        model.set('ServiceTypeId', 1);
                    }

                    return JSON.stringify({ ok: true });
                } catch (e) {
                    return JSON.stringify({ ok: false, error: e.message || String(e) });
                }
            })();
        """.trimIndent()
    }

    fun finishVehicleWithRegJs(vehicle: VehicleEntry): String {
        val payload = JSONObject().apply {
            put("vehicleReg", vehicle.vehicleReg)
            put("imei", vehicle.imei)
            put("districtAliases", JSONArray(vehicle.districtAliases))
        }.toString()

        return """
            (function() {
                try {
                    var cfg = $payload;
                    var $ = window.jQuery;
                    var regEl = document.querySelector('#VehicleRegNo');
                    var depot = $ ? $('#DepotId').data('kendoDropDownList') : null;
                    var combo = $ ? $('#DeviceSrNo').data('kendoComboBox') : null;
                    if (!regEl || !depot || !combo) {
                        return JSON.stringify({ ok: false, retry: true });
                    }
                    regEl.value = cfg.vehicleReg;
                    regEl.dispatchEvent(new Event('input', { bubbles: true }));
                    regEl.dispatchEvent(new Event('change', { bubbles: true }));
                    regEl.dispatchEvent(new Event('blur', { bubbles: true }));

                    var dTextF = depot.options.dataTextField || 'Text';
                    var dValF = depot.options.dataValueField || 'Value';
                    var dItems = depot.dataSource.data();
                    var norm = function(s) { return String(s || '').toUpperCase().replace(/[^A-Z0-9]/g, ''); };
                    var matchedDepot = null;
                    for (var a = 0; a < cfg.districtAliases.length && !matchedDepot; a++) {
                        var target = cfg.districtAliases[a].toUpperCase();
                        for (var j = 0; j < dItems.length; j++) {
                            if (String(dItems[j][dTextF] || '').trim().toUpperCase() === target) {
                                matchedDepot = { val: String(dItems[j][dValF]), text: String(dItems[j][dTextF]).trim() };
                                break;
                            }
                        }
                    }
                    for (var a2 = 0; a2 < cfg.districtAliases.length && !matchedDepot; a2++) {
                        var nTarget = norm(cfg.districtAliases[a2]);
                        for (var j2 = 0; j2 < dItems.length; j2++) {
                            if (norm(dItems[j2][dTextF]) === nTarget) {
                                matchedDepot = { val: String(dItems[j2][dValF]), text: String(dItems[j2][dTextF]).trim() };
                                break;
                            }
                        }
                    }
                    if (!matchedDepot) {
                        throw new Error('District not found for aliases ' + JSON.stringify(cfg.districtAliases));
                    }
                    depot.value(matchedDepot.val);
                    depot.trigger('change');
                    $('#DepotId').trigger('change');

                    $('#InstallDate, #WarrantyEndDate').removeAttr('data-val-date');
                    var svcDd = $('#ServiceTypeId').data('kendoDropDownList');
                    if (svcDd) {
                        svcDd.value('1');
                        svcDd.trigger('change');
                        $('#ServiceTypeId').trigger('change');
                    }

                    var grid = $('.k-grid[data-role="grid"]').first().data('kendoGrid');
                    var model = (grid && grid.editable && grid.editable.options) ? grid.editable.options.model : null;
                    if (model && typeof model.set === 'function') {
                        model.set('VehicleRegNo', cfg.vehicleReg);
                        model.set('DepotId', Number(matchedDepot.val));
                        model.set('ServiceTypeId', 1);
                    }
                    var valid = (grid && grid.editable && grid.editable.validatable)
                        ? grid.editable.validatable.validate() : true;
                    var errs = [];
                    $('.k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation').each(function(_, el) {
                        var t = $(el).text().trim();
                        if (t) errs.push(t);
                    });
                    var ok = !!valid && errs.length === 0 && $('#VehicleRegNo').val() === cfg.vehicleReg &&
                        combo && combo.text().trim() === cfg.imei && String(combo.value()).length > 0;

                    return JSON.stringify({
                        ok: ok,
                        district: matchedDepot.text,
                        valid: valid,
                        error: ok ? '' : (errs.join('; ') || 'Vehicle validation failed')
                    });
                } catch (e) {
                    return JSON.stringify({ ok: false, error: e.message || String(e) });
                }
            })();
        """.trimIndent()
    }

    fun clickSubmitJs(): String = """
        (function() {
            window.__cgmSkipManualHook = false;
            var $ = window.jQuery;
            var btn = document.querySelector('.k-edit-form-container a.k-grid-update');
            if (!btn) return JSON.stringify({ ok: false, error: 'Submit button not found' });
            if ($) {
                $('#InstallDate, #WarrantyEndDate').removeAttr('data-val-date');
                $('.k-edit-form-container a.k-grid-update').prop('disabled', false).removeClass('k-state-disabled');
            }
            var grid = $ ? $('.k-grid[data-role="grid"]').first().data('kendoGrid') : null;
            if (grid && grid.editable && grid.editable.validatable && !grid.editable.validatable.validate()) {
                var errs = [];
                $('.k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation').each(function(_, el) {
                    var t = $(el).text().trim();
                    if (t) errs.push(t);
                });
                return JSON.stringify({ ok: false, validationFailed: true, error: errs.join('; ') || 'Validation failed' });
            }
            window.__cgmSubmitState = { done: false, dataCode: null, errors: null, httpError: null, sessionExpired: false };
            if (grid && grid.dataSource) {
                grid.dataSource.one('requestEnd', function(e) {
                    if (e.type === 'create' || e.type === 'update') {
                        var resp = e.response || {};
                        var code = (resp.Data && resp.Data.length) ? resp.Data[0] : null;
                        window.__cgmSubmitState = {
                            done: true,
                            dataCode: code !== null && code !== undefined ? String(code) : null,
                            errors: resp.Errors ? JSON.stringify(resp.Errors) : null,
                            httpError: null,
                            sessionExpired: false
                        };
                    }
                });
                grid.dataSource.one('error', function(e) {
                    var xhr = e && e.xhr ? e.xhr : {};
                    var txt = xhr.responseText || '';
                    window.__cgmSubmitState = {
                        done: true,
                        dataCode: null,
                        errors: null,
                        httpError: 'HTTP ' + (xhr.status || 'error') + ' ' + (e.errorThrown || ''),
                        sessionExpired: txt.indexOf('CaptchaInputText') >= 0 || xhr.status === 401 || xhr.status === 403
                    };
                });
            }
            btn.click();
            return JSON.stringify({ ok: true });
        })();
    """.trimIndent()

    fun clickCancelJs(): String = """
        (function() {
            window.__cgmSkipManualHook = false;
            var btn = document.querySelector('.k-edit-form-container a.k-grid-cancel');
            if (btn) btn.click();
            return JSON.stringify({ ok: true });
        })();
    """.trimIndent()

    fun checkModalStatusJs(): String = """
        (function() {
            var modal = document.querySelector('.k-edit-form-container');
            var $ = window.jQuery;
            var errs = [];
            if (modal && $) {
                $('.k-edit-form-container .validation-summary-errors li, .k-edit-form-container .field-validation-error, .k-edit-form-container .k-tooltip-validation')
                    .each(function(_, el) {
                        var t = $(el).text().trim();
                        if (t) errs.push(t);
                    });
            }
            return JSON.stringify({
                open: !!modal,
                errors: errs,
                submitState: window.__cgmSubmitState || null
            });
        })();
    """.trimIndent()
}
