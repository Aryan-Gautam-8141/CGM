package com.ddr.cgmautomation.browser

import com.ddr.cgmautomation.model.InstallWarrantyDates
import org.json.JSONObject

object PortalScripts {
    const val BASE_URL = "https://vtmscgm.gujarat.gov.in/"
    const val DASHBOARD_URL = "https://vtmscgm.gujarat.gov.in/Dashboard/FleetOverview"
    const val DEVICE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/DeviceMaster/ViewDeviceList"
    const val VEHICLE_MASTER_URL = "https://vtmscgm.gujarat.gov.in/VehicleMaster/ViewVehicleMasterList"

    private const val ACCOUNT_USER_EXTRACTOR_JS = """
                var userSelectors = [
                    'a[title*="Change password" i]',
                    'a[title*="password" i]',
                    '.nk-user-name',
                    '.user-name',
                    '.username'
                ];
                var badUser = /^(dashboard|masters|reports|logout|logoff|menu|change\s*password|my\s*profile|profile|settings|edit)$/i;
                for (var i = 0; i < userSelectors.length; i++) {
                    var el = document.querySelector(userSelectors[i]);
                    if (el) {
                        var t = (el.textContent || '').replace(/\s+/g, ' ').trim();
                        if (t && t.length <= 60 && !badUser.test(t)) {
                            accountUser = t;
                            break;
                        }
                    }
                }"""

    fun checkLoginStateJs(): String = """
        (function() {
            var path = (window.location.pathname || '').toLowerCase();
            var hasLoggedInMenu = !!document.querySelector('a[href*="/DeviceMaster/"]:not([href*="ReturnUrl" i]), a[href*="/VehicleMaster/"]:not([href*="ReturnUrl" i]), a[href*="Logout"]:not([href*="ReturnUrl" i]), a[href*="LogOff"]:not([href*="ReturnUrl" i])');
            var hasCaptchaOrLoginBtn = !!document.querySelector('#txtCaptcha, #CaptchaCode, #btnlogin, #CaptchaInputText, img[src*="Captcha"]');
            var hasPassword = !!document.querySelector('input[type="password"]');
            var hasLogin = hasCaptchaOrLoginBtn || (!hasLoggedInMenu && hasPassword);
            var loggedIn = !hasLogin && (hasLoggedInMenu || path.indexOf('/dashboard') >= 0 || path.indexOf('/devicemaster/') >= 0 || path.indexOf('/vehiclemaster/') >= 0);
            var accountUser = '';
            if (loggedIn) {
$ACCOUNT_USER_EXTRACTOR_JS
            }
            return JSON.stringify({
                url: (window.location.href || '').toLowerCase(),
                hasLogin: hasLogin,
                hasLoggedInMenu: hasLoggedInMenu,
                loggedIn: loggedIn,
                accountUser: accountUser
            });
        })();
    """.trimIndent()

    fun extractDepotPairsFromDomJs(): String = """
        (function() {
            try {
                var $ = window.jQuery;
                if (!$) return null;
                var dd = $('#DepotId').data('kendoDropDownList');
                if (!dd || !dd.dataSource) return null;
                var data = dd.dataSource.data();
                if (!data || !data.length) return null;
                var tf = (dd.options && dd.options.dataTextField) || 'Text';
                var vf = (dd.options && dd.options.dataValueField) || 'Value';
                var out = [];
                for (var i = 0; i < data.length; i++) {
                    var t = String((data[i][tf] !== undefined && data[i][tf] !== null) ? data[i][tf] : '').trim();
                    var v = String((data[i][vf] !== undefined && data[i][vf] !== null) ? data[i][vf] : '').trim();
                    if (t && v) out.push({ Text: t, Value: v });
                }
                return out.length ? JSON.stringify(out) : null;
            } catch (e) {
                return null;
            }
        })();
    """.trimIndent()

    fun extractDeviceModelsFromDomJs(): String = """
        (function() {
            try {
                var $ = window.jQuery;
                if (!$) return null;
                var dd = $('#ModelId').data('kendoDropDownList');
                if (!dd || !dd.dataSource) return null;
                var data = dd.dataSource.data();
                if (!data || !data.length) return null;
                var tf = (dd.options && dd.options.dataTextField) || 'Text';
                var vf = (dd.options && dd.options.dataValueField) || 'Value';
                var out = [];
                for (var i = 0; i < data.length; i++) {
                    var t = String((data[i][tf] !== undefined && data[i][tf] !== null) ? data[i][tf] : '').trim();
                    var v = String((data[i][vf] !== undefined && data[i][vf] !== null) ? data[i][vf] : '').trim();
                    if (t && v) out.push({ Text: t, Value: v });
                }
                return out.length ? JSON.stringify(out) : null;
            } catch (e) {
                return null;
            }
        })();
    """.trimIndent()

    fun extractAccountUserJs(): String = """
        (function() {
            try {
                var accountUser = '';
$ACCOUNT_USER_EXTRACTOR_JS
                return accountUser;
            } catch (e) {
                return '';
            }
        })();
    """.trimIndent()

    /**
     * Executes a same-origin fetch() inside the logged-in WebView so Chromium's exact cookies,
     * TLS/HTTP2 fingerprint, Sec-Fetch-* headers, and session affinity are preserved seamlessly.
     * Results are stored on window.__cgmFetchResults[reqId] and polled by MainActivity.
     */
    fun startSameOriginFetchJs(
        reqId: String,
        url: String,
        method: String,
        body: String?,
        ajax: Boolean
    ): String {
        val cfg = JSONObject().apply {
            put("reqId", reqId)
            put("url", url)
            put("method", method)
            if (body != null) put("body", body) else put("body", JSONObject.NULL)
            put("ajax", ajax)
        }.toString()

        return """
            (function() {
                var cfg = $cfg;
                window.__cgmFetchResults = window.__cgmFetchResults || {};
                window.__cgmFetchResults[cfg.reqId] = "__PENDING__";
                var delivered = false;
                function deliver(payload) {
                    if (delivered) return;
                    delivered = true;
                    try {
                        if (window.__cgmBridge && typeof window.__cgmBridge.onFetchResult === 'function') {
                            delete window.__cgmFetchResults[cfg.reqId];
                            window.__cgmBridge.onFetchResult(cfg.reqId, payload);
                            return;
                        }
                    } catch (e) {}
                    try { window.__cgmFetchResults[cfg.reqId] = payload; } catch (e2) {}
                }
                try {
                    var headers = {};
                    headers['Accept'] = cfg.ajax ? '*/*' : 'text/html,*/*';
                    if (cfg.ajax) headers['X-Requested-With'] = 'XMLHttpRequest';
                    if (cfg.body !== null) headers['Content-Type'] = 'application/x-www-form-urlencoded; charset=UTF-8';
                    var reqBody = cfg.body;
                    if (reqBody !== null && reqBody.indexOf('__RequestVerificationToken=') < 0) {
                        var tokenEl = document.querySelector('input[name="__RequestVerificationToken"]');
                        if (tokenEl && tokenEl.value) {
                            reqBody = reqBody + (reqBody.length ? '&' : '') +
                                '__RequestVerificationToken=' + encodeURIComponent(tokenEl.value);
                        }
                    }
                    var controller = (typeof AbortController === 'function') ? new AbortController() : null;
                    var timer = controller ? setTimeout(function() { controller.abort(); }, 25000) : null;
                    var opts = {
                        method: cfg.method,
                        credentials: 'same-origin',
                        cache: 'no-store',
                        redirect: 'follow',
                        headers: headers
                    };
                    if (controller) opts.signal = controller.signal;
                    if (reqBody !== null) opts.body = reqBody;
                    fetch(cfg.url, opts)
                        .then(function(res) {
                            return res.text().then(function(txt) {
                                if (timer) clearTimeout(timer);
                                var payload = JSON.stringify({
                                    done: true,
                                    ok: res.ok,
                                    status: res.status,
                                    url: res.url || '',
                                    redirected: !!res.redirected,
                                    referer: window.location.href || '',
                                    body: txt.slice(0, 1000000)
                                });
                                if (payload.length > 2400000) {
                                    payload = JSON.stringify({
                                        done: true,
                                        ok: false,
                                        status: 0,
                                        url: res.url || '',
                                        redirected: !!res.redirected,
                                        referer: window.location.href || '',
                                        body: '',
                                        error: 'Portal response exceeded bridge size limit.'
                                    });
                                }
                                deliver(payload);
                            });
                        })
                        .catch(function(err) {
                            if (timer) clearTimeout(timer);
                            deliver(JSON.stringify({
                                done: true,
                                ok: false,
                                status: 0,
                                url: '',
                                redirected: false,
                                referer: window.location.href || '',
                                body: '',
                                error: String((err && err.message) || err || 'Network error')
                            }));
                        });
                } catch (syncErr) {
                    deliver(JSON.stringify({
                        done: true,
                        ok: false,
                        status: 0,
                        url: '',
                        redirected: false,
                        referer: window.location.href || '',
                        body: '',
                        error: String((syncErr && syncErr.message) || syncErr || 'Fetch setup error')
                    }));
                }
            })();
        """.trimIndent()
    }

    fun readAndClearFetchResultJs(reqId: String): String {
        val idJson = JSONObject.quote(reqId)
        return """
            (function() {
                var store = window.__cgmFetchResults;
                if (!store || !($idJson in store)) {
                    return JSON.stringify({
                        done: true,
                        ok: false,
                        status: 0,
                        url: '',
                        redirected: false,
                        referer: window.location.href || '',
                        body: '',
                        error: 'Page navigated during request.'
                    });
                }
                var val = store[$idJson];
                if (val === "__PENDING__") return null;
                delete store[$idJson];
                return val;
            })();
        """.trimIndent()
    }

    fun installManualAutoDefaultsHookJs(dates: InstallWarrantyDates, isTraxSmart: Boolean = false): String {
        val cfg = JSONObject().apply {
            put("installYear", dates.installParts.year)
            put("installMonth", dates.installParts.month)
            put("installDay", dates.installParts.day)
            put("warrantyYear", dates.warrantyParts.year)
            put("warrantyMonth", dates.warrantyParts.month)
            put("warrantyDay", dates.warrantyParts.day)
            put("modelValue", if (isTraxSmart) "129" else "102")
            put("fillServiceType", !isTraxSmart)
        }.toString()

        return """
            (function() {
                window.__cgmDefaultsCfg = $cfg;
                if (window.__cgmDefaultsHookInstalled) return;
                window.__cgmDefaultsHookInstalled = true;

                function tryPrefillStaticModal() {
                    try {
                        var dCfg = window.__cgmDefaultsCfg || {};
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
                            if (!setDrop('#ModelId', dCfg.modelValue || '102') || !setDrop('#Type', '3')) return;
                            var s = document.querySelector('#SerialNo');
                            if (s) {
                                s.value = '';
                                s.dispatchEvent(new Event('change', { bubbles: true }));
                            }
                            modal.dataset.cgmPrefilled = '1';
                        } else if ($('#VehicleRegNo').length && $('#BusTypeID').data('kendoDropDownList') && $('#InstallDate').data('kendoDatePicker')) {
                            if (!setDrop('#BusTypeID', '36') || !setDrop('#MakerId', '46') ||
                                !setDrop('#Fule_type_id', '8') ||
                                (dCfg.fillServiceType && !setDrop('#ServiceTypeId', '1')) ||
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

    /**
     * Auto-fills ONLY the portal username & password and focuses the CAPTCHA box.
     * Never reads, computes, fills, or bypasses the CAPTCHA or submits the login form.
     */
    fun fillLoginCredentialsJs(username: String, password: String): String {
        val uJson = JSONObject.quote(username)
        val pJson = JSONObject.quote(password)
        return """
            (function() {
                try {
                    var u = document.querySelector('#UserName, input[name="UserName"]');
                    var p = document.querySelector('#Password, input[name="Password"]');
                    if (!u || !p) return 'MISSING';
                    function setVal(el, v) {
                        el.value = v;
                        try { el.dispatchEvent(new Event('input', { bubbles: true })); } catch (e) {}
                        try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (e) {}
                    }
                    setVal(u, $uJson);
                    setVal(p, $pJson);
                    var cap = document.querySelector('#txtCaptcha, #CaptchaInputText');
                    if (cap && typeof cap.focus === 'function') {
                        cap.focus();
                    }
                    return 'FILLED';
                } catch (e) {
                    return 'ERROR';
                }
            })();
        """.trimIndent()
    }
}
