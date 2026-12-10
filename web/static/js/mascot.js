// =========================================================
// Liliya — animasi maskot & antarmuka dengan GSAP
// - Hero tab Asisten: "kamera" menyorot mata lalu mundur, mata melirik
//   dengan ancang-ancang, kedip, menyipit, kaget, tertawa.
// - Ekspresi ikut status suara (body.state-listening/thinking/speaking).
// - Pergantian tab: isi muncul bergantian dengan efek pop.
// =========================================================
(function () {
    if (!window.gsap) return;
    const reduce = window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches;
    if (reduce) gsap.globalTimeline.timeScale(0.6);
    const rand = gsap.utils.random;
    const pick = arr => arr[Math.floor(Math.random() * arr.length)];
    const onAssistant = () => document.body.dataset.tab === 'assistant' && !document.hidden;

    // ---------------------------------------------------------
    // Maskot
    // ---------------------------------------------------------
    const svg = document.querySelector('.hero-face');
    if (svg) {
        const face = svg.querySelector('.face');
        // Semua angka gerak ditulis dalam "satuan desain" lebar 400; K mengubahnya ke satuan viewBox gambar.
        // Lanskap: wajah di tengah (bukan bagian atas) supaya mata tetap terlihat
        const fitFace = () => svg.setAttribute('preserveAspectRatio', innerWidth > innerHeight * 1.1 ? 'xMidYMid slice' : 'xMidYMin slice');
        fitFace();
        addEventListener('resize', fitFace);
        const VB = svg.viewBox.baseVal;
        const K = VB.width / 400;
        const u = v => v * K;
        const eyes = [...svg.querySelectorAll('.eye')];
        const E = eyes.map(e => ({
            el: e,
            cx: +e.dataset.cx, cy: +e.dataset.cy, ry: +e.dataset.ry,
            pupil: e.querySelector('.pupil'),
            up: [...e.querySelectorAll('.lid.up')],   // bisa >1 elemen (klip + garis tepi)
            lo: [...e.querySelectorAll('.lid.lo')],
        }));
        const pupils = E.map(e => e.pupil);
        const mouth = svg.querySelector('.mouth');
        const smile = svg.querySelector('.smile');

        // Mulut: versi 3D = tumpukan gambar per tingkat bukaan (.mouth3d image[data-i]); versi lama = bentuk SVG diskalakan
        const mouth3d = svg.querySelector('.mouth3d');
        const mLevels = mouth3d ? [...mouth3d.querySelectorAll('image')] : [];
        const mState = { v: 0 };
        let mShown = -1;
        function showMouth() {
            // tingkat 0 = garis senyum (sudah ada di lapisan bulu); gambar ke-j = tingkat j+1
            const i = Math.round(gsap.utils.clamp(0, 1, mState.v) * mLevels.length);
            if (i === mShown) return;
            mLevels.forEach((im, j) => im.setAttribute('opacity', j === i - 1 ? '1' : '0'));
            mShown = i;
        }
        if (mouth) gsap.set(mouth, { scaleY: 0, scaleX: 0.6, opacity: 0, svgOrigin: mouth.dataset.o || '202 288' });
        E.forEach(e => {
            gsap.set(e.el, { svgOrigin: `${e.cx} ${e.cy}` });
            gsap.set(e.pupil, { svgOrigin: `${e.cx} ${e.cy}` });
        });
        gsap.set(face, { svgOrigin: face.dataset.o || '200 240' });

        // Kelopak: up 0..1 (turun menutup), lo 0..1 (naik menutup)
        let lidState = { up: 0, lo: 0 };
        const lidEls = [], lidMeta = [];
        E.forEach(e => {
            e.up.forEach(el => { lidEls.push(el); lidMeta.push([e, 'up']); });
            e.lo.forEach(el => { lidEls.push(el); lidMeta.push([e, 'lo']); });
        });
        function lids(up, lo, dur, ease) {
            lidState = { up, lo };
            return gsap.to(lidEls, {
                // up=1: tepi atas turun ke cy+0,5ry; lo=1: tepi bawah naik ke cy-0,3ry (bertumpuk, tanpa celah)
                y: (i) => {
                    const [e, side] = lidMeta[i];
                    return side === 'up' ? up * (1.5 * e.ry + u(7)) : -lo * (1.3 * e.ry + u(7));
                },
                duration: dur ?? 0.25, ease: ease || 'power2.out', overwrite: 'auto',
            });
        }

        // Lirik dengan ancang-ancang kecil lalu memantul
        let gaze = { x: 16, y: 10 };
        function look(x, y, opts = {}) {
            const dx = x - gaze.x, dy = y - gaze.y;
            gaze = { x, y };
            const tl = gsap.timeline();
            if (Math.hypot(dx, dy) > 10) {
                tl.to(pupils, { x: `-=${u(dx * 0.08)}`, y: `-=${u(dy * 0.08)}`, duration: 0.07, ease: 'power1.out' });
            }
            tl.to(pupils[0], { x: u(x), y: u(y), scale: opts.scale ?? 1, duration: opts.dur ?? 0.42, ease: opts.ease || 'back.out(2.2)' });
            // mata kedua sedikit terlambat → terasa hidup
            tl.to(pupils[1], { x: u(x * 0.95), y: u(y), scale: opts.scale ?? 1, duration: opts.dur ?? 0.42, ease: opts.ease || 'back.out(2)' }, '<0.03');
            return tl;
        }

        function blink(times = 1) {
            const keep = { ...lidState };
            const tl = gsap.timeline();
            for (let i = 0; i < times; i++) {
                tl.add(lids(1, 1, 0.07, 'power2.in'))
                  .to(eyes, { scaleY: 0.94, scaleX: 1.03, duration: 0.07, ease: 'power2.in' }, '<')
                  .add(lids(keep.up, keep.lo, 0.16, 'power2.out'), '+=0.04')
                  .to(eyes, { scaleY: 1, scaleX: 1, duration: 0.35, ease: 'elastic.out(1, 0.45)' }, '<');
                if (i < times - 1) tl.to({}, { duration: 0.08 });
            }
            return tl;
        }

        function mouthTo(open, wide, dur) {
            if (mouth3d) {
                return gsap.to(mState, { v: open, duration: dur ?? 0.18, ease: open > mState.v ? 'power2.out' : 'power2.in', overwrite: 'auto', onUpdate: showMouth });
            }
            const closing = open <= 0.05;   // menutup tanpa pantulan (skala negatif = mulut terbalik)
            return gsap.to(mouth, { scaleY: Math.max(open, 0.001), scaleX: wide ?? (0.7 + open * 0.3), opacity: closing ? 0 : 1,
                duration: dur ?? 0.18, ease: closing ? 'power2.in' : 'back.out(1.6)', overwrite: 'auto' });
        }
        function smileVis(v) { if (smile) gsap.to(smile, { opacity: v, duration: 0.15 }); }

        // Ekspresi siap pakai
        const ACT = {
            lookAround() {
                const tl = gsap.timeline();
                const n = gsap.utils.random(1, 3, 1);
                for (let i = 0; i < n; i++) tl.add(look(rand(-25, 25), rand(-20, 18)), i ? `+=${rand(0.35, 1.1)}` : 0);
                return tl;
            },
            blink() { return blink(Math.random() < 0.3 ? 2 : 1); },
            suspicious() {
                return gsap.timeline()
                    .add(look(pick([-25, 25]), 8, { dur: 0.6, ease: 'power3.inOut' }))
                    .add(lids(0.45, 0.25, 0.35), '<')
                    .to(face, { rotation: rand(-3, 3), duration: 0.8, ease: 'sine.inOut' }, '<')
                    .add(() => look(-gaze.x, 6, { dur: 0.9, ease: 'power2.inOut' }), '+=0.5')
                    .add(() => lids(0, 0, 0.3), '+=1.6')
                    .to(face, { rotation: 0, duration: 0.6, ease: 'sine.inOut' }, '<');
            },
            surprised() {
                return gsap.timeline()
                    .add(lids(0, 0, 0.1))
                    .to(eyes, { scale: 1.1, duration: 0.35, ease: 'back.out(3)' }, 0)
                    .add(look(0, 0, { scale: 0.86, dur: 0.3 }), 0)
                    .add(mouthTo(0.35, 0.5, 0.2), 0)
                    .to(face, { y: u(-6), duration: 0.25, ease: 'power2.out' }, 0)
                    .to(eyes, { scale: 1, duration: 0.8, ease: 'elastic.out(1, 0.4)' }, '+=0.7')
                    .add(look(rand(-10, 10), 8, { scale: 1 }), '<')
                    .add(mouthTo(0, 0.6, 0.25), '<')
                    .to(face, { y: 0, duration: 0.6, ease: 'bounce.out' }, '<');
            },
            laugh() {
                const tl = gsap.timeline();
                tl.add(() => camTo(1.04, MID.x, MID.y + 15, 0.5, 'power2.out'), 0)   // mundur supaya mulut tak tertutup judul
                  .add(lids(0.3, 0.75, 0.2), 0)
                  .add(() => smileVis(0), 0)
                  .add(mouthTo(0.8, 0.9, 0.22), 0);
                for (let i = 0; i < 4; i++) {
                    tl.to(face, { scaleY: 0.96, scaleX: 1.03, y: u(4), duration: 0.11, ease: 'power1.in' })
                      .to(face, { scaleY: 1.02, scaleX: 0.99, y: u(-3), duration: 0.13, ease: 'power1.out' })
                      .add(mouthTo(i % 2 ? 1 : 0.6, 1, 0.12), '<');
                }
                tl.to(face, { scaleY: 1, scaleX: 1, y: 0, duration: 0.5, ease: 'elastic.out(1, 0.5)' })
                  .add(mouthTo(0, 0.6, 0.25), '<')
                  .add(() => smileVis(1), '<0.15')
                  .add(lids(0, 0, 0.3), '<');
                return tl;
            },
            sleepy() {
                return gsap.timeline()
                    .add(lids(0.7, 0.15, 1.4, 'sine.inOut'))
                    .add(look(0, 12, { dur: 1.2, ease: 'sine.inOut' }), '<')
                    .to(face, { rotation: -2, y: u(3), duration: 1.4, ease: 'sine.inOut' }, '<')
                    .add(lids(0, 0, 0.12, 'power3.out'), '+=0.3')        // tersentak bangun
                    .to(eyes, { scale: 1.07, duration: 0.12 }, '<')
                    .to(eyes, { scale: 1, duration: 0.6, ease: 'elastic.out(1, 0.4)' })
                    .to(face, { rotation: 0, y: 0, duration: 0.5, ease: 'back.out(2)' }, '<');
            },
        };

        // ---- Kamera: sorot satu mata, geser, lalu mundur (seperti video referensi)
        const VW = 400, VH = VB.height / K;
        const EL = { x: E[0].cx / K, y: E[0].cy / K }, ER = { x: E[1].cx / K, y: E[1].cy / K };
        const MID = { x: (EL.x + ER.x) / 2, y: (EL.y + ER.y) / 2 };
        const NOSE = svg.dataset.nose ? svg.dataset.nose.split(' ').map(v => +v / K) : [MID.x, MID.y + 70];
        function camTo(scale, fx, fy, dur, ease) {
            const lim = (scale - 1) * 50;
            const xp = gsap.utils.clamp(-lim, lim, (0.5 - fx / VW) * scale * 100);
            const yp = gsap.utils.clamp(-lim, lim * 0.6, (0.42 - fy / VH) * scale * 100);
            return gsap.to(svg, { scale, xPercent: xp, yPercent: yp, duration: dur, ease: ease || 'power2.inOut', overwrite: 'auto' });
        }
        gsap.set(svg, { transformOrigin: '50% 42%' });
        const camShots = [
            () => camTo(1.55, EL.x, EL.y, 2.6),      // dekat mata kiri
            () => camTo(1.5, ER.x, ER.y, 2.8),       // geser ke mata kanan
            () => camTo(1.12, MID.x, MID.y + 40, 2.4), // mundur ke wajah
            () => camTo(1.0, MID.x, MID.y + 20, 3.0),
            () => camTo(1.25, NOSE[0], NOSE[1], 2.6),   // dekat hidung
        ];
        let camIdx = 0;
        function camLoop() {
            if (onAssistant() && stateNow === 'idle') camShots[camIdx++ % camShots.length]();
            setTimeout(camLoop, rand(3800, 6000));
        }

        // ---- Sutradara saat diam
        let stateNow = 'idle';
        let current = null;
        function play(tl) {
            if (current) current.kill();
            current = tl;
            return tl;
        }
        function director() {
            if (onAssistant() && stateNow === 'idle' && (!current || !current.isActive())) {
                const r = Math.random();
                const act = r < 0.38 ? 'lookAround' : r < 0.58 ? 'blink' : r < 0.72 ? 'suspicious'
                          : r < 0.82 ? 'surprised' : r < 0.93 ? 'laugh' : 'sleepy';
                play(ACT[act]());
                if (act === 'lookAround' && Math.random() < 0.5) gsap.delayedCall(rand(0.4, 1), () => blink());
            }
            setTimeout(director, rand(700, 1500));
        }

        // ---- Bicara: mulut bergerak acak seperti suku kata
        let talkTimer = null;
        function talk() {
            if (stateNow !== 'speaking') return;
            const open = Math.random() < 0.2 ? 0.1 : rand(0.35, 1);
            mouthTo(open, 0.6 + open * 0.4, rand(0.08, 0.14));
            gsap.to(face, { y: u(-open * 3), duration: 0.12, overwrite: 'auto' });
            talkTimer = setTimeout(talk, rand(90, 190));
        }

        // ---- Reaksi status suara
        function applyState() {
            const c = document.body.className;
            const s = c.includes('state-listening') ? 'listening' : c.includes('state-thinking') ? 'thinking'
                    : c.includes('state-speaking') ? 'speaking' : 'idle';
            if (s === stateNow) return;
            stateNow = s;
            if (current) current.kill();
            clearTimeout(talkTimer);
            gsap.killTweensOf(face);
            if (s === 'listening') {
                camTo(1.18, MID.x, MID.y + 25, 0.8, 'power3.out');
                play(gsap.timeline().add(ACT.surprised()).add(look(0, 4, { scale: 1.12 }), 0.9));
            } else if (s === 'thinking') {
                camTo(1.1, MID.x, MID.y + 30, 1, 'power2.inOut');
                play(gsap.timeline().add(look(-26, -24, { scale: 0.92, dur: 0.6, ease: 'power3.inOut' }))
                    .add(lids(0.38, 0.12, 0.4), '<'));
                gsap.fromTo(face, { rotation: 2 }, { rotation: -3, duration: 0.9, ease: 'sine.inOut', yoyo: true, repeat: -1 });
            } else if (s === 'speaking') {
                camTo(1.12, MID.x, MID.y + 50, 0.9);
                smileVis(0);
                play(gsap.timeline().add(lids(0.15, 0.2, 0.25)).add(look(rand(-6, 6), 8, { scale: 1.04 }), 0));
                gsap.to(face, { rotation: 0, duration: 0.4 });
                talk();
            } else {
                mouthTo(0, 0.6, 0.25);
                smileVis(1);
                gsap.to(face, { rotation: 0, y: 0, scaleX: 1, scaleY: 1, duration: 0.6, ease: 'elastic.out(1, 0.5)' });
                play(gsap.timeline().add(lids(0, 0, 0.3)).add(look(rand(-10, 10), 8, { scale: 1 }), 0));
            }
        }
        new MutationObserver(applyState).observe(document.body, { attributes: true, attributeFilter: ['class'] });

        // Kedip berkala saat mendengar/berpikir/berbicara
        (function blinkLoop() {
            if (onAssistant() && stateNow !== 'idle' && Math.random() < 0.7) blink();
            setTimeout(blinkLoop, rand(2400, 4800));
        })();

        // Awal: sorot dekat lalu mundur sambil menoleh
        gsap.set(svg, { scale: 1.6, xPercent: 12, yPercent: 4 });
        gsap.set(pupils, { x: u(16), y: u(10) });
        camTo(1.08, MID.x, MID.y + 35, 2.2, 'power3.inOut');
        gsap.delayedCall(0.8, () => play(gsap.timeline().add(look(-14, 4)).add(blink(), '+=0.5')));
        setTimeout(director, 3200);
        setTimeout(camLoop, 4500);

        // Hidup terus: lirikan kecil (saccade) di sela ekspresi, wajah melayang & bergoyang pelan
        (function saccade() {
            if (onAssistant() && stateNow === 'idle' && (!current || !current.isActive()) && Math.random() < 0.7) {
                look(gaze.x + rand(-9, 9), gaze.y + rand(-6, 6), { dur: 0.18, ease: 'power2.out' });
            }
            setTimeout(saccade, rand(350, 900));
        })();
        gsap.to(svg, { x: () => rand(-8, 8), y: () => rand(-6, 6), duration: () => rand(2.2, 3.4), ease: 'sine.inOut', repeat: -1, repeatRefresh: true });
        gsap.to(svg, { rotation: () => rand(-1.8, 1.8), duration: () => rand(2.5, 4), ease: 'sine.inOut', repeat: -1, repeatRefresh: true });

        // Tombol bicara ditekan → maskot kaget sebentar
        document.getElementById('orb-wrapper')?.addEventListener('pointerdown', () => {
            if (stateNow === 'idle') play(ACT.surprised());
        });
    }

    // ---------------------------------------------------------
    // Antarmuka: tab, kartu, tombol
    // ---------------------------------------------------------
    const app = document.querySelector('.app-container');
    let listObs = null;
    function watchLists(panel) {
        // Daftar yang datang belakangan (perangkat, router, dokumen, radio): muncul bergantian sekali saat tab dibuka
        if (listObs) listObs.disconnect();
        const until = Date.now() + 2500;
        listObs = new MutationObserver(muts => {
            if (Date.now() > until) { listObs.disconnect(); return; }
            const els = [];
            muts.forEach(m => m.addedNodes.forEach(n => {
                if (n.nodeType !== 1) return;
                if (n.classList.contains('device-grid')) els.push(...n.children);
                else if (n.parentElement && n.parentElement !== panel) els.push(n);
            }));
            if (els.length) gsap.fromTo(els.slice(0, 14), { y: 18, opacity: 0, scale: 0.97 },
                { y: 0, opacity: 1, scale: 1, duration: 0.5, stagger: 0.045, ease: 'back.out(1.5)', clearProps: 'transform,opacity' });
        });
        listObs.observe(panel, { childList: true, subtree: true });
    }
    function enterPanel(tab) {
        const panel = document.getElementById('panel-' + tab);
        if (!panel) return;
        const kids = [...panel.children].filter(el => !el.hidden && !el.classList.contains('hero-title'));
        gsap.fromTo(kids, { y: 26, opacity: 0, scale: 0.96 },
            { y: 0, opacity: 1, scale: 1, duration: 0.6, stagger: 0.06, ease: 'back.out(1.6)', clearProps: 'transform,opacity' });
        const title = panel.querySelector('.hero-title');
        if (title) gsap.fromTo(title, { y: 24, scale: 0.85, opacity: 0, transformOrigin: '0% 100%' },
            { y: 0, scale: 1, opacity: 1, duration: 0.9, ease: 'elastic.out(1, 0.55)', clearProps: 'transform,opacity' });
        watchLists(panel);
    }
    if (app) {
        let last = app.dataset.tab;
        new MutationObserver(() => {
            const t = app.dataset.tab;
            if (t === last) return;
            last = t;
            enterPanel(t);
            const btn = document.querySelector('.tab-btn.active');
            if (btn) gsap.fromTo(btn, { scale: 0.55, rotation: -25 }, { scale: 1, rotation: 0, duration: 0.7, ease: 'elastic.out(1, 0.45)', clearProps: 'transform' });
        }).observe(app, { attributes: true, attributeFilter: ['data-tab'] });
        requestAnimationFrame(() => enterPanel(app.dataset.tab));
    }

    // Tekan = memipih, lepas = memantul
    const PRESS = '.pill-btn, .mic-button, .send-btn, .dev-card.switchable, .rt-device, .radio-row, .icon-btn';
    document.addEventListener('pointerdown', e => {
        const el = e.target.closest(PRESS);
        if (!el) return;
        gsap.to(el, { scale: 0.94, duration: 0.12, ease: 'power2.out', overwrite: 'auto' });
        const up = () => {
            gsap.to(el, { scale: 1, duration: 0.6, ease: 'elastic.out(1.1, 0.4)', overwrite: 'auto', clearProps: 'transform' });
            window.removeEventListener('pointerup', up);
            window.removeEventListener('pointercancel', up);
        };
        window.addEventListener('pointerup', up);
        window.addEventListener('pointercancel', up);
    }, { passive: true });

    // Saklar perangkat: ikon memantul saat ditekan
    document.addEventListener('click', e => {
        const card = e.target.closest('.dev-card.switchable');
        if (!card) return;
        setTimeout(() => {
            const ic = card.querySelector('.dev-icon');
            if (ic) gsap.fromTo(ic, { scale: 0.6, rotation: -20 }, { scale: 1, rotation: 0, duration: 0.7, ease: 'elastic.out(1, 0.4)', clearProps: 'transform' });
        }, 60);
    });
})();
