import glob
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import threading
import time
from core.audio_hw import (find_active_playback_device, auto_unmute_hardware_audio,
                           pulse_env, pulse_sink_available)
from core.volume import VOLUME

RADIO_STATIONS = {
    "prambors": "https://stream.radiojar.com/7csmg90fuqruv",
    "gen fm": "https://stream.radiojar.com/078r4uvfuqruv",
    "jak fm": "https://stream.radiojar.com/84u8v8vfuqruv",
    "hard rock": "https://stream.radiojar.com/v2m6b4vfuqruv",
    "elshinta": "https://stream.elshinta.com/live"
}


PLAYER_CHECK_S = 5  # pemutar yang mati sebelum ini dianggap gagal (link kedaluwarsa, 403, dsb.)
_URL_RE = re.compile(r"https?://\S+")


def _find_url(text: str) -> str | None:
    """Link di dalam permintaan (mis. 'putar ini https://youtu.be/...'), untuk diputar langsung."""
    m = _URL_RE.search(text or "")
    return m.group(0).rstrip(".,)") if m else None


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
        self._request_id = 0  # naik tiap lagu baru/stop; pencarian lama tidak boleh memutar
        self._status = {"state": "idle", "since": 0.0}
        self.cache_dir = "/tmp/stb_assistant_music"
        os.makedirs(self.cache_dir, exist_ok=True)
        self._ipc_path = os.path.join(self.cache_dir, "mpv.sock")  # ubah volume saat lagu berjalan
        self._bt_gain = None  # penguat dasar bila musik keluar di speaker Bluetooth, None = kabel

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
        return sink if pulse_sink_available(sink) else None

    def _start_player(self, file_or_url: str, music: bool = False) -> tuple[subprocess.Popen, str]:
        """Jalankan pemutar. music=True (radio/YouTube) memakai `music_output` bila tersambung."""
        sink = self._music_sink() if music else None
        if music:
            self._bt_gain = float(self.config.get("music_gain_db", 6)) if sink else None
        if sink and shutil.which("mpv"):
            cmd = self._get_player_cmd(file_or_url, pulse_sink=sink, music=True)
            return subprocess.Popen(cmd, env=pulse_env()), "Speaker Bluetooth"
        return subprocess.Popen(self._get_player_cmd(file_or_url, music=music)), "Speaker STB"

    def apply_volume(self) -> bool:
        """Terapkan volume musik ke pemutar yang sedang jalan (tanpa mengulang lagu)."""
        cmd = {"command": ["af", "set", f"lavfi=[{VOLUME.audio_filter('music', self._bt_gain)}]"]}
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                s.settimeout(1.0)
                s.connect(self._ipc_path)
                s.sendall((json.dumps(cmd) + "\n").encode())
                return b'"success"' in s.recv(4096)
        except OSError:
            return False  # tidak ada musik yang jalan; volume dipakai saat lagu berikutnya mulai

    def _get_player_cmd(self, file_or_url: str, pulse_sink: str | None = None, music: bool = False) -> list[str]:
        """music=True: volume dari slider musik. False (adzan, alarm): volume tetap."""
        target_dev = find_active_playback_device()
        if shutil.which("mpv"):
            output = ["--ao=pulse", f"--audio-device=pulse/{pulse_sink}"] if pulse_sink else \
                     ["--ao=alsa", f"--audio-device=alsa/{target_dev}"]
            volume = 70
            if music:
                volume = 100  # keras-pelannya diatur penguat + limiter di bawah
                output += [f"--af=lavfi=[{VOLUME.audio_filter('music', self._bt_gain)}]",
                           f"--input-ipc-server={self._ipc_path}"]
            return [
                "mpv",
                "--no-video",
                "--really-quiet",
                *output,
                f"--volume={volume}",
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
            self._request_id += 1
            self._set_status("idle")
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
                self._set_status("diputar", title=title, where=where)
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
        """Cari dan putar lagu/musik dari YouTube. Isi query dengan judul lagu dan/atau penyanyi,
        atau link YouTube apa adanya bila pengguna memberikan link. Pencarian berjalan di latar
        belakang beberapa detik; cek hasilnya dengan get_now_playing."""
        self.stop_music()
        query = (query or "").strip()
        link = _find_url(query)
        if link:
            target, title_display = link, "lagu dari link YouTube"
        else:
            target = query
            if not any(w in target.lower() for w in ["lagu", "song", "dan", "official", "audio"]):
                target += " audio"
            target = f"ytsearch1:{target}"
            title_display = query.title()

        with self.lock:
            self._request_id += 1
            req = self._request_id
            self.current_title = title_display
            self._set_status("mencari", query=query, title=title_display)
        if self.event_bridge:
            self.event_bridge.broadcast_now_playing(f"⏳ Memuat: {title_display}...")
        print(f"[MediaPlayer] 🔍 Mencari lagu YouTube: '{target}'")

        threading.Thread(target=self._fetch_and_play_youtube, args=(req, target, title_display, query),
                         daemon=True).start()
        if link:
            return "Sebentar, saya putarkan lagu dari link YouTube tersebut."
        return f"Sebentar, saya carikan lagu {query}."

    def _still_current(self, req: int) -> bool:
        return self._request_id == req

    def _launch_and_check(self, req: int, source: str, title: str) -> bool:
        """Jalankan pemutar; True bila masih berjalan setelah beberapa detik pertama."""
        with self.lock:
            if not self._still_current(req):
                return True  # sudah diganti/dihentikan; jangan dianggap gagal
            self.is_paused = False
            proc, where = self._start_player(source, music=True)
            self.current_process = proc
            self.current_title = title
            self._set_status("diputar", query=self._status.get("query", ""), title=title, where=where)
        print(f"[MediaPlayer] ▶️ Memutar Lagu di {where}: {title}")
        if self.event_bridge:
            self.event_bridge.broadcast_now_playing(f"🎵 {title}")
        try:
            proc.wait(timeout=PLAYER_CHECK_S)
        except subprocess.TimeoutExpired:
            threading.Thread(target=self._clear_when_done, args=(req, proc, title), daemon=True).start()
            return True
        if not self._still_current(req):
            return True
        print(f"[MediaPlayer] ⚠️ Pemutar berhenti dalam {PLAYER_CHECK_S} dtk (kode {proc.returncode}): {title}")
        return False

    def _clear_when_done(self, req: int, proc: subprocess.Popen, title: str):
        """Lagu selesai/berhenti: kosongkan status "sedang diputar"."""
        proc.wait()
        with self.lock:
            if self._still_current(req) and self.current_process is proc:
                self.current_process = None
                self.current_title = ""
                self._set_status("selesai", title=title)
                print(f"[MediaPlayer] ⏹️ Lagu selesai: {title}")
                if self.event_bridge:
                    self.event_bridge.broadcast_now_playing("")

    def _fetch_and_play_youtube(self, req: int, target: str, title: str, query: str):
        yt_bin = shutil.which("yt-dlp") or "/usr/local/bin/yt-dlp"
        base = [yt_bin, "--no-check-certificates", "--geo-bypass", "--no-playlist", "-f", "ba/b"]
        error = ""
        try:
            # 1. Judul asli + URL stream langsung. Klien dipilih otomatis oleh yt-dlp: memaksa
            #    player_client=android,mweb (Des 2026) hanya menghasilkan gambar tanpa runtime JavaScript.
            res = subprocess.run(base + ["--print", "title", "--print", "urls", target],
                                 capture_output=True, text=True, timeout=25)
            lines = [l.strip() for l in (res.stdout or "").splitlines() if l.strip()]
            urls = [l for l in lines if l.startswith("http")]
            names = [l for l in lines if not l.startswith("http")]
            if names:
                title = names[0]
            if not urls:
                error = _last_error(res.stderr)
                print(f"[MediaPlayer] ⚠️ URL stream gagal: {error}")

            # 2. Tunggu sampai suara respon BUDI selesai dibacakan
            self._wait_for_tts_finish()
            if not self._still_current(req):
                return
            auto_unmute_hardware_audio()
            if urls and self._launch_and_check(req, urls[0], title):
                return

            # 3. Cadangan: unduh dulu lalu putar file lokal
            if not self._still_current(req):
                return
            with self.lock:
                self._set_status("mencari", query=query, title=title)
            print(f"[MediaPlayer] ⬇️ Mengunduh audio cadangan untuk '{title}'...")
            dl_file = os.path.join(self.cache_dir, "current_song.opus")
            try:
                os.remove(dl_file)
            except OSError:
                pass
            res_dl = subprocess.run(base + ["-o", dl_file, target], stdout=subprocess.DEVNULL,
                                    stderr=subprocess.PIPE, text=True, timeout=60)
            if os.path.exists(dl_file) and self._still_current(req):
                if self._launch_and_check(req, dl_file, title):
                    return
                error = "pemutar berhenti sendiri"
            else:
                error = _last_error(res_dl.stderr)
        except Exception as e:
            error = str(e)
            print(f"[MediaPlayer Error] {e}")

        if not self._still_current(req):
            return
        print(f"[MediaPlayer] ❌ Lagu '{title}' gagal diputar: {error}")
        with self.lock:
            self.current_process = None
            self.current_title = ""
            self._set_status("gagal", query=query, title=title, error=error)
        msg = f"Maaf, lagu {query or title} tidak berhasil saya putar. Coba sebutkan judul dan penyanyinya."
        if self.event_bridge:
            self.event_bridge.broadcast_now_playing("")
            self.event_bridge.broadcast_assistant_reply(msg)
            tts = getattr(self.event_bridge, "tts", None)
            if tts:
                tts.speak(msg)

    def get_now_playing(self) -> str:
        """Cek status pemutar musik/radio: sedang mencari lagu, sedang memutar (judul & speaker),
        dijeda, atau gagal. Gunakan saat pengguna bertanya lagu apa yang diputar, atau mengeluh
        lagu belum/tidak bunyi."""
        with self.lock:
            st = dict(self._status)
            running = self.current_process is not None and self.current_process.poll() is None
            paused = self.is_paused
            title = self.current_title
        age = int(time.monotonic() - st.get("since", 0))
        if st.get("state") == "mencari":
            return f"Masih mencari lagu '{st.get('query') or st.get('title')}' di YouTube (sudah {age} detik), belum mulai bunyi."
        if running:
            where = st.get("where") or "speaker"
            return f"Sedang {'dijeda' if paused else 'memutar'}: {title} di {where}."
        if st.get("state") == "gagal" and age < 600:
            return f"Lagu '{st.get('query') or st.get('title')}' gagal diputar {age} detik lalu ({st.get('error') or 'tanpa alasan'})."
        return "Tidak ada musik atau radio yang sedang diputar."

    def _set_status(self, state: str, **info):
        self._status = {"state": state, "since": time.monotonic(), **info}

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
