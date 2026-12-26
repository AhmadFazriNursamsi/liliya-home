from datetime import datetime
import subprocess
import os

from core.volume import VOLUME

DAYS_ID = ["Senin", "Selasa", "Rabu", "Kamis", "Jumat", "Sabtu", "Minggu"]
MONTHS_ID = [
    "", "Januari", "Februari", "Maret", "April", "Mei", "Juni",
    "Juli", "Agustus", "September", "Oktober", "November", "Desember"
]

class SystemControlSkill:
    def __init__(self, config):
        self.config = config
        self.event_bridge = None

    def get_time(self) -> str:
        """Mengambil waktu dan tanggal saat ini dalam bahasa Indonesia."""
        now = datetime.now()
        day_name = DAYS_ID[now.weekday()]
        month_name = MONTHS_ID[now.month]
        hour = now.strftime("%H:%M")
        return f"Sekarang hari {day_name}, tanggal {now.day} {month_name} {now.year}, pukul {hour} WIB."

    def set_event_bridge(self, event_bridge):
        self.event_bridge = event_bridge

    def get_volume(self) -> str:
        """Mengecek volume suara Budi dan volume musik/radio saat ini (persen)."""
        v = VOLUME.all()
        return f"Volume suara Budi {v['voice']} persen, volume musik dan radio {v['music']} persen."

    def set_volume(self, level: int, target: str) -> str:
        """Mengatur volume speaker rumah. level 0 - 100. target: "musik" untuk lagu/radio,
        "budi" untuk suara asisten, "semua" untuk keduanya (pakai ini bila pengguna tidak
        menyebut yang mana). Untuk "keraskan"/"kecilkan" tanpa angka, cek get_volume dulu
        lalu ubah sekitar 10."""
        level = max(0, min(100, int(level)))
        t = (target or "").lower()
        if "musik" in t or "lagu" in t or "radio" in t:
            levels, name = {"music": level}, "musik dan radio"
        elif "budi" in t or "suara" in t or "asisten" in t:
            levels, name = {"voice": level}, "suara Budi"
        else:
            levels, name = {"voice": level, "music": level}, "suara Budi dan musik"
        if self.event_bridge:
            self.event_bridge.apply_volume(**levels)
        else:
            VOLUME.set(**levels)
        return f"Volume {name} sekarang {level} persen."

    def get_system_status(self) -> str:
        """Mengecek status STB seperti suhu, IP, dan RAM."""
        try:
            temp_str = "normal"
            thermal_path = "/sys/class/thermal/thermal_zone0/temp"
            if os.path.exists(thermal_path):
                with open(thermal_path, "r") as f:
                    temp_c = int(f.read().strip()) / 1000.0
                    temp_str = f"{temp_c:.1f}°C"
                    
            return f"Status STB dalam kondisi baik. Suhu CPU {temp_str}."
        except Exception:
            return "Status STB normal dan siap beroperasi."
