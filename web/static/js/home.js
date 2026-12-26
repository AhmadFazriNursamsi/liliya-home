// =========================================================
// BUDI — Tab Navigasi, Saklar Smart Home Manual & CCTV
// =========================================================

const BudiHome = (() => {
    const appContainer = document.querySelector('.app-container');
    const homeGrid = document.getElementById('home-rooms');
    const homeSummary = document.getElementById('home-summary');
    const cctvRoot = document.getElementById('panel-cctv');

    const SWITCHABLE = new Set(['light', 'fan', 'ac', 'switch', 'plug', 'socket']);
    const DAYS_SHORT = ["Min", "Sen", "Sel", "Rab", "Kam", "Jum", "Sab"];
    const MONTHS_SHORT = ["Jan", "Feb", "Mar", "Apr", "Mei", "Jun", "Jul", "Agu", "Sep", "Okt", "Nov", "Des"];

    const devices = new Map();
    const pending = new Map();

    function esc(s) {
        return String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
    }

    async function api(path, opts = {}) {
        const res = await fetch(path, { credentials: 'same-origin', ...opts });
        if (res.status === 401) {
            location.href = '/login?next=' + encodeURIComponent(location.pathname + location.hash);
            throw new Error('Unauthorized');
        }
        if (!res.ok) {
            let msg = res.status >= 500 ? `Server tidak merespons dengan benar (kode ${res.status}). Coba lagi sebentar.` : `Error ${res.status}`;
            try { const j = await res.json(); if (j.error) msg = j.error; } catch (e) {}
            throw new Error(msg);
        }
        return res.json();
    }

    // ---------- Tabs ----------
    function setTab(tab) {
        const tabs = ['assistant', 'home', 'cctv', 'router', 'docs', 'unduh', 'radio', 'server', 'ai'];
        if (window.BudiAndroid) tabs.push('hp');   // tab HP hanya di APK Liliya
        if (!tabs.includes(tab)) tab = 'assistant';
        if (appContainer.dataset.tab !== tab) window.scrollTo(0, 0);
        appContainer.dataset.tab = tab;
        document.body.dataset.tab = tab;   // tema: hero maskot hanya di tab Asisten
        try {   // APK >= v1.0.43: bilah status pink di hero, pink muda di tab lain
            if (window.BudiAndroid && BudiAndroid.setStatusBar) {
                if (tab === 'assistant') BudiAndroid.setStatusBar('#EC6E77', false);
                else BudiAndroid.setStatusBar('#F7D4D6', true);
            }
        } catch (e) {}
        document.querySelectorAll('.tab-btn[data-tab]').forEach(b => b.classList.toggle('active', b.dataset.tab === tab));
        try { localStorage.setItem('budi_tab', tab); } catch (e) {}
        if (tab === 'home') { loadDevices(); DoorLock.load(); }
        if (tab === 'cctv') Cctv.show(); else Cctv.hide();
        if (tab === 'router') Router.show();
        if (tab === 'docs') Docs.show(); else Docs.hide();
        if (tab === 'unduh') Unduh.show(); else Unduh.hide();
        if (tab === 'radio') { Radio.show(); Volume.load(); }
        if (tab === 'server') ServerStatus.show(); else ServerStatus.hide();
    }

    // Sapaan besar di hero + tanggal
    (function greet() {
        const h = new Date().getHours();
        const t = h < 11 ? 'Selamat pagi!' : h < 15 ? 'Selamat siang!' : h < 18 ? 'Selamat sore!' : 'Selamat malam!';
        const el = document.getElementById('hero-title');
        if (el) el.textContent = t;
        const d = document.getElementById('hero-date');
        if (d) d.textContent = new Date().toLocaleDateString('id-ID', { weekday: 'long', day: 'numeric', month: 'short' });
    })();

    if (window.BudiAndroid) {
        document.getElementById('tab-btn-hp').hidden = false;
        document.querySelector('.bottom-nav')?.classList.add('many');
    }
    document.querySelectorAll('.tab-btn[data-tab]').forEach(b => b.addEventListener('click', () => setTab(b.dataset.tab)));

    // ---------- Smart home ----------
    function isOn(d) { return String(d.state).toLowerCase() === 'on'; }

    function describe(d) {
        switch (d.type) {
            case 'light': return isOn(d) ? `Menyala · ${d.brightness ?? 100}%${d.color_mode === 'colour' ? ' · Warna' : ''}` : 'Mati';
            case 'ac': return isOn(d) ? `Menyala · ${d.temperature ?? 24}°C` : 'Mati';
            case 'fan': return isOn(d) ? `Menyala · Kecepatan ${d.speed ?? 1}` : 'Mati';
            case 'sensor_climate': return `${d.temperature ?? '--'}°C · ${d.humidity ?? '--'}%`;
            case 'sensor_contact': return d.is_open ? 'Terbuka' : 'Tertutup';
            case 'sensor_motion': return d.motion_detected ? 'Ada gerakan!' : 'Tidak ada gerakan';
            case 'sensor_gas': return `${d.status ?? 'Aman'} · ${d.ppm ?? 0} ppm`;
            default: return d.state ? (isOn(d) ? 'Menyala' : 'Mati') : '';
        }
    }

    function isAlert(d) {
        return (d.type === 'sensor_motion' && d.motion_detected)
            || (d.type === 'sensor_contact' && d.is_open)
            || (d.type === 'sensor_gas' && (d.ppm ?? 0) > 100);
    }

    function cardHtml(d) {
        const switchable = SWITCHABLE.has(d.type) || (d.state !== undefined && !String(d.type).startsWith('sensor'));
        const on = switchable && isOn(d);
        const cls = ['dev-card', switchable ? 'switchable' : '', on ? 'is-on' : '', isAlert(d) ? 'alert' : '', pending.has(d.id) ? 'pending' : '', d.online === false ? 'offline' : ''].join(' ');
        let extra = '';
        if (d.type === 'light' && on) {
            const colour = d.color_mode === 'colour';
            const tune = colour
                ? `<input type="range" class="hue-range" min="0" max="355" step="5" value="${Number(d.hue ?? 0)}" data-act="hue" aria-label="Warna">`
                : `<input type="range" class="temp-range" min="0" max="100" step="5" value="${Number(d.white_temp ?? 50)}" data-act="white_temp" aria-label="Putih hangat ke dingin">`;
            extra = `<div class="dev-extra"><i class="fa-solid fa-sun"></i><input type="range" min="5" max="100" step="5" value="${Number(d.brightness ?? 100)}" data-act="brightness" aria-label="Kecerahan"></div>`
                + `<div class="dev-extra"><button class="mode-btn${colour ? ' is-colour' : ''}" data-act="mode" title="${colour ? 'Ganti ke putih' : 'Ganti ke warna'}" aria-label="${colour ? 'Ganti ke putih' : 'Ganti ke warna'}"><i class="fa-solid ${colour ? 'fa-palette' : 'fa-temperature-half'}"></i></button>${tune}</div>`;
        } else if (d.type === 'ac' && on) {
            extra = `<div class="dev-extra"><button class="step-btn" data-act="temp" data-delta="-1">−</button><span class="step-val">${Number(d.temperature ?? 24)}°C</span><button class="step-btn" data-act="temp" data-delta="1">+</button></div>`;
        } else if (d.type === 'fan' && on) {
            extra = `<div class="dev-extra"><button class="step-btn" data-act="speed" data-delta="-1">−</button><span class="step-val">${Number(d.speed ?? 1)}</span><button class="step-btn" data-act="speed" data-delta="1">+</button></div>`;
        }
        return `<div class="${cls}" data-id="${esc(d.id)}" ${switchable ? 'role="switch" aria-checked="' + on + '" tabindex="0"' : ''}>
            <div class="dev-top">
                <div class="dev-icon"${on && d.type === 'light' && d.color_mode === 'colour' ? ` style="background:hsl(${Number(d.hue ?? 0)},90%,55%)"` : ''}><i class="fa-solid ${esc(d.icon || 'fa-plug')}"></i></div>
                ${switchable ? '<span class="switch"></span>' : ''}
            </div>
            <div class="dev-bottom">
                <div><div class="dev-room">${esc(d.room || '')}</div><div class="dev-name">${esc(d.name || d.id)}</div><div class="dev-state">${esc(describe(d))}${d.online === false ? ' <span class="dev-badge">Offline</span>' : d.unresponsive ? ' <span class="dev-badge" title="Perintah terkirim tapi lampu tidak berubah. Mungkin di luar jangkauan gateway.">Tidak merespons</span>' : ''}</div></div>
                <button class="dev-edit" data-act="edit" aria-label="Edit ${esc(d.name || d.id)}" title="Edit perangkat"><i class="fa-solid fa-pen"></i></button>
            </div>
            ${extra}
        </div>`;
    }

    function renderDevices() {
        if (!homeGrid) return;
        const list = [...devices.values()];
        if (!list.length) {
            homeGrid.innerHTML = '<div class="empty-note">Belum ada perangkat. Tekan <strong>+ Tambah</strong> untuk menambahkan lampu dari Smart Life.</div>';
            if (homeSummary) homeSummary.textContent = 'Belum ada perangkat';
            return;
        }
        // Satu grid untuk semua perangkat (diurutkan per ruangan); nama ruangan tampil di kartu
        const sorted = [...list].sort((a, b) => (a.room || '').localeCompare(b.room || '') || (a.name || '').localeCompare(b.name || ''));
        homeGrid.innerHTML = `<div class="device-grid">${sorted.map(cardHtml).join('')}</div>`;

        const lights = list.filter(d => d.type === 'light');
        const onCount = lights.filter(isOn).length;
        if (homeSummary) homeSummary.textContent = `${onCount} dari ${lights.length} lampu menyala`;
    }

    async function setDevice(id, updates) {
        const d = devices.get(id);
        if (!d) return;
        const before = { ...d };
        Object.assign(d, updates);
        pending.set(id, Date.now());
        renderDevices();
        try {
            const res = await api(`/api/device/${encodeURIComponent(id)}`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(updates)
            });
            if (res.device) devices.set(id, res.device);
        } catch (e) {
            devices.set(id, before);
            toast(`Gagal mengubah ${before.name || id}`);
        } finally {
            pending.delete(id);
            renderDevices();
        }
    }

    async function setAllLights(on) {
        const targets = [...devices.values()].filter(d => d.type === 'light' && isOn(d) !== on);
        await Promise.all(targets.map(d => setDevice(d.id, { state: on ? 'on' : 'off' })));
    }

    if (homeGrid) {
        homeGrid.addEventListener('click', (e) => {
            const editBtn = e.target.closest('[data-act="edit"]');
            if (editBtn) {
                const d = devices.get(editBtn.closest('.dev-card').dataset.id);
                if (d) DeviceEditor.openEdit(d);
                return;
            }
            const card = e.target.closest('.dev-card.switchable');
            if (!card) return;
            const id = card.dataset.id;
            const d = devices.get(id);
            if (!d || pending.has(id)) return;
            const btn = e.target.closest('[data-act]');
            if (btn && btn.dataset.act === 'temp') {
                const t = Math.max(16, Math.min(30, Number(d.temperature ?? 24) + Number(btn.dataset.delta)));
                return setDevice(id, { temperature: t });
            }
            if (btn && btn.dataset.act === 'mode') {
                return setDevice(id, d.color_mode === 'colour'
                    ? { state: 'on', color_mode: 'white', white_temp: Number(d.white_temp ?? 50) }
                    : { state: 'on', color_mode: 'colour', hue: Number(d.hue ?? 0), saturation: Number(d.saturation ?? 100) });
            }
            if (btn && btn.dataset.act === 'speed') {
                const s = Math.max(1, Math.min(3, Number(d.speed ?? 1) + Number(btn.dataset.delta)));
                return setDevice(id, { speed: s });
            }
            if (e.target.closest('.dev-extra')) return;
            if (navigator.vibrate) navigator.vibrate(15);
            setDevice(id, { state: isOn(d) ? 'off' : 'on' });
        });
        // Grid digambar ulang setiap ada perubahan; slider kartu lain bisa berpindah ke bawah jari
        // yang masih menempel dan menerima nilai liar. Hanya terima geseran yang dimulai di slider itu.
        let touchedSlider = null;
        const SLIDERS = ['brightness', 'white_temp', 'hue'];
        homeGrid.addEventListener('pointerdown', (e) => {
            touchedSlider = SLIDERS.includes(e.target.dataset.act) ? e.target : null;
        });
        homeGrid.addEventListener('change', (e) => {
            const act = e.target.dataset.act;
            if (!SLIDERS.includes(act)) return;
            if (e.target !== touchedSlider) {
                renderDevices();
                return;
            }
            touchedSlider = null;
            const id = e.target.closest('.dev-card').dataset.id;
            const v = Number(e.target.value);
            if (act === 'white_temp') return setDevice(id, { state: 'on', color_mode: 'white', white_temp: v });
            if (act === 'hue') return setDevice(id, { state: 'on', color_mode: 'colour', hue: v, saturation: 100 });
            setDevice(id, { state: 'on', brightness: v });
        });
        homeGrid.addEventListener('keydown', (e) => {
            if ((e.key === 'Enter' || e.key === ' ') && e.target.classList.contains('switchable')) {
                e.preventDefault();
                e.target.click();
            }
        });
    }

    document.getElementById('btn-all-on')?.addEventListener('click', () => setAllLights(true));
    document.getElementById('btn-all-off')?.addEventListener('click', () => setAllLights(false));

    function replaceDevices(list) {
        const next = new Map();
        list.forEach(d => next.set(d.id, pending.has(d.id) && devices.has(d.id) ? devices.get(d.id) : d));
        devices.clear();
        next.forEach((d, id) => devices.set(id, d));
        renderDevices();
    }

    async function loadDevices() {
        try {
            replaceDevices(await api('/api/devices'));
        } catch (e) {
            if (homeGrid && !devices.size) homeGrid.innerHTML = '<div class="empty-note">Gagal memuat perangkat. Periksa koneksi ke BUDI.</div>';
        }
    }

    // Event realtime dari WebSocket BUDI (dipanggil dari handleServerEvent)
    function onEvent(data) {
        if (data.type === 'smart_home_sync' && Array.isArray(data.devices)) {
            replaceDevices(data.devices);
        } else if (data.type === 'now_playing') {
            Radio.nowPlaying(data.title || '');
        } else if (data.type === 'volume' && data.levels) {
            Volume.update(data.levels);
        } else if (data.type === 'door_lock' && data.status) {
            DoorLock.update(data.status);
        } else if (data.type === 'smart_home_device_update' && data.device) {
            if (!pending.has(data.device.id)) {
                devices.set(data.device.id, data.device);
                renderDevices();
            }
        }
    }

    // ---------- Menu akun: Keluar & Keluarkan semua perangkat ----------
    // Dari WiFi rumah / Tailscale server tidak meminta login, jadi "Keluar" di sana tidak berarti apa-apa
    // (halaman login langsung mengembalikan ke beranda) -> tombolnya hanya muncul saat dibuka dari luar rumah.
    (() => {
        const btn = document.getElementById('btn-account');
        const modal = document.getElementById('account-modal');
        if (!btn || !modal) return;
        const card = modal.querySelector('.modal-card');

        function close() {
            modal.hidden = true;
            card.innerHTML = '';
            document.body.classList.remove('modal-open');
            btn.focus();
        }

        function render(st, confirming = false, msg = '') {
            const status = !st.login
                ? '<i class="fa-solid fa-lock-open"></i> Login tidak aktif di server.'
                : st.trusted
                    ? '<i class="fa-solid fa-house-signal"></i> Terhubung lewat <b>jaringan rumah</b>, tidak perlu login. Tombol Keluar hanya ada saat Liliya dibuka dari luar rumah.'
                    : `<i class="fa-solid fa-lock"></i> Masuk dengan password. Sesi berlaku ${st.session_days} hari.`;
            const actions = confirming ? `
                <p class="modal-sub">Semua HP & browser yang login dari luar rumah harus memasukkan password lagi. Perangkat ini tetap masuk.</p>
                <div class="modal-actions">
                    <button type="button" class="pill-btn" data-act="cancel">Batal</button>
                    <button type="button" class="pill-btn danger" data-act="revoke"><i class="fa-solid fa-user-slash"></i> Ya, keluarkan</button>
                </div>` : `
                <div class="modal-actions">
                    ${st.login ? '<button type="button" class="pill-btn danger" data-act="ask-revoke"><i class="fa-solid fa-user-slash"></i> Keluarkan semua perangkat</button><span class="spacer"></span>' : ''}
                    <button type="button" class="pill-btn" data-close>Tutup</button>
                    ${st.login && !st.trusted ? '<a class="pill-btn active" href="/logout"><i class="fa-solid fa-arrow-right-from-bracket"></i> Keluar</a>' : ''}
                </div>`;
            card.innerHTML = `
                <h3 id="account-title">Akun</h3>
                <p class="modal-sub">${status}</p>
                ${msg ? `<p class="modal-sub"><b>${esc(msg)}</b></p>` : ''}
                ${actions}`;
            (card.querySelector('[data-act="cancel"]') || card.querySelector('[data-close]'))?.focus();
        }

        let state = null;
        btn.addEventListener('click', async () => {
            modal.hidden = false;
            document.body.classList.add('modal-open');
            card.innerHTML = '<div class="modal-loading">Memuat…</div>';
            try {
                state = await api('/api/auth/status');
                render(state);
            } catch (e) {
                card.innerHTML = `<p class="modal-sub">${esc(e.message)}</p>
                    <div class="modal-actions"><a class="pill-btn" href="/logout">Keluar</a><button type="button" class="pill-btn" data-close>Tutup</button></div>`;
            }
        });

        modal.addEventListener('click', async (e) => {
            if (e.target === modal || e.target.closest('[data-close]')) return close();
            const act = e.target.closest('[data-act]')?.dataset.act;
            if (act === 'ask-revoke') render(state, true);
            else if (act === 'cancel') render(state);
            else if (act === 'revoke') {
                e.target.closest('button').disabled = true;
                try {
                    await api('/api/auth/revoke-all', { method: 'POST' });
                    render(state, false, 'Semua perangkat lain sudah dikeluarkan.');
                } catch (err) {
                    render(state, false, err.message);
                }
            }
        });
        document.addEventListener('keydown', (e) => {
            if (e.key === 'Escape' && !modal.hidden) close();
        });
    })();

    // ---------- Tambah / Edit / Hapus perangkat ----------
    const DeviceEditor = (() => {
        const modal = document.getElementById('device-modal');
        const card = modal.querySelector('.modal-card');
        const TYPE_LABELS = { light: 'Lampu', switch: 'Saklar / Stopkontak', fan: 'Kipas', ac: 'AC' };
        const TYPE_ICONS = { light: 'fa-lightbulb', switch: 'fa-plug', fan: 'fa-fan', ac: 'fa-snowflake' };
        let lastFocus = null;

        function open(html) {
            if (modal.hidden) lastFocus = document.activeElement;
            card.innerHTML = html;
            modal.hidden = false;
            document.body.classList.add('modal-open');
            (card.querySelector('[autofocus]') || card.querySelector('button, input, select'))?.focus();
        }

        function close() {
            modal.hidden = true;
            card.innerHTML = '';
            document.body.classList.remove('modal-open');
            lastFocus?.focus?.();
        }

        modal.addEventListener('click', (e) => {
            if (e.target === modal || e.target.closest('[data-close]')) close();
        });
        document.addEventListener('keydown', (e) => {
            if (e.key === 'Escape' && !modal.hidden) close();
        });

        function rooms() {
            return [...new Set([...devices.values()].map(d => d.room).filter(Boolean))].sort();
        }

        // Langkah 1: pilih perangkat dari akun Smart Life
        async function openPicker(onPick, { allowManual = true, currentTuyaId = '' } = {}) {
            open(`<h3>Pilih Perangkat Smart Life</h3><div class="modal-loading"><i class="fa-solid fa-spinner fa-spin"></i> Mengambil daftar perangkat dari Smart Life...</div>`);
            let data;
            try {
                data = await api('/api/tuya/devices');
            } catch (e) {
                data = { enabled: true, error: e.message, devices: [] };
            }
            if (modal.hidden) return;
            const list = data.devices || [];
            let body;
            if (!data.enabled) {
                body = '<div class="empty-note">Integrasi Tuya / Smart Life belum aktif di config.yaml.</div>';
            } else if (data.error) {
                body = `<div class="form-error">Gagal mengambil perangkat: ${esc(data.error)}</div>`;
            } else if (!list.length) {
                body = '<div class="empty-note">Belum ada perangkat di akun Smart Life.</div>';
            } else {
                body = `<div class="tuya-list">${list.map(t => {
                    const used = t.used_by && t.tuya_id !== currentTuyaId;
                    return `<button type="button" class="tuya-item" data-tuya="${esc(t.tuya_id)}" ${used ? 'disabled' : ''}>
                        <span class="tuya-icon"><i class="fa-solid ${TYPE_ICONS[t.suggested_type] || 'fa-plug'}"></i></span>
                        <span class="tuya-info"><strong>${esc(t.name)}</strong>
                            <small>${t.online ? '<span class="dot-online"></span>Online' : '<span class="dot-offline"></span>Offline'}${t.via_gateway ? ' · lewat gateway' : ''}${used ? ` · dipakai "${esc(t.used_by)}"` : ''}</small></span>
                        ${used ? '' : '<i class="fa-solid fa-chevron-right"></i>'}
                    </button>`;
                }).join('')}</div>`;
            }
            open(`<h3>Pilih Perangkat Smart Life</h3>
                <p class="modal-sub">Perangkat harus sudah di-pairing di aplikasi Smart Life. Lampu Bluetooth perlu terhubung ke gateway agar bisa dikontrol dari internet.</p>
                ${body}
                <div class="modal-actions">
                    ${allowManual ? '<button type="button" class="pill-btn" data-act="manual"><i class="fa-solid fa-pen-ruler"></i> Tanpa Smart Life</button>' : ''}
                    <button type="button" class="pill-btn" data-act="reload"><i class="fa-solid fa-rotate"></i> Muat ulang</button>
                    <button type="button" class="pill-btn" data-close>Batal</button>
                </div>`);
            card.querySelector('[data-act="reload"]').addEventListener('click', () => openPicker(onPick, { allowManual, currentTuyaId }));
            card.querySelector('[data-act="manual"]')?.addEventListener('click', () => onPick(null));
            card.querySelectorAll('.tuya-item:not([disabled])').forEach(b => b.addEventListener('click', () => {
                onPick(list.find(t => t.tuya_id === b.dataset.tuya));
            }));
        }

        // Langkah 2: form nama, ruangan, jenis & nama panggilan suara
        function openForm(mode, draft) {
            const title = mode === 'add' ? 'Tambah Perangkat' : 'Edit Perangkat';
            const typeOptions = Object.entries(TYPE_LABELS).map(([v, l]) =>
                `<option value="${v}" ${draft.type === v ? 'selected' : ''}>${l}</option>`).join('');
            const aliases = (draft.aliases || []).filter(a => a !== String(draft.name || '').toLowerCase()).join(', ');
            open(`<h3>${title}</h3>
                <form class="device-form" novalidate>
                    <label>Nama perangkat
                        <input name="name" maxlength="40" required autofocus value="${esc(draft.name || '')}" placeholder="mis. Lampu Dapur">
                    </label>
                    <label>Ruangan
                        <input name="room" maxlength="30" required list="room-options" value="${esc(draft.room || '')}" placeholder="mis. Dapur">
                        <datalist id="room-options">${rooms().map(r => `<option value="${esc(r)}">`).join('')}</datalist>
                    </label>
                    <label>Jenis
                        <select name="type">${typeOptions}</select>
                    </label>
                    <label>Nama panggilan untuk perintah suara <small>(opsional, pisahkan dengan koma)</small>
                        <input name="aliases" maxlength="200" value="${esc(aliases)}" placeholder="mis. lampu masak, lampu belakang">
                    </label>
                    <div class="tuya-link">
                        <i class="fa-solid fa-link"></i>
                        <span>${draft.tuya_id ? `Smart Life: <strong>${esc(draft.tuya_name || draft.tuya_id)}</strong>` : 'Tidak terhubung ke Smart Life (perangkat virtual)'}</span>
                        <button type="button" class="pill-btn" data-act="relink">${draft.tuya_id ? 'Ganti' : 'Hubungkan'}</button>
                        ${draft.tuya_id ? '<button type="button" class="pill-btn" data-act="unlink">Lepas</button>' : ''}
                    </div>
                    <div class="form-error" hidden></div>
                    <div class="modal-actions">
                        ${mode === 'edit' ? '<button type="button" class="pill-btn danger" data-act="delete"><i class="fa-solid fa-trash"></i> Hapus</button><span class="spacer"></span>' : ''}
                        <button type="button" class="pill-btn" data-close>Batal</button>
                        <button type="submit" class="pill-btn active"><i class="fa-solid fa-check"></i> Simpan</button>
                    </div>
                    <div class="delete-confirm" hidden>
                        <p>Hapus <strong>${esc(draft.name || '')}</strong> dari BUDI? Perangkat tetap ada di Smart Life dan bisa ditambahkan lagi kapan saja.</p>
                        <div class="modal-actions">
                            <button type="button" class="pill-btn" data-act="cancel-delete">Batal</button>
                            <button type="button" class="pill-btn danger" data-act="confirm-delete"><i class="fa-solid fa-trash"></i> Ya, hapus</button>
                        </div>
                    </div>
                </form>`);

            const form = card.querySelector('form');
            const errorBox = form.querySelector('.form-error');
            const field = (n) => form.elements[n].value;
            const readForm = () => ({
                ...draft,
                name: field('name').trim(),
                room: field('room').trim(),
                type: field('type'),
                aliases: field('aliases').split(',').map(a => a.trim()).filter(Boolean),
            });
            const showError = (msg) => { errorBox.textContent = msg; errorBox.hidden = false; };

            form.querySelector('[data-act="relink"]').addEventListener('click', () => {
                const current = readForm();
                openPicker((t) => openForm(mode, t
                    ? { ...current, tuya_id: t.tuya_id, tuya_name: t.name }
                    : { ...current, tuya_id: '', tuya_name: '' }), { currentTuyaId: draft.tuya_id });
            });
            form.querySelector('[data-act="unlink"]')?.addEventListener('click', () => openForm(mode, { ...readForm(), tuya_id: '', tuya_name: '' }));

            const confirmBox = form.querySelector('.delete-confirm');
            form.querySelector('[data-act="delete"]')?.addEventListener('click', () => { confirmBox.hidden = false; });
            form.querySelector('[data-act="cancel-delete"]')?.addEventListener('click', () => { confirmBox.hidden = true; });
            form.querySelector('[data-act="confirm-delete"]')?.addEventListener('click', async (e) => {
                e.currentTarget.disabled = true;
                try {
                    await api(`/api/devices/${encodeURIComponent(draft.id)}`, { method: 'DELETE' });
                    devices.delete(draft.id);
                    renderDevices();
                    close();
                    toast(`${draft.name} dihapus`);
                } catch (err) {
                    e.currentTarget.disabled = false;
                    confirmBox.hidden = true;
                    showError(err.message);
                }
            });

            form.addEventListener('submit', async (e) => {
                e.preventDefault();
                const data = readForm();
                if (!data.name) return showError('Nama perangkat wajib diisi.');
                if (!data.room) return showError('Ruangan wajib diisi.');
                const submit = form.querySelector('[type="submit"]');
                submit.disabled = true;
                const payload = { name: data.name, room: data.room, type: data.type, aliases: data.aliases, tuya_id: data.tuya_id || '' };
                try {
                    const res = mode === 'add'
                        ? await api('/api/devices', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) })
                        : await api(`/api/devices/${encodeURIComponent(draft.id)}`, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) });
                    devices.set(res.device.id, res.device);
                    renderDevices();
                    close();
                    toast(mode === 'add' ? `${res.device.name} ditambahkan` : 'Perubahan disimpan');
                } catch (err) {
                    submit.disabled = false;
                    showError(err.message);
                }
            });
        }

        function openAdd() {
            openPicker((t) => openForm('add', t
                ? { type: t.suggested_type, tuya_id: t.tuya_id, tuya_name: t.name, room: '' }
                : { type: 'light', tuya_id: '', room: '' }));
        }

        async function openEdit(d) {
            const draft = { ...d, tuya_name: '' };
            openForm('edit', draft);
            if (d.tuya_id) {
                // Tampilkan nama perangkat Smart Life (bukan hanya ID) bila tersedia
                try {
                    const data = await api('/api/tuya/devices');
                    const t = (data.devices || []).find(x => x.tuya_id === d.tuya_id);
                    const nameEl = card.querySelector('.tuya-link strong');
                    if (t && nameEl && !modal.hidden) {
                        draft.tuya_name = t.name;
                        nameEl.textContent = t.name;
                    }
                } catch (e) {}
            }
        }

        document.getElementById('btn-add-device')?.addEventListener('click', openAdd);
        return { openAdd, openEdit, open, close };
    })();


    // ---------- Toast ----------
    let toastTimer = null;
    function toast(msg) {
        let el = document.getElementById('budi-toast');
        if (!el) {
            el = document.createElement('div');
            el.id = 'budi-toast';
            el.className = 'toast';
            el.setAttribute('role', 'status');
            document.body.appendChild(el);
        }
        el.textContent = msg;
        el.hidden = false;
        clearTimeout(toastTimer);
        toastTimer = setTimeout(() => { el.hidden = true; }, 3000);
    }

    // ---------- CCTV ----------
    const Cctv = (() => {
        let cameras = [];
        let cam = null;
        let quality = 'sd';
        let soundOn = false;
        let mode = 'live';
        let segments = [];
        let currentFile = null;
        let playerLoaded = null;
        let liveEl = null;
        let motionOnly = false;
        let motionEnabled = false;
        let detectionEnabled = false;   // deteksi orang/hewan STB aktif: filter & tanda pakai hasil deteksi
        let detections = [];

        const stage = document.getElementById('cctv-stage');
        const badge = document.getElementById('cctv-badge');
        const camRow = document.getElementById('cctv-cameras');
        const dateRow = document.getElementById('cctv-dates');
        const hoursBox = document.getElementById('cctv-segments');
        const meta = document.getElementById('cctv-playback-meta');
        const ptzPad = document.getElementById('ptz-pad');
        const btnLive = document.getElementById('btn-cctv-live');
        const btnQuality = document.getElementById('btn-cctv-quality');
        const btnSound = document.getElementById('btn-cctv-sound');
        const motionTools = document.getElementById('cctv-motion-tools');
        const motionSummary = document.getElementById('cctv-motion-summary');
        const btnMotion = document.getElementById('btn-cctv-motion');

        const pad2 = n => String(n).padStart(2, '0');
        const fmtClock = ts => { const d = new Date(ts * 1000); return `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`; };
        const fmtOffset = s => `${pad2(Math.floor(s / 60))}:${pad2(Math.floor(s % 60))}`;
        const hasMotion = s => (s.motion || []).length > 0;
        const isHit = m => m.people || (m.objs || []).length > 0;
        // Rekaman yang "penting": ada orang/hewan (bila deteksi aktif), atau sekadar ada gerakan
        const relevantEvents = s => (s.motion || []).filter(m => !detectionEnabled || isHit(m));
        const isRelevant = s => relevantEvents(s).length > 0;
        const objsOf = s => {
            const seen = new Map();
            (s.motion || []).forEach(m => (m.objs || []).forEach(o => seen.set(o.k, o)));
            return [...seen.values()];
        };
        const detEl = document.getElementById('cctv-detections');
        const detList = document.getElementById('cctv-det-list');
        const detCount = document.getElementById('cctv-det-count');

        // Live view dimulai tanpa suara (seperti aplikasi Tapo) agar tidak terjadi feedback/denging
        // saat HP berada di dekat kamera. Suara bisa dinyalakan lewat tombol.
        function applySound() {
            const v = liveEl && liveEl.video;
            if (v) v.muted = !soundOn;
            btnSound.innerHTML = soundOn ? '<i class="fa-solid fa-volume-high"></i> Suara' : '<i class="fa-solid fa-volume-xmark"></i> Bisu';
            btnSound.classList.toggle('active', soundOn);
        }
        const btnFull = document.getElementById('btn-cctv-full');

        function loadPlayer() {
            if (!playerLoaded) {
                playerLoaded = import('/cctv/live/video-stream.js?v=2').catch(err => {
                    playerLoaded = null;
                    throw err;
                });
            }
            return playerLoaded;
        }

        function setBadge(text, playback) {
            badge.innerHTML = `<span class="dot"></span>${esc(text)}`;
            badge.classList.toggle('playback', !!playback);
        }

        function clearStage() {
            if (liveEl) { liveEl.remove(); liveEl = null; }
            stage.querySelectorAll('video.playback').forEach(v => { v.pause(); v.removeAttribute('src'); v.load(); v.remove(); });
            stage.querySelector('.empty-note')?.remove();
            stage.querySelector('img.det-photo')?.remove();
            stage.querySelector('canvas.det-overlay')?.remove();
            detList.querySelectorAll('.det-card.active').forEach(c => c.classList.remove('active'));
        }

        // Foto deteksi di layar utama (bila rekamannya sudah terhapus / masih direkam)
        function showDetectionPhoto(ev) {
            mode = 'photo';
            currentFile = null;
            clearStage();
            ptzPad.hidden = true;
            updateTalk();
            btnLive.classList.remove('active');
            btnQuality.hidden = true;
            btnSound.hidden = true;
            setBadge(`FOTO · ${fmtClock(ev.t)}`, true);
            const img = document.createElement('img');
            img.className = 'det-photo';
            img.alt = (ev.objs || []).map(o => o.name).join(', ');
            img.src = ev.img;
            stage.prepend(img);
            meta.hidden = true;
            renderSegments();
        }

        function openDetection(ev, card) {
            const seg = segments.find(s => ev.t >= s.start_ts && ev.t <= s.end_ts);
            if (seg && !seg.recording) {
                playSegment(seg.file, ev.t - seg.start_ts);
            } else if (ev.img) {
                if (seg && seg.recording) toast('Rekaman jam ini masih berjalan, foto deteksi ditampilkan dulu.');
                showDetectionPhoto(ev);
            } else {
                toast('Rekaman untuk kejadian ini sudah tidak tersedia.');
                return;
            }
            card?.classList.add('active');
        }

        async function loadDetections(date) {
            if (!cam || !detectionEnabled) { detEl.hidden = true; return; }
            try {
                const data = await api(`/api/cctv/${encodeURIComponent(cam.id)}/detections?date=${encodeURIComponent(date || '')}`);
                detections = data.events || [];
            } catch (e) {
                detEl.hidden = true;
                return;
            }
            detEl.hidden = false;
            detCount.textContent = detections.length ? `· ${detections.length} kejadian` : '';
            detList.innerHTML = detections.length ? detections.map((ev, i) => {
                const label = (ev.objs || []).map(o => `${o.emoji} ${esc(o.name)}`).join(', ') || 'Objek';
                const pic = ev.img
                    ? `<img src="${esc(ev.img)}" alt="" loading="lazy">`
                    : `<span class="det-noimg">${(ev.objs || []).map(o => o.emoji).join('') || '👀'}</span>`;
                const span = ev.end > ev.t ? ` – ${fmtClock(ev.end).slice(0, 5)}` : '';
                return `<button class="det-card" data-idx="${i}">${pic}<span class="det-label">${label}</span>
                    <span class="det-time">${fmtClock(ev.t)}${span}</span></button>`;
            }).join('') : '<div class="det-empty">Belum ada orang atau hewan terdeteksi pada tanggal ini.</div>';
        }

        async function startLive() {
            if (!cam) return;
            mode = 'live';
            currentFile = null;
            clearStage();
            setBadge(quality === 'hd' ? 'LIVE · HD' : 'LIVE', false);
            ptzPad.hidden = !cam.ptz;
            updateTalk();
            btnLive.classList.add('active');
            btnQuality.hidden = false;
            btnSound.hidden = false;
            btnQuality.innerHTML = quality === 'hd' ? '<i class="fa-solid fa-film"></i> HD' : '<i class="fa-solid fa-gauge-simple"></i> Hemat';
            renderSegments();
            try {
                await loadPlayer();
            } catch (e) {
                stage.insertAdjacentHTML('beforeend', '<div class="empty-note">Gagal memuat player live. Pastikan service go2rtc berjalan.</div>');
                return;
            }
            liveEl = document.createElement('video-stream');
            liveEl.mode = 'mse';
            liveEl.background = false;
            stage.prepend(liveEl);
            applySound();
            liveEl.src = `/cctv/live/api/ws?src=${encodeURIComponent(quality === 'hd' ? cam.hd_stream : cam.live_stream)}`;
        }

        // ---------- Kotak deteksi yang ikut bergerak di rekaman ----------
        // Posisi kotak per frame (4 fps) dibuat STB di latar setelah rekaman selesai; di sini dihaluskan
        // (interpolasi antar-frame) dan digambar di atas video sesuai area gambar sebenarnya (object-fit: contain).
        const TRACK_COLORS = { person: '#ff3b30' };
        function attachTrackOverlay(v, seg) {
            const canvas = document.createElement('canvas');
            canvas.className = 'det-overlay';
            stage.appendChild(canvas);
            const ctx = canvas.getContext('2d');
            let frames = [];
            let labels = {};
            const note = document.createElement('div');
            note.className = 'track-note';
            meta.appendChild(note);
            api(`/api/cctv/${encodeURIComponent(cam.id)}/tracks/${encodeURIComponent(seg.file)}`).then(d => {
                frames = d.frames || [];
                labels = d.labels || {};
                const has = frames.some(f => f[1].length);
                note.innerHTML = has
                    ? '<i class="fa-solid fa-crosshairs"></i> Kotak deteksi aktif di sekitar kejadian'
                    : (d.pending ? '<i class="fa-solid fa-hourglass-half"></i> Kotak deteksi sedang disiapkan STB (beberapa menit setelah rekaman selesai)' : '');
            }).catch(() => {});

            function boxesAt(t) {
                if (!frames.length) return [];
                let lo = 0, hi = frames.length - 1;
                while (lo < hi) {                       // frame terakhir dengan waktu <= t
                    const mid = (lo + hi + 1) >> 1;
                    if (frames[mid][0] <= t) lo = mid; else hi = mid - 1;
                }
                const a = frames[lo][0] <= t ? frames[lo] : null;
                const b = a ? frames[lo + 1] : frames[0];
                if (!a) return b && b[0] - t < 0.3 ? b[1] : [];
                if (t - a[0] > 0.6) return b && b[0] - t < 0.3 ? b[1] : [];
                if (!b || b[0] - a[0] > 0.6) return a[1];
                const f = (t - a[0]) / (b[0] - a[0]);
                return a[1].map(box => {
                    const cx = (box[2] + box[4]) / 2, cy = (box[3] + box[5]) / 2;
                    let best = null, bestD = 0.25;
                    b[1].forEach(o => {
                        if (o[0] !== box[0]) return;
                        const d = Math.hypot((o[2] + o[4]) / 2 - cx, (o[3] + o[5]) / 2 - cy);
                        if (d < bestD) { bestD = d; best = o; }
                    });
                    if (!best) return f < 0.5 ? box : null;
                    return [box[0], box[1] + (best[1] - box[1]) * f, ...[2, 3, 4, 5].map(i => box[i] + (best[i] - box[i]) * f)];
                }).filter(Boolean);
            }

            function draw() {
                if (!canvas.isConnected) return;
                requestAnimationFrame(draw);
                const dpr = window.devicePixelRatio || 1;
                const w = canvas.clientWidth, h = canvas.clientHeight;
                if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
                    canvas.width = Math.round(w * dpr);
                    canvas.height = Math.round(h * dpr);
                }
                ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
                ctx.clearRect(0, 0, w, h);
                if (!frames.length || !v.videoWidth) return;
                const sc = Math.min(w / v.videoWidth, h / v.videoHeight);
                const cw = v.videoWidth * sc, ch = v.videoHeight * sc, ox = (w - cw) / 2, oy = (h - ch) / 2;
                const fs = Math.max(11, Math.min(15, cw / 45));
                boxesAt(v.currentTime).forEach(([k, score, x1, y1, x2, y2]) => {
                    const color = TRACK_COLORS[k] || '#34c759';
                    const bx = ox + x1 * cw, by = oy + y1 * ch, bw = (x2 - x1) * cw, bh = (y2 - y1) * ch;
                    const c = Math.max(8, Math.min(bw, bh) * 0.22);
                    // isi tipis + garis tipis + sudut tebal
                    ctx.fillStyle = color + '1f';
                    ctx.fillRect(bx, by, bw, bh);
                    ctx.strokeStyle = color + '99';
                    ctx.lineWidth = 1;
                    ctx.strokeRect(bx, by, bw, bh);
                    ctx.strokeStyle = color;
                    ctx.lineWidth = 3;
                    ctx.lineCap = 'round';
                    ctx.beginPath();
                    [[bx, by, 1, 1], [bx + bw, by, -1, 1], [bx, by + bh, 1, -1], [bx + bw, by + bh, -1, -1]].forEach(([x, y, dx, dy]) => {
                        ctx.moveTo(x + dx * c, y); ctx.lineTo(x, y); ctx.lineTo(x, y + dy * c);
                    });
                    ctx.stroke();
                    // label: emoji nama skor
                    const [name, emoji] = labels[k] || [k, ''];
                    const text = `${emoji} ${name} ${Math.round(score * 100)}%`;
                    ctx.font = `600 ${fs}px system-ui, sans-serif`;
                    const tw = ctx.measureText(text).width + 12, th = fs + 8;
                    const ly = by - th - 3 >= oy ? by - th - 3 : by + 3;
                    ctx.fillStyle = color;
                    ctx.beginPath();
                    if (ctx.roundRect) ctx.roundRect(bx, ly, tw, th, 6); else ctx.rect(bx, ly, tw, th);
                    ctx.fill();
                    ctx.fillStyle = '#fff';
                    ctx.textBaseline = 'middle';
                    ctx.fillText(text, bx + 6, ly + th / 2 + 1);
                });
            }
            requestAnimationFrame(draw);
        }

        function playSegment(file, seekTo = null) {
            const seg = segments.find(s => s.file === file);
            if (!seg || seg.recording) return;
            mode = 'playback';
            currentFile = file;
            clearStage();
            ptzPad.hidden = true;
            updateTalk();
            btnLive.classList.remove('active');
            btnQuality.hidden = true;
            btnSound.hidden = true;
            setBadge(`REKAMAN · ${seg.date} ${seg.start.slice(0, 5)}`, true);
            const v = document.createElement('video');
            v.className = 'playback';
            v.controls = true;
            v.playsInline = true;
            v.autoplay = true;
            v.preload = 'metadata';
            v.src = `/cctv/rec/${encodeURIComponent(cam.id)}/${encodeURIComponent(file)}`;
            const playNext = () => {
                const idx = segments.findIndex(s => s.file === file);
                const next = segments.slice(idx + 1).find(s => !motionOnly || isRelevant(s));
                if (next && !next.recording) playSegment(next.file);
            };
            // Dari riwayat deteksi: mulai 3 detik sebelum kejadian.
            // Mode "Hanya orang & hewan" / "Hanya gerakan": lompat ke kejadian pertama di segmen ini
            const startAt = seekTo !== null ? seekTo : (motionOnly && isRelevant(seg) ? relevantEvents(seg)[0].t : null);
            if (startAt !== null) {
                v.addEventListener('loadedmetadata', () => { v.currentTime = Math.max(0, startAt - 3); }, { once: true });
            }
            v.addEventListener('ended', playNext);
            v.addEventListener('error', () => {
                toast(`Rekaman ${seg.start.slice(0, 5)} tidak bisa diputar, lanjut ke berikutnya.`);
                playNext();
            });
            stage.prepend(v);
            renderSegments();
            const end = new Date(seg.end_ts * 1000);
            meta.innerHTML = `<div class="playback-row"><span>Memutar <strong>${esc(seg.start.slice(0, 5))} – ${String(end.getHours()).padStart(2, '0')}:${String(end.getMinutes()).padStart(2, '0')}</strong> · ${(seg.size / 1048576).toFixed(0)} MB</span>
                <a class="pill-btn" href="${v.src}?download=1" download><i class="fa-solid fa-download"></i> Unduh</a></div>
                ${renderMotionTrack(seg)}`;
            meta.hidden = false;
            if (detectionEnabled && relevantEvents(seg).length) attachTrackOverlay(v, seg);

            const track = meta.querySelector('.motion-track');
            if (track) {
                const cursor = track.querySelector('.motion-cursor');
                const total = () => (isFinite(v.duration) && v.duration > 0 ? v.duration : Math.max(1, seg.end_ts - seg.start_ts));
                v.addEventListener('timeupdate', () => { cursor.style.left = `${Math.min(100, v.currentTime / total() * 100)}%`; });
                track.addEventListener('click', e => {
                    if (e.target.closest('[data-seek]')) return;
                    const r = track.getBoundingClientRect();
                    v.currentTime = (e.clientX - r.left) / r.width * total();
                });
            }
            meta.querySelectorAll('[data-seek]').forEach(b => b.addEventListener('click', () => {
                v.currentTime = Math.max(0, Number(b.dataset.seek) - 3);
                v.play().catch(() => {});
            }));
        }

        // Garis waktu segmen dengan tanda oranye di detik terjadinya gerakan
        function renderMotionTrack(seg) {
            if (!motionEnabled) return '';
            const events = seg.motion || [];
            if (!events.length) return '<div class="motion-none"><i class="fa-regular fa-circle-check"></i> Tidak ada gerakan di rekaman ini</div>';
            const total = Math.max(1, seg.end_ts - seg.start_ts);
            const kindCls = m => m.people ? 'people' : ((m.objs || []).length ? 'animal' : '');
            const objText = m => (m.objs || []).map(o => `${o.emoji} ${esc(o.name)}`).join(', ');
            const marks = events.map(m => `<button class="motion-mark ${kindCls(m)}" data-seek="${m.t}"
                style="left:${(m.t / total * 100).toFixed(2)}%;width:${(m.d / total * 100).toFixed(2)}%"
                title="${fmtClock(seg.start_ts + m.t)}${objText(m) ? ' · ' + objText(m) : ''}" aria-label="Gerakan pukul ${fmtClock(seg.start_ts + m.t)}"></button>`).join('');
            const chips = events.map(m => `<button class="pill-btn motion-chip ${kindCls(m)}" data-seek="${m.t}">
                ${objText(m) ? `<b class="motion-objs">${objText(m)}</b>` : `<i class="fa-solid ${m.people ? 'fa-person' : 'fa-person-running'}"></i>`}
                <strong>${fmtClock(seg.start_ts + m.t)}</strong><span>menit ${fmtOffset(m.t)}${m.d > 2 ? ` · ${m.d} dtk` : ''}</span></button>`).join('');
            return `<div class="motion-track" title="Ketuk untuk lompat"><div class="motion-cursor"></div>${marks}</div>
                <div class="motion-head"><i class="fa-solid fa-person-running"></i> ${events.length} gerakan terdeteksi · ketuk untuk lompat</div>
                <div class="pill-row motion-list">${chips}</div>`;
        }

        // Notifikasi gerakan ke HP (FCM): sakelar global + tombol tes
        const pushEl = document.getElementById('cctv-push');
        async function loadPush() {
            let p;
            try { p = await api('/api/push/settings'); } catch (e) { pushEl.hidden = true; return; }
            if (!p.enabled) { pushEl.hidden = true; return; }
            pushEl.innerHTML = `<i class="fa-solid ${p.motion ? 'fa-bell' : 'fa-bell-slash'}"></i>
                <span>Notifikasi gerakan ke HP · <strong>${p.motion ? 'aktif' : 'mati'}</strong><small>${p.devices} HP terdaftar</small></span>
                <button class="pill-btn icon" data-push="test" title="Kirim notifikasi tes" aria-label="Kirim notifikasi tes"><i class="fa-solid fa-paper-plane"></i></button>
                <button class="switch ${p.motion ? 'on' : ''}" data-push="toggle" role="switch" aria-checked="${p.motion}" aria-label="Notifikasi gerakan"><span></span></button>`;
            pushEl.classList.toggle('off', !p.motion);
            pushEl.hidden = false;
        }
        pushEl.addEventListener('click', async (e) => {
            const b = e.target.closest('[data-push]');
            if (!b) return;
            b.disabled = true;
            try {
                if (b.dataset.push === 'toggle') {
                    const on = b.getAttribute('aria-checked') !== 'true';
                    await api('/api/push/settings', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ motion: on }) });
                    toast(on ? 'Notifikasi gerakan dinyalakan' : 'Notifikasi gerakan dimatikan');
                    loadPush();
                } else {
                    const r = await api('/api/push/test', { method: 'POST' });
                    toast(r.sent ? `Notifikasi tes dikirim ke ${r.sent} HP` : 'Belum ada HP terdaftar. Buka aplikasi Liliya di HP dulu.');
                }
            } catch (err) { toast(err.message); }
            b.disabled = false;
        });

        const backupEl = document.getElementById('cctv-backup');
        const DRIVE_WARN_BYTES = 200 * 1024 ** 3;

        function fmtBytes(b) {
            if (b >= 1024 ** 4) return (b / 1024 ** 4).toFixed(2) + ' TB';
            if (b >= 1024 ** 3) return (b / 1024 ** 3).toFixed(1) + ' GB';
            return Math.round(b / 1024 ** 2) + ' MB';
        }

        async function loadBackup() {
            let b;
            try { b = await api('/api/cctv/backup'); } catch (e) { return; }
            if (!b.enabled) { backupEl.hidden = true; return; }
            const last = b.last_success ? new Date(b.last_success * 1000) : null;
            const lastText = last ? `${String(last.getHours()).padStart(2, '0')}:${String(last.getMinutes()).padStart(2, '0')}` : 'belum pernah';
            const stale = !last || Date.now() / 1000 - b.last_success > 3 * 3600;
            const lowSpace = b.drive_free != null && b.drive_free < DRIVE_WARN_BYTES;
            let html = `<i class="fa-brands fa-google-drive"></i> Cadangan 720p ke Google Drive · terakhir ${esc(lastText)}`;
            if (b.pending_files) html += ` · ${b.pending_files} antre (${fmtBytes(b.pending_bytes)})`;
            if (b.drive_free != null) html += ` · sisa ${fmtBytes(b.drive_free)}`;
            if (lowSpace) html += `<br><strong>⚠️ Google Drive hampir penuh!</strong> Hapus rekaman lama di folder CCTV atau tambah kuota, agar upload tidak berhenti.`;
            else if (stale && b.error) html += `<br><strong>⚠️ Upload gagal:</strong> ${esc(b.error.slice(0, 160))}`;
            backupEl.innerHTML = html;
            backupEl.classList.toggle('warn', lowSpace || (stale && !!b.error));
            backupEl.hidden = false;
        }

        function dateLabel(iso) {
            const d = new Date(iso + 'T00:00:00');
            const today = new Date(); today.setHours(0, 0, 0, 0);
            const diff = Math.round((today - d) / 86400000);
            if (diff === 0) return 'Hari ini';
            if (diff === 1) return 'Kemarin';
            return `${DAYS_SHORT[d.getDay()]}, ${d.getDate()} ${MONTHS_SHORT[d.getMonth()]}`;
        }

        async function loadRecordings(date) {
            if (!cam) return;
            try {
                const data = await api(`/api/cctv/${encodeURIComponent(cam.id)}/recordings${date ? '?date=' + encodeURIComponent(date) : ''}`);
                segments = data.segments || [];
                motionEnabled = !!data.motion_enabled;
                detectionEnabled = motionEnabled && !!data.detection_enabled;
                btnMotion.innerHTML = detectionEnabled
                    ? '<i class="fa-solid fa-user-check"></i> Hanya orang & hewan'
                    : '<i class="fa-solid fa-person-running"></i> Hanya gerakan';
                loadDetections(data.date);
                dateRow.innerHTML = (data.dates || []).map(dt =>
                    `<button class="pill-btn ${dt === data.date ? 'active' : ''}" data-date="${esc(dt)}">${esc(dateLabel(dt))}</button>`).join('')
                    || '<span class="sub">Belum ada rekaman.</span>';
                renderSegments();
            } catch (e) {
                hoursBox.innerHTML = '<div class="empty-note">Gagal memuat daftar rekaman.</div>';
            }
        }

        // Tanda di tombol rekaman: emoji orang/hewan yang terdeteksi, atau jumlah gerakan biasa
        function segmentBadge(s) {
            if (!hasMotion(s)) return '';
            const objs = objsOf(s);
            const people = s.motion.some(m => m.people);
            if (objs.length) {
                const n = relevantEvents(s).length;
                return `<span class="motion-count obj ${people ? 'people' : ''}" title="${esc(objs.map(o => o.name).join(', '))} · ${n} kejadian">${objs.map(o => o.emoji).join('')}${n > 1 ? n : ''}</span>`;
            }
            if (detectionEnabled) {
                return `<span class="motion-count" title="${s.motion.length} gerakan tanpa orang/hewan" style="opacity:.55"><i class="fa-solid fa-person-running"></i>${s.motion.length}</span>`;
            }
            return `<span class="motion-count ${people ? 'people' : ''}" title="${s.motion.length} gerakan"><i class="fa-solid fa-person-running"></i>${s.motion.length}</span>`;
        }

        function renderSegments() {
            const withMotion = segments.filter(isRelevant);
            motionTools.hidden = !motionEnabled || !segments.length;
            const totalEvents = segments.reduce((n, s) => n + (s.motion || []).length, 0);
            if (detectionEnabled) {
                const hits = withMotion.reduce((n, s) => n + relevantEvents(s).length, 0);
                motionSummary.textContent = hits
                    ? `${hits} orang/hewan di ${withMotion.length} rekaman · ${totalEvents} gerakan`
                    : (totalEvents ? `${totalEvents} gerakan, tanpa orang/hewan` : 'Belum ada gerakan');
            } else {
                motionSummary.textContent = totalEvents ? `${totalEvents} gerakan di ${withMotion.length} rekaman` : 'Belum ada gerakan hari ini';
            }
            btnMotion.classList.toggle('active', motionOnly);
            if (!segments.length) {
                hoursBox.innerHTML = '<div class="empty-note">Belum ada rekaman untuk tanggal ini.</div>';
                return;
            }
            const shown = motionOnly && motionEnabled ? withMotion : segments;
            if (!shown.length) {
                hoursBox.innerHTML = `<div class="empty-note">${detectionEnabled ? 'Tidak ada orang atau hewan' : 'Tidak ada gerakan'} terdeteksi pada tanggal ini.</div>`;
                return;
            }
            const byHour = new Map();
            shown.forEach(s => {
                const h = s.start.slice(0, 2);
                if (!byHour.has(h)) byHour.set(h, []);
                byHour.get(h).push(s);
            });
            hoursBox.innerHTML = [...byHour.entries()].sort((a, b) => b[0].localeCompare(a[0])).map(([h, list]) => `
                <div class="segment-hour"><span class="hour-label">${h}:00</span>
                    <div class="pill-row">${list.map(s => `<button class="pill-btn segment-btn ${s.file === currentFile ? 'active' : ''} ${s.recording ? 'recording' : ''}" data-file="${esc(s.file)}" ${s.recording ? 'disabled title="Sedang direkam"' : ''}>
                        ${s.recording ? '<i class="fa-solid fa-circle" style="color:var(--accent-red);font-size:.55rem"></i>' : ''}${esc(s.start.slice(0, 5))}${segmentBadge(s)}</button>`).join('')}
                    </div></div>`).join('');
        }

        // ---------- Kontrol kamera Tapo (privasi, deteksi, mode malam, balik gambar) ----------
        const ctrlEl = document.getElementById('cctv-controls');
        let ctrl = null;
        const SENS = [['low', 'Rendah'], ['normal', 'Normal'], ['high', 'Tinggi']];
        const NIGHT = [['auto', 'Otomatis'], ['on', 'Inframerah'], ['off', 'Mati']];
        const seg = (key, opts, value, disabled) => `<div class="seg-ctl" role="radiogroup">${opts.map(([v, l]) =>
            `<button data-ctl="${key}" data-val="${v}" class="${v === value ? 'on' : ''}" role="radio" aria-checked="${v === value}" ${disabled ? 'disabled' : ''}>${l}</button>`).join('')}</div>`;
        const sw = (key, on, label) => `<button class="switch ${on ? 'on' : ''}" data-ctl="${key}" role="switch" aria-checked="${on}" aria-label="${label}"><span></span></button>`;

        function renderControls() {
            updateTalk();
            if (!ctrl) return;
            if (ctrl.error) {
                ctrlEl.innerHTML = `<div class="ctl-error"><i class="fa-solid fa-triangle-exclamation"></i><span>${esc(ctrl.error)}</span>
                    <button class="pill-btn icon" data-ctl="reload" aria-label="Coba lagi"><i class="fa-solid fa-rotate"></i></button></div>`;
                return;
            }
            const off = ctrl.privacy;   // saat mode privasi, kamera tidur: pengaturan lain tidak berguna
            ctrlEl.innerHTML = `
                <div class="ctl-row ${ctrl.privacy ? 'warn' : ''}">
                    <i class="fa-solid ${ctrl.privacy ? 'fa-eye-slash' : 'fa-eye'}"></i>
                    <span><strong>Mode privasi</strong><small>${ctrl.privacy ? 'Kamera tidur: tidak ada live, rekaman, maupun deteksi' : 'Kamera aktif merekam'}</small></span>
                    ${sw('privacy', ctrl.privacy, 'Mode privasi')}
                </div>
                <div class="ctl-row ${off ? 'dim' : ''}">
                    <i class="fa-solid fa-person-running"></i>
                    <span><strong>Deteksi gerakan</strong><small>${ctrl.motion ? 'Notifikasi & penanda gerakan aktif' : 'Mati: tidak ada notifikasi gerakan'}</small></span>
                    ${sw('motion', ctrl.motion, 'Deteksi gerakan')}
                </div>
                ${ctrl.motion ? `<div class="ctl-sub ${off ? 'dim' : ''}"><small>Sensitivitas</small>${seg('sensitivity', SENS, ctrl.sensitivity, off)}</div>` : ''}
                ${ctrl.person === null ? '' : `<div class="ctl-row ${off ? 'dim' : ''}">
                    <i class="fa-solid fa-user"></i>
                    <span><strong>Deteksi orang</strong><small>Tandai khusus bila yang bergerak adalah orang</small></span>
                    ${sw('person', ctrl.person, 'Deteksi orang')}
                </div>`}
                <div class="ctl-row ${off ? 'dim' : ''}">
                    <i class="fa-solid fa-moon"></i>
                    <span><strong>Mode malam</strong><small>Inframerah = gambar hitam-putih saat gelap</small></span>
                </div>
                <div class="ctl-sub ${off ? 'dim' : ''}">${seg('night', NIGHT, ctrl.night, off)}</div>
                <div class="ctl-row ${off ? 'dim' : ''}">
                    <i class="fa-solid fa-arrows-up-down"></i>
                    <span><strong>Balik gambar</strong><small>Nyalakan bila kamera dipasang menggantung di plafon</small></span>
                    ${sw('flip', ctrl.flip, 'Balik gambar')}
                </div>`;
        }

        async function loadControls() {
            if (!cam) return;
            try {
                ctrl = await api(`/api/cctv/${encodeURIComponent(cam.id)}/controls`);
            } catch (e) {
                if (e.message === 'Error 404') { ctrl = null; updateTalk(); ctrlEl.hidden = true; return; }   // kamera tanpa kontrol Tapo
                ctrl = { error: e.message };
            }
            renderControls();
            ctrlEl.hidden = false;
        }

        async function saveControl(body, btn) {
            ctrlEl.querySelectorAll('button').forEach(b => { b.disabled = true; });
            if (btn) btn.classList.add('busy');
            try {
                ctrl = await api(`/api/cctv/${encodeURIComponent(cam.id)}/controls`, {
                    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
                });
                if ('flip' in body) toast(body.flip ? 'Gambar dibalik' : 'Gambar kembali normal');
                if ('privacy' in body) {
                    toast(body.privacy ? 'Mode privasi aktif: kamera tidur' : 'Kamera aktif kembali');
                    if (mode === 'live') setTimeout(startLive, body.privacy ? 0 : 2500);
                }
            } catch (e) {
                toast(e.message);
            }
            renderControls();
        }

        ctrlEl.addEventListener('click', e => {
            const b = e.target.closest('[data-ctl]');
            if (!b || b.disabled || !ctrl) return;
            const key = b.dataset.ctl;
            if (key === 'reload') return loadControls();
            if (b.dataset.val) {
                if (ctrl[key] !== b.dataset.val) saveControl({ [key]: b.dataset.val }, b);
                return;
            }
            saveControl({ [key]: !ctrl[key] }, b);
        });

        async function ptz(direction) {
            if (!cam) return;
            if (navigator.vibrate) navigator.vibrate(10);
            // Gambar dibalik (kamera menggantung): motor tilt tidak ikut terbalik, jadi atas/bawah ditukar
            if (ctrl && ctrl.flip && (direction === 'up' || direction === 'down')) direction = direction === 'up' ? 'down' : 'up';
            try {
                await api(`/api/cctv/${encodeURIComponent(cam.id)}/ptz`, {
                    method: 'POST', headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ direction, step: 0.08 })
                });
            } catch (e) {
                toast('Gagal menggerakkan kamera');
            }
        }

        // ---------- Bicara lewat speaker kamera: tahan tombol, bicara, lepas untuk mengirim (seperti Tapo) ----------
        const talkBtn = document.getElementById('btn-cctv-talk');
        const TALK_MAX_MS = 30000;
        const TALK_MIN_MS = 600;
        let talk = null;        // sesi rekaman yang sedang berjalan
        let talkSending = false;

        const callBtn = document.getElementById('btn-cctv-call');
        function updateTalk() {
            const can = !!(mode === 'live' && ctrl && !ctrl.error && ctrl.talk && !ctrl.privacy);
            talkBtn.hidden = !can || !!(live && live.call);
            callBtn.hidden = !can || !(live && live.supported());
            if (!can && talk) talk.stop(false);
            if (!can && live) live.close();
        }

        // ---------- Bicara langsung (realtime) lewat WebSocket ----------
        // Tahan tombol = bicara selama ditahan. Ketuk sekali = bicara terus sampai diketuk lagi.
        // Sambungan ke kamera butuh beberapa detik, jadi dibiarkan terbuka selama tampilan live dibuka.
        const LIVE_RATE = 16000;
        const LIVE_IDLE_MS = 120000;
        const TAP_MS = 350;
        var live = {   // var: updateTalk() bisa terpanggil sebelum baris ini dijalankan
            ws: null, camId: null, ready: false, sending: false, locked: false, pressAt: 0,
            mic: null, idle: null, tick: null, since: 0, call: false, prevSound: false, voiceAt: 0,
            supported() {
                return !!((window.BudiAndroid && BudiAndroid.startTalkStream) ||
                    (window.isSecureContext && navigator.mediaDevices?.getUserMedia && (window.AudioContext || window.webkitAudioContext)));
            },
            ui() {
                clearInterval(this.tick); this.tick = null;
                if (this.call) {
                    talkUi('', '');
                    if (!this.ready) return setBtnUi(callBtn, 'busy', 'Menghubungkan…');
                    const label = () => 'Panggilan ' + fmtOffset((Date.now() - this.since) / 1000);
                    setBtnUi(callBtn, '', label());
                    this.tick = setInterval(() => setBtnUi(callBtn, '', label()), 500);
                    return;
                }
                setBtnUi(callBtn, '', '');
                if (!this.ws) return talkUi('', '');
                if (!this.ready) return talkUi('busy', this.sending ? 'Menghubungkan…' : '');
                if (!this.sending) return talkUi('', '');
                const label = () => (this.locked ? 'Bicara · ketuk untuk henti ' : '') + fmtOffset((Date.now() - this.since) / 1000);
                talkUi('rec', label());
                this.tick = setInterval(() => talkUi('rec', label()), 250);
            },
            open() {
                if (this.ws && this.camId === cam.id) return;
                if (this.ws) this.close();   // hanya bila ada sambungan lain; jangan sampai membatalkan panggilan yang baru dimulai
                this.camId = cam.id;
                const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
                const ws = new WebSocket(`${proto}//${location.host}/api/cctv/${encodeURIComponent(cam.id)}/talk/live`);
                ws.binaryType = 'arraybuffer';
                this.ws = ws; this.ready = false;
                ws.onmessage = e => {
                    let m; try { m = JSON.parse(e.data); } catch (err) { return; }
                    if (ws !== this.ws) return;
                    if (m.type === 'ready') { this.ready = true; this.since = Date.now(); if (this.sending && navigator.vibrate) navigator.vibrate(30); this.ui(); }
                    else if (m.type === 'error') { toast(m.message || 'Bicara langsung gagal'); this.close(); }
                };
                ws.onclose = () => { if (ws === this.ws) { if (!this.ready && this.sending) toast('Sambungan suara ke kamera terputus'); this.close(); } };
            },
            close() {
                const ws = this.ws;
                const wasCall = this.call;
                this.call = false;
                this.ws = null; this.ready = false; this.sending = false; this.locked = false;
                if (wasCall) {
                    if (window.BudiAndroid && BudiAndroid.setCallMode) BudiAndroid.setCallMode(false);
                    const v = liveEl && liveEl.video;
                    if (v) v.volume = 1;
                    soundOn = this.prevSound; applySound();
                    callBtn.classList.remove('on');
                }
                clearTimeout(this.idle); this.idle = null;
                this.stopMic();
                if (ws) { try { ws.close(); } catch (e) {} }
                this.ui();
                if (wasCall) updateTalk();
            },
            startCall() {
                if (!cam || this.call) return;
                if (this.ws) this.close();
                this.prevSound = soundOn;
                this.call = true;
                this.open();
                this.locked = true; this.sending = true; this.since = Date.now(); this.voiceAt = 0;
                soundOn = true; applySound();
                if (window.BudiAndroid && BudiAndroid.setCallMode) BudiAndroid.setCallMode(true);
                this.startMic();
                callBtn.classList.add('on');
                if (navigator.vibrate) navigator.vibrate(30);
                updateTalk();
                this.ui();
            },
            // Saat Anda bicara, suara kamera di HP dikecilkan sebentar agar tidak kembali ke mic (gema/denging)
            duck(buf) {
                if (!this.call) return;
                const a = new Int16Array(buf);
                let sum = 0;
                for (let i = 0; i < a.length; i++) sum += a[i] * a[i];
                const rms = Math.sqrt(sum / Math.max(1, a.length)) / 32768;
                const now = Date.now();
                if (rms > 0.04) this.voiceAt = now;
                const v = liveEl && liveEl.video;
                const target = now - this.voiceAt < 700 ? 0.25 : 1;
                if (v && v.volume !== target) v.volume = target;
            },
            send(buf) {
                this.duck(buf);
                if (this.sending && this.ready && this.ws && this.ws.readyState === 1) this.ws.send(buf);
            },
            async startMic() {
                if (this.mic) return;
                if (window.BudiAndroid && BudiAndroid.startTalkStream) {
                    this.mic = { stop: () => BudiAndroid.stopTalkStream() };
                    BudiAndroid.startTalkStream();
                    return;
                }
                const mic = { stopped: false, stop() { this.stopped = true; } };
                this.mic = mic;
                let stream;
                try {
                    stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } });
                } catch (e) {
                    if (this.mic === mic) { this.mic = null; this.sending = false; this.locked = false; this.ui(); }
                    toast('Izin mikrofon ditolak.');
                    return;
                }
                const Ctx = window.AudioContext || window.webkitAudioContext;
                const ctx = new Ctx();
                const srcNode = ctx.createMediaStreamSource(stream);
                const proc = ctx.createScriptProcessor(2048, 1, 1);
                const ratio = ctx.sampleRate / LIVE_RATE;
                proc.onaudioprocess = e => {
                    const input = e.inputBuffer.getChannelData(0);
                    const n = Math.floor(input.length / ratio);
                    const out = new Int16Array(n);
                    for (let i = 0; i < n; i++) {
                        const a = Math.floor(i * ratio), b = Math.min(input.length, Math.floor((i + 1) * ratio));
                        let sum = 0;
                        for (let j = a; j < b; j++) sum += input[j];
                        const v = Math.max(-1, Math.min(1, sum / Math.max(1, b - a)));
                        out[i] = v < 0 ? v * 0x8000 : v * 0x7fff;
                    }
                    this.send(out.buffer);
                };
                srcNode.connect(proc);
                proc.connect(ctx.destination);
                const stopAll = () => { try { proc.disconnect(); srcNode.disconnect(); ctx.close(); } catch (e) {} stream.getTracks().forEach(t => t.stop()); };
                if (mic.stopped) return stopAll();
                mic.stop = stopAll;
            },
            stopMic() {
                if (this.mic) { const m = this.mic; this.mic = null; m.stop(); }
            },
            press() {
                if (!cam) return;
                clearTimeout(this.idle); this.idle = null;
                this.pressAt = Date.now();
                if (this.locked) return;   // ketukan kedua saat mode terus: dihentikan di release()
                this.open();
                this.sending = true;
                this.since = Date.now();
                if (navigator.vibrate) navigator.vibrate(15);
                this.startMic();
                this.ui();
            },
            release() {
                if (!this.ws) return;
                const tap = Date.now() - this.pressAt < TAP_MS;
                if (this.locked) { if (tap) this.locked = false; else return; }
                else if (tap) { this.locked = true; this.ui(); return; }
                this.sending = false;
                this.stopMic();
                this.ui();
                this.idle = setTimeout(() => this.close(), LIVE_IDLE_MS);
            }
        };
        // Dipanggil MainActivity: potongan PCM 16 kHz (base64) dari AudioRecord
        window.BudiTalkFeed = b64 => {
            const bin = atob(b64);
            const buf = new Uint8Array(bin.length);
            for (let i = 0; i < bin.length; i++) buf[i] = bin.charCodeAt(i);
            live.send(buf.buffer);
        };

        function setBtnUi(btn, state, text) {
            btn.classList.toggle('rec', state === 'rec');
            btn.classList.toggle('busy', state === 'busy');
            btn.querySelector('span').textContent = text || '';
        }
        function talkUi(state, text) { setBtnUi(talkBtn, state, text); }

        async function sendTalk(blob) {
            if (!cam) return;
            talkSending = true;
            talkUi('busy', 'Diputar di kamera…');
            try {
                const r = await api(`/api/cctv/${encodeURIComponent(cam.id)}/talk`, {
                    method: 'POST', headers: { 'Content-Type': blob.type || 'application/octet-stream' }, body: blob
                });
                toast(`Suara terkirim ke kamera (${r.seconds} dtk)`);
            } catch (e) {
                toast(e.message);
            }
            talkSending = false;
            talkUi('', '');
        }

        async function startTalk() {
            if (talk || talkSending || !cam) return;
            const started = Date.now();
            const tick = setInterval(() => talkUi('rec', fmtOffset((Date.now() - started) / 1000)), 250);
            const limit = setTimeout(() => talk && talk.stop(true), TALK_MAX_MS);
            const finish = () => { clearInterval(tick); clearTimeout(limit); talk = null; talkUi('', ''); };
            const longEnough = () => Date.now() - started >= TALK_MIN_MS;
            if (navigator.vibrate) navigator.vibrate(15);
            talkUi('rec', '00:00');

            if (window.BudiAndroid && BudiAndroid.startTalk) {
                // Aplikasi Android merekam secara native: di WiFi rumah halaman memakai http, getUserMedia tidak tersedia
                talk = { started, finish, stop: send => { const ok = send && longEnough(); finish(); BudiAndroid.stopTalk(ok); } };
                BudiAndroid.startTalk();
                return;
            }
            if (!window.isSecureContext || !navigator.mediaDevices?.getUserMedia || !window.MediaRecorder) {
                finish();
                toast('Mikrofon hanya bisa dipakai lewat aplikasi Liliya atau alamat https.');
                return;
            }
            const pending = { started, finish, cancelled: false, stop: () => { pending.cancelled = true; finish(); } };
            talk = pending;
            let stream;
            try {
                stream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } });
            } catch (e) {
                if (talk === pending) finish();
                toast('Izin mikrofon ditolak.');
                return;
            }
            if (pending.cancelled) { stream.getTracks().forEach(t => t.stop()); return; }   // tombol dilepas sebelum mikrofon siap
            const rec = new MediaRecorder(stream);
            const chunks = [];
            let send = false;
            rec.ondataavailable = e => { if (e.data.size) chunks.push(e.data); };
            rec.onstop = () => {
                stream.getTracks().forEach(t => t.stop());
                if (send) sendTalk(new Blob(chunks, { type: rec.mimeType || 'audio/webm' }));
            };
            rec.start();
            talk = { started, finish, stop: s => { send = s && longEnough(); finish(); rec.stop(); } };
        }

        function endTalk(e) {
            if (!talk) return;
            e.preventDefault();
            const short = Date.now() - talk.started < TALK_MIN_MS;
            talk.stop(true);
            if (short) toast('Tahan tombol sambil bicara, lalu lepas untuk mengirim.');
        }

        // Dipanggil MainActivity setelah rekaman native selesai
        window.budiNativeTalk = {
            audio: (b64, mime) => {
                const bin = atob(b64);
                const buf = new Uint8Array(bin.length);
                for (let i = 0; i < bin.length; i++) buf[i] = bin.charCodeAt(i);
                sendTalk(new Blob([buf], { type: mime }));
            },
            error: msg => {
                if (talk) talk.finish();
                if (live.call) live.close();
                else if (live.mic) { live.mic = null; live.sending = false; live.locked = false; live.ui(); }
                toast(msg);
            }
        };

        callBtn.addEventListener('click', () => { if (live.call) live.close(); else live.startCall(); });
        // Aplikasi ditinggalkan (layar mati / pindah aplikasi): tutup panggilan, mikrofon sudah dilepas Android
        document.addEventListener('visibilitychange', () => { if (document.hidden && live.call) live.close(); });
        talkBtn.addEventListener('pointerdown', e => {
            e.preventDefault();
            try { talkBtn.setPointerCapture(e.pointerId); } catch (err) {}   // jari bergeser keluar tombol tetap terhitung
            if (live.supported()) live.press(); else startTalk();
        });
        const talkUp = e => { if (live.ws) { e.preventDefault(); live.release(); } else endTalk(e); };
        talkBtn.addEventListener('pointerup', talkUp);
        talkBtn.addEventListener('pointercancel', talkUp);
        talkBtn.addEventListener('contextmenu', e => e.preventDefault());   // tahan lama di HP tidak memunculkan menu
        talkBtn.addEventListener('keydown', e => {
            if ((e.key === 'Enter' || e.key === ' ') && !e.repeat) { e.preventDefault(); if (live.supported()) live.press(); else startTalk(); }
        });
        talkBtn.addEventListener('keyup', e => { if (e.key === 'Enter' || e.key === ' ') talkUp(e); });

        function selectCamera(id) {
            cam = cameras.find(c => c.id === id) || cameras[0];
            camRow.innerHTML = cameras.length > 1 ? cameras.map(c =>
                `<button class="pill-btn ${c.id === cam.id ? 'active' : ''}" data-cam="${esc(c.id)}"><i class="fa-solid fa-video"></i> ${esc(c.name)}</button>`).join('') : '';
            document.getElementById('cctv-title').textContent = cam.name;
            meta.hidden = true;
            startLive();
            loadRecordings();
            loadBackup();
            loadControls();
        }

        camRow.addEventListener('click', e => { const b = e.target.closest('[data-cam]'); if (b) selectCamera(b.dataset.cam); });
        dateRow.addEventListener('click', e => { const b = e.target.closest('[data-date]'); if (b) loadRecordings(b.dataset.date); });
        hoursBox.addEventListener('click', e => { const b = e.target.closest('[data-file]'); if (b && !b.disabled) playSegment(b.dataset.file); });
        btnMotion.addEventListener('click', () => { motionOnly = !motionOnly; renderSegments(); });
        detList.addEventListener('click', e => {
            const card = e.target.closest('[data-idx]');
            const ev = card && detections[Number(card.dataset.idx)];
            if (ev) openDetection(ev, card);
        });
        ptzPad.addEventListener('click', e => { const b = e.target.closest('[data-dir]'); if (b) ptz(b.dataset.dir); });
        btnLive.addEventListener('click', () => { meta.hidden = true; startLive(); });
        btnQuality.addEventListener('click', () => { quality = quality === 'hd' ? 'sd' : 'hd'; startLive(); });
        btnSound.addEventListener('click', () => {
            soundOn = !soundOn;
            applySound();
            if (soundOn) toast('Suara aktif. Jauhkan HP dari kamera agar tidak berdenging.');
        });
        btnFull.addEventListener('click', () => {
            const target = (stage.querySelector('canvas.det-overlay') && stage.requestFullscreen) ? stage : (stage.querySelector('video') || stage);
            const req = target.requestFullscreen || target.webkitRequestFullscreen || target.webkitEnterFullscreen;
            if (req) req.call(target);
        });
        document.getElementById('btn-cctv-refresh').addEventListener('click', () => {
            loadRecordings(dateRow.querySelector('.active')?.dataset.date);
            loadBackup();
        });

        let initialized = false;
        async function show() {
            if (!initialized) {
                try {
                    const data = await api('/api/cctv/cameras');
                    cameras = data.cameras || [];
                } catch (e) {
                    cameras = [];
                }
                if (!cameras.length) {
                    cctvRoot.querySelector('.cctv-body').innerHTML = '<div class="empty-note">CCTV belum dikonfigurasi di config.yaml.</div>';
                    return;
                }
                initialized = true;
                selectCamera(cameras[0].id);
            } else if (mode === 'live' && !liveEl) {
                startLive();
            } else {
                loadRecordings(dateRow.querySelector('.active')?.dataset.date);
            }
            if (initialized) { loadBackup(); loadPush(); loadControls(); }
        }

        function hide() {
            // Hentikan live stream & playback saat tab ditinggalkan agar hemat kuota & CPU
            if (liveEl) { liveEl.remove(); liveEl = null; }
            stage?.querySelectorAll('video.playback').forEach(v => v.pause());
            if (talk) talk.stop(false);
        }

        return { show, hide };
    })();

    // ---------- Router (ZTE) ----------
    const Router = (() => {
        const root = document.getElementById('panel-router');
        const statusBox = document.getElementById('router-status');
        const listBox = document.getElementById('router-devices');
        const summary = document.getElementById('router-summary');
        const ICONS = {
            phone: ['fa-mobile-screen', 'HP'], laptop: ['fa-laptop', 'Laptop / PC'], tv: ['fa-tv', 'TV'],
            camera: ['fa-video', 'Kamera'], server: ['fa-server', 'Server / STB'], smart: ['fa-plug', 'Perangkat pintar'],
            router: ['fa-wifi', 'Router / Repeater'], other: ['fa-circle-question', 'Lainnya']
        };
        let data = null;
        let loading = false;

        function guessIcon(c) {
            const h = (c.hostname || '').toLowerCase();
            if (c.icon) return c.icon;
            if (/redmi|galaxy|iphone|oppo|vivo|realme|android|poco|xiaomi|infinix|samsung|pixel/.test(h)) return 'phone';
            if (/aml|box|armbian|raspberry|server/.test(h)) return 'server';
            if (/desktop|laptop|pc|macbook|thinkpad/.test(h)) return 'laptop';
            if (/tv|chromecast|roku/.test(h)) return 'tv';
            if (/tapo|cam|ipc/.test(h)) return 'camera';
            if (/^(c4:82:e1|d8:1f:12|10:d5:61|50:8a:06|68:57:2d|a0:92:08|38:1f:8d|84:e3:42)/i.test(c.mac)) return 'smart';
            return 'other';
        }
        const displayName = c => c.name || c.hostname || (guessIcon(c) === 'smart' ? 'Perangkat Tuya' : 'Tanpa nama');
        const ipNum = ip => String(ip).split('.').reduce((n, x) => n * 256 + Number(x), 0);

        function fmtDuration(sec) {
            if (sec == null) return '-';
            const d = Math.floor(sec / 86400), h = Math.floor(sec % 86400 / 3600), m = Math.floor(sec % 3600 / 60);
            return d ? `${d} hari ${h} jam` : h ? `${h} jam ${m} mnt` : `${m} mnt`;
        }

        function renderStatus() {
            const w = data.wan, o = data.optical;
            statusBox.innerHTML = `
                <div class="rt-stat ${w.connected ? 'ok' : 'bad'}"><i class="fa-solid fa-globe"></i>
                    <div><strong>${w.connected ? 'Internet terhubung' : 'Internet terputus'}</strong>
                    <small>${w.connected ? `Online ${fmtDuration(w.online_seconds)}` : esc(w.status || 'Tidak ada koneksi')}</small></div></div>
                <div class="rt-stat ${o.quality === 'baik' ? 'ok' : o.quality ? 'warn' : ''}"><i class="fa-solid fa-signal"></i>
                    <div><strong>Sinyal fiber ${o.quality ? esc(o.quality) : '-'}</strong>
                    <small>${o.rx_dbm != null ? `${o.rx_dbm} dBm` : 'tidak terbaca'}</small></div></div>
                <div class="rt-stat"><i class="fa-solid fa-network-wired"></i>
                    <div><strong>${data.clients.length} perangkat</strong>
                    <small>${data.reservations.length} IP terkunci${(data.blocked || []).length ? ` · ${data.blocked.length} diblokir` : ''}</small></div></div>`;
            const time = new Date(data.fetched_at * 1000).toLocaleTimeString('id-ID', { hour: '2-digit', minute: '2-digit' });
            summary.textContent = `${data.device.model || 'Router'} · diperbarui ${time}`;
        }

        function deviceRow(c, offline) {
            const icon = guessIcon(c);
            const tags = [];
            if (!offline) tags.push(`<span class="rt-tag">${c.connection === 'lan' ? 'Kabel' : 'WiFi'}</span>`);
            if (c.reserved_ip) tags.push('<span class="rt-tag lock"><i class="fa-solid fa-lock"></i> IP terkunci</span>');
            if (offline) tags.push('<span class="rt-tag off">Offline</span>');
            if (c.blocked) tags.push('<span class="rt-tag blocked"><i class="fa-solid fa-ban"></i> Diblokir</span>');
            return `<button class="rt-device ${offline ? 'offline' : ''} ${c.blocked ? 'blocked' : ''}" data-mac="${esc(c.mac)}">
                <span class="rt-icon"><i class="fa-solid ${ICONS[icon][0]}"></i></span>
                <span class="rt-info"><strong>${esc(displayName(c))}</strong>
                    <small><span class="mono">${esc(c.reserved_ip || c.ip)}</span> ${tags.join(' ')}</small></span>
                <i class="fa-solid fa-chevron-right"></i></button>`;
        }

        function renderDevices() {
            const online = [...data.clients].sort((a, b) => ipNum(a.ip) - ipNum(b.ip));
            const blocked = (data.blocked_devices || []).filter(b => !b.online);
            const offline = data.reservations.filter(r => !r.online && !r.blocked);
            listBox.innerHTML = online.map(c => deviceRow(c, false)).join('')
                + (blocked.length ? `<div class="rt-section">Diblokir</div>${blocked.map(b => deviceRow({ ...b, blocked: true, reserved_ip: b.ip }, true)).join('')}` : '')
                + (offline.length ? `<div class="rt-section">IP terkunci · sedang offline</div>${offline.map(r => deviceRow({ ...r, reserved_ip: r.ip }, true)).join('')}` : '');
        }

        async function load(refresh) {
            if (loading) return;
            loading = true;
            root.classList.add('is-loading');
            try {
                const res = await api('/api/router/status' + (refresh ? '?refresh=1' : ''));
                if (!res.enabled) {
                    statusBox.innerHTML = '';
                    listBox.innerHTML = '<div class="empty-note">Router belum dikonfigurasi di config.yaml (bagian router).</div>';
                    return;
                }
                data = res;
                renderStatus();
                renderDevices();
            } catch (e) {
                if (!data) { statusBox.innerHTML = ''; listBox.innerHTML = ''; }
                listBox.querySelector('.form-error')?.remove();
                listBox.insertAdjacentHTML('afterbegin', `<div class="form-error">${esc(e.message)}</div>`);
            } finally {
                loading = false;
                root.classList.remove('is-loading');
            }
        }

        function findDevice(mac) {
            const c = data.clients.find(x => x.mac === mac);
            if (c) return { ...c, online: true };
            const r = data.reservations.find(x => x.mac === mac);
            if (r) return { ...r, reserved_ip: r.ip, online: false, connection: '' };
            const b = (data.blocked_devices || []).find(x => x.mac === mac);
            return b ? { ...b, blocked: true, reserved_ip: null, online: false, connection: '' } : null;
        }

        function openDevice(mac) {
            const c = findDevice(mac);
            if (!c) return;
            const icon = guessIcon(c);
            const iconOptions = Object.entries(ICONS).map(([k, [, label]]) =>
                `<option value="${k}" ${icon === k ? 'selected' : ''}>${label}</option>`).join('');
            const randomWarn = c.random_mac && c.connection === 'wifi'
                ? '<div class="rt-note"><i class="fa-solid fa-shuffle"></i> Perangkat ini memakai <strong>MAC acak (privasi)</strong>. Agar IP terkunci tetap berlaku, ubah pengaturan WiFi rumah di perangkat tersebut ke "MAC perangkat" / matikan "MAC acak".</div>' : '';
            const lockBlock = c.reserved_ip
                ? `<div class="rt-lock on"><i class="fa-solid fa-lock"></i><div><strong>IP terkunci di ${esc(c.reserved_ip)}</strong><small>Router selalu memberi IP ini ke perangkat ini.</small></div>
                    <button type="button" class="pill-btn danger" data-act="unlock">Lepas</button></div>`
                : `<div class="rt-lock"><i class="fa-solid fa-lock-open"></i><div><strong>IP belum dikunci</strong><small>IP bisa berubah saat perangkat restart.</small></div></div>
                    <label>Kunci ke IP <input name="ip" class="mono" inputmode="decimal" value="${esc(c.ip)}" placeholder="192.168.1.x"></label>
                    <button type="button" class="pill-btn primary" data-act="lock"><i class="fa-solid fa-lock"></i> Kunci IP</button>`;
            const where = c.online ? ` · ${esc(c.ip)} · ${c.connection === 'lan' ? 'Kabel ' + esc(c.port) : 'WiFi'}` : ' · offline';
            DeviceEditor.open(`<h3>${esc(displayName(c))}</h3>
                <p class="modal-sub mono">${esc(c.mac)}${where}${c.hostname ? ` · ${esc(c.hostname)}` : ''}</p>
                <form class="device-form" novalidate>
                    <label>Nama <input name="name" maxlength="40" value="${esc(c.name || '')}" placeholder="${esc(c.hostname || 'mis. HP Ibu')}"></label>
                    <label>Jenis <select name="icon">${iconOptions}</select></label>
                    <button type="button" class="pill-btn" data-act="save"><i class="fa-solid fa-check"></i> Simpan nama</button>
                    <div class="rt-divider"></div>
                    ${lockBlock}
                    ${randomWarn}
                    <div class="rt-divider"></div>
                    ${c.blocked
                        ? `<div class="rt-lock blocked"><i class="fa-solid fa-ban"></i><div><strong>Internet diblokir</strong><small>Perangkat ini tidak bisa memakai internet & jaringan rumah.</small></div>
                            <button type="button" class="pill-btn primary" data-act="unblock">Buka blokir</button></div>`
                        : `<button type="button" class="pill-btn danger" data-act="block"><i class="fa-solid fa-ban"></i> Blokir perangkat ini</button>`}
                    <div class="form-error" hidden></div>
                </form>
                <div class="modal-actions"><span class="spacer"></span><button type="button" class="pill-btn" data-close>Tutup</button></div>`);
            const form = document.querySelector('#device-modal .device-form');
            const errBox = form.querySelector('.form-error');
            const fail = (btn, html, msg) => { errBox.textContent = msg; errBox.hidden = false; btn.disabled = false; btn.innerHTML = html; };
            const working = (btn, html) => { const old = btn.innerHTML; btn.disabled = true; btn.innerHTML = html; return old; };

            wireBlock(c, form, fail, working);
            form.querySelector('[data-act="save"]').addEventListener('click', async (e) => {
                const btn = e.currentTarget, old = working(btn, '<i class="fa-solid fa-spinner fa-spin"></i>');
                try {
                    await api(`/api/router/devices/${encodeURIComponent(c.mac)}`, {
                        method: 'PUT', headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ name: form.elements.name.value, icon: form.elements.icon.value })
                    });
                    toast('Nama perangkat disimpan');
                    DeviceEditor.close();
                    load(false);
                } catch (err) { fail(btn, old, err.message); }
            });
            form.querySelector('[data-act="lock"]')?.addEventListener('click', async (e) => {
                const ip = form.elements.ip.value.trim();
                const btn = e.currentTarget, old = working(btn, '<i class="fa-solid fa-spinner fa-spin"></i> Menyimpan ke router...');
                try {
                    await api('/api/router/reservations', {
                        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ mac: c.mac, ip })
                    });
                    toast(`IP ${ip} dikunci`);
                    DeviceEditor.close();
                    load(true);
                } catch (err) { fail(btn, old, err.message); }
            });
            form.querySelector('[data-act="unlock"]')?.addEventListener('click', async (e) => {
                const btn = e.currentTarget, old = working(btn, '<i class="fa-solid fa-spinner fa-spin"></i>');
                try {
                    await api(`/api/router/reservations/${encodeURIComponent(c.mac)}`, { method: 'DELETE' });
                    toast('Kunci IP dilepas');
                    DeviceEditor.close();
                    load(true);
                } catch (err) { fail(btn, old, err.message); }
            });
        }

        function wireBlock(c, form, fail, working) {
            form.querySelector('[data-act="block"]')?.addEventListener('click', async (e) => {
                const btn = e.currentTarget;
                if (btn.dataset.confirm !== '1') {
                    btn.dataset.confirm = '1';
                    btn.innerHTML = '<i class="fa-solid fa-triangle-exclamation"></i> Yakin? Ketuk lagi untuk blokir';
                    return;
                }
                const old = working(btn, '<i class="fa-solid fa-spinner fa-spin"></i> Memblokir...');
                try {
                    await api(`/api/router/block/${encodeURIComponent(c.mac)}`, { method: 'POST' });
                    toast(`${displayName(c)} diblokir`);
                    DeviceEditor.close();
                    load(true);
                } catch (err) { btn.dataset.confirm = ''; fail(btn, '<i class="fa-solid fa-ban"></i> Blokir perangkat ini', err.message); }
            });
            form.querySelector('[data-act="unblock"]')?.addEventListener('click', async (e) => {
                const btn = e.currentTarget, old = working(btn, '<i class="fa-solid fa-spinner fa-spin"></i>');
                try {
                    await api(`/api/router/block/${encodeURIComponent(c.mac)}`, { method: 'DELETE' });
                    toast(`Blokir ${displayName(c)} dibuka`);
                    DeviceEditor.close();
                    load(true);
                } catch (err) { fail(btn, old, err.message); }
            });
        }

        function confirmReboot() {
            DeviceEditor.open(`<h3>Restart router?</h3>
                <p class="modal-sub">Internet dan WiFi di rumah akan mati sekitar 1–2 menit. Liliya dari luar rumah juga ikut terputus sampai router menyala lagi.</p>
                <div class="modal-actions"><span class="spacer"></span>
                    <button type="button" class="pill-btn" data-close>Batal</button>
                    <button type="button" class="pill-btn danger" data-act="reboot"><i class="fa-solid fa-power-off"></i> Restart</button></div>`);
            document.querySelector('#device-modal [data-act="reboot"]').addEventListener('click', async (e) => {
                e.currentTarget.disabled = true;
                try {
                    await api('/api/router/reboot', { method: 'POST' });
                    toast('Router sedang restart, tunggu ±2 menit');
                } catch (err) { toast(err.message); }
                DeviceEditor.close();
            });
        }


        // ---------- WiFi (wajib sandi aplikasi untuk melihat / mengubah) ----------
        const wifiBox = document.getElementById('router-wifi');
        let wifi = null;

        async function loadWifi() {
            try {
                wifi = await api('/api/router/wifi');
            } catch (e) {
                wifiBox.innerHTML = `<div class="form-error">WiFi: ${esc(e.message)}</div>`;
                return;
            }
            wifiBox.innerHTML = `
                <div class="rt-wifi-head">
                    <span class="rt-icon"><i class="fa-solid fa-wifi"></i></span>
                    <div class="rt-info"><strong>${esc(wifi.ssid)}</strong>
                        <small>${esc(wifi.security || 'Terbuka')} · ${esc(wifi.band)}${wifi.hidden ? ' · <span class="rt-tag">Tersembunyi</span>' : ''} · ${wifi.connected} perangkat</small></div>
                </div>
                <div class="pill-row">
                    <button class="pill-btn" data-wifi="reveal"><i class="fa-solid fa-eye"></i> Lihat password</button>
                    <button class="pill-btn" data-wifi="edit"><i class="fa-solid fa-pen"></i> Ubah WiFi</button>
                </div>`;
        }

        const appPasswordField = `<label>Sandi aplikasi Liliya
            <input name="app_password" type="password" autocomplete="current-password" required placeholder="Sandi untuk masuk Liliya"></label>`;

        function openReveal() {
            DeviceEditor.open(`<h3>Lihat password WiFi</h3>
                <p class="modal-sub">Demi keamanan, masukkan sandi aplikasi Liliya dulu.</p>
                <form class="device-form" novalidate>
                    ${appPasswordField}
                    <div class="rt-secret" hidden></div>
                    <div class="form-error" hidden></div>
                </form>
                <div class="modal-actions"><span class="spacer"></span>
                    <button type="button" class="pill-btn" data-close>Tutup</button>
                    <button type="button" class="pill-btn primary" data-act="go"><i class="fa-solid fa-eye"></i> Tampilkan</button></div>`);
            const card = document.querySelector('#device-modal .modal-card');
            const form = card.querySelector('form');
            const err = form.querySelector('.form-error');
            const go = async () => {
                const btn = card.querySelector('[data-act="go"]');
                btn.disabled = true;
                err.hidden = true;
                try {
                    const r = await api('/api/router/wifi/reveal', {
                        method: 'POST', headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ app_password: form.elements.app_password.value })
                    });
                    const box = form.querySelector('.rt-secret');
                    box.innerHTML = `<small>Password WiFi "${esc(wifi?.ssid || '')}"</small><strong class="mono">${esc(r.password)}</strong>
                        <button type="button" class="pill-btn" data-act="copy"><i class="fa-regular fa-copy"></i> Salin</button>`;
                    box.hidden = false;
                    form.elements.app_password.closest('label').hidden = true;
                    btn.hidden = true;
                    box.querySelector('[data-act="copy"]').addEventListener('click', () => {
                        navigator.clipboard?.writeText(r.password).then(() => toast('Password disalin'), () => toast('Gagal menyalin'));
                    });
                } catch (e) { err.textContent = e.message; err.hidden = false; btn.disabled = false; }
            };
            card.querySelector('[data-act="go"]').addEventListener('click', go);
            form.addEventListener('submit', (e) => { e.preventDefault(); go(); });
        }

        function openEditWifi() {
            DeviceEditor.open(`<h3>Ubah WiFi</h3>
                <form class="device-form" novalidate>
                    <label>Nama WiFi <input name="ssid" maxlength="32" value="${esc(wifi?.ssid || '')}"></label>
                    <label>Password baru <small>(kosongkan jika tidak diganti)</small>
                        <span class="rt-pass"><input name="password" type="password" maxlength="63" autocomplete="new-password" placeholder="Minimal 8 karakter">
                        <button type="button" class="pill-btn icon" data-act="toggle" aria-label="Tampilkan password"><i class="fa-solid fa-eye"></i></button></span></label>
                    <label class="rt-check"><input name="hidden" type="checkbox" ${wifi?.hidden ? 'checked' : ''}> Sembunyikan nama WiFi (tidak muncul di daftar WiFi)</label>
                    <div class="rt-note"><i class="fa-solid fa-triangle-exclamation"></i> Setelah disimpan, <strong>semua perangkat WiFi terputus</strong> beberapa detik. Jika nama atau password diganti, HP, laptop, kamera WiFi & <strong>gateway Tuya</strong> harus disambungkan ulang (gateway Tuya biasanya perlu pairing ulang di Smart Life).</div>
                    ${appPasswordField}
                    <div class="form-error" hidden></div>
                </form>
                <div class="modal-actions"><span class="spacer"></span>
                    <button type="button" class="pill-btn" data-close>Batal</button>
                    <button type="button" class="pill-btn primary" data-act="save"><i class="fa-solid fa-check"></i> Simpan</button></div>`);
            const card = document.querySelector('#device-modal .modal-card');
            const form = card.querySelector('form');
            const err = form.querySelector('.form-error');
            const fail = (msg) => { err.textContent = msg; err.hidden = false; };
            card.querySelector('[data-act="toggle"]').addEventListener('click', (e) => {
                const input = form.elements.password;
                input.type = input.type === 'password' ? 'text' : 'password';
                e.currentTarget.innerHTML = `<i class="fa-solid ${input.type === 'password' ? 'fa-eye' : 'fa-eye-slash'}"></i>`;
            });
            card.querySelector('[data-act="save"]').addEventListener('click', async (e) => {
                const btn = e.currentTarget;
                err.hidden = true;
                const body = { app_password: form.elements.app_password.value };
                const ssid = form.elements.ssid.value.trim();
                const password = form.elements.password.value;
                const hidden = form.elements.hidden.checked;
                if (ssid !== wifi.ssid) body.ssid = ssid;
                if (password) body.password = password;
                if (hidden !== wifi.hidden) body.hidden = hidden;
                if (!body.ssid && !body.password && body.hidden === undefined) return fail('Belum ada yang diubah.');
                if (body.ssid !== undefined && !ssid) return fail('Nama WiFi tidak boleh kosong.');
                if (body.password && (password.length < 8 || /\s/.test(password))) return fail('Password minimal 8 karakter, tanpa spasi.');
                if (!body.app_password) return fail('Masukkan sandi aplikasi Liliya.');
                btn.disabled = true;
                btn.innerHTML = '<i class="fa-solid fa-spinner fa-spin"></i> Menyimpan ke router...';
                try {
                    await api('/api/router/wifi', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
                    DeviceEditor.close();
                    toast('WiFi diperbarui. Sambungkan ulang perangkat bila diminta.');
                    loadWifi();
                } catch (e2) {
                    if (e2 instanceof TypeError) {
                        // Koneksi HP ikut terputus karena WiFi router restart: perubahan kemungkinan besar sudah tersimpan
                        DeviceEditor.close();
                        toast('Koneksi terputus saat WiFi restart. Sambungkan ulang ke WiFi, lalu cek lagi.');
                        return;
                    }
                    fail(e2.message);
                    btn.disabled = false;
                    btn.innerHTML = '<i class="fa-solid fa-check"></i> Simpan';
                }
            });
        }

        wifiBox.addEventListener('click', e => {
            const b = e.target.closest('[data-wifi]');
            if (!b || !wifi) return;
            if (b.dataset.wifi === 'reveal') openReveal(); else openEditWifi();
        });

        listBox.addEventListener('click', e => { const b = e.target.closest('[data-mac]'); if (b && data) openDevice(b.dataset.mac); });
        document.getElementById('btn-router-refresh').addEventListener('click', () => { load(true).then(loadWifi); });
        document.getElementById('btn-router-reboot').addEventListener('click', confirmReboot);

        return { show: () => load(false).then(() => { if (!wifi) loadWifi(); }) };
    })();

    // ---------- Dokumen (Word / Excel / PowerPoint / PDF tanpa iklan) ----------
    const Docs = (() => {
        const listBox = document.getElementById('docs-list');
        const summary = document.getElementById('docs-summary');
        const fileInput = document.getElementById('docs-file');
        const progress = document.getElementById('docs-progress');
        const KIND = { word: 'Word', sheet: 'Excel', slides: 'PowerPoint', pdf: 'PDF', markdown: 'Markdown', text: 'Teks', archive: 'Arsip' };
        let docs = [];
        let pollTimer = null;
        let visible = false;

        const fmtSize = b => b >= 1048576 ? (b / 1048576).toFixed(1).replace('.', ',') + ' MB' : Math.max(1, Math.round(b / 1024)) + ' KB';
        function fmtWhen(ts) {
            const d = new Date(ts * 1000), now = new Date();
            const time = d.toLocaleTimeString('id-ID', { hour: '2-digit', minute: '2-digit' });
            if (d.toDateString() === now.toDateString()) return `Hari ini ${time}`;
            const y = new Date(now); y.setDate(now.getDate() - 1);
            if (d.toDateString() === y.toDateString()) return `Kemarin ${time}`;
            return `${d.getDate()} ${MONTHS_SHORT[d.getMonth()]} ${time}`;
        }

        function render() {
            if (!docs.length) {
                listBox.innerHTML = `<div class="empty-note"><i class="fa-regular fa-folder-open"></i><br>Belum ada dokumen.<br>Ketuk <b>Buka file</b>, atau buka dari WhatsApp lewat aplikasi Liliya.</div>`;
                return;
            }
            listBox.innerHTML = docs.map(d => {
                const tag = d.status === 'converting' ? '<span class="rt-tag busy"><i class="fa-solid fa-spinner fa-spin"></i> Menyiapkan</span>'
                    : d.status === 'error' ? '<span class="rt-tag off">Gagal</span>' : '';
                return `<div class="doc-row">
                    <a class="rt-device" href="/docs/${encodeURIComponent(d.id)}">
                        <span class="doc-ico ${esc(d.kind)}">${esc(d.ext.toUpperCase().slice(0, 4))}</span>
                        <span class="rt-info"><strong>${esc(d.name)}</strong>
                            <small>${KIND[d.kind] || 'Dokumen'} · ${fmtSize(d.size)} · ${fmtWhen(d.opened)} ${tag}</small></span>
                        <i class="fa-solid fa-chevron-right"></i></a>
                    <button class="doc-del" data-del="${esc(d.id)}" title="Hapus" aria-label="Hapus ${esc(d.name)}"><i class="fa-regular fa-trash-can"></i></button>
                </div>`;
            }).join('');
        }

        async function load() {
            try {
                const data = await api('/api/docs');
                docs = data.docs;
                summary.textContent = docs.length
                    ? `${docs.length} dokumen · terhapus otomatis bila 30 hari tidak dibuka`
                    : (data.office ? 'Buka Word, Excel, PowerPoint, PDF, Markdown & ZIP/RAR tanpa iklan' : 'Baru PDF yang bisa dibuka (LibreOffice belum terpasang)');
                render();
            } catch (e) {
                listBox.innerHTML = `<div class="empty-note">${esc(e.message)}</div>`;
            }
            clearTimeout(pollTimer);
            if (visible && docs.some(d => d.status === 'converting')) pollTimer = setTimeout(load, 2500);
        }

        function upload(file) {
            if (!file) return;
            const nameEl = document.getElementById('docs-progress-name');
            const pctEl = document.getElementById('docs-progress-pct');
            const bar = document.getElementById('docs-progress-bar');
            nameEl.textContent = file.name;
            pctEl.textContent = '0%';
            bar.style.width = '0';
            progress.hidden = false;
            const xhr = new XMLHttpRequest();
            xhr.open('POST', '/api/docs');
            xhr.setRequestHeader('X-Filename', encodeURIComponent(file.name));
            if (file.type) xhr.setRequestHeader('Content-Type', file.type);
            xhr.upload.onprogress = e => {
                if (!e.lengthComputable) return;
                const pct = Math.round(e.loaded / e.total * 100);
                bar.style.width = pct + '%';
                pctEl.textContent = pct < 100 ? pct + '%' : 'Memproses…';
            };
            xhr.onload = () => {
                progress.hidden = true;
                let body = {};
                try { body = JSON.parse(xhr.responseText); } catch (e) {}
                if (xhr.status === 401) { location.href = '/login?next=' + encodeURIComponent('/#docs'); return; }
                if (xhr.status >= 300 || !body.id) { toast(body.error || `Gagal mengunggah (kode ${xhr.status})`); return; }
                location.href = '/docs/' + encodeURIComponent(body.id);
            };
            xhr.onerror = () => { progress.hidden = true; toast('Koneksi ke server terputus saat mengunggah.'); };
            xhr.send(file);
        }

        fileInput.addEventListener('change', () => { upload(fileInput.files[0]); fileInput.value = ''; });
        document.getElementById('btn-docs-refresh').addEventListener('click', load);
        listBox.addEventListener('click', async e => {
            const b = e.target.closest('[data-del]');
            if (!b) return;
            const doc = docs.find(d => d.id === b.dataset.del);
            if (!doc || !confirm(`Hapus "${doc.name}" dari server?`)) return;
            try {
                await api('/api/docs/' + encodeURIComponent(doc.id), { method: 'DELETE' });
                docs = docs.filter(d => d.id !== doc.id);
                render();
                toast('Dokumen dihapus');
            } catch (err) { toast(err.message); }
        });

        return {
            show: () => { visible = true; load(); },
            hide: () => { visible = false; clearTimeout(pollTimer); }
        };
    })();

    // ---------- Unduh (video TikTok tanpa watermark, YouTube, Instagram, dll.) ----------
    const Unduh = (() => {
        const listBox = document.getElementById('unduh-list');
        const form = document.getElementById('unduh-form');
        const input = document.getElementById('unduh-url');
        const hdBox = document.getElementById('unduh-hd');
        const goBtn = document.getElementById('btn-unduh-go');
        const pasteBtn = document.getElementById('btn-unduh-paste');
        let jobs = [];
        let pollTimer = null;
        let visible = false;
        const autoSave = new Set();     // dimulai dari halaman ini: simpan otomatis begitu siap
        const saved = new Set();

        const fmtSize = b => b >= 1048576 ? (b / 1048576).toFixed(1).replace('.', ',') + ' MB' : Math.max(1, Math.round(b / 1024)) + ' KB';
        const fileUrl = j => '/api/unduh/' + encodeURIComponent(j.id) + '/file';

        function render() {
            if (!jobs.length) {
                listBox.innerHTML = `<div class="empty-note"><i class="fa-solid fa-film"></i><br>Belum ada unduhan.<br>Tempel link video di atas, atau bagikan dari TikTok ke Liliya.</div>`;
                return;
            }
            listBox.innerHTML = jobs.map(j => {
                const tiktok = j.site === 'TikTok';
                let info, action = '';
                if (j.status === 'working') {
                    info = '<span class="rt-tag busy"><i class="fa-solid fa-spinner fa-spin"></i> Mengambil video</span>';
                } else if (j.status === 'error') {
                    info = `<span class="rt-tag off">Gagal</span> ${esc(j.error || '')}`;
                    action = `<button class="unduh-save" data-retry="${esc(j.id)}"><i class="fa-solid fa-rotate-right"></i> Ulangi</button>`;
                } else if (saved.has(j.id)) {
                    info = '<span class="rt-tag ok"><i class="fa-solid fa-check"></i> Tersimpan</span> Cek folder Download / Galeri';
                } else {
                    info = `${esc(j.site || '')} · ${fmtSize(j.size || 0)}${j.author ? ' · @' + esc(j.author) : ''}`;
                    action = `<a class="unduh-save" href="${fileUrl(j)}" download data-save="${esc(j.id)}"><i class="fa-solid fa-download"></i> Simpan</a>`;
                }
                return `<div class="doc-row"><div class="unduh-row">
                        <span class="unduh-ico ${tiktok ? 'tiktok' : ''}"><i class="${tiktok ? 'fa-brands fa-tiktok' : 'fa-solid fa-film'}"></i></span>
                        <span class="rt-info"><strong>${esc(j.title || j.url)}</strong><small>${info}</small></span>${action}</div>
                    <button class="doc-del" data-del="${esc(j.id)}" title="Hapus" aria-label="Hapus"><i class="fa-regular fa-trash-can"></i></button></div>`;
            }).join('');
        }

        function save(job) {
            saved.add(job.id);
            autoSave.delete(job.id);
            const a = document.createElement('a');
            a.href = fileUrl(job);
            a.download = '';
            document.body.appendChild(a);
            a.click();
            a.remove();
            toast('Menyimpan video…');
        }

        async function load() {
            try {
                const data = await api('/api/unduh');
                // File yang sudah terkirim dihapus server: tetap tampilkan "Tersimpan" selama halaman terbuka
                const gone = jobs.filter(j => saved.has(j.id) && !data.jobs.some(n => n.id === j.id));
                jobs = data.jobs.concat(gone.slice(0, 5));
                jobs.filter(j => j.status === 'ready' && autoSave.has(j.id)).forEach(save);
                jobs.filter(j => j.status === 'error').forEach(j => autoSave.delete(j.id));
                render();
            } catch (e) {
                listBox.innerHTML = `<div class="empty-note">${esc(e.message)}</div>`;
            }
            clearTimeout(pollTimer);
            if (visible && jobs.some(j => j.status === 'working')) pollTimer = setTimeout(load, 2000);
        }

        async function start(url, hd) {
            url = (url || '').trim();
            if (!url) { input.focus(); return; }
            goBtn.disabled = true;
            try {
                const job = await api('/api/unduh', {
                    method: 'POST', headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ url, hd })
                });
                autoSave.add(job.id);
                input.value = '';
                jobs.unshift(job);
                render();
                load();
            } catch (e) { toast(e.message); }
            finally { goBtn.disabled = false; }
        }

        form.addEventListener('submit', e => { e.preventDefault(); start(input.value, hdBox.checked); });
        document.getElementById('btn-unduh-refresh').addEventListener('click', load);
        // Editor video offline: hanya di aplikasi Android Liliya (diproses di HP, tidak diunggah).
        // APK lama (tanpa editor) diberi tahu untuk memperbarui, browser biasa tidak menampilkan kartu.
        const editCard = document.getElementById('edit-card');
        const editBtn = document.getElementById('btn-video-editor');
        if (editCard && window.BudiAndroid) {
            editCard.hidden = false;
            if (BudiAndroid.openVideoEditorPick || BudiAndroid.openVideoEditor) {
                editBtn.addEventListener('click', () => {
                    if (BudiAndroid.openVideoEditorPick) BudiAndroid.openVideoEditorPick();
                    else BudiAndroid.openVideoEditor();
                });
            } else {
                editCard.classList.add('old');
                document.getElementById('edit-card-sub').textContent = 'Perbarui aplikasi Liliya (v1.0.27 atau lebih baru) untuk memakai editor video.';
                editBtn.innerHTML = '<i class="fa-solid fa-download"></i> Perbarui';
                editBtn.addEventListener('click', () => {
                    location.href = 'https://github.com/AhmadFazriNursamsi/liliya-home/releases/latest';
                });
            }
        }
        if (navigator.clipboard && navigator.clipboard.readText) {
            pasteBtn.hidden = false;
            pasteBtn.addEventListener('click', async () => {
                try { input.value = await navigator.clipboard.readText(); }
                catch (e) { input.focus(); toast('Tekan lama kolom link, lalu pilih Tempel'); }
            });
        }
        listBox.addEventListener('click', async e => {
            const s = e.target.closest('[data-save]');
            if (s) { saved.add(s.dataset.save); setTimeout(render, 0); return; }
            const b = e.target.closest('[data-retry], [data-del]');
            if (!b) return;
            const job = jobs.find(j => j.id === (b.dataset.retry || b.dataset.del));
            if (!job) return;
            try { await api('/api/unduh/' + encodeURIComponent(job.id), { method: 'DELETE' }); } catch (err) { /* sudah terhapus */ }
            jobs = jobs.filter(j => j.id !== job.id);
            render();
            if (b.dataset.retry) start(job.url, job.hd);
        });

        return {
            show: () => { visible = true; load(); },
            hide: () => { visible = false; clearTimeout(pollTimer); },
            // Dari "Bagikan → Liliya" di APK (atau /?unduh=<link>)
            share: url => { setTab('unduh'); start(url, hdBox.checked); }
        };
    })();

    // ---------- Kunci pintu (ESP32 RFID + servo + sensor pintu) ----------
    const DoorLock = (() => {
        const box = document.getElementById('door-lock');
        let st = null;
        let busy = false;
        let armed = false;      // buka kunci perlu dua ketukan agar tidak terpencet
        let armTimer = null;

        function fmtTime(ts) {
            const d = new Date(ts * 1000);
            const today = new Date().toDateString() === d.toDateString();
            const hm = d.toLocaleTimeString('id-ID', { hour: '2-digit', minute: '2-digit' });
            return today ? hm : `${d.getDate()} ${MONTHS_SHORT[d.getMonth()]} ${hm}`;
        }

        function render() {
            if (!box || !st) return;
            box.hidden = false;
            const locked = st.locked !== false;
            const door = st.door_closed === true ? 'pintu tertutup' : st.door_closed === false ? 'pintu terbuka' : 'pintu belum terbaca';
            const offline = st.online ? '' : `<span class="rt-tag off">${st.last_seen_s == null ? 'Belum terhubung' : 'Offline'}</span>`;
            const label = busy ? '<i class="fa-solid fa-spinner fa-spin"></i> Menunggu'
                : locked ? (armed ? '<i class="fa-solid fa-lock-open"></i> Ketuk lagi' : '<i class="fa-solid fa-lock-open"></i> Buka')
                : '<i class="fa-solid fa-lock"></i> Kunci';
            const log = (st.history || []).slice(0, 6).map(h => `<li><time>${fmtTime(h.ts)}</time><span>${esc(h.text)}${h.by ? ` · ${esc(h.by)}` : ''}${h.detail ? ` <code>${esc(h.detail)}</code>` : ''}</span></li>`).join('');
            box.innerHTML = `
                <div class="door-head">
                    <span class="door-ico ${locked ? 'locked' : 'open'}"><i class="fa-solid ${locked ? 'fa-lock' : 'fa-lock-open'}"></i></span>
                    <span class="rt-info"><strong>${esc(st.name)}</strong>
                        <small>${locked ? 'Terkunci' : 'Tidak terkunci'} · ${door} ${offline}</small></span>
                    <button class="pill-btn ${armed ? 'danger' : locked ? 'primary' : ''}" id="door-toggle" ${!st.online || busy ? 'disabled' : ''}>${label}</button>
                </div>
                ${log ? `<ul class="door-log">${log}</ul>` : ''}`;
        }

        async function load() {
            try { st = await api('/api/door/status'); render(); } catch (e) { /* kartu tetap tersembunyi */ }
        }

        async function toggle() {
            if (!st || busy) return;
            const action = st.locked !== false ? 'unlock' : 'lock';
            if (action === 'unlock' && !armed) {
                armed = true;
                render();
                clearTimeout(armTimer);
                armTimer = setTimeout(() => { armed = false; render(); }, 3000);
                return;
            }
            armed = false;
            clearTimeout(armTimer);
            busy = true;
            render();
            try {
                const r = await api('/api/door/command', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ action })
                });
                st = r.status;
                toast(action === 'unlock' ? 'Kunci pintu dibuka' : 'Pintu dikunci');
            } catch (e) {
                toast(e.message);
                load();
            }
            busy = false;
            render();
        }

        box?.addEventListener('click', e => { if (e.target.closest('#door-toggle')) toggle(); });
        return { load, update: s => { st = s; if (!busy) render(); } };
    })();

    // ---------- Radio: 20 radio Indonesia terpopuler, diputar di speaker STB atau di HP ini ----------
    const Radio = (() => {
        const listBox = document.getElementById('radio-list');
        const nowBox = document.getElementById('radio-now');
        const nowTitle = document.getElementById('radio-now-title');
        const nowWhere = document.getElementById('radio-now-where');
        const outBox = document.getElementById('radio-out');
        const OUT_KEY = 'liliya.radioOutput';
        let stations = [];
        let playing = '';       // judul dari server: "⏳ Memutar: X", "📻 X", "X", atau ""
        let loaded = false;
        let output = 'server';
        try { if (localStorage.getItem(OUT_KEY) === 'hp') output = 'hp'; } catch (e) {}

        // Radio di HP ini: APK Liliya memakai RadioService (tetap jalan saat layar mati),
        // browser biasa memakai <audio> (berhenti bila halaman ditutup).
        const native = () => !!(window.BudiAndroid && BudiAndroid.radioPlay);
        let phone = { state: 'idle', title: '' };
        let audioEl = null;
        let pollTimer = null;

        const cleanTitle = t => String(t || '').replace(/^⏳ Memutar: /, '').replace(/^📻 /, '').trim();
        const isLoading = () => playing.startsWith('⏳');

        function render() {
            outBox.querySelectorAll('button').forEach(b => {
                b.classList.toggle('on', b.dataset.out === output);
                b.setAttribute('aria-checked', b.dataset.out === output);
            });
            const onServer = cleanTitle(playing);
            const onPhone = phone.state !== 'idle' ? phone.title : '';
            const phoneLoading = phone.state === 'loading';
            // Kotak "sedang diputar": utamakan HP ini, lalu speaker rumah
            const shown = onPhone ? 'hp' : (onServer ? 'server' : '');
            nowBox.hidden = !shown;
            nowBox.dataset.where = shown;
            nowWhere.textContent = shown === 'hp' ? 'Sedang diputar di HP ini' : 'Sedang diputar di speaker rumah';
            const loadingNow = shown === 'hp' ? phoneLoading : isLoading();
            nowTitle.textContent = (shown === 'hp' ? onPhone : onServer) + (loadingNow ? ' (memuat…)' : '');
            if (!stations.length) return;
            listBox.innerHTML = stations.map((s, i) => {
                const where = s.name === onPhone ? 'hp' : (s.name === onServer ? 'server' : '');
                const loading = where === 'hp' ? phoneLoading : (where === 'server' && isLoading());
                const meta = [s.place, ...(s.tags || [])].filter(Boolean).slice(0, 3).join(' · ');
                const btn = where
                    ? (loading ? '<i class="fa-solid fa-spinner fa-spin"></i> Memuat' : '<i class="fa-solid fa-stop"></i> Stop')
                    : '<i class="fa-solid fa-play"></i> Putar';
                return `<div class="radio-row ${where ? 'active' : ''}">
                        <span class="radio-rank">${i + 1}</span>
                        <span class="rt-info"><strong>${esc(s.name)}</strong><small>${esc(meta || 'Radio')}${where === 'hp' ? ' · di HP ini' : ''}</small></span>
                        <button class="unduh-save ${where ? '' : 'idle'}" ${where ? `data-stop="${where}"` : `data-play="${esc(s.uuid)}"`}>${btn}</button></div>`;
            }).join('');
        }

        function readNative() {
            if (!native()) return;
            try {
                const st = JSON.parse(BudiAndroid.radioState());
                if (st.error) toast(st.error);
                phone = { state: st.state || 'idle', title: st.title || '' };
            } catch (e) {
                phone = { state: 'idle', title: '' };
            }
        }

        function watchPhone() {
            clearInterval(pollTimer);
            pollTimer = setInterval(() => {
                readNative();
                render();
                if (phone.state === 'idle') clearInterval(pollTimer);
            }, 1500);
        }

        function phonePlay(s) {
            phone = { state: 'loading', title: s.name };
            render();
            if (native()) {
                BudiAndroid.radioPlay(s.url, s.name);
                watchPhone();
                return;
            }
            if (!audioEl) {
                audioEl = new Audio();
                audioEl.addEventListener('playing', () => { phone.state = 'playing'; render(); });
                audioEl.addEventListener('waiting', () => { if (phone.state !== 'idle') { phone.state = 'loading'; render(); } });
                audioEl.addEventListener('error', () => {
                    if (phone.state === 'idle') return;
                    phone = { state: 'idle', title: '' };
                    render();
                    toast('Radio ini tidak bisa diputar di browser HP.');
                });
            }
            // Halaman https tidak boleh memutar stream http (mixed content) -> diteruskan lewat server
            const direct = s.url.startsWith('https:') || location.protocol === 'http:';
            audioEl.src = direct ? s.url : '/api/radio/stream/' + encodeURIComponent(s.uuid);
            audioEl.play().catch(() => {});
        }

        function phoneStop() {
            phone = { state: 'idle', title: '' };
            if (native()) BudiAndroid.radioStop();
            if (audioEl) {
                audioEl.pause();
                audioEl.removeAttribute('src');
                audioEl.load();
            }
            render();
        }

        async function load(refresh = false) {
            readNative();
            if (phone.state !== 'idle') watchPhone();
            try {
                const data = await api('/api/radio/top' + (refresh ? '?refresh=1' : ''));
                stations = data.stations || [];
                playing = data.playing || '';
                loaded = true;
                if (!stations.length) listBox.innerHTML = '<div class="empty-note"><i class="fa-solid fa-radio"></i><br>Daftar radio kosong.</div>';
                render();
            } catch (e) {
                listBox.innerHTML = `<div class="empty-note">${esc(e.message)}</div>`;
            }
        }

        async function play(uuid) {
            const s = stations.find(x => x.uuid === uuid);
            if (!s) return;
            if (output === 'hp') return phonePlay(s);
            playing = '⏳ Memutar: ' + s.name;
            render();
            try {
                await api('/api/radio/play', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ uuid })
                });
                toast('Memutar ' + s.name + ' di speaker');
            } catch (e) {
                playing = '';
                render();
                toast(e.message);
            }
        }

        async function stop() {
            playing = '';
            render();
            try { await api('/api/radio/stop', { method: 'POST' }); } catch (e) { toast(e.message); }
        }

        listBox.addEventListener('click', e => {
            const p = e.target.closest('[data-play]');
            if (p) return play(p.dataset.play);
            const st = e.target.closest('[data-stop]');
            if (st) st.dataset.stop === 'hp' ? phoneStop() : stop();
        });
        document.getElementById('btn-radio-stop')?.addEventListener('click', () => {
            nowBox.dataset.where === 'hp' ? phoneStop() : stop();
        });
        outBox.addEventListener('click', e => {
            const b = e.target.closest('[data-out]');
            if (!b) return;
            output = b.dataset.out;
            try { localStorage.setItem(OUT_KEY, output); } catch (err) {}
            render();
        });
        render();
        document.getElementById('btn-radio-refresh')?.addEventListener('click', () => {
            listBox.innerHTML = '<div class="modal-loading"><i class="fa-solid fa-spinner fa-spin"></i> Memuat...</div>';
            load(true);
        });

        return {
            show: () => load(false),
            nowPlaying: t => { playing = t; if (loaded) render(); }
        };
    })();

    // ---------- Volume speaker rumah: suara Budi & musik (kartu di tab Radio) ----------
    const Volume = (() => {
        const card = document.getElementById('vol-card');
        const sliders = [...card.querySelectorAll('[data-vol]')];
        let dragging = null;
        const label = el => { el.nextElementSibling.textContent = Number(el.value) ? el.value + '%' : 'Bisu'; };

        function update(levels) {
            sliders.forEach(el => {
                if (el === dragging || !(el.dataset.vol in levels)) return;
                el.value = levels[el.dataset.vol];
                label(el);
            });
            card.hidden = false;
        }
        async function load() {
            try { update(await api('/api/volume')); } catch (e) { card.hidden = true; }
        }
        sliders.forEach(el => {
            el.addEventListener('input', () => { dragging = el; label(el); });
            el.addEventListener('change', async () => {
                dragging = null;
                try {
                    await api('/api/volume', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ [el.dataset.vol]: Number(el.value) })
                    });
                } catch (e) { toast(e.message); load(); }
            });
        });
        return { load, update };
    })();

    // ---------- Server: layanan & situs web di server rumah (hanya baca) ----------
    const ServerStatus = (() => {
        const panel = document.getElementById('panel-server');
        const summary = document.getElementById('server-summary');
        const banner = document.getElementById('server-banner');
        const sysBox = document.getElementById('server-system');
        const sitesBox = document.getElementById('server-sites');
        const svcBox = document.getElementById('server-services');
        const reportBox = document.getElementById('server-report');
        let timer = null, busy = false, reportBusy = false;

        function dur(sec) {
            if (sec == null) return '';
            const d = Math.floor(sec / 86400), h = Math.floor(sec % 86400 / 3600), m = Math.floor(sec % 3600 / 60);
            return d ? `${d} hari ${h} jam` : h ? `${h} jam ${m} mnt` : `${Math.max(m, 1)} mnt`;
        }
        function size(b) {
            if (b == null) return '';
            return b >= 1e9 ? `${(b / 1e9).toFixed(1).replace('.', ',')} GB` : `${Math.round(b / 1e6)} MB`;
        }
        const pct = (u, t) => Math.round(u / t * 100);
        const STATE = { active: 'Berjalan', activating: 'Sedang dinyalakan', deactivating: 'Sedang dimatikan',
                        inactive: 'Mati', failed: 'Gagal', 'not-found': 'Tidak terpasang', unknown: 'Tidak diketahui' };

        function renderSystem(sy) {
            const t = sy.cpu_temp, mem = sy.mem, disk = sy.disk, bat = sy.battery;
            const cards = [];
            cards.push(`<div class="rt-stat ok"><i class="fa-solid fa-power-off"></i>
                <div><strong>Nyala ${esc(dur(sy.uptime) || '-')}</strong><small>sejak terakhir dihidupkan</small></div></div>`);
            cards.push(`<div class="rt-stat ${t == null ? '' : t >= 80 ? 'bad' : t >= 70 ? 'warn' : 'ok'}"><i class="fa-solid fa-temperature-half"></i>
                <div><strong>Suhu ${t == null ? '-' : String(Math.round(t)) + '°C'}</strong><small>${t == null ? 'tidak terbaca' : t >= 80 ? 'terlalu panas' : t >= 70 ? 'agak panas' : 'normal'}</small></div></div>`);
            if (sy.load) {
                const busyPct = Math.min(100, Math.round(sy.load[0] / (sy.cores || 1) * 100));
                cards.push(`<div class="rt-stat ${busyPct >= 90 ? 'warn' : 'ok'}"><i class="fa-solid fa-microchip"></i>
                    <div><strong>Prosesor ${busyPct}%</strong><small>beban rata-rata 1 mnt</small></div></div>`);
            }
            if (mem) {
                const p = pct(mem.used, mem.total);
                cards.push(`<div class="rt-stat ${p >= 90 ? 'warn' : 'ok'}"><i class="fa-solid fa-memory"></i>
                    <div><strong>Memori ${p}%</strong><small>${size(mem.used)} dari ${size(mem.total)}</small></div></div>`);
            }
            if (disk) {
                const p = pct(disk.used, disk.total);
                cards.push(`<div class="rt-stat ${p >= 90 ? 'bad' : p >= 80 ? 'warn' : 'ok'}"><i class="fa-solid fa-hard-drive"></i>
                    <div><strong>Disk ${p}%</strong><small>sisa ${size(disk.total - disk.used)}</small></div></div>`);
            }
            if (bat) {
                const onBat = bat.ac === false;
                const st = onBat ? 'pakai baterai (listrik padam?)' : bat.status === 'Charging' ? 'sedang mengisi' : 'listrik tersambung';
                cards.push(`<div class="rt-stat ${onBat ? (bat.percent <= 20 ? 'bad' : 'warn') : 'ok'}"><i class="fa-solid ${onBat ? 'fa-battery-half' : 'fa-plug'}"></i>
                    <div><strong>Baterai ${bat.percent}%</strong><small>${st}</small></div></div>`);
            }
            sysBox.innerHTML = cards.join('');
        }

        function probeText(p) {
            if (!p) return '';
            if (p.ok) return `${p.ms} ms`;
            return p.code ? `error ${p.code}` : 'tidak menjawab';
        }

        function renderSites(sites) {
            sitesBox.innerHTML = sites.map(s => {
                const pub = s.public, loc = s.local;
                const ok = pub ? pub.ok : (loc && loc.ok);
                let note = '';
                if (pub && !pub.ok && loc && loc.ok) note = 'Situs hidup di server, tapi tidak bisa dibuka dari internet (cek tunnel Cloudflare).';
                else if (!ok) note = (pub && pub.error) || 'Situs tidak menjawab.';
                const host = s.url ? s.url.replace(/^https?:\/\//, '') : '';
                const tags = [];
                if (pub) tags.push(`<span class="rt-tag ${pub.ok ? '' : 'off'}">Publik ${esc(probeText(pub))}</span>`);
                if (loc) tags.push(`<span class="rt-tag ${loc.ok ? '' : 'off'}">Lokal ${esc(probeText(loc))}</span>`);
                const inner = `<span class="sv-dot ${ok ? 'ok' : 'bad'}"></span>
                    <span class="rt-info"><strong>${esc(s.name)}</strong><small><span class="mono">${esc(host)}</span>${tags.join('')}</small>
                    ${note ? `<small class="sv-note">${esc(note)}</small>` : ''}</span>`;
                return s.url
                    ? `<a class="rt-device sv-row" href="${esc(s.url)}" target="_blank" rel="noopener">${inner}<i class="fa-solid fa-arrow-up-right-from-square sv-open"></i></a>`
                    : `<div class="rt-device sv-row">${inner}</div>`;
            }).join('') || '<div class="rt-note">Belum ada situs yang dipantau.</div>';
        }

        function renderServices(list, otherFailed) {
            const rows = list.map(s => {
                const ok = s.state === 'active';
                const warn = ['activating', 'deactivating', 'reloading'].includes(s.state);
                const bits = [];
                if (ok && s.since != null) bits.push(`nyala ${dur(s.since)}`);
                if (s.mem) bits.push(size(s.mem));
                if (s.restarts) bits.push(`dimulai ulang ${s.restarts}x`);
                return `<div class="rt-device sv-row">
                    <span class="sv-dot ${ok ? 'ok' : warn ? 'warn' : 'bad'}"></span>
                    <span class="rt-info"><strong>${esc(s.name)}</strong>
                    <small><span class="rt-tag ${ok ? '' : 'off'}">${esc(STATE[s.state] || s.state)}</span>${esc(bits.join(' · '))}</small>
                    ${s.desc ? `<small class="sv-desc">${esc(s.desc)} · <span class="mono">${esc(s.unit)}</span></small>` : ''}</span></div>`;
            });
            (otherFailed || []).forEach(u => rows.push(`<div class="rt-device sv-row">
                <span class="sv-dot bad"></span>
                <span class="rt-info"><strong class="mono">${esc(u)}</strong><small><span class="rt-tag off">Gagal</span>layanan sistem lain</small></span></div>`));
            svcBox.innerHTML = rows.join('');
        }

        function render(d) {
            const badSites = d.sites.filter(s => !(s.public ? s.public.ok : s.local && s.local.ok));
            const badSvc = d.services.filter(s => s.state !== 'active');
            const problems = badSites.length + badSvc.length + (d.other_failed || []).length;
            banner.hidden = false;
            banner.className = 'sv-banner ' + (problems ? 'bad' : 'ok');
            banner.innerHTML = problems
                ? `<i class="fa-solid fa-triangle-exclamation"></i><div><strong>${problems} masalah</strong><small>${esc([
                    ...badSites.map(s => s.name + ' (situs)'), ...badSvc.map(s => s.name), ...(d.other_failed || [])].join(', '))}</small></div>`
                : `<i class="fa-solid fa-circle-check"></i><div><strong>Semua normal</strong><small>${d.services.length} layanan berjalan · ${d.sites.length} situs bisa dibuka</small></div>`;
            renderSystem(d.system);
            renderSites(d.sites);
            renderServices(d.services, d.other_failed);
            const time = new Date(d.checked_at * 1000).toLocaleTimeString('id-ID', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
            summary.textContent = `${d.system.hostname || 'Server'} · diperiksa ${time}`;
        }

        const num = n => Number(n || 0).toLocaleString('id-ID');
        const dayName = iso => new Date(iso + 'T12:00:00').toLocaleDateString('id-ID', { weekday: 'short' });
        const ICON = { ok: 'fa-circle-check', warn: 'fa-circle-exclamation', bad: 'fa-circle-xmark' };

        function renderReport(r) {
            const max = Math.max(1, ...r.sites.flatMap(s => (s.visits && s.visits.daily) || [0]));
            const started = r.log_since && r.log_since > r.days[0]
                ? `<div class="rt-note"><i class="fa-solid fa-circle-info"></i> Penghitungan kunjungan baru dimulai ${new Date(r.log_since + 'T12:00:00').toLocaleDateString('id-ID', { day: 'numeric', month: 'long' })}.</div>` : '';
            const notReady = !r.log_ready
                ? '<div class="rt-note"><i class="fa-solid fa-circle-info"></i> Pencatatan kunjungan per situs belum aktif di nginx.</div>' : '';
            reportBox.innerHTML = notReady + started + r.sites.map((s, i) => {
                const v = s.visits || { visitors: 0, views: 0, daily: [], pages: [], sources: [], bots: 0, googlebot: 0 };
                const seo = s.seo || {};
                const score = seo.score ?? null;
                const cls = score == null ? '' : score >= 85 ? 'ok' : score >= 65 ? 'warn' : 'bad';
                const bars = (v.daily || []).map((n, j) => `<span class="sv-bar" title="${esc(dayName(r.days[j]))}: ${n} pengunjung">
                    <i style="height:${Math.round(n / max * 100)}%"></i><b>${esc(dayName(r.days[j]).slice(0, 2))}</b></span>`).join('');
                const fixes = (seo.checks || []).filter(c => c.status !== 'ok');
                const checks = (seo.checks || []).slice().sort((a, b) => (a.status === 'ok') - (b.status === 'ok'))
                    .map(c => `<li class="${c.status}"><i class="fa-solid ${ICON[c.status]}"></i><span><strong>${esc(c.label)}</strong><small>${esc(c.detail)}</small></span></li>`).join('');
                const extra = [];
                if (v.pages.length) extra.push(`<div><small>Halaman teratas</small>${v.pages.map(([p, n]) => `<span class="rt-tag mono">${esc(p)} · ${n}</span>`).join('')}</div>`);
                if (v.sources.length) extra.push(`<div><small>Datang dari</small>${v.sources.map(([p, n]) => `<span class="rt-tag">${esc(p)} · ${n}</span>`).join('')}</div>`);
                extra.push(`<div><small>Mesin pencari &amp; bot</small><span class="rt-tag">Googlebot ${num(v.googlebot)}x</span><span class="rt-tag">bot lain ${num(v.bots - v.googlebot)}x</span></div>`);
                return `<div class="sv-report">
                    <div class="sv-rhead">
                        <span class="radio-rank">${i + 1}</span>
                        <span class="rt-info"><strong>${esc(s.name)}</strong>
                            <small><b>${num(v.visitors)}</b> pengunjung · ${num(v.views)} halaman dilihat</small></span>
                        <span class="sv-score ${cls}" title="Skor SEO">${score == null ? '-' : score}<small>SEO</small></span>
                    </div>
                    <div class="sv-bars">${bars}</div>
                    <div class="sv-extra">${extra.join('')}</div>
                    ${seo.error ? `<div class="sv-note-bad">${esc(seo.error)}</div>` : `
                    <details class="sv-seo"><summary>${fixes.length ? `${fixes.length} saran perbaikan SEO` : 'SEO sudah baik'} <i class="fa-solid fa-chevron-down"></i></summary>
                        <ul>${checks}</ul></details>`}
                </div>`;
            }).join('');
        }

        async function loadReport(force) {
            if (reportBusy) return;
            reportBusy = true;
            try {
                renderReport(await api('/api/server/sites' + (force ? '?refresh=1' : '')));
            } catch (e) {
                reportBox.innerHTML = `<div class="rt-note"><i class="fa-solid fa-triangle-exclamation"></i> Gagal memuat: ${esc(e.message)}</div>`;
            } finally {
                reportBusy = false;
            }
        }

        async function load(force) {
            if (busy) return;
            busy = true;
            panel.classList.add('is-loading');
            try {
                render(await api('/api/server/status' + (force ? '?refresh=1' : '')));
            } catch (e) {
                banner.hidden = false;
                banner.className = 'sv-banner bad';
                banner.innerHTML = `<i class="fa-solid fa-plug-circle-xmark"></i><div><strong>Server tidak bisa dihubungi</strong><small>${esc(e.message)}</small></div>`;
            } finally {
                busy = false;
                panel.classList.remove('is-loading');
            }
        }

        document.getElementById('btn-server-refresh')?.addEventListener('click', () => { load(true); loadReport(true); });
        document.addEventListener('visibilitychange', () => {
            if (document.hidden) clearInterval(timer);
            else if (timer) { ServerStatus.show(); }
        });

        return {
            show() {
                load(false);
                loadReport(false);
                clearInterval(timer);
                timer = setInterval(() => load(false), 30000);
            },
            hide() { clearInterval(timer); timer = null; }
        };
    })();

    // ---------- AI Studio: dibuka di Chrome Custom Tab (APK) / tab baru (web) ----------
    (() => {
        const URLS = {
            apps: 'https://aistudio.google.com/apps',
            chat: 'https://aistudio.google.com/prompts/new_chat',
            live: 'https://aistudio.google.com/live'
        };
        const inApk = !!window.BudiAndroid;
        const hasTab = inApk && !!BudiAndroid.openAiStudio;
        if (inApk && !hasTab) {
            const note = document.getElementById('ai-note');
            if (note) note.textContent = 'Perbarui aplikasi Liliya supaya AI Studio terbuka di dalam aplikasi (sekarang masih lewat browser).';
        }
        document.querySelectorAll('[data-ai]').forEach(btn => btn.addEventListener('click', () => {
            const url = URLS[btn.dataset.ai];
            if (!url) return;
            if (hasTab) BudiAndroid.openAiStudio(url);
            else window.open(url, '_blank', 'noopener');
        }));
    })();

    // ---------- Cek saldo kartu (APK Liliya + HP ber-NFC) ----------
    (() => {
        const card = document.getElementById('saldo-card');
        const btn = document.getElementById('btn-saldo');
        if (!card || !window.BudiAndroid) return;
        if (BudiAndroid.openSaldo) {
            if (BudiAndroid.hasNfc && !BudiAndroid.hasNfc()) return;
            card.hidden = false;
            btn.addEventListener('click', () => BudiAndroid.openSaldo());
        } else {
            // APK lama: tawarkan pembaruan
            card.hidden = false;
            card.classList.add('old');
            document.getElementById('saldo-card-sub').textContent = 'Perbarui aplikasi Liliya untuk cek saldo e-money lewat NFC.';
            btn.innerHTML = '<i class="fa-solid fa-download"></i> Perbarui';
            btn.addEventListener('click', () => {
                location.href = 'https://github.com/AhmadFazriNursamsi/liliya-home/releases/latest';
            });
        }
    })();

    // ---------- Bersihkan memori HP (APK Liliya) ----------
    (() => {
        const card = document.getElementById('storage-card');
        const btn = document.getElementById('btn-storage');
        if (!card || !window.BudiAndroid) return;
        card.hidden = false;
        if (BudiAndroid.openStorage) {
            btn.addEventListener('click', () => BudiAndroid.openStorage());
        } else {
            // APK lama: tawarkan pembaruan
            card.classList.add('old');
            document.getElementById('storage-card-sub').textContent = 'Perbarui aplikasi Liliya untuk membersihkan memori HP.';
            btn.innerHTML = '<i class="fa-solid fa-download"></i> Perbarui';
            btn.addEventListener('click', () => {
                if (BudiAndroid.checkAppUpdate) BudiAndroid.checkAppUpdate();
                else location.href = 'https://github.com/AhmadFazriNursamsi/liliya-home/releases/latest';
            });
        }
    })();

    // ---------- Pindah ke Google Drive (APK Liliya) ----------
    (() => {
        const card = document.getElementById('drive-card');
        const btn = document.getElementById('btn-drive');
        if (!card || !window.BudiAndroid) return;
        card.hidden = false;
        if (BudiAndroid.openDriveMove) {
            btn.addEventListener('click', () => BudiAndroid.openDriveMove());
        } else {
            card.classList.add('old');
            document.getElementById('drive-card-sub').textContent = 'Perbarui aplikasi Liliya untuk memindahkan file ke Google Drive.';
            btn.innerHTML = '<i class="fa-solid fa-download"></i> Perbarui';
            btn.addEventListener('click', () => {
                if (BudiAndroid.checkAppUpdate) BudiAndroid.checkAppUpdate();
                else location.href = 'https://github.com/AhmadFazriNursamsi/liliya-home/releases/latest';
            });
        }
    })();

    // ---------- Init ----------
    let initialTab = 'assistant';
    try { initialTab = (location.hash.replace('#', '') || localStorage.getItem('budi_tab') || 'assistant'); } catch (e) {}
    const shared = new URLSearchParams(location.search).get('unduh');
    if (shared) {
        history.replaceState(null, '', '/#unduh');
        Unduh.share(shared);
    } else {
        setTab(initialTab);
    }

    return { onEvent, setTab, toast, unduh: url => Unduh.share(url) };
})();
