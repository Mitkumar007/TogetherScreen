# TogetherScreen — Two-Way Mobile Screen Sharing & Teaching App

TogetherScreen is a private, two-person Android screen-sharing and voice-teaching app built for teaching family members how to use their phones.

## Features
- **Simple 6-Digit Room Code**: No accounts, sign-ups, or passwords. One phone creates a 6-digit code; the other joins. (Rooms automatically lock to 2 people.)
- **Two-Way Full-Screen Sharing**: Either you or your wife can share your entire Android phone screen—even when minimizing the app and opening WhatsApp, Settings, or any other app.
- **Live Voice Audio**: Talk together while watching the screen, with quick **Mic Mute** and **Speaker/Earpiece** toggles.
- **Live Tap Pointer & Finger Drawing Overlay**:
  - Tap anywhere on your partner's shared screen to send a glowing **"TAP"** ring to the exact spot on her phone.
  - Drag your finger to circle buttons or draw arrows.
  - Enable **Floating Pointer Over Apps** (`Display over other apps`) so those tap rings and drawings appear directly on top of whatever app is open.

---

## 1. Run or Deploy the Signaling Server

WebRTC needs a tiny signaling server so both phones can find each other by 6-digit room code.

### Option A: Free Internet Hosting (Render.com)
1. Push this `TogetherScreen` folder to a GitHub repository.
2. On [Render](https://render.com), choose **New → Blueprint** (it will auto-detect `render.yaml`), or **New → Web Service** with root directory `server`, build command `npm install`, start command `npm start`.
3. Once deployed, copy your URL (e.g. `https://togetherscreen-signaling.onrender.com`).
4. In the **TogetherScreen** Android app, open **Server & Network Settings** and enter:
   ```
   wss://togetherscreen-signaling.onrender.com
   ```
   Tap **Save & Test Server**.

### Option B: Local / Same Wi-Fi (or Quick Tunnel)
```bash
cd server
npm install
npm start
```
- On the same home Wi-Fi, find your PC's local IP (e.g. `192.168.1.25`) and enter `ws://192.168.1.25:8080` in both phones.
- Or expose port `8080` over the internet using `cloudflared tunnel --url http://localhost:8080` or `ngrok http 8080` and enter the `wss://...` URL in both phones.

---

## 2. Install the Android App on Both Phones

1. Locate the compiled APK at:
   `android/app/build/outputs/apk/debug/app-debug.apk`
2. Copy `app-debug.apk` to both Android phones and open it to install (allow "Install unknown apps" if prompted), **or** connect each phone via USB and run:
   ```bash
   adb install -r android/app/build/outputs/apk/debug/app-debug.apk
   ```

---

## 3. How to Teach Together
1. Open **TogetherScreen** on both phones and enter the same **Signaling Server URL** under **Server & Network Settings** (only needed once—it is saved automatically).
2. On Phone 1, tap **Create Room (6-Digit Code)** and tap **Invite** to send the code (or read it out loud).
3. On Phone 2, enter the 6-digit code and tap **Join Room**.
4. Tap **Share Screen** on whichever phone needs help (or the one demonstrating).
5. *(Recommended)* On the phone being taught, tap **Enable Floating Pointer Over Apps** once so the teacher's tap rings and circles appear right over WhatsApp, Settings, etc.
