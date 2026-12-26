/*
 * Улучшение изображения без AI — только по запросу, для выбранного диафильма.
 *
 * Для каждого кадра по уменьшенной копии считаются гистограммы каналов, и подбирается мягкая поправка:
 *  - баланс белого по светлым местам кадра (снимает рыжий/синий налёт выцветшей плёнки);
 *  - общий контраст по яркости и гамма (тусклые, тёмные или пересвеченные сканы);
 *  - чуть больше насыщенности и лёгкая резкость.
 * Поправка накладывается SVG-фильтром на картинку: файлы кадров не меняются, выключается мгновенно.
 *
 * Чтобы прочитать пиксели, кадр нужен «своего» происхождения: картинки с сайта браузер читать не даёт,
 * поэтому кадр берётся через фоновую службу (blob:) или из сохранённого файла. Если и это не вышло —
 * применяется умеренная поправка «по умолчанию», без анализа.
 */
(function () {
    'use strict';
    var App = window.App;
    var NS = 'http://www.w3.org/2000/svg';
    var defs = null;
    var seq = 0;
    var cache = {};     // исходный адрес -> Promise<{src, filter}>
    var blobUrls = [];

    var DEFAULT = { r: [1.07, -0.035], g: [1.07, -0.035], b: [1.07, -0.035], gamma: 1, sat: 1.06, sharp: 0.18 };

    function ensureDefs() {
        if (defs) return defs;
        var svg = document.createElementNS(NS, 'svg');
        svg.setAttribute('width', '0');
        svg.setAttribute('height', '0');
        svg.setAttribute('style', 'position:absolute;width:0;height:0;overflow:hidden');
        defs = document.createElementNS(NS, 'defs');
        svg.appendChild(defs);
        document.body.appendChild(svg);
        return defs;
    }

    function el(name, attrs, kids) {
        var e = document.createElementNS(NS, name);
        Object.keys(attrs || {}).forEach(function (k) { e.setAttribute(k, attrs[k]); });
        (kids || []).forEach(function (c) { e.appendChild(c); });
        return e;
    }

    /** Создаёт SVG-фильтр по параметрам и возвращает значение для style.filter. */
    function makeFilter(p) {
        var id = 'dia-enh-' + (seq++);
        function lin(ch, c) { return el('feFunc' + ch, { type: 'linear', slope: c[0].toFixed(4), intercept: c[1].toFixed(4) }); }
        function gam(ch) { return el('feFunc' + ch, { type: 'gamma', amplitude: '1', exponent: p.gamma.toFixed(3), offset: '0' }); }
        var k = p.sharp;
        var kernel = [0, -k, 0, -k, 1 + 4 * k, -k, 0, -k, 0].map(function (v) { return v.toFixed(3); }).join(' ');
        var f = el('filter', { id: id, 'color-interpolation-filters': 'sRGB', x: '0', y: '0', width: '100%', height: '100%' }, [
            el('feComponentTransfer', {}, [lin('R', p.r), lin('G', p.g), lin('B', p.b)]),
            el('feComponentTransfer', {}, [gam('R'), gam('G'), gam('B')]),
            el('feColorMatrix', { type: 'saturate', values: p.sat.toFixed(3) }),
            el('feConvolveMatrix', { order: '3', kernelMatrix: kernel, preserveAlpha: 'true', edgeMode: 'duplicate' })
        ]);
        ensureDefs().appendChild(f);
        return 'url(#' + id + ')';
    }

    /**
     * Подбор поправки по уменьшенной копии кадра:
     *  1) баланс белого по самым светлым 5% точек (в диафильме это бумага, небо, титры) —
     *     частично и с ограничением, чтобы не перекрашивать кадры, где светлое и должно быть цветным;
     *  2) общий контраст по яркости (0,5% / 99,5%), смягчённый;
     *  3) гамма по средней яркости.
     */
    function analyze(img) {
        var w = 160, h = Math.max(1, Math.round(160 * img.naturalHeight / Math.max(1, img.naturalWidth)));
        var c = document.createElement('canvas');
        c.width = w; c.height = h;
        var ctx = c.getContext('2d');
        ctx.drawImage(img, 0, 0, w, h);
        var d = ctx.getImageData(0, 0, w, h).data; // бросит SecurityError для «чужой» картинки
        var n = d.length / 4;
        var lum = new Float32Array(n);
        var lumHist = new Uint32Array(256);
        for (var i = 0, j = 0; i < d.length; i += 4, j++) {
            var L = 0.2126 * d[i] + 0.7152 * d[i + 1] + 0.0722 * d[i + 2];
            lum[j] = L;
            lumHist[Math.min(255, Math.round(L))]++;
        }
        function pct(q) {
            var target = n * q, acc = 0;
            for (var v = 0; v < 256; v++) { acc += lumHist[v]; if (acc >= target) return v; }
            return 255;
        }
        // 1) баланс белого
        var hiCut = pct(0.95);
        var sr = 0, sg = 0, sb = 0, cnt = 0;
        for (i = 0, j = 0; i < d.length; i += 4, j++) {
            if (Math.round(lum[j]) >= hiCut) { sr += d[i]; sg += d[i + 1]; sb += d[i + 2]; cnt++; }
        }
        var gain = [1, 1, 1];
        if (cnt) {
            var hr = sr / cnt, hg = sg / cnt, hb = sb / cnt, avg = (hr + hg + hb) / 3;
            gain = [hr, hg, hb].map(function (v) {
                var g = 1 + (avg / Math.max(1, v) - 1) * 0.65;   // 65% пути к нейтральному
                return Math.min(1.3, Math.max(0.8, g));
            });
            // светлые места не должны «пережечься»: нормируем так, чтобы самый сильный канал не рос
            var m = Math.max(gain[0] * hr, gain[1] * hg, gain[2] * hb) / Math.max(hr, hg, hb);
            gain = gain.map(function (g) { return g / m; });
        }
        // 2) контраст по яркости
        var lo = pct(0.005) / 255, hi = pct(0.995) / 255;
        lo = Math.min(lo, 0.3) * 0.8;
        hi = 1 - Math.min(1 - hi, 0.3) * 0.8;
        if (hi - lo < 0.4) { var mid = (hi + lo) / 2; lo = Math.max(0, mid - 0.2); hi = Math.min(1, mid + 0.2); }
        var span = hi - lo;
        function chan(g) { return [g / span, -lo / span]; }
        // 3) гамма: средняя яркость после поправок стремится к ~0,5
        var mean = 0;
        for (j = 0; j < n; j++) mean += lum[j];
        mean = mean / n / 255;
        var after = Math.min(0.97, Math.max(0.03, (mean - lo) / span));
        var g0 = Math.log(0.5) / Math.log(after);
        return {
            r: chan(gain[0]), g: chan(gain[1]), b: chan(gain[2]),
            gamma: Math.min(1.25, Math.max(0.8, 1 + (g0 - 1) * 0.5)),
            sat: 1.06,
            sharp: 0.18
        };
    }

    function loadImage(src) {
        return new Promise(function (resolve, reject) {
            var im = new Image();
            im.onload = function () { resolve(im); };
            im.onerror = function () { reject(new Error('img')); };
            im.src = src;
        });
    }

    /** Источник, пиксели которого можно читать. */
    function readableSource(src, film, n) {
        if (film) {
            // Сохранённый файл: пробуем как есть, при запрете — через службу (data:)
            return loadImage(src).then(function (im) {
                analyze(im);
                return { src: src, img: im };
            }).catch(function () {
                return App.saved.readFrame(film, n).then(function (u) { return loadImage(u).then(function (im) { return { src: u, img: im }; }); });
            });
        }
        if (src.indexOf('blob:') === 0 || src.indexOf('data:') === 0) return loadImage(src).then(function (im) { return { src: src, img: im }; });
        return App.net.blob(src).then(function (blob) {
            var u = URL.createObjectURL(blob);
            blobUrls.push(u);
            return loadImage(u).then(function (im) { return { src: u, img: im }; });
        });
    }

    App.enhance = {
        analyze: analyze, // для проверки
        isOn: function (id) { return !!App.store.get('enh_' + id, false); },
        setOn: function (id, on) { if (on) App.store.set('enh_' + id, true); else App.store.del('enh_' + id); },

        /** Включает улучшение на картинке кадра. Возвращает Promise. */
        apply: function (img, src, film, n) {
            if (!cache[src]) {
                cache[src] = readableSource(src, film, n).then(function (r) {
                    var p;
                    try { p = analyze(r.img); } catch (e) { p = DEFAULT; }
                    return { src: r.src, filter: makeFilter(p), adaptive: p !== DEFAULT };
                }).catch(function () {
                    return { src: null, filter: makeFilter(DEFAULT), adaptive: false };
                });
            }
            img.setAttribute('data-enh', '1');
            return cache[src].then(function (res) {
                if (img.getAttribute('data-enh') !== '1') return res; // успели выключить
                if (res.src && img.src !== res.src) img.src = res.src;
                img.style.filter = res.filter;
                return res;
            });
        },

        clear: function (img) {
            img.removeAttribute('data-enh');
            img.style.filter = '';
        },

        /** Освобождает память при выходе из просмотра. */
        reset: function () {
            blobUrls.forEach(function (u) { URL.revokeObjectURL(u); });
            blobUrls = [];
            cache = {};
            if (defs) while (defs.firstChild) defs.removeChild(defs.firstChild);
        }
    };
})();
