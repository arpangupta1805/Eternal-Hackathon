# 07. Testing on real phones

How to run the full demo on 4 borrowed Android phones (Android 8 or newer). Phones are called **A** (Customer), **B** (Rider), **C** (Store node) and **D** (gateway, the only one with internet). Plan about 45 minutes the first time.

## Before you meet (laptop)

1. Build the APK:
   ```
   source ~/.eternal-env.sh
   cd android && ./gradlew assembleDebug
   cp app/build/outputs/apk/debug/app-debug.apk /mnt/c/eternal/eternal-lite.apk
   ```
2. Start the backend: `cd backend && npm run dev`. Open the dashboard at `http://localhost:8080/`.
3. Choose how the phones will reach the backend. They need it twice: once for setup (all 4 phones), then only D during the demo.
   - **Tunnel (recommended).** A temporary public `https://...trycloudflare.com` address that forwards to the laptop. It works over mobile data and any Wi-Fi. The address changes every time the tunnel starts, so set the phones up after starting it. Anyone who has the address can open the dashboard, so stop the tunnel after the session.
   - **Same Wi-Fi.** This only works if the laptop's port 8080 is reachable from the LAN. WSL2 hides it behind NAT by default, and campus Wi-Fi often blocks phone-to-laptop traffic. Avoid this option unless the tunnel fails.

## Install (each phone)

1. Send `eternal-lite.apk` to the phone (WhatsApp to yourself, Drive, or USB file copy). Open it and allow "Install unknown apps" when asked.
2. Turn on **Bluetooth** and **Location**. Nearby needs both.
3. Disable battery optimisation for Eternal Lite (Settings > Apps > Eternal Lite > Battery > Unrestricted). Xiaomi, Oppo, Vivo, Realme and OnePlus phones kill background apps hard. Keep the app open on screen during tests.

## Set up (each phone, with internet)

1. Open the app. Fill name, phone and address with anything.
2. Role: A = Customer, B = Rider, C = Store node, D = Customer (or Rider).
3. Server address: the tunnel address (or `http://<laptop ip>:8080`).
4. Tap "Set up this phone". The store list should appear. If it says setup needs internet, the server address is wrong or not reachable: open that address in the phone's browser, which should show the dashboard.
5. Allow every permission it asks for (nearby devices, location, notifications).
6. Open **Relay**. Write down the phone's node id (8 characters) on paper, with the letter of the phone.

## Force the chain A - B - C - D

The phones will be next to each other, so without help they would all connect directly. To get a real 3-hop path, set allowed peers on each phone in **Relay > Debug tools > Allowed peers**, then tap Save:

| Phone | Allowed peers | Force offline |
|---|---|---|
| A | B | on |
| B | A, C | on |
| C | B, D | on |
| D | C | **off** (D must have internet) |

Use "Force offline" instead of airplane mode. Airplane mode turns Bluetooth off on many phones, and the mesh needs it.

Within about 30 seconds, each Relay screen should list its allowed neighbours under connected peers. The phone's notification says "Relay active, N peers". If a phone stays at 0 peers for more than a minute, check the table below.

## Run the demo (from `06-build-plan.md`)

1. **Problem:** A shows the red "Lite mode" strip and "Menu as of N min ago".
2. **3 hops:** order on A. The dashboard shows the path A > B (Rider) > C (Store node) > D > Server. A shows "Confirmed" and a notification.
3. **Live stock:** on A, add brown bread and set "If unavailable: Replace with" white bread. Mark brown bread out of stock on the dashboard. Within about 10 to 20 s it greys out on A.
4. **One round trip:** place the order anyway. A shows "Confirmed with changes".
5. **Tamper:** on B, turn on "Tamper next relayed order". Order on A. The dashboard's tampered-rejected count goes up by 1, and the order on A stays waiting.
6. **Self-relay:** on A, turn the Relay switch off, then order: "Waiting for a relay or signal". Turn Force offline off on A. Two orders confirm: the new one and the step 5 one.

Write down for each order: time placed on A, time confirmed on A, hops on the dashboard. These are the M8 numbers.

## When something goes wrong

Phones with internet send their logs to the laptop every 15 seconds. Offline phones send theirs when they get internet again. On the laptop:

```
cd backend
npm run phone-logs                    # latest lines from every phone
npm run phone-logs -- --node <node id> --lines 200
```

On a phone, **Debug tools > Share log** sends the same log through WhatsApp or any app.

| Symptom | Likely cause |
|---|---|
| 0 peers, status mentions permission | A permission was refused. Relay screen > Allow, or allow it in app settings. |
| 0 peers, no error | Bluetooth or Location is off, or an allowed-peers typo. Node ids are lowercase. |
| Peers connect then drop every few seconds | Phones too far apart, or a battery saver is active. Keep them within 2 m. |
| Order stuck "Waiting" on A with peers connected | D has no internet, or D's server address is wrong. Check D's strip says "Online". |
| Setup fails | Server address not reachable from that phone. Test it in the phone's browser. |
| App closed by itself | Battery optimisation. Set it to Unrestricted and keep the app on screen. |
