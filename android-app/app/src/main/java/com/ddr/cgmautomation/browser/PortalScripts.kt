package com.ddr.cgmautomation.browser

import com.ddr.cgmautomation.model.InstallWarrantyDates
import org.json.JSONObject

object PortalScripts {
    const val BASE_URL = "https://vtmscgm.gujarat.gov.in/"
    const val DEVICE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/ViewDeviceList"
    const val VEHICLE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/ViewVehicleMasterList"

    fun checkLoginStateJs(): String = """
        (function() {
            var url = (window.location.href || '').toLowerCase();
            var hasLogin = !!document.querySelector('input[type="password"], #txtCaptcha, #CaptchaCode, #btnlogin, #CaptchaInputText, img[src*="Captcha"]');
            var hasLoggedInMenu = !!document.querySelector('a[href*="DeviceMaster"], a[href*="VehicleMaster"], a[href*="Logout"], a[href*="LogOff"]');
            return JSON.stringify({
                url: url,
                hasLogin: hasLogin,
                hasLoggedInMenu: hasLoggedInMenu,
                loggedIn: !hasLogin && (hasLoggedInMenu || url.indexOf('/dashboard') >= 0 || url.indexOf('/devicemaster/') >= 0 || url.indexOf('/vehiclemaster/') >= 0)
            });
        })();
    """.trimIndent()

    fun keepSessionAliveJs(): String = """
        (function() {
            try {
                if (!document.querySelector('#txtCaptcha, #CaptchaInputText, #btnlogin')) {
                    fetch('/VehicleMaster/GetDeviceIdList', { method: 'GET', credentials: 'same-origin', cache: 'no-store' }).catch(function(){});
                }
            } catch (e) {}
        })();
    """.trimIndent()

    fun installManualAutoDefaultsHookJs(dates: InstallWarrantyDates): String {
        val cfg = JSONObject().apply {
            put("installYear", dates.installParts.year)
            put("installMonth", dates.installParts.month)
            put("installDay", dates.installParts.day)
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
                    try {
                        var $ = window.jQuery;
                        if (!$) return;
                        var modal = document.querySelector('.k-edit-form-container');
                        if (!modal || modal.dataset.cgmPrefilled === '1') return;

                        var setDrop = function(sel, val) {
                            var dd = $(sel).data('kendoDropDownList');
                            if (!dd || !dd.dataSource || dd.dataSource.data().length === 0) return false;
                            dd.value(String(val));
                            dd.trigger('change');
                            $(sel).trigger('change');
                            return true;
                        };
                        var setDate = function(sel, y, m, d) {
                            $(sel).removeAttr('data-val-date');
                            var picker = $(sel).data('kendoDatePicker');
                            if (!picker) return false;
                            picker.value(new Date(y, m - 1, d));
                            picker.trigger('change');
                            $(sel).trigger('change').trigger('blur');
                            return true;
                        };

                        if ($('#Device_Id').length && $('#ModelId').data('kendoDropDownList') && $('#Type').data('kendoDropDownList')) {
                            if (!setDrop('#ModelId', '102') || !setDrop('#Type', '3')) return;
                            var s = document.querySelector('#SerialNo');
                            if (s) {
                                s.value = '';
                                s.dispatchEvent(new Event('change', { bubbles: true }));
                            }
                            modal.dataset.cgmPrefilled = '1';
                        } else if ($('#VehicleRegNo').length && $('#BusTypeID').data('kendoDropDownList') && $('#InstallDate').data('kendoDatePicker')) {
                            if (!setDrop('#BusTypeID', '36') || !setDrop('#MakerId', '46') ||
                                !setDrop('#Fule_type_id', '8') || !setDrop('#ServiceTypeId', '1') ||
                                !setDate('#InstallDate', dCfg.installYear, dCfg.installMonth, dCfg.installDay) ||
                                !setDate('#WarrantyEndDate', dCfg.warrantyYear, dCfg.warrantyMonth, dCfg.warrantyDay)) return;
                            modal.dataset.cgmPrefilled = '1';
                        }
                    } catch (e) {}
                }

                function scheduleManualPrefillRetries(attemptsLeft) {
                    if (attemptsLeft <= 0) return;
                    tryPrefillStaticModal();
                    var modal = document.querySelector('.k-edit-form-container');
                    if (modal && modal.dataset.cgmPrefilled === '1') return;
                    setTimeout(function() { scheduleManualPrefillRetries(attemptsLeft - 1); }, 200);
                }

                document.addEventListener('click', function(ev) {
                    var t = ev.target;
                    if (t && typeof t.closest === 'function' && t.closest('a.k-grid-add')) {
                        setTimeout(function() { scheduleManualPrefillRetries(10); }, 150);
                    }
                }, true);
            })();
        """.trimIndent()
    }
}
