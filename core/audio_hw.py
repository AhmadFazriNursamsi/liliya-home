import os
import subprocess

BASE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# Ada = mode pamer: suara Budi ikut ke speaker musik (skills.music_output). Dibuat/dihapus
# oleh perintah `clova pamer` / `clova normal` di server; tidak butuh restart.
VOICE_TO_MUSIC_FLAG = os.path.join(BASE_DIR, "data", "suara_ke_bluetooth")


def pulse_env() -> dict:
    """Layanan systemd tidak punya XDG_RUNTIME_DIR; arahkan klien Pulse ke PipeWire user ini."""
    env = dict(os.environ)
    runtime = env.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}"
    env.setdefault("XDG_RUNTIME_DIR", runtime)
    env.setdefault("PULSE_SERVER", f"unix:{runtime}/pulse/native")
    return env


def pulse_sink_available(sink: str | None) -> bool:
    """True bila sink PipeWire itu sedang ada (mis. speaker Bluetooth tersambung)."""
    if not sink:
        return False
    try:
        res = subprocess.run(["pactl", "list", "short", "sinks"], capture_output=True,
                             text=True, timeout=5, env=pulse_env())
        return any(line.split("\t")[1:2] == [sink] for line in res.stdout.splitlines())
    except Exception as e:
        print(f"[Audio Warning] Gagal cek sink {sink}: {e}")
        return False


def voice_sink(music_sink: str | None) -> str | None:
    """Sink untuk suara Budi: speaker musik hanya saat mode pamer & tersambung, selain itu None."""
    if music_sink and os.path.exists(VOICE_TO_MUSIC_FLAG) and pulse_sink_available(music_sink):
        return music_sink
    return None

def auto_unmute_hardware_audio():
    """
    Otomatis membuka saklar DAC hardware STB (S905X & USB) pada level 0dB optimal (255)
    agar sinyal hardware analog tidak tenggelam di bawah noise floor.
    """
    cmds = [
        # S905X Built-in AV Jack Codec Routing (Card 0 dan Card 1)
        "amixer -c 0 cset name='AIU ACODEC SRC' 'I2S' 2>/dev/null || true",
        "amixer -c 0 sset 'AIU ACODEC OUT EN' on 2>/dev/null || true",
        "amixer -c 0 cset name='ACODEC Playback Volume' 255 2>/dev/null || true",
        "amixer -c 0 set 'Master' 100% unmute 2>/dev/null || true",
        "amixer -c 0 set 'PCM' 100% unmute 2>/dev/null || true",
        "amixer -c 0 set 'Speaker' 100% unmute 2>/dev/null || true",
        "amixer -c 0 set 'ACODEC' 100% unmute 2>/dev/null || true",

        "amixer -c 1 cset name='AIU ACODEC SRC' 'I2S' 2>/dev/null || true",
        "amixer -c 1 sset 'AIU ACODEC OUT EN' on 2>/dev/null || true",
        "amixer -c 1 cset name='ACODEC Playback Volume' 255 2>/dev/null || true",
        "amixer -c 1 set 'Master' 100% unmute 2>/dev/null || true",
        "amixer -c 1 set 'PCM' 100% unmute 2>/dev/null || true",
        "amixer -c 1 set 'Speaker' 100% unmute 2>/dev/null || true",
        "amixer -c 1 set 'ACODEC' 100% unmute 2>/dev/null || true",
    ]
    for cmd in cmds:
        try:
            subprocess.run(cmd, shell=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        except Exception:
            pass

def find_active_playback_device() -> str:
    """Mencari kartu suara output aktif (S905X AV jack atau USB Audio)."""
    try:
        res = subprocess.run(['aplay', '-l'], capture_output=True, text=True)
        out = res.stdout
        for line in out.splitlines():
            if 'card ' in line and 'S905X' in line:
                card_num = line.split()[1].replace(':', '')
                return f"plughw:{card_num},0"
            elif 'card ' in line and ('USB' in line or 'Audio' in line):
                card_num = line.split()[1].replace(':', '')
                return f"plughw:{card_num},0"
    except Exception:
        pass
    return "plughw:1,0"
