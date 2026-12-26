/*
 * Диафильмы — фоновая служба webOS (Node.js; на телевизорах бывает и очень старый, проверять на 0.12, 4.4 и 8).
 *
 * Зачем: веб-приложение на webOS подчиняется CORS, а diafilmy.su не отдаёт
 * разрешающих заголовков. Служба читает страницы сайта сама и передаёт их приложению.
 *
 * Бережность к сайту (после того как массовое сканирование привело к блокировке):
 *  - строго один запрос за раз; между HTML-запросами пауза 1,5 с, между картинками 0,4 с;
 *  - при ответах 403/429/503 служба прекращает обращения на паузу (Retry-After или 1 час);
 *  - честный User-Agent.
 *
 * Улучшение через AI делает домашний сервер: служба отправляет ему уже сохранённые кадры
 * и забирает готовые. Обращений к сайту при этом нет.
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

var VERSION = '1.11.1';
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
    if (!m) m = /<meta[^>]+charset=["']?([\w-]+)/i.exec(buf.slice(0, 2048).toString('binary'));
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
        // ca нужен всегда: старый Node.js на телевизоре не понимает secureContext и без ca
        // берёт свой устаревший список (UNABLE_TO_GET_ISSUER_CERT_LOCALLY)
        ca: lib === https ? CA_LIST : undefined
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
        if (err && CERT_ERRORS.indexOf(err.code) >= 0) err = new Error('Телевизор не смог проверить сертификат сайта (' + err.code + ', Node ' + process.version + ')');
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
    msg.respond({ returnValue: true, version: VERSION, node: process.version, blockedUntil: blockedUntil, queue: queue.length });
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
var savingNow = {};  // id фильмов, чьи временные папки сейчас в работе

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
        fs.readdirSync(s.dir).forEach(function (f) { if (/^\.tmp_\d+$/.test(f) && !savingNow[f.slice(5)]) { try { rmrf(path.join(s.dir, f)); } catch (e) { /* ignore */ } } });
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
                savingNow[id] = true;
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
        delete savingNow[id];
        msg.respond({ returnValue: true, film: film, dir: s.dir });
    } catch (e) {
        msg.respond({ returnValue: false, errorText: 'Не удалось завершить сохранение: ' + (e.code || e.message) });
    }
});

service.register('abortFilm', function (msg) {
    var id = safeId((msg.payload || {}).id);
    var s = getStorage();
    if (id) delete savingNow[id];
    if (s && id) { try { rmrf(path.join(s.dir, '.tmp_' + id)); } catch (e) { /* ignore */ } }
    msg.respond({ returnValue: true });
});

service.register('removeFilm', function (msg) {
    var id = safeId((msg.payload || {}).id);
    var s = getStorage();
    if (!s) return noStorage(msg);
    if (!id) return msg.respond({ returnValue: false, errorText: 'Нет id фильма' });
    aiDrop(id); // улучшение удалённого фильма больше не нужно
    try { rmrf(path.join(s.dir, id)); msg.respond({ returnValue: true }); }
    catch (e) { msg.respond({ returnValue: false, errorText: 'Не удалось удалить: ' + (e.code || e.message) }); }
});

/** readFrame { id, name, ai } — кадр (ai: true — улучшенный) как base64 (если приложению нельзя открыть файл напрямую). */
service.register('readFrame', function (msg) {
    var p = msg.payload || {};
    var id = safeId(p.id);
    var s = getStorage();
    if (!s) return noStorage(msg);
    if (!id || !p.name || /[\/\\]/.test(p.name)) return msg.respond({ returnValue: false, errorText: 'Неверный кадр' });
    try {
        var buf = fs.readFileSync(p.ai ? path.join(s.dir, id, AI_DIR, p.name) : path.join(s.dir, id, p.name));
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
    savingNow[id] = true;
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

// =====================================================================
// Улучшение через AI на домашнем сервере (помощник «Диафильмы», порт 8766).
//
// Ход работы хранится на сервере, здесь — только список заказанных фильмов (ai.json).
// Каждый проход сверяет заказ с сервером и делает недостающее: досылает кадры,
// забирает готовые. Поэтому после выключения телевизора работа продолжается с того же места.
// Готовые кадры лежат рядом с оригиналами: <фильм>/ai/001.jpg, запись о них — в meta.json (поле ai).
// =====================================================================

var AI_DIR = 'ai';
var AI_TMP = '.ai_tmp';
var AI_POLL = 6000;
var AI_RETRY_MAX = 60000;
var IMAGE_TYPES = { jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp' };

var aiSaved = null;      // { jobs: {id: {title, total, addedAt, error}}, cleanup: [id — удалить с сервера] }
var aiView = {};         // id -> { stage, done, total, position, etaSec } — для экрана
var aiServer = '';
var aiWatchers = [];
var aiRunning = false;
var aiAgain = false;
var aiTimer = null;
var aiOffline = null;    // текст ошибки, если сервер не отвечает
var aiFails = 0;
var aiRev = 0;           // растёт, когда изменилось «Сохранённое»
var aiLastSent = '';
var aiKeepAlive = null;

function aiState() {
    if (aiSaved) return aiSaved;
    var s = getStorage();
    var data = null;
    if (s) { try { data = JSON.parse(fs.readFileSync(path.join(s.dir, 'ai.json'), 'utf8')); } catch (e) { /* ещё нет */ } }
    aiSaved = { jobs: (data && data.jobs) || {}, cleanup: (data && data.cleanup) || [] };
    Object.keys(aiSaved.jobs).forEach(function (id) { aiSaved.jobs[id].submit = false; });
    return aiSaved;
}

function writeJson(file, data) {
    fs.writeFileSync(file + '.new', JSON.stringify(data));
    fs.renameSync(file + '.new', file);
}

function aiPersist() {
    var s = getStorage();
    if (!s) return;
    try { writeJson(path.join(s.dir, 'ai.json'), aiSaved); } catch (e) { /* останется в памяти службы */ }
}

/** Список заказов для экрана, старые первыми. */
function aiSnapshot() {
    var st = aiState();
    var jobs = Object.keys(st.jobs).map(function (id) {
        var j = st.jobs[id], v = aiView[id] || {};
        return {
            id: +id, title: j.title, addedAt: j.addedAt, error: j.error || null,
            stage: j.error ? 'error' : (v.stage || 'waiting'),
            done: v.done || 0, total: v.total || j.total,
            position: v.position || 0, etaSec: typeof v.etaSec === 'number' ? v.etaSec : null
        };
    }).sort(function (a, b) { return a.addedAt - b.addedAt; });
    return { jobs: jobs, offline: aiOffline, rev: aiRev };
}

function aiPublish() {
    var snap = aiSnapshot();
    var text = JSON.stringify(snap);
    if (text === aiLastSent) return;
    aiLastSent = text;
    aiWatchers.forEach(function (w) { w.respond({ returnValue: true, subscribed: true, progress: snap }); });
}

function aiSetView(id, stage, done, total, film) {
    aiView[id] = { stage: stage, done: done, total: total, position: film ? film.position : 0, etaSec: film ? film.etaSec : null };
    aiPublish();
}

/** Не даёт системе выгрузить службу посреди передачи кадров. */
function aiHold(on) {
    try {
        if (on && !aiKeepAlive) {
            var hold = aiKeepAlive = { activity: null, over: false };
            service.activityManager.create('aiTransfer', function (a) {
                hold.activity = a;
                if (hold.over) service.activityManager.complete(a, function () {});
            });
        } else if (!on && aiKeepAlive) {
            aiKeepAlive.over = true;
            if (aiKeepAlive.activity) service.activityManager.complete(aiKeepAlive.activity, function () {});
            aiKeepAlive = null;
        }
    } catch (e) { /* без удержания служба живёт, пока открыто приложение */ }
}

/** Запрос к домашнему серверу. Ошибка сети — err.network, ответ сервера с ошибкой — err.status. */
function helper(method, p, opts) {
    opts = opts || {};
    return new Promise(function (resolve, reject) {
        var u = urlm.parse((opts.server || aiServer) + p);
        var headers = {};
        if (opts.body) { headers['Content-Type'] = opts.type || 'application/json'; headers['Content-Length'] = opts.body.length; }
        else if (method === 'POST' || method === 'PUT') headers['Content-Length'] = 0;
        function network(text) { var e = new Error(text); e.network = true; reject(e); }
        var req;
        try {
            req = http.request({ hostname: u.hostname, port: u.port, path: u.path, method: method, headers: headers, agent: false }, function (res) {
                var chunks = [];
                res.on('data', function (c) { chunks.push(c); });
                res.on('aborted', function () { network('Связь с домашним сервером прервалась'); });
                res.on('end', function () {
                    var buf = Buffer.concat(chunks);
                    var want = parseInt(res.headers['content-length'], 10);
                    if (!isNaN(want) && want !== buf.length) return network('Связь с домашним сервером прервалась');
                    var ok = res.statusCode >= 200 && res.statusCode < 300;
                    if (ok && opts.binary) return resolve(buf);
                    var json = null;
                    try { json = JSON.parse(buf.toString('utf8')); } catch (e) { /* не JSON */ }
                    if (ok && json) return resolve(json);
                    var err = new Error((json && json.error) || (ok ? 'По этому адресу отвечает не помощник «Диафильмы»' : 'Домашний сервер ответил ошибкой ' + res.statusCode));
                    err.status = res.statusCode;
                    reject(err);
                });
            });
        } catch (e) { return reject(new Error('Неверный адрес домашнего сервера')); }
        req.setTimeout(opts.timeout || 30000, function () { network('Домашний сервер не отвечает'); req.abort(); });
        req.on('error', function () { network('Домашний сервер не отвечает'); });
        if (opts.body) req.write(opts.body);
        req.end();
    });
}

/** Buffer.from появился только в Node 4.5. */
function toBuffer(text) { return typeof Buffer.alloc === 'function' ? Buffer.from(text, 'utf8') : new Buffer(text, 'utf8'); }

/** Выполняет fn для элементов по очереди. */
function eachInTurn(list, fn) {
    return list.reduce(function (p, x) { return p.then(function () { return fn(x); }); }, Promise.resolve());
}

function STOPPED() { var e = new Error('stopped'); e.stopped = true; return e; }
function pad3(n) { return ('00' + n).slice(-3); }
function isMissing(e) { return e.status === 404; }

/** Один проход по заказанному фильму. */
function aiStep(id) {
    var st = aiState();
    var job = st.jobs[id];
    var s = getStorage();
    var film = s ? readMeta(s.dir, id) : null;
    if (!job || job.error) return Promise.resolve();
    if (!film || film.ai) { delete st.jobs[id]; delete aiView[id]; aiPersist(); aiPublish(); return Promise.resolve(); }

    var api = '/api/films/' + id;
    var dir = path.join(s.dir, id);
    var tmp = path.join(dir, AI_TMP);
    var total = film.frames.length;

    /** Заказ могли отменить, пока шёл запрос. */
    function check() { if (st.jobs[id] !== job) throw STOPPED(); }
    function submit() {
        job.submits = (job.submits || 0) + 1;
        if (job.submits > 3) throw new Error('Домашний сервер не сохраняет этот фильм');
        var body = toBuffer(JSON.stringify({ title: film.title || '', total: total }));
        function post() { return helper('POST', api, { body: body }); }
        return post().catch(function (e) {
            if (e.status !== 409) throw e;
            // на сервере остался этот фильм с другим числом кадров
            return helper('DELETE', api).then(post);
        }).then(function (f) { job.submit = false; return f; });
    }
    function get() { return helper('GET', api); }
    function upload(f) {
        var sent = f.received;
        aiSetView(id, 'uploading', sent, total);
        return eachInTurn(f.missing || [], function (n) {
            check();
            var name = film.frames[n - 1];
            var body;
            try { body = fs.readFileSync(path.join(dir, name)); }
            catch (e) { throw new Error('Сохранённый кадр ' + n + ' не читается. Удалите фильм и сохраните его снова'); }
            var ext = name.split('.').pop().toLowerCase();
            return helper('PUT', api + '/frames/' + n, { body: body, type: IMAGE_TYPES[ext] || 'image/jpeg', timeout: 60000 }).then(function () {
                check();
                aiSetView(id, 'uploading', ++sent, total);
            });
        }).then(get);
    }
    function have(n) { return fs.existsSync(path.join(tmp, pad3(n) + '.jpg')); }
    function fetchReady(f) {
        var finished = f.state === 'done';
        var todo = (f.ready || []).filter(function (n) { return n >= 1 && n <= total && !have(n); });
        var got = (f.ready || []).length - todo.length;
        if (finished) aiSetView(id, 'downloading', got, total);
        return eachInTurn(todo, function (n) {
            check();
            return helper('GET', api + '/frames/' + n, { binary: true, timeout: 60000 }).then(function (buf) {
                check();
                if (!buf.length) throw new Error('Домашний сервер прислал пустой кадр ' + n);
                if (!fs.existsSync(tmp)) fs.mkdirSync(tmp);
                var file = path.join(tmp, pad3(n) + '.jpg');
                fs.writeFileSync(file + '.part', buf);
                fs.renameSync(file + '.part', file);
                if (finished) aiSetView(id, 'downloading', ++got, total);
            });
        });
    }
    function commit() {
        var names = [], size = 0;
        for (var n = 1; n <= total; n++) {
            if (!have(n)) throw new Error('Домашний сервер не отдал кадр ' + n);
            names.push(pad3(n) + '.jpg');
            size += fs.statSync(path.join(tmp, pad3(n) + '.jpg')).size;
        }
        rmrf(path.join(dir, AI_DIR));
        fs.renameSync(tmp, path.join(dir, AI_DIR));
        film.ai = { frames: names, sizeBytes: size, doneAt: Date.now() };
        writeJson(path.join(dir, 'meta.json'), film);
        delete st.jobs[id];
        delete aiView[id];
        if (st.cleanup.indexOf(id) < 0) st.cleanup.push(id);
        aiRev++;
        aiPersist();
        aiPublish();
    }

    return Promise.resolve().then(function () {
        return job.submit ? submit() : get().catch(function (e) { if (isMissing(e)) return submit(); throw e; });
    }).then(function (f) {
        check();
        aiOffline = null;
        return f.state === 'uploading' ? upload(f) : f;
    }).then(function (f) {
        check();
        if (f.state === 'error') throw new Error(f.error || 'Не удалось улучшить фильм');
        if (f.state === 'uploading') { aiSetView(id, 'uploading', f.received, total); return; }
        if (f.state !== 'done') aiSetView(id, f.state, f.done, total, f);
        return fetchReady(f).then(function () { check(); if (f.state === 'done') commit(); });
    }).catch(function (e) {
        if (e.stopped || st.jobs[id] !== job) return;
        if (e.network) throw e;
        if (isMissing(e)) return; // фильм или кадр пропал с сервера: следующий проход разберётся
        job.error = e.code === 'ENOSPC' || e.code === 'EDQUOT' ? 'Не хватает места на телевизоре' : String(e.message || e);
        aiPersist();
        aiPublish();
    });
}

/** Удаляет с сервера то, что уже забрано или отменено. */
function aiCleanup() {
    var st = aiState();
    return eachInTurn(st.cleanup.slice(), function (id) {
        if (st.cleanup.indexOf(id) < 0) return; // фильм заказали снова
        return helper('DELETE', '/api/films/' + id).catch(function (e) { if (e.network) throw e; }).then(function () {
            st.cleanup = st.cleanup.filter(function (x) { return x !== id; });
            aiPersist();
            // пока шло удаление, фильм заказали снова: пусть следующий проход отправит его заново
            if (st.jobs[id]) st.jobs[id].submit = true;
        });
    });
}

function aiPending() {
    var st = aiState();
    return Object.keys(st.jobs).filter(function (id) { return !st.jobs[id].error; });
}

function aiFinishWatchers() {
    var list = aiWatchers;
    aiWatchers = [];
    aiLastSent = '';
    list.forEach(function (w) { w.respond({ returnValue: true, subscribed: false, done: true }); });
}

/** Проходы идут, пока открыто приложение и есть незаконченные заказы. */
function aiRun() {
    if (aiRunning) { aiAgain = true; return; }
    clearTimeout(aiTimer);
    if (!aiServer) return;
    aiRunning = true;
    aiAgain = false;
    aiHold(true);
    aiCleanup().then(function () { return eachInTurn(aiPending(), aiStep); }).then(function () {
        aiOffline = null;
        aiFails = 0;
    }, function (e) {
        aiOffline = String(e.message || e);
        aiFails++;
    }).then(function () {
        aiRunning = false;
        aiHold(false);
        aiPublish();
        if (aiAgain) return aiRun();
        if (!aiPending().length && !aiState().cleanup.length) return aiFinishWatchers();
        if (aiWatchers.length) aiTimer = setTimeout(aiRun, aiFails ? Math.min(AI_POLL * Math.pow(2, aiFails), AI_RETRY_MAX) : AI_POLL);
    });
}

/** Снимает заказ и стирает недокачанное. */
function aiDrop(id) {
    var st = aiState();
    var s = getStorage();
    if (!st.jobs[id]) return;
    delete st.jobs[id];
    delete aiView[id];
    if (st.cleanup.indexOf(id) < 0) st.cleanup.push(id);
    if (s) { try { rmrf(path.join(s.dir, id, AI_TMP)); } catch (e) { /* ignore */ } }
    aiPersist();
    aiPublish();
    aiRun();
}

/** aiCheck { server } — отвечает ли по адресу помощник «Диафильмы». */
service.register('aiCheck', function (msg) {
    var server = String((msg.payload || {}).server || '');
    helper('GET', '/api/status', { server: server, timeout: 8000 }).then(function (r) {
        if (r.app !== 'Диафильмы') throw new Error('По этому адресу отвечает не помощник «Диафильмы»');
        msg.respond({ returnValue: true, version: r.version, queue: r.queue, freeMb: r.freeMb });
    }).catch(function (e) { msg.respond({ returnValue: false, errorText: String(e.message || e) }); });
});

/** aiStart { id, server } — заказать улучшение сохранённого фильма или повторить после ошибки. */
service.register('aiStart', function (msg) {
    var p = msg.payload || {};
    var id = safeId(p.id);
    var s = getStorage();
    if (!s) return noStorage(msg);
    var film = id ? readMeta(s.dir, id) : null;
    if (!film) return msg.respond({ returnValue: false, errorText: 'Сначала сохраните диафильм на телевизоре' });
    if (film.ai) return msg.respond({ returnValue: true, ready: true });
    if (!p.server) return msg.respond({ returnValue: false, errorText: 'Не указан адрес домашнего сервера' });
    aiServer = p.server;
    var st = aiState();
    var old = st.jobs[id];
    if (!old || old.error) {
        st.jobs[id] = { title: film.title, total: film.frames.length, addedAt: old ? old.addedAt : Date.now(), error: null, submit: true };
        delete aiView[id];
    }
    st.cleanup = st.cleanup.filter(function (x) { return x !== id; });
    aiFails = 0;
    aiPersist();
    aiPublish();
    aiRun();
    msg.respond({ returnValue: true });
});

/** aiCancel { id } — отменить улучшение. */
service.register('aiCancel', function (msg) {
    var id = safeId((msg.payload || {}).id);
    if (id) aiDrop(id);
    msg.respond({ returnValue: true });
});

/** aiRemove { id } — удалить улучшенную версию, оригинал остаётся. */
service.register('aiRemove', function (msg) {
    var id = safeId((msg.payload || {}).id);
    var s = getStorage();
    if (!s) return noStorage(msg);
    var film = id ? readMeta(s.dir, id) : null;
    if (!film) return msg.respond({ returnValue: false, errorText: 'Диафильм не найден' });
    try {
        delete film.ai;
        writeJson(path.join(s.dir, id, 'meta.json'), film);
        rmrf(path.join(s.dir, id, AI_DIR));
        msg.respond({ returnValue: true });
    } catch (e) { msg.respond({ returnValue: false, errorText: 'Не удалось удалить: ' + (e.code || e.message) }); }
});

/**
 * aiWatch { server, token, subscribe: true } — ход работы: { progress: { jobs, offline, rev } },
 * в конце, когда работы не осталось, — { done: true }.
 */
service.register('aiWatch', function (msg) {
    var p = msg.payload || {};
    if (!getStorage()) return noStorage(msg);
    if (p.server && p.server !== aiServer) { aiServer = p.server; aiFails = 0; }
    aiWatchers.push(msg);
    msg.respond({ returnValue: true, subscribed: true, progress: aiSnapshot() });
    if (aiServer) aiRun(); else aiFinishWatchers();
}, function (msg) {
    var token = (msg.payload || {}).token;
    aiWatchers = aiWatchers.filter(function (w) {
        return w !== msg && !(token && (w.payload || {}).token === token);
    });
});
