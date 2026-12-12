import base64
import os
import threading
import time
import logging
from typing import Dict, Any, List, Optional

try:
    import tinytuya
except ImportError:
    tinytuya = None

# Kategori Tuya -> jenis perangkat BUDI (untuk saran saat menambah perangkat)
CATEGORY_TYPES = {
    "dj": "light", "dd": "light", "xdd": "light", "fwd": "light", "dc": "light", "tgq": "light", "tgkg": "light",
    "kg": "switch", "cz": "switch", "pc": "switch", "tdq": "switch", "cl": "switch",
    "fs": "fan", "kt": "ac", "ktkzq": "ac",
}
SWITCH_CODES = ("switch_led", "switch_1", "switch", "switch_led_1")
COLOUR_KEYS = ("color_mode", "hue", "saturation", "white_temp")


def _is_on(value) -> bool:
    return str(value).lower() in ["on", "true", "1", "nyalakan", "buka"]


def _clamp_int(value, lo: int, hi: int, default: int) -> int:
    try:
        return max(lo, min(hi, int(value)))
    except (TypeError, ValueError):
        return default


def mesh_hsv(hue, saturation, value) -> str:
    """Warna lampu Bluetooth mesh Tuya (DP 11, colour_data_raw): base64 dari 4 byte
    [hue tinggi, hue rendah, saturasi 0-100, nilai 1-100]. Diuji di lampu halaman depan 12 Des 2026."""
    h = _clamp_int(hue, 0, 100000, 0) % 360
    raw = bytes((h >> 8, h & 0xFF, _clamp_int(saturation, 0, 100, 100), _clamp_int(value, 1, 100, 100)))
    return base64.b64encode(raw).decode("ascii")


class TuyaCloudBridge:
    def __init__(self, config: dict):
        self.config = config.get("tuya", {})
        self.enabled = self.config.get("enabled", False)
        self.api_region = self.config.get("api_region", "us").lower().strip() # us, eu, cn, in
        self.api_key = self.config.get("api_key", "").strip()
        self.api_secret = self.config.get("api_secret", "").strip()
        self.device_mappings = self.config.get("devices", {}) # {"lampu_ruang_tamu": "a367dbdwalw1wp1n", ...}
        
        self.cloud = None
        self._device_code_cache: Dict[str, str] = {} # tuya_dev_id -> switch code (e.g. "switch_led")
        self._last_sent_states: Dict[str, tuple] = {} # tuya_dev_id -> (is_on, timestamp)
        self._last_command_at: Dict[str, float] = {}  # tuya_dev_id -> waktu perintah terakhir dari BUDI
        self.sync_active_interval = int(self.config.get("sync_interval_active", 15))
        self.sync_idle_interval = int(self.config.get("sync_interval_idle", 300))
        self._sync_wakeup = threading.Event()
        self._offline_since: Dict[str, float] = {}  # tuya_dev_id -> pertama kali dilaporkan offline
        self.offline_grace = int(self.config.get("offline_grace_seconds", 60))
        self._sync_thread = None
        self._db = None
        self.verify_delays = [int(x) for x in self.config.get("verify_delays", [6, 15])]

        # Kendali lokal lewat gateway Bluetooth Tuya di LAN (tanpa Tuya Cloud). Kunci hanya di config.yaml.
        local = config.get("tuya_local") or {}
        self.local_gateway = local.get("gateway") or {}
        self.local_devices = {tid: d for tid, d in (local.get("devices") or {}).items() if d.get("node_id")}
        self.local_retries = int(local.get("retries", 3))
        self._local_lock = threading.Lock()
        if tinytuya and self.local_devices and all(self.local_gateway.get(k) for k in ("id", "ip", "local_key")):
            print(f"[TuyaBridge] 🏠 Kendali lokal aktif lewat gateway {self.local_gateway['ip']} untuk {len(self.local_devices)} perangkat.")
        else:
            self.local_devices = {}

        if self.enabled and self.api_key and self.api_secret and tinytuya:
            try:
                self.cloud = tinytuya.Cloud(
                    apiRegion=self.api_region,
                    apiKey=self.api_key,
                    apiSecret=self.api_secret
                )
                print(f"[TuyaBridge] 🌐 Tuya Cloud Bridge aktif (Region: {self.api_region.upper()}) dengan {len(self.device_mappings)} mapping perangkat.")
                self._detect_device_functions_async()
            except Exception as e:
                print(f"[TuyaBridge Error] Gagal inisialisasi Tuya Cloud: {e}")
        elif self.enabled and (not self.api_key or not self.api_secret):
            print("[TuyaBridge Warning] Fitur Tuya diaktifkan tapi api_key / api_secret belum diisi di config.yaml.")

    def _detect_device_functions_async(self):
        """Deteksi kode DP switch & brightness secara otomatis di latar belakang."""
        def _detect():
            if not self.cloud:
                return
            for name, dev_id in self.device_mappings.items():
                try:
                    status_res = self.cloud.getstatus(dev_id)
                    if status_res and "result" in status_res and isinstance(status_res["result"], list):
                        codes = [item.get("code") for item in status_res["result"] if isinstance(item, dict)]
                        # Cari switch code
                        for candidate in ["switch_led", "switch_1", "switch", "switch_led_1"]:
                            if candidate in codes:
                                self._device_code_cache[dev_id] = candidate
                                break
                        print(f"[TuyaBridge] 🔍 Terdeteksi perangkat '{name}' ({dev_id}) mendukung DP: {codes}")
                except Exception as e:
                    print(f"[TuyaBridge] Gagal deteksi DP perangkat '{name}': {e}")
        threading.Thread(target=_detect, daemon=True).start()

    def _local_steps(self, tuya_dev_id: str, updates: dict, device: Optional[dict] = None) -> List[dict]:
        """Ubah updates BUDI menjadi urutan paket DP lokal: nyala/mati (DP 1), kecerahan (DP 3, 10-1000),
        mode putih/warna (DP 2), suhu putih (DP 4, 0 = hangat) dan warna (DP 11).
        Lampu mengabaikan DP 11 bila dikirim satu paket dengan DP 2, jadi mode dan warna dikirim terpisah."""
        dev = self.local_devices.get(tuya_dev_id) or {}
        sw = str(dev.get("switch_dp", 1))
        if "state" in updates and not _is_on(updates["state"]):
            return [{sw: False}]
        state = {**(device or {}), **updates}
        mode = "colour" if state.get("color_mode") == "colour" else "white"
        bright = _clamp_int(state.get("brightness"), 1, 100, 100)
        first = {sw: True} if "state" in updates else {}
        touched = any(k in updates for k in COLOUR_KEYS)
        steps = []
        if mode == "colour" and (touched or "brightness" in updates):
            # Dalam mode warna kecerahan ikut di byte nilai DP 11; DP 3 diabaikan lampu
            if first:
                steps.append(first)
            steps.append({str(dev.get("mode_dp", 2)): "colour"})
            steps.append({str(dev.get("colour_dp", 11)): mesh_hsv(state.get("hue", 0), state.get("saturation", 100), bright)})
            return steps
        if "color_mode" in updates:
            if first:
                steps.append(first)
                first = {}
            steps.append({str(dev.get("mode_dp", 2)): "white"})
        white = dict(first)
        if "brightness" in updates or "color_mode" in updates:
            white[str(dev.get("bright_dp", 3))] = max(10, bright * 10)
        if "white_temp" in updates or "color_mode" in updates:
            white[str(dev.get("temp_dp", 4))] = _clamp_int(state.get("white_temp"), 0, 100, 50) * 10
        if white:
            steps.append(white)
        return steps

    def _send_local(self, tuya_dev_id: str, steps: List[dict]) -> bool:
        """Kirim DP langsung ke gateway di LAN. Gateway tidak pernah membalas perintah,
        jadi 'berhasil' berarti perintah terkirim tanpa gangguan koneksi. Koneksi ke gateway
        kadang putus-sambung, karena itu dicoba ulang beberapa kali."""
        dev = self.local_devices.get(tuya_dev_id)
        if not dev:
            return False
        gw_conf = self.local_gateway
        with self._local_lock:
            for attempt in range(1, self.local_retries + 1):
                gw = None
                try:
                    gw = tinytuya.Device(gw_conf["id"], gw_conf["ip"], gw_conf["local_key"],
                                         version=float(gw_conf.get("version", 3.4)), persist=True)
                    gw.set_socketTimeout(5)
                    gw.set_socketRetryLimit(1)
                    sub = tinytuya.Device(tuya_dev_id, cid=dev["node_id"], parent=gw)
                    for i, dps in enumerate(steps):
                        if i:
                            time.sleep(0.4)  # lampu butuh jeda antara mode (DP 2) dan warna (DP 11)
                        # Jangan tunggu balasan: gateway tidak pernah membalas, menunggu hanya menambah jeda 5 dtk
                        res = sub._send_receive(sub.generate_payload(tinytuya.CONTROL, dps), getresponse=False)
                        if isinstance(res, dict) and res.get("Err"):
                            raise ConnectionError(res.get("Error") or res.get("Err"))
                    time.sleep(0.3)  # beri waktu gateway membaca sebelum koneksi ditutup
                    shown = steps[0] if len(steps) == 1 else steps
                    print(f"[TuyaBridge] 🏠 Perintah lokal terkirim ke '{dev.get('name', tuya_dev_id)}': {shown}")
                    return True
                except Exception as e:
                    print(f"[TuyaBridge] Kirim lokal ke '{dev.get('name', tuya_dev_id)}' gagal (percobaan {attempt}): {e}")
                    time.sleep(1.5)
                finally:
                    if gw:
                        try:
                            gw.close()
                        except Exception:
                            pass
        return False

    def _repeat_local(self, tuya_dev_id: str, steps: List[dict]) -> None:
        """Kirim ulang untuk lampu yang sinyal Bluetooth-nya lemah (tuya_local.devices.<id>.repeat).
        Berhenti bila ada perintah baru untuk lampu yang sama."""
        dev = self.local_devices.get(tuya_dev_id) or {}
        sent_at = self._last_command_at.get(tuya_dev_id, 0)
        for _ in range(int(dev.get("repeat", 1)) - 1):
            time.sleep(float(dev.get("repeat_gap", 2)))
            if self._last_command_at.get(tuya_dev_id, 0) != sent_at:
                return
            self._send_local(tuya_dev_id, steps)

    def push_device_update(self, device_id: str, updates: dict, tuya_id: Optional[str] = None,
                           device: Optional[dict] = None):
        """Mengirim perintah perubahan state / brightness: lokal lewat gateway dulu, Tuya Cloud sebagai cadangan."""
        if not self.enabled or not (self.cloud or self.local_devices):
            return

        # ID Tuya disimpan di database perangkat; mapping config.yaml hanya cadangan untuk data lama
        tuya_dev_id = tuya_id if tuya_id is not None else self.device_mappings.get(device_id)
        if not tuya_dev_id:
            # Tidak ada mapping untuk device_id ini, lewati
            return

        # Anti-Flicker & Debounce: Jika status yang diminta sama dengan yang baru saja dikirim (< 5 detik), abaikan.
        # Hanya untuk perintah nyala/mati murni; perubahan kecerahan/warna membawa state "on" dan tidak boleh terbuang.
        if set(updates) == {"state"}:
            is_on = (str(updates["state"]).lower() in ["on", "true", "1", "nyalakan", "buka"])
            last_state, last_time = self._last_sent_states.get(tuya_dev_id, (None, 0))
            if last_state == is_on and (time.time() - last_time) < 5.0:
                return
            self._last_sent_states[tuya_dev_id] = (is_on, time.time())

        self._last_command_at[tuya_dev_id] = time.time()
        updates = dict(updates)

        def _worker():
            try:
                # Nyala/mati, kecerahan dan warna: coba lokal dulu, cloud hanya bila gateway tidak terjangkau
                steps = self._local_steps(tuya_dev_id, updates, device) if tuya_dev_id in self.local_devices else []
                if steps:
                    if self._send_local(tuya_dev_id, steps):
                        if self._db:
                            self._db.set_device_report(device_id, {"unresponsive": False})
                        self._repeat_local(tuya_dev_id, steps)
                        return
                    print(f"[TuyaBridge] Gateway lokal tidak terjangkau, pakai Tuya Cloud untuk '{device_id}'")
                    if not ({"state", "brightness"} & updates.keys()):
                        return  # Tuya Cloud tidak mendukung warna lampu Bluetooth ini
                if not self.cloud:
                    return

                commands = []
                
                # Cari kode switch yang cocok
                switch_code = self._device_code_cache.get(tuya_dev_id, "switch_led")
                
                # Handler State ON/OFF
                if "state" in updates:
                    is_on = (str(updates["state"]).lower() in ["on", "true", "1", "nyalakan", "buka"])
                    commands.append({"code": switch_code, "value": is_on})
                
                # Handler Brightness (1-100% -> 10-1000)
                if "brightness" in updates and updates.get("state") != "off":
                    try:
                        val_pct = int(updates["brightness"])
                        val_pct = max(1, min(100, val_pct))
                        bright_val = int(val_pct * 10)
                        commands.append({"code": "bright_value_v2", "value": bright_val})
                    except Exception:
                        pass

                if not commands:
                    return

                payload = {"commands": commands}
                print(f"[TuyaBridge] 📡 Mengirim perintah ke Tuya Dev ID '{tuya_dev_id}': {payload}")
                res = self.cloud.sendcommand(tuya_dev_id, payload)
                
                # Jika gagal karena kode DP tidak cocok, coba fallback ke switch_1 / switch
                if res and not res.get("success"):
                    if res.get("code") in [1106, 2008, 1100] and switch_code == "switch_led":
                        fallback_code = "switch_1"
                        commands = [{"code": fallback_code, "value": (str(updates.get("state", "on")).lower() in ["on", "true", "1"])}]
                        res_fallback = self.cloud.sendcommand(tuya_dev_id, {"commands": commands})
                        if res_fallback and res_fallback.get("success"):
                            self._device_code_cache[tuya_dev_id] = fallback_code
                            print(f"[TuyaBridge] ✅ Berhasil kontrol lampu fisik '{device_id}' via fallback ({fallback_code})")
                            return

                if res and res.get("success"):
                    print(f"[TuyaBridge] 📨 Perintah diterima Tuya Cloud untuk '{device_id}' ({tuya_dev_id}), cek respons lampu...")
                    if "state" in updates:
                        want = "on" if (str(updates["state"]).lower() in ["on", "true", "1", "nyalakan", "buka"]) else "off"
                        self._verify_state(device_id, tuya_dev_id, want)
                else:
                    print(f"[TuyaBridge Warning] Respon Tuya Cloud: {res}")
            except Exception as e:
                print(f"[TuyaBridge Error] Gagal kirim perintah ke Tuya: {e}")

        threading.Thread(target=_worker, daemon=True).start()

    def _verify_state(self, device_id: str, tuya_dev_id: str, want: str) -> None:
        """Pastikan perangkat fisik benar-benar berubah. Tuya Cloud menjawab 'success' begitu perintah
        diteruskan ke gateway, walau lampu Bluetooth di luar jangkauan tidak pernah menerimanya."""
        sent_at = self._last_command_at.get(tuya_dev_id, 0)
        report = {}
        for delay in self.verify_delays:
            time.sleep(delay)
            if self._last_command_at.get(tuya_dev_id, 0) != sent_at:
                return  # ada perintah baru, biarkan pengecekan berikutnya yang menilai
            try:
                report = self._read_reports([tuya_dev_id]).get(tuya_dev_id) or {}
            except Exception as e:
                print(f"[TuyaBridge] Cek respons '{device_id}' gagal: {e}")
                return
            if report.get("online") is not False and "state" not in report:
                # Tuya tidak melaporkan nyala/mati perangkat ini (umum untuk lampu Bluetooth lewat gateway);
                # tidak bisa dinilai, jadi jangan tandai tidak merespons.
                if self._db:
                    self._db.set_device_report(device_id, {"unresponsive": False})
                return
            if report.get("state") == want and report.get("online") is not False:
                print(f"[TuyaBridge] ✅ Lampu fisik '{device_id}' terkonfirmasi {want}")
                if self._db:
                    self._db.set_device_report(device_id, {"unresponsive": False, "online": True})
                return
        print(f"[TuyaBridge Warning] ⚠️ '{device_id}' tidak merespons (diminta {want}, dilaporkan "
              f"{report.get('state', '?')}, online={report.get('online', '?')}) — mungkin di luar jangkauan gateway")
        if self._db:
            fields = {"unresponsive": True}
            if report.get("state") in ("on", "off"):
                fields["state"] = report["state"]
            if "online" in report:
                fields["online"] = report["online"]
            self._db.set_device_report(device_id, fields)

    # ---------- Daftar perangkat akun Smart Life (untuk fitur Tambah Perangkat) ----------
    def _online_map(self, tuya_ids: List[str]) -> Dict[str, dict]:
        """Info perangkat (termasuk online) untuk banyak ID sekaligus, 20 ID per panggilan API."""
        info = {}
        for i in range(0, len(tuya_ids), 20):
            chunk = tuya_ids[i:i + 20]
            res = self.cloud.cloudrequest("/v1.0/devices", query={"device_ids": ",".join(chunk)})
            if res and res.get("success"):
                for d in (res.get("result") or {}).get("devices", []):
                    info[d.get("id")] = d
        return info

    def list_cloud_devices(self) -> List[dict]:
        """Semua perangkat di akun Tuya / Smart Life, tanpa gateway."""
        if not self.enabled or not self.cloud:
            raise RuntimeError("Tuya belum aktif di config.yaml")
        devices = self.cloud.getdevices(verbose=False)
        if not isinstance(devices, list):
            raise RuntimeError(f"Gagal mengambil daftar perangkat Tuya: {devices}")
        info = self._online_map([d["id"] for d in devices if d.get("id")])
        result = []
        for d in devices:
            category = d.get("category", "")
            if category.startswith("wg"):
                continue  # gateway, tidak bisa dinyalakan/dimatikan
            result.append({
                "tuya_id": d.get("id"),
                "name": d.get("name") or d.get("product_name") or d.get("id"),
                "product_name": d.get("product_name", ""),
                "category": category,
                "suggested_type": CATEGORY_TYPES.get(category, "switch"),
                "online": bool(info.get(d.get("id"), {}).get("online")),
                "via_gateway": bool(d.get("gateway_id")),
            })
        result.sort(key=lambda x: (not x["online"], x["name"].lower()))
        return result

    # ---------- Sinkronisasi status dari Tuya ke BUDI ----------
    def _read_reports(self, tuya_ids: List[str]) -> Dict[str, dict]:
        """Online + nyala/mati + kecerahan yang dilaporkan Tuya. Field yang tidak dilaporkan tidak diisi."""
        reports = {tid: {} for tid in tuya_ids}
        for tid, d in self._online_map(tuya_ids).items():
            if tid in reports:
                reports[tid]["online"] = bool(d.get("online"))
        for i in range(0, len(tuya_ids), 20):
            chunk = tuya_ids[i:i + 20]
            res = self.cloud.cloudrequest("/v1.0/iot-03/devices/status", query={"device_ids": ",".join(chunk)})
            if not (res and res.get("success")):
                continue
            for item in res.get("result") or []:
                status = {s.get("code"): s.get("value") for s in item.get("status") or []}
                report = reports.get(item.get("id"))
                if report is None or not status:
                    continue
                for code in SWITCH_CODES:
                    if code in status:
                        report["state"] = "on" if status[code] else "off"
                        break
                if "bright_value_v2" in status:
                    report["brightness"] = max(1, min(100, round(int(status["bright_value_v2"]) / 10)))
        return reports

    def sync_now(self, db) -> None:
        devices = [d for d in db.get_all_devices() if d.get("tuya_id")]
        if not devices:
            return
        reports = self._read_reports([d["tuya_id"] for d in devices])
        now = time.time()
        for d in devices:
            report = reports.get(d["tuya_id"]) or {}
            # Abaikan status sesaat setelah BUDI mengirim perintah (cloud masih membawa status lama)
            # Perangkat yang dikendalikan lokal: status nyala/mati di cloud tidak ikut berubah (basi), jadi abaikan
            if now - self._last_command_at.get(d["tuya_id"], 0) < 45 or d["tuya_id"] in self.local_devices:
                report.pop("state", None)
                report.pop("brightness", None)
            if report.get("state") == "off":
                report.pop("brightness", None)
            # Status online Tuya untuk perangkat Bluetooth lewat gateway sering naik-turun sesaat;
            # tandai offline hanya bila terus-menerus offline melewati masa tenggang.
            if report.get("online") is False:
                since = self._offline_since.setdefault(d["tuya_id"], now)
                if now - since < self.offline_grace:
                    report.pop("online")
            elif report.get("online") is True:
                self._offline_since.pop(d["tuya_id"], None)
            if report:
                db.set_device_report(d["id"], report)

    def start_sync(self, db) -> None:
        """Polling ringan: tiap 15 detik saat ada yang membuka aplikasi, tiap 5 menit saat tidak ada."""
        self._db = db
        if not self.enabled or not self.cloud or self._sync_thread:
            return

        def _loop():
            time.sleep(5)
            while True:
                try:
                    self.sync_now(db)
                except Exception as e:
                    print(f"[TuyaBridge] Sinkronisasi status gagal: {e}")
                interval = self.sync_active_interval if db.has_viewers() else self.sync_idle_interval
                self._sync_wakeup.wait(interval)
                self._sync_wakeup.clear()

        self._sync_thread = threading.Thread(target=_loop, daemon=True)
        self._sync_thread.start()
        print(f"[TuyaBridge] 🔄 Sinkronisasi status aktif ({self.sync_active_interval} dtk saat aplikasi dibuka, {self.sync_idle_interval} dtk saat idle)")

    def request_sync(self) -> None:
        """Minta sinkronisasi segera (mis. saat aplikasi baru dibuka)."""
        self._sync_wakeup.set()
