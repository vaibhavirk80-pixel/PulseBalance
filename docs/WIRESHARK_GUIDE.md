# Capturing PulseBalance Traffic on Windows Loopback (Wireshark & TShark)

Because PulseBalance runs the proxy (`:8080`), backends (`:9001–9003`), and clients on `127.0.0.1`, standard Ethernet/Wi-Fi adapters will not see these packets. You must capture on the **Npcap Loopback Adapter**.

---

## 1. Prerequisites
1. Install **Wireshark** (which bundles **Npcap**).
2. During Npcap installation, keep **"Support loopback traffic (`Npcap Loopback Adapter`)"** checked.
3. Add `C:\Program Files\Wireshark` to your Windows `PATH` if you want to run `tshark` from PowerShell.

---

## 2. Capturing in Wireshark GUI
1. Launch Wireshark and double-click **`Adapter for loopback traffic capture`**.
2. Set the **Capture Filter** (optional, before starting) to exclude dashboard polling on `:9090`:
   ```text
   tcp port 8080 or tcp portrange 9001-9003