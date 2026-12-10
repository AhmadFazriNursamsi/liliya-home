// =========================================================
// Liliya — maskot berbulu di hero tab Asisten
// Mata melirik, berkedip, kadang menyipit; ekspresi ikut status suara
// (body.state-listening / state-thinking / state-speaking).
// =========================================================
(function () {
    const face = document.querySelector('.hero-face');
    if (!face) return;
    const reduce = window.matchMedia && matchMedia('(prefers-reduced-motion: reduce)').matches;
    const pupils = [...face.querySelectorAll('.pupil')];
    const lids = [...face.querySelectorAll('.lid')];
    const R = [62, 60];               // tinggi (ry) tiap mata, satuan viewBox
    const rand = (a, b) => a + Math.random() * (b - a);

    let lidOpen = 0;                  // 0 = melek, 1 = terpejam
    let busy = false;

    function setLids(f, ms) {
        lids.forEach((l, i) => {
            l.style.transition = `transform ${ms || 90}ms ${f > lidOpen ? 'ease-in' : 'ease-out'}`;
            l.style.transform = `translateY(${(2 * R[i] + 10) * f}px)`;
        });
        lidOpen = f;
    }

    function look(x, y, scale) {
        pupils.forEach(p => { p.style.transform = `translate(${x}px, ${y}px) scale(${scale || 1})`; });
    }

    function state() {
        const c = document.body.className;
        if (c.includes('state-listening')) return 'listening';
        if (c.includes('state-thinking')) return 'thinking';
        if (c.includes('state-speaking')) return 'speaking';
        return 'idle';
    }

    function blink() {
        if (busy) return;
        busy = true;
        const keep = lidOpen;
        setLids(1, 80);
        setTimeout(() => { setLids(keep, 140); busy = false; }, 120);
        if (Math.random() < 0.25) setTimeout(blink, 260);   // kadang kedip dua kali
    }

    // Ekspresi sesuai status suara
    function applyState() {
        const s = state();
        face.classList.toggle('talking', s === 'speaking');
        if (s === 'listening') { look(0, 4, 1.12); setLids(0, 160); }
        else if (s === 'thinking') { look(-14, -16, 1); setLids(0.38, 220); }
        else if (s === 'speaking') { look(rand(-6, 6), 6, 1.04); setLids(0.12, 200); }
        else { setLids(0, 200); }
    }
    new MutationObserver(applyState).observe(document.body, { attributes: true, attributeFilter: ['class'] });

    // Gerak santai saat diam: lirik acak, kadang menyipit/curiga
    function idleTick() {
        const visible = document.body.dataset.tab === 'assistant' && !document.hidden;
        if (visible && state() === 'idle' && !busy) {
            const r = Math.random();
            if (r < 0.15) {                       // menyipit sebentar
                look(rand(-18, 18), rand(0, 10));
                setLids(0.35, 260);
                setTimeout(() => { if (state() === 'idle') setLids(0, 260); }, rand(900, 1600));
            } else {
                look(rand(-20, 20), rand(-16, 16));
            }
            if (Math.random() < 0.45) setTimeout(blink, rand(150, 600));
        }
        setTimeout(idleTick, reduce ? 6000 : rand(1300, 3000));
    }

    look(16, 10);
    setTimeout(idleTick, 1200);
    // Kedip berkala juga saat berbicara/mendengar
    (function blinkLoop() {
        if (document.body.dataset.tab === 'assistant' && !document.hidden && Math.random() < 0.6) blink();
        setTimeout(blinkLoop, rand(2600, 5200));
    })();
})();
