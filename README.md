# PocketCloud v1.1.0 — ระบบคลาวด์ส่วนตัวบนมือถือ Android (Server + Client)

เปลี่ยนโฟลเดอร์ที่เลือกในมือถือ Android ให้เป็น **Cloud Drive ส่วนตัว** ที่เครื่องอื่นสามารถเข้าถึงได้ทันทีทั้งบน **Wi-Fi เดียวกัน**, **Wi-Fi ที่บล็อกระหว่างเครื่อง (AP Isolation / แยกวง 2.4G-5G)**, **Mobile Hotspot** และ **ข้ามเครือข่ายอินเทอร์เน็ต 4G/5G** โดย **ไม่ต้องตั้งค่าเซิร์ฟเวอร์หรือ Forward Port เอง**

---

## ไฟล์พร้อมติดตั้ง

- **เครื่องต้นทางเก็บไฟล์ (`PocketCloud Server` Android):** `server-app/build/outputs/apk/debug/server-app-debug.apk`
- **เครื่องเข้าถึงไฟล์ (`PocketCloud Client` Android):** `client-app/build/outputs/apk/debug/client-app-debug.apk`
- **เครื่องเข้าถึงไฟล์บนคอมพิวเตอร์ Windows (`PocketCloudClient.exe`):** `python-client/` (ดาวน์โหลดไฟล์ `.exe` สำเร็จรูปได้จาก GitHub Actions Artifact `pocketcloud-windows-exe` หรือรัน `python-client/build_exe.bat`)

---

## จุดเด่นสถาปัตยกรรม (v1.1.0)

1. **Zero-Config Cloud ID (`6 หลัก` เช่น `K7M-9P2`) + เข้ารหัส `AES-256-GCM` ตั้งแต่ต้นทางถึงปลายทาง (E2EE):**
   - เมื่อกดเปิด `PocketCloud Server` แอปจะลงทะเบียนรหัส **Cloud ID** อัตโนมัติทันที
   - เครื่อง `PocketCloud Client` เพียงกด **สแกน QR** หรือกรอก **รหัส Cloud ID + PIN** ก็เชื่อมต่อได้จากทุกที่
   - **Smart Happy-Eyeballs:** แอปจะลองวิ่งตรงผ่าน LAN/Hotspot ความเร็วสูงสุด (100+ Mbps) ก่อนอัตโนมัติ หากติด Router AP Isolation หรืออยู่คนละเน็ต (4G/5G) จะสลับเข้าท่อเข้ารหัส **Cloud Tunnel** ให้อัตโนมัติแบบไร้รอยต่อ

2. **ระบบค้นหาอัตโนมัติ 4 ชั้น (`4-Layer Auto-Discovery`):**
   - **ชั้นที่ 1 (NSD/mDNS):** รองรับ Android 8–15 พร้อม TXT IPv4/CloudID และ UTF-8 ภาษาไทย
   - **ชั้นที่ 2 (Interface-Bound UDP Broadcast):** ผูกซ็อกเก็ตตรงเข้ากับชิป Wi-Fi / Hotspot ไม่ให้เน็ตซิม 4G/5G หรือ VPN แย่งเส้นทาง
   - **ชั้นที่ 3 (CIDR Subnet + Hotspot Gateway Scanner):** รองรับวง `/24`, `/23`, `/22` (Mesh Wi-Fi) และเช็ก Gateway ของ Hotspot ทันที
   - **ชั้นที่ 4 (Same-Router Cloud WAN Discovery):** ต่อให้ Router หอพัก/คอนโดเปิด AP Isolation บล็อก LAN 100% เครื่องที่ต่อ Router ตัวเดียวกันก็ยังมองเห็นกันอัตโนมัติ!

3. **สแกน QR Code ในตัวแอป Client (`CameraX + ZXing`):**
   - ส่องกล้องสแกนจากหน้าจอเครื่อง Server ได้ทันที หรือเลือกรูปภาพแคปหน้าจอ QR จากอัลบั้ม/แชทได้โดยตรง

4. **ระบบตรวจสอบความพร้อมตัวเอง (`Self-Diagnostics`) & ความเสถียรบน Android 14/15:**
   - ใช้ `foregroundServiceType="specialUse"` พร้อม `WIFI_MODE_FULL_HIGH_PERF` ไม่ตัดเน็ตเมื่อพักหน้าจอหรือสลับแอป
   - ตรวจเช็กพอร์ต HTTP ในเครื่อง (`127.0.0.1`) และสิทธิ์การอ่านโฟลเดอร์ SAF อัตโนมัติทุกครั้งที่เปิด

---

## คำสั่งทดสอบและ Build

```bash
# รันชุดทดสอบ End-to-End (Direct HTTP + Chunked Upload + E2EE Cloud ID Tunnel + Live WSS + Node Relay)
gradle :shared:test

# สร้างไฟล์ APK ทั้งสองแอป
gradle :server-app:assembleDebug :client-app:assembleDebug
```
