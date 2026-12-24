# CGM Device & Vehicle Masters Automation

Automates **Masters → Device Masters (`Add device`)** and **Masters → Vehicle Master (`Add Vehicle`)** on `https://vtmscgm.gujarat.gov.in/` as one unified workflow.

## How the Unified Workflow Works (`run.bat` / `cgm_automation.js`)
1. Paste one or more **GPSBull AI** `*Details*` blocks (or save them in `devices.txt`).
2. Complete login + CAPTCHA in the Chrome window if prompted.
3. For each device:
   - **Step 1 (Device Masters):** Fills `Device Id` (`IMEI`), `ICCID`, `Model: GPSBULL-4G`, `Type: GPS`, blank `Serial No`, `IMEI No.`, and `E SIM 1/2` + Providers strictly from **`Billing Network`** (`A` = Airtel / Phone 1, `B` = BSNL / Phone 2, `V` = Vodafone / Phone 3).
   - **Step 2 (Vehicle Master):** Automatically prompts **only for your Vehicle Reg No** (e.g., `GJ16UU5529`), carries over that device's `IMEI`, checks if the IMEI is already assigned (if so, stops immediately and notifies you without filling details), otherwise fills `HGMV - Heavy Goods Motor Vehicle`, `TATA Motors Ltd`, `Diesel`, `District` from [rto_districts.json](rto_districts.json), today's `Install Date` (`dd/MM/yyyy`), +1 year `Warranty End Date`, and `Mineral Carrying`.
4. In interactive mode, asks if you want to add another device + vehicle without closing Chrome.

## Scripts
- **Default unified flow (Device → ask Vehicle Reg → Vehicle):** Double-click [run.bat](run.bat) (or [run_full.bat](run_full.bat) / `npm start`)
- **Device Masters only:** `npm run device`
- **Vehicle Master only:** Double-click [run_vehicle.bat](run_vehicle.bat) (or `npm run vehicle`)
- **Auto-submit without confirmation pauses:** `npm run auto`
- **PC Wi-Fi Bridge (optional, Bearer-token protected):** Double-click [run_bridge.bat](run_bridge.bat) (or `npm run bridge`) — prints a per-run `Authorization: Bearer <token>` required by `/api/*`.

## Android App (`android-app/`)
- **Prebuilt APK (`v3.8.0` — Remote Kill-Switch + Local Data Wipe + Uninstall prompt, Play Protect-friendly, legacy icons, updated repo URLs to `Aryan-Gautam-8141/CGM`):** [apk/CGM-Automation-v3.8.0.apk](apk/CGM-Automation-v3.8.0.apk)
- **Remote Kill-Switch:** On launch/resume (and periodically), the app checks the secret GitHub Gist JSON (`cgm_kill_switch.json`) with zero extra sensitive permissions. Setting `"enabled": false` (or `"disabled": true` / `"revoked": true`) locks the app, wipes all local credentials/tokens/cookies/WebStorage/logs/Keystore key, and shows an **Uninstall App** button (`ACTION_DELETE`). Offline grace lock is optional (`"offlineGraceHours": 0` by default).
- Includes a built-in `WebView` browser mode (runs directly on the phone) and a PC Wi-Fi Bridge mode (`pc_bridge.js`).
- Build APK locally with `./gradlew assembleDebug` inside `android-app/` (outputs `app/build/outputs/apk/debug/app-debug.apk`).

Audit logs are saved to `results.csv` and `vehicle_results.csv`.
