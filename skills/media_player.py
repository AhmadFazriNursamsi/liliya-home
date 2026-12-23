import glob
import os
import shutil
import signal
import subprocess
import threading
import time
from core.audio_hw import find_active_playback_device, auto_unmute_hardware_audio

RADIO_STATIONS = {
    "prambors": "https://stream.radiojar.com/7csmg90fuqruv",
    "gen fm": "https://stream.radiojar.com/078r4uvfuqruv",
    "jak fm": "https://stream.radiojar.com/84u8v8vfuqruv",
    "hard rock": "https://stream.radiojar.com/v2m6b4vfuqruv",
    "elshinta": "https://stream.elshinta.com/live"
}


def _last_error(stderr) -> str:
    """Baris ERROR/terakhir dari keluaran yt-dlp, agar kegagalan terlihat di log."""
    lines = [l for l in (stderr or "").splitlines() if l.strip()]
    errs = [l for l in lines if l.startswith("ERROR")]
    return ((errs or lines or ["(tanpa pesan)"])[-1])[:240]

class MediaPlayerSkill:
    def __init__(self, config, event_bridge=None):
        self.config = config.get("skills", {})
        self.event_bridge = event_bridge
        self.current_process = None
        self.current_title = ""
        self.is_paused = False
        self.lock = threading.Lock()
        self.cache_dir = "/tmp/stb_assistant_music"
        os.makedirs(self.cache_dir, exist_ok=True)

    def set_event_bridge(self, event_bridge):
        self.event_bridge = event_bridge

    def _wait_for_tts_finish(self):
        """Menunggu sampai suara balasan TTS (aplay) selesai berbicara di speaker."""
        for _ in range(40):
            res = subprocess.run(["pgrep", "aplay"], capture_output=True, text=True)
            if not res.stdout.strip():
                break
            time.sleep(0.15)
        time.sleep(0.3)

    def _music_sink(self) -> str | None:
        """Sink PipeWire untuk musik & radio (`skills.music_output`, mis. speaker Bluetooth).

        None bila tidak diatur atau sink itu sedang tidak ada (speaker BT putus / dipakai HP),
        sehingga musik kembali ke speaker STB.
        """
        sink = (self.config.get("music_output") or "").strip()
        if not sink or not shutil.which("pactl"):
            return None
        try:
            res = subprocess.run(["pactl", "list", "short", "sinks"], capture_output=True,
                                 text=True, timeout=5, env=self._pulse_env())
            if any(line.split("\t")[1:2] == [sink] for line in res.stdout.splitlines()):
                return sink
        except Exception as e:
            print(f"[MediaPlayer Warning] Gagal cek speaker musik: {e}")
        return None

    @staticmethod
    def _pulse_env() -> dict:
        """Layanan systemd tidak punya XDG_RUNTIME_DIR; arahkan klien Pulse ke PipeWire user ini."""
        env = dict(os.environ)
        runtime = env.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}"
        env.setdefault("XDG_RUNTIME_DIR", runtime)
        env.setdefault("PULSE_SERVER", f"unix:{runtime}/pulse/native")
        return env

    def _start_player(self, file_or_url: str, music: bool = False) -> tuple[subprocess.Popen, str]:
        """Jalankan pemutar. music=True (radio/YouTube) memakai `music_output` bila tersambung."""
        sink = self._music_sink() if music else None
        if sink and shutil.which("mpv"):
            cmd = self._get_player_cmd(file_or_url, pulse_sink=sink)
            return subprocess.Popen(cmd, env=self._pulse_env()), "Speaker Bluetooth"
        return subprocess.Popen(self._get_player_cmd(file_or_url)), "Speaker STB"

    def _get_player_cmd(self, file_or_url: str, pulse_sink: str | None = None) -> list[str]:
        target_dev = find_active_playback_device()
        if shutil.which("mpv"):
            output = ["--ao=pulse", f"--audio-device=pulse/{pulse_sink}"] if pulse_sink else \
                     ["--ao=alsa", f"--audio-device=alsa/{target_dev}"]
            return [
                "mpv",
                "--no-video",
                "--really-quiet",
                *output,
                "--volume=70",
                "--user-agent=Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36",
                file_or_url
            ]
        elif shutil.which("ffplay"):
            return [
                "ffplay",
                "-nodisp",
                "-autoexit",
                "-loglevel", "quiet",
                "-volume", "70",
                "-user_agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36",
                file_or_url
            ]
        return ["mpv", "--no-video", file_or_url]

    def pause_music(self):
        with self.lock:
            if self.current_process and self.current_process.poll() is None and not self.is_paused:
                try:
                    os.kill(self.current_process.pid, signal.SIGSTOP)
                    self.is_paused = True
                    print(f"[MediaPlayer] ⏸️ Musik dijeda: {self.current_title}")
                except Exception as e:
                    print(f"[MediaPlayer Warning] Gagal pause: {e}")

    def resume_music(self):
        with self.lock:
            if self.current_process and self.current_process.poll() is None and self.is_paused:
                try:
                    os.kill(self.current_process.pid, signal.SIGCONT)
                    self.is_paused = False
                    print(f"[MediaPlayer] ▶️ Melanjutkan musik: {self.current_title}")
                except Exception as e:
                    print(f"[MediaPlayer Warning] Gagal resume: {e}")

    def stop_music(self) -> str:
        with self.lock:
            self.is_paused = False
            if self.current_process:
                try:
                    self.current_process.terminate()
                    self.current_process.wait(timeout=1.0)
                except Exception:
                    try:
                        self.current_process.kill()
                    except Exception:
                        pass
                self.current_process = None
                
            try:
                subprocess.run(["pkill", "-9", "mpv"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                subprocess.run(["pkill", "-9", "ffplay"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            except Exception:
                pass
                
            time.sleep(0.3)
            title = self.current_title
            self.current_title = ""
            if self.event_bridge:
                self.event_bridge.broadcast_now_playing("")
            return f"Musik '{title}' telah dihentikan." if title else "Musik telah dihentikan."

    def is_playing(self) -> bool:
        with self.lock:
            return self.current_process is not None and self.current_process.poll() is None

    def play_radio(self, station_name: str) -> str:
        self.stop_music()
        station_key = station_name.lower().strip()
        stream_url = None
        
        for name, url in RADIO_STATIONS.items():
            if name in station_key or station_key in name:
                stream_url = url
                station_name = name.title()
                break
                
        if not stream_url:
            station_name = "Prambors FM"
            stream_url = RADIO_STATIONS["prambors"]

        self.play_stream(stream_url, f"Radio {station_name}", stop_first=False)
        return f"Memutar radio {station_name} sekarang."

    def play_stream(self, stream_url: str, title: str, stop_first: bool = True) -> None:
        """Memutar siaran radio internet di speaker STB (dipakai perintah suara dan tab Radio)."""
        if stop_first:
            self.stop_music()
        self.current_title = title
        if self.event_bridge:
            self.event_bridge.broadcast_now_playing(f"⏳ Memutar: {title}")

        def _play():
            self._wait_for_tts_finish()
            auto_unmute_hardware_audio()
            with self.lock:
                if self.current_title != title:
                    return  # sudah diganti/dihentikan sebelum sempat diputar
                self.is_paused = False
                proc, where = self._start_player(stream_url, music=True)
                self.current_process = proc
                print(f"[MediaPlayer] 📻 Sedang Memutar Radio di {where}: {title}")
                if self.event_bridge:
                    self.event_bridge.broadcast_now_playing(f"📻 {title}")
            # Siaran putus / gagal dibuka: kosongkan status "sedang diputar"
            proc.wait()
            with self.lock:
                if self.current_process is proc and self.current_title == title:
                    self.current_process = None
                    self.current_title = ""
                    print(f"[MediaPlayer] 📻 Siaran berhenti: {title}")
                    if self.event_bridge:
                        self.event_bridge.broadcast_now_playing("")

        threading.Thread(target=_play, daemon=True).start()

    def play_youtube(self, query: str) -> str:
        self.stop_music()
        search_query = query.strip()
        if not any(w in search_query.lower() for w in ["lagu", "song", "dan", "official", "audio"]):
            search_query += " audio"
            
        title_display = query.title()
        self.current_title = title_display
        if self.event_bridge:
            self.event_bridge.broadcast_now_playing(f"⏳ Memuat: {title_display}...")
            
        print(f"[MediaPlayer] 🔍 Mencari lagu YouTube untuk Speaker STB: '{search_query}'")

        def _fetch_and_play():
            try:
                yt_bin = shutil.which("yt-dlp") or "/usr/local/bin/yt-dlp" or "yt-dlp"
                
                # 1. Ekstraksi URL streaming langsung. Klien dipilih otomatis oleh yt-dlp: memaksa
                #    player_client=android,mweb (Des 2026) hanya menghasilkan gambar tanpa runtime JavaScript.
                stream_cmd = [
                    yt_bin,
                    "--no-check-certificates",
                    "--geo-bypass",
                    "-f", "ba/b",
                    "-g",
                    f"ytsearch1:{search_query}"
                ]
                res_url = subprocess.run(stream_cmd, capture_output=True, text=True, timeout=20)
                stream_url = res_url.stdout.strip().splitlines()[0] if (res_url and res_url.stdout) else ""
                if not stream_url:
                    print(f"[MediaPlayer] ⚠️ URL stream gagal: {_last_error(res_url.stderr)}")

                # 2. Tunggu sampai suara respon BUDI (TTS aplay) selesai membaca di speaker STB
                self._wait_for_tts_finish()
                auto_unmute_hardware_audio()

                if stream_url:
                    with self.lock:
                        self.is_paused = False
                        self.current_process, where = self._start_player(stream_url, music=True)
                        print(f"[MediaPlayer] ▶️ Memutar Lagu di {where}: {title_display}")
                        if self.event_bridge:
                            self.event_bridge.broadcast_now_playing(f"🎵 {title_display}")
                        return

                # 3. Fallback: Download cepat ke /tmp dan putar file lokal (100% tahan banting)
                print(f"[MediaPlayer] ⬇️ Mengunduh audio fallback untuk '{title_display}'...")
                dl_file = os.path.join(self.cache_dir, "current_song.opus")
                if os.path.exists(dl_file):
                    try: os.remove(dl_file)
                    except: pass

                dl_cmd = [
                    yt_bin,
                    "--no-check-certificates",
                    "--geo-bypass",
                    "-f", "ba/b",
                    "-o", dl_file,
                    f"ytsearch1:{search_query}"
                ]
                res_dl = subprocess.run(dl_cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True, timeout=25)

                if os.path.exists(dl_file):
                    with self.lock:
                        self.is_paused = False
                        self.current_process, where = self._start_player(dl_file, music=True)
                        print(f"[MediaPlayer] ▶️ Memutar Audio Lokal di {where}: {title_display}")
                        if self.event_bridge:
                            self.event_bridge.broadcast_now_playing(f"🎵 {title_display}")
                        return
                print(f"[MediaPlayer] ❌ Lagu '{title_display}' gagal diunduh: {_last_error(res_dl.stderr)}")
                if self.event_bridge:
                    self.event_bridge.broadcast_now_playing("")

            except Exception as e:
                print(f"[MediaPlayer Error] {e}")

        threading.Thread(target=_fetch_and_play, daemon=True).start()
        return f"Baik, memutar {query} untuk Anda."

    def play_file(self, file_path: str, title: str = "Audio") -> str:
        """Memutar file audio lokal (misal: adzan, nada alarm, file musik lokal)."""
        self.stop_music()
        title_display = title if title else os.path.basename(file_path)
        self.current_title = title_display
        
        if self.event_bridge:
            self.event_bridge.broadcast_now_playing(f"⏳ Memuat: {title_display}")

        def _play():
            self._wait_for_tts_finish()
            auto_unmute_hardware_audio()
            with self.lock:
                self.is_paused = False
                cmd = self._get_player_cmd(file_path)
                self.current_process = subprocess.Popen(cmd)
                print(f"[MediaPlayer] 🔊 Memutar File Audio: {title_display}")
                if self.event_bridge:
                    self.event_bridge.broadcast_now_playing(title_display)
                    
            # Tunggu proses selesai
            if self.current_process:
                self.current_process.wait()
                with self.lock:
                    if self.current_title == title_display:
                        self.current_title = ""
                        if self.event_bridge:
                            self.event_bridge.broadcast_now_playing("")

        threading.Thread(target=_play, daemon=True).start()
        return f"Memutar {title_display} sekarang."
