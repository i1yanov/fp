/*
 * Диафильмы — фоновая служба webOS (Node.js, совместимо с Node 8 на webOS 4).
 *
 * Зачем: веб-приложение на webOS подчиняется CORS, а diafilmy.su не отдаёт
 * разрешающих заголовков. Служба читает страницы сайта сама и передаёт их приложению.
 *
 * Бережность к сайту (после того как массовое сканирование привело к блокировке):
 *  - строго один запрос за раз; между HTML-запросами пауза 1,5 с, между картинками 0,4 с;
 *  - при ответах 403/429/503 служба прекращает обращения на паузу (Retry-After или 1 час);
 *  - честный User-Agent.
 */
'use strict';

var Service = require('webos-service');
var https = require('https');
var http = require('http');
var urlm = require('url');
var fs = require('fs');
var path = require('path');

// Свежий список корневых сертификатов (набор Mozilla). Встроенный в webOS Node.js
// бывает слишком старым и не доверяет сертификату сайта ("unable to get local issuer certificate").
var CA_LIST = (function () {
    try {
        var pem = fs.readFileSync(path.join(__dirname, 'cacert.pem'), 'utf8');
        return pem.match(/-----BEGIN CERTIFICATE-----[\s\S]+?-----END CERTIFICATE-----/g) || undefined;
    } catch (e) { return undefined; }
})();
var CERT_ERRORS = ['UNABLE_TO_GET_ISSUER_CERT_LOCALLY', 'UNABLE_TO_VERIFY_LEAF_SIGNATURE', 'UNABLE_TO_GET_ISSUER_CERT',
    'SELF_SIGNED_CERT_IN_CHAIN', 'CERT_UNTRUSTED', 'DEPTH_ZERO_SELF_SIGNED_CERT'];
// Одно постоянное соединение на все запросы: сертификаты разбираются один раз,
// TLS-рукопожатие не повторяется на каждый кадр (на процессоре телевизора это секунды).
var tls = require('tls');
var SECURE_CONTEXT = null;
try { SECURE_CONTEXT = CA_LIST ? tls.createSecureContext({ ca: CA_LIST }) : null; } catch (e) { SECURE_CONTEXT = null; }
var HTTPS_AGENT = new https.Agent({ keepAlive: true, maxSockets: 3 });
var HTTP_AGENT = new http.Agent({ keepAlive: true, maxSockets: 3 });
var httpFallback = false; // сайт открыт только по http: включается сам, если https не проходит проверку

var VERSION = '1.10.0';
var UA = 'DiafilmApp/' + VERSION + ' (webOS; viewer for diafilmy.su)';
var HTML_GAP = 1500;
var BINARY_GAP = 400;
var DEFAULT_PAUSE = 60 * 60 * 1000;
var BLOCK_CODES = [403, 429, 503];

var service = new Service('app.diafilmy.service');

// ---------- Очередь запросов ----------

var queue = [];
var busy = false;
var lastAt = 0;
var lastGap = 0;
var blockedUntil = 0;
var blockedCode = 0;
var siteCharset = 'utf-8';

function enqueue(gap, job) {
    queue.push({ gap: gap, job: job });
    pump();
}

function pump() {
    if (busy || !queue.length) return;
    var next = queue[0];
    var wait = lastAt + Math.max(lastGap, next.gap) - Date.now();
    if (wait > 0) {
        setTimeout(pump, wait);
        return;
    }
    queue.shift();
    busy = true;
    next.job(function () {
        busy = false;
        lastAt = Date.now();
        lastGap = next.gap;
        pump();
    });
}

// ---------- Кодировка windows-1251 (на случай, если сайт отдаёт её) ----------

var CP1251_80 = 'ЂЃ‚ѓ„…†‡€‰Љ‹ЊЌЋЏђ‘’“”•–—�™љ›њќћџ ЎўЈ¤Ґ¦§Ё©Є«¬­®Ї°±Ііґµ¶·ё№є»јЅѕї';

function decode1251(buf) {
    var out = '';
    for (var i = 0; i < buf.length; i++) {
        var b = buf[i];
        if (b < 0x80) out += String.fromCharCode(b);
        else if (b < 0xC0) out += CP1251_80.charAt(b - 0x80);
        else out += String.fromCharCode(0x410 + b - 0xC0);
    }
    return out;
}

function encode1251Component(str) {
    var bytes = [];
    for (var i = 0; i < str.length; i++) {
        var c = str.charCodeAt(i);
        if (c < 0x80) bytes.push(c);
        else if (c >= 0x410 && c <= 0x44F) bytes.push(c - 0x410 + 0xC0);
        else {
            var k = CP1251_80.indexOf(str.charAt(i));
            bytes.push(k >= 0 ? 0x80 + k : 0x3F);
        }
    }
    var s = '';
    for (var j = 0; j < bytes.length; j++) {
        var b = bytes[j];
        var ch = String.fromCharCode(b);
        if (/[A-Za-z0-9\-_.~]/.test(ch)) s += ch;
        else if (b === 0x20) s += '+';
        else s += '%' + (b < 16 ? '0' : '') + b.toString(16).toUpperCase();
    }
    return s;
}

function detectCharset(contentType, buf) {
    var m = /charset=([\w-]+)/i.exec(contentType || '');
    if (!m) m = /<meta[^>]+charset=["']?([\w-]+)/i.exec(buf.slice(0, 2048).toString('latin1'));
    var cs = m ? m[1].toLowerCase() : 'utf-8';
    if (cs === 'cp1251' || cs === 'windows-1251') return 'windows-1251';
    return 'utf-8';
}

function encodeForm(form) {
    var parts = [];
    Object.keys(form || {}).forEach(function (k) {
        var v = String(form[k]);
        var enc = siteCharset === 'windows-1251'
            ? encode1251Component(v)
            : encodeURIComponent(v).replace(/%20/g, '+');
        parts.push(encodeURIComponent(k) + '=' + enc);
    });
    return parts.join('&');
}

// ---------- HTTP ----------

function request(opts, cb, redirects) {
    redirects = redirects || 0;
    var u = urlm.parse(httpFallback && !redirects ? opts.url.replace(/^https:/, 'http:') : opts.url);
    var lib = u.protocol === 'http:' ? http : https;
    var body = opts.method === 'POST' ? encodeForm(opts.form) : null;
    var headers = {
        'User-Agent': UA,
        'Accept-Language': 'ru-RU,ru;q=0.9',
        'Accept': opts.binary ? 'image/*,*/*;q=0.8' : 'text/html,*/*;q=0.8'
    };
    if (body !== null) {
        headers['Content-Type'] = 'application/x-www-form-urlencoded';
        headers['Content-Length'] = Buffer.byteLength(body);
    }
    var done = false;
    function finish(err, res) {
        if (done) return;
        done = true;
        cb(err, res);
    }
    var req = lib.request({
        protocol: u.protocol,
        hostname: u.hostname,
        port: u.port,
        path: u.path,
        method: opts.method || 'GET',
        headers: headers,
        agent: lib === https ? HTTPS_AGENT : HTTP_AGENT,
        secureContext: lib === https && SECURE_CONTEXT ? SECURE_CONTEXT : undefined,
        ca: lib === https && !SECURE_CONTEXT ? CA_LIST : undefined
    }, function (res) {
        var status = res.statusCode;
        if (status >= 300 && status < 400 && res.headers.location && redirects < 5) {
            res.resume();
            var next = urlm.resolve(u.href, res.headers.location);
            var nextOpts = { url: next, method: status === 303 ? 'GET' : opts.method, form: opts.form, binary: opts.binary, noFallback: opts.noFallback };
            if (status === 301 || status === 302) nextOpts.method = 'GET';
            return request(nextOpts, finish, redirects + 1);
        }
        var chunks = [];
        res.on('data', function (c) { chunks.push(c); });
        res.on('end', function () {
            finish(null, { status: status, headers: res.headers, body: Buffer.concat(chunks), url: opts.url });
        });
        res.on('error', finish);
    });
    req.setTimeout(30000, function () { req.abort(); finish(new Error('Сайт не отвечает (таймаут)')); });
    req.on('error', function (err) {
        // Сертификат так и не прошёл проверку (например, сайт не отдаёт промежуточный сертификат):
        // публичные страницы читаем по http, как разрешено и в Android-версии
        if (err && CERT_ERRORS.indexOf(err.code) >= 0 && u.protocol === 'https:' && !opts.noFallback && redirects === 0) {
            httpFallback = true;
            return request({ url: opts.url.replace(/^https:/, 'http:'), method: opts.method, form: opts.form,
                binary: opts.binary, noFallback: true }, finish, 0);
        }
        if (err && CERT_ERRORS.indexOf(err.code) >= 0) err = new Error('Телевизор не смог проверить сертификат сайта (' + err.code + ')');
        finish(err);
    });
    if (body !== null) req.write(body);
    req.end();
}

function blockedReply(msg) {
    msg.respond({ returnValue: true, blocked: true, status: blockedCode, until: blockedUntil });
}

// ---------- Методы службы ----------

/**
 * fetch { url, method?: "GET"|"POST", form?: {}, binary?: bool }
 * -> { status, body (текст или base64), contentType } | { blocked, status, until }
 */
service.register('fetch', function (msg) {
    var p = msg.payload || {};
    if (!p.url || !/^https?:\/\/(www\.)?diafilmy\.su\//.test(p.url)) {
        return msg.respond({ returnValue: false, errorText: 'Разрешены только адреса diafilmy.su' });
    }
    if (blockedUntil > Date.now()) return blockedReply(msg);

    enqueue(p.binary ? BINARY_GAP : HTML_GAP, function (next) {
        if (blockedUntil > Date.now()) { next(); return blockedReply(msg); }
        request({ url: p.url, method: p.method || 'GET', form: p.form, binary: !!p.binary }, function (err, res) {
            next();
            if (err) return msg.respond({ returnValue: false, errorText: String(err.message || err) });
            if (BLOCK_CODES.indexOf(res.status) >= 0) {
                var ra = parseInt(res.headers['retry-after'], 10);
                var pause = isNaN(ra) ? DEFAULT_PAUSE : Math.min(Math.max(ra * 1000, 5 * 60 * 1000), 24 * 3600 * 1000);
                blockedUntil = Date.now() + pause;
                blockedCode = res.status;
                return blockedReply(msg);
            }
            var ct = res.headers['content-type'] || '';
            var out = { returnValue: true, status: res.status, contentType: ct, url: res.url };
            if (p.binary) {
                out.body = res.body.toString('base64');
            } else {
                siteCharset = detectCharset(ct, res.body);
                out.body = siteCharset === 'windows-1251' ? decode1251(res.body) : res.body.toString('utf8');
            }
            msg.respond(out);
        });
    });
});

/** Ручная проверка по кнопке «Повторить»: снимаем паузу. */
service.register('clearBlock', function (msg) {
    blockedUntil = 0;
    msg.respond({ returnValue: true });
});

/** Состояние: версия, пауза, длина очереди. */
service.register('status', function (msg) {
    msg.respond({ returnValue: true, version: VERSION, blockedUntil: blockedUntil, queue: queue.length });
});

// =====================================================================
// «Сохранённое»: кадры пишутся в файлы на телевизоре.
// (IndexedDB в приложениях webOS, запущенных из файлов, не работает:
//  "Internal error opening backing store for indexedDB.open".)
// =====================================================================

var STORAGE_CANDIDATES = [
    { dir: '/media/internal/diafilmy', persistent: true },
    { dir: '/var/lib/webosbrew/diafilmy', persistent: true },
    { dir: '/media/developer/diafilmy', persistent: true },
    { dir: path.join(__dirname, 'saved'), persistent: true, note: 'удалится при переустановке приложения' },
    { dir: '/tmp/diafilmy', persistent: false, note: 'очищается при выключении телевизора' }
];
var storage = null; // { dir, persistent, note }

function mkdirp(dir) {
    if (fs.existsSync(dir)) return;
    mkdirp(path.dirname(dir));
    fs.mkdirSync(dir);
}

function rmrf(p) {
    if (!fs.existsSync(p)) return;
    var st = fs.lstatSync(p);
    if (st.isDirectory()) {
        fs.readdirSync(p).forEach(function (f) { rmrf(path.join(p, f)); });
        fs.rmdirSync(p);
    } else fs.unlinkSync(p);
}

function writable(dir) {
    try {
        mkdirp(dir);
        var probe = path.join(dir, '.probe');
        fs.writeFileSync(probe, 'ok');
        var ok = fs.readFileSync(probe, 'utf8') === 'ok';
        fs.unlinkSync(probe);
        return ok;
    } catch (e) { return false; }
}

function hasFilms(dir) {
    try {
        return fs.readdirSync(dir).some(function (f) { return /^\d+$/.test(f) && fs.existsSync(path.join(dir, f, 'meta.json')); });
    } catch (e) { return false; }
}

/** Выбор папки: сначала та, где уже есть сохранённые фильмы, иначе первая доступная для записи. */
function getStorage() {
    if (storage && writable(storage.dir)) return storage;
    storage = null;
    var withFilms = STORAGE_CANDIDATES.filter(function (c) { return hasFilms(c.dir) && writable(c.dir); })[0];
    storage = withFilms || STORAGE_CANDIDATES.filter(function (c) { return writable(c.dir); })[0] || null;
    return storage;
}

function noStorage(msg) {
    msg.respond({ returnValue: false, errorText: 'На телевизоре не нашлось папки, доступной для записи' });
}

function safeId(v) { var n = parseInt(v, 10); return n > 0 ? String(n) : null; }

function readMeta(dir, id) {
    try { return JSON.parse(fs.readFileSync(path.join(dir, id, 'meta.json'), 'utf8')); } catch (e) { return null; }
}

/** Свободное место (КБ) — через df, если он доступен. */
function freeKb(dir, cb) {
    try {
        require('child_process').execFile('df', ['-k', dir], { timeout: 3000 }, function (err, out) {
            if (err) return cb(null);
            var lines = String(out).trim().split('\n');
            var cols = lines[lines.length - 1].trim().split(/\s+/);
            var avail = parseInt(cols[cols.length - 3], 10);
            cb(isNaN(avail) ? null : avail);
        });
    } catch (e) { cb(null); }
}

service.register('storage', function (msg) {
    var s = getStorage();
    if (!s) return noStorage(msg);
    freeKb(s.dir, function (kb) {
        msg.respond({ returnValue: true, dir: s.dir, persistent: s.persistent, note: s.note || '', freeKb: kb });
    });
});

service.register('listSaved', function (msg) {
    var s = getStorage();
    if (!s) return noStorage(msg);
    var films = [];
    try {
        fs.readdirSync(s.dir).forEach(function (f) {
            if (!/^\d+$/.test(f)) return;
            var m = readMeta(s.dir, f);
            if (m) films.push(m);
        });
        // хвосты прерванных загрузок
        fs.readdirSync(s.dir).forEach(function (f) { if (/^\.tmp_\d+$/.test(f)) { try { rmrf(path.join(s.dir, f)); } catch (e) { /* ignore */ } } });
    } catch (e) { /* пусто */ }
    msg.respond({ returnValue: true, dir: s.dir, persistent: s.persistent, note: s.note || '', films: films });
});

/** saveFrame { id, n, url } — скачать один кадр во временную папку фильма. */
service.register('saveFrame', function (msg) {
    var p = msg.payload || {};
    var id = safeId(p.id);
    var n = parseInt(p.n, 10);
    if (!id || isNaN(n) || !p.url || !/^https?:\/\/(www\.)?diafilmy\.su\//.test(p.url)) {
        return msg.respond({ returnValue: false, errorText: 'Неверные параметры кадра' });
    }
    var s = getStorage();
    if (!s) return noStorage(msg);
    if (blockedUntil > Date.now()) return blockedReply(msg);
    enqueue(BINARY_GAP, function (next) {
        if (blockedUntil > Date.now()) { next(); return blockedReply(msg); }
        request({ url: p.url, method: 'GET', binary: true }, function (err, res) {
            next();
            if (err) return msg.respond({ returnValue: false, errorText: String(err.message || err) });
            if (BLOCK_CODES.indexOf(res.status) >= 0) {
                blockedUntil = Date.now() + DEFAULT_PAUSE;
                blockedCode = res.status;
                return blockedReply(msg);
            }
            if (res.status < 200 || res.status >= 300) return msg.respond({ returnValue: false, errorText: 'Кадр не загрузился (' + res.status + ')' });
            var ext = (/\.(jpe?g|png|gif|webp)(\?|$)/i.exec(p.url) || [null, 'jpg'])[1].toLowerCase();
            var name = ('00' + (n + 1)).slice(-3) + '.' + ext;
            try {
                var tmp = path.join(s.dir, '.tmp_' + id);
                mkdirp(tmp);
                fs.writeFileSync(path.join(tmp, name), res.body);
                msg.respond({ returnValue: true, name: name, size: res.body.length });
            } catch (e) {
                var full = e && (e.code === 'ENOSPC' || e.code === 'EDQUOT');
                msg.respond({ returnValue: false, errorText: full ? 'Не хватает места на телевизоре' : 'Не удалось записать файл: ' + (e.code || e.message) });
            }
        });
    });
});

/** commitFilm { film: {id, title, url, meta, year, frames:[имена]} } — переносит кадры на место и пишет meta.json. */
service.register('commitFilm', function (msg) {
    var film = (msg.payload || {}).film || {};
    var id = safeId(film.id);
    var s = getStorage();
    if (!s) return noStorage(msg);
    if (!id) return msg.respond({ returnValue: false, errorText: 'Нет id фильма' });
    try {
        var tmp = path.join(s.dir, '.tmp_' + id);
        var size = 0;
        (film.frames || []).forEach(function (f) {
            if (/[\/\\]/.test(f)) throw new Error('bad name');
            size += fs.statSync(path.join(tmp, f)).size;
        });
        film.sizeBytes = size;
        film.savedAt = Date.now();
        fs.writeFileSync(path.join(tmp, 'meta.json'), JSON.stringify(film));
        var target = path.join(s.dir, id);
        rmrf(target);
        fs.renameSync(tmp, target);
        msg.respond({ returnValue: true, film: film, dir: s.dir });
    } catch (e) {
        msg.respond({ returnValue: false, errorText: 'Не удалось завершить сохранение: ' + (e.code || e.message) });
    }
});

service.register('abortFilm', function (msg) {
    var id = safeId((msg.payload || {}).id);
    var s = getStorage();
    if (s && id) { try { rmrf(path.join(s.dir, '.tmp_' + id)); } catch (e) { /* ignore */ } }
    msg.respond({ returnValue: true });
});

service.register('removeFilm', function (msg) {
    var id = safeId((msg.payload || {}).id);
    var s = getStorage();
    if (!s) return noStorage(msg);
    if (!id) return msg.respond({ returnValue: false, errorText: 'Нет id фильма' });
    try { rmrf(path.join(s.dir, id)); msg.respond({ returnValue: true }); }
    catch (e) { msg.respond({ returnValue: false, errorText: 'Не удалось удалить: ' + (e.code || e.message) }); }
});

/** readFrame { id, name } — кадр как base64 (если приложению нельзя открыть файл напрямую). */
service.register('readFrame', function (msg) {
    var p = msg.payload || {};
    var id = safeId(p.id);
    var s = getStorage();
    if (!s) return noStorage(msg);
    if (!id || !p.name || /[\/\\]/.test(p.name)) return msg.respond({ returnValue: false, errorText: 'Неверный кадр' });
    try {
        var buf = fs.readFileSync(path.join(s.dir, id, p.name));
        var type = /\.png$/i.test(p.name) ? 'image/png' : (/\.gif$/i.test(p.name) ? 'image/gif' : 'image/jpeg');
        msg.respond({ returnValue: true, body: buf.toString('base64'), contentType: type });
    } catch (e) {
        msg.respond({ returnValue: false, errorText: 'Кадр не найден' });
    }
});


/**
 * saveFilm { id, frames: [url, …], subscribe: true }
 * Сохраняет весь фильм одной командой: два кадра одновременно по постоянному соединению.
 * Прогресс приходит ответами подписки: { progress: {done, total} }, в конце — { done: true, names }.
 */
var activeSaves = {};
service.register('saveFilm', function (msg) {
    var p = msg.payload || {};
    var id = safeId(p.id);
    var urls = (p.frames || []).filter(function (u) { return /^https?:\/\/(www\.)?diafilmy\.su\//.test(u); });
    if (!id || !urls.length) return msg.respond({ returnValue: false, errorText: 'Неверные параметры фильма' });
    var s = getStorage();
    if (!s) return noStorage(msg);
    if (blockedUntil > Date.now()) return blockedReply(msg);

    var tmp = path.join(s.dir, '.tmp_' + id);
    try { rmrf(tmp); mkdirp(tmp); } catch (e) { return msg.respond({ returnValue: false, errorText: 'Не удалось создать папку: ' + (e.code || e.message) }); }
    var job = activeSaves[id] = { cancelled: false };
    var names = new Array(urls.length);
    var next = 0, done = 0, running = 0, finished = false;
    var PARALLEL = 2, GAP = 150;

    function finish(err) {
        if (finished) return;
        finished = true;
        delete activeSaves[id];
        if (err) {
            try { rmrf(tmp); } catch (e) { /* ignore */ }
            if (err === 'blocked') return blockedReply(msg);
            return msg.respond({ returnValue: false, errorText: err });
        }
        msg.respond({ returnValue: true, done: true, names: names, subscribed: false });
    }
    function startOne() {
        if (finished) return;
        if (job.cancelled) return finish('cancelled');
        if (next >= urls.length) { if (running === 0) finish(null); return; }
        if (blockedUntil > Date.now()) return finish('blocked');
        var n = next++;
        running++;
        var url = urls[n];
        var attempt = 0;
        (function tryLoad() {
            request({ url: url, method: 'GET', binary: true }, function (err, res) {
                if (finished) return;
                if (!err && BLOCK_CODES.indexOf(res.status) >= 0) {
                    blockedUntil = Date.now() + DEFAULT_PAUSE; blockedCode = res.status;
                    return finish('blocked');
                }
                if (err || res.status < 200 || res.status >= 300) {
                    if (++attempt < 3) return setTimeout(tryLoad, 1000 * attempt);
                    return finish(err ? String(err.message || err) : 'Кадр ' + (n + 1) + ' не загрузился (' + res.status + ')');
                }
                var ext = (/\.(jpe?g|png|gif|webp)(\?|$)/i.exec(url) || [null, 'jpg'])[1].toLowerCase();
                var name = ('00' + (n + 1)).slice(-3) + '.' + ext;
                try {
                    fs.writeFileSync(path.join(tmp, name), res.body);
                } catch (e) {
                    var full = e && (e.code === 'ENOSPC' || e.code === 'EDQUOT');
                    return finish(full ? 'Не хватает места на телевизоре' : 'Не удалось записать файл: ' + (e.code || e.message));
                }
                names[n] = name;
                done++;
                running--;
                if (msg.isSubscription) msg.respond({ returnValue: true, subscribed: true, progress: { done: done, total: urls.length } });
                setTimeout(startOne, GAP);
            });
        })();
    }
    for (var k = 0; k < PARALLEL; k++) setTimeout(startOne, k * GAP);
}, function cancel(msg) {
    // приложение отменило подписку — останавливаем загрузку
    var id = safeId((msg.payload || {}).id);
    if (id && activeSaves[id]) activeSaves[id].cancelled = true;
});

service.register('cancelSave', function (msg) {
    var id = safeId((msg.payload || {}).id);
    if (id && activeSaves[id]) activeSaves[id].cancelled = true;
    msg.respond({ returnValue: true });
});
