/*
 * Улучшение выбранного диафильма через AI на домашнем сервере — только по запросу.
 * Кадры отправляет и забирает фоновая служба, здесь — заказы, ход работы и адрес сервера.
 */
(function () {
    'use strict';
    var App = window.App;
    var PORT = 8766;

    var jobs = [];          // [{id, title, stage, done, total, position, etaSec, error}]
    var offline = null;     // сервер не отвечает (текст)
    var afterSave = {};     // id -> true: улучшить, как только фильм сохранится
    var listeners = [];
    var watching = false;
    var rev = null;
    var retryTimer = null;

    function emit() { listeners.forEach(function (f) { f(); }); }
    function params(extra) { var p = { server: App.ai.server() }; Object.keys(extra || {}).forEach(function (k) { p[k] = extra[k]; }); return p; }

    function onProgress(p) {
        var before = jobs;
        jobs = p.jobs || [];
        offline = p.offline || null;
        if (rev !== null && p.rev !== rev) {
            // какой-то фильм готов: обновляем «Сохранённое» и сообщаем
            App.saved.reload().then(function () {
                before.forEach(function (j) {
                    var f = App.saved.get(j.id);
                    if (f && f.ai && !App.ai.job(j.id)) App.toast('Готова улучшенная версия: «' + App.parser.cleanTitle(f.title) + '»', 6000);
                });
                emit();
            });
        }
        rev = p.rev;
        emit();
    }

    function minutes(sec) {
        if (typeof sec !== 'number') return '';
        return sec < 60 ? ' · осталось меньше минуты' : ' · осталось примерно ' + Math.round(sec / 60) + ' мин';
    }

    App.ai = {
        server: function () { return App.store.get('ai_server', ''); },
        /** «192.168.1.50» -> «http://192.168.1.50:8766» */
        normalizeUrl: function (s) {
            s = String(s || '').replace(/\s+/g, '').replace(/^https?:\/\//i, '').replace(/\/.*$/, '');
            if (!s) return '';
            return 'http://' + (/:\d+$/.test(s) ? s : s.replace(/:$/, '') + ':' + PORT);
        },
        setServer: function (url) {
            if (url) App.store.set('ai_server', url); else App.store.del('ai_server');
            App.ai.watch(true);
            emit();
        },
        check: function (url) { return App.luna('aiCheck', { server: url }); },

        listen: function (fn) { listeners.push(fn); return function () { listeners = listeners.filter(function (x) { return x !== fn; }); }; },
        jobs: function () { return jobs; },
        job: function (id) { for (var i = 0; i < jobs.length; i++) if (jobs[i].id === id) return jobs[i]; return null; },
        /** Улучшение заказано, но фильм ещё сохраняется. */
        waitsSave: function (id) { var d = App.saved.downloads()[id]; return !!(afterSave[id] && d && !d.error); },

        /** Ход работы словами. */
        text: function (j) {
            if (j.stage === 'error') return 'не удалось улучшить: ' + j.error;
            if (offline) return 'домашний сервер не отвечает — попробуем ещё раз сами';
            switch (j.stage) {
                case 'uploading': return 'отправляется на сервер: кадр ' + j.done + ' из ' + j.total;
                case 'queued': return 'в очереди на сервере' + (j.position ? ', впереди: ' + j.position : '') + minutes(j.etaSec);
                case 'processing': return 'улучшается: кадр ' + j.done + ' из ' + j.total + minutes(j.etaSec);
                case 'downloading': return 'готово, переносим на телевизор: кадр ' + j.done + ' из ' + j.total;
                default: return 'ждёт отправки на сервер';
            }
        },
        /** Можно ли уже выключать телевизор: все кадры на сервере. */
        onServer: function (j) { return !offline && (j.stage === 'queued' || j.stage === 'processing'); },

        /** Следить за ходом работы, пока она есть. */
        watch: function (restart) {
            if (watching && !restart) return;
            if (watching) watching.cancel();
            clearTimeout(retryTimer);
            watching = false;
            if (!App.ai.server()) return;
            rev = null;
            var my = watching = App.lunaSubscribe('aiWatch', params({ token: String(Date.now()) + Math.random() }), function (p) {
                if (watching === my) onProgress(p);
            });
            my.promise.then(function () {
                if (watching === my) watching = false;
            }, function (e) {
                if (watching !== my) return;
                watching = false;
                // службу могла выгрузить система: подключаемся снова
                if (e.message !== 'NO_BRIDGE') retryTimer = setTimeout(App.ai.watch, 30000);
            });
        },

        /** Заказать улучшение сохранённого фильма (или повторить после ошибки). */
        start: function (id) {
            delete afterSave[id];
            return App.luna('aiStart', params({ id: id })).then(function (r) {
                if (r.ready) return App.saved.reload();
                App.ai.watch();
            }).catch(function (e) {
                App.toast(e.message === 'NO_BRIDGE' ? 'Улучшение работает только на телевизоре' : e.message, 6000);
            });
        },
        /** Заказать улучшение из просмотра: несохранённый фильм сначала сохраняется. */
        request: function (id, detail) {
            if (App.saved.get(id)) { App.ai.start(id); return; }
            afterSave[id] = true;
            var d = App.saved.downloads()[id];
            if (d && !d.error) return; // уже сохраняется
            if (detail) App.saved.download(detail);
        },
        /** Вызывается, когда фильм сохранился. */
        saved: function (id) { if (afterSave[id]) App.ai.start(id); },
        /** Сохранение отменено или не удалось: улучшать нечего. */
        forget: function (id) { delete afterSave[id]; },

        cancel: function (id) {
            jobs = jobs.filter(function (j) { return j.id !== id; });
            emit();
            return App.luna('aiCancel', { id: id }).catch(function (e) { App.toast(e.message, 5000); });
        },
        /** Удалить улучшенную версию, оригинал остаётся. */
        remove: function (id) {
            return App.luna('aiRemove', { id: id }).then(function () {
                App.store.del('aiorig_' + id);
                return App.saved.reload();
            }, function (e) { App.toast(e.message || 'Не удалось удалить', 5000); });
        },

        /** Какую версию показывать: по умолчанию улучшенную, выбор запоминается для фильма. */
        prefersOriginal: function (id) { return !!App.store.get('aiorig_' + id, false); },
        setPrefersOriginal: function (id, on) { if (on) App.store.set('aiorig_' + id, true); else App.store.del('aiorig_' + id); }
    };
})();
