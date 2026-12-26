#!/bin/bash
# Диафильмы — установка домашнего помощника на Linux-сервер (Debian, Ubuntu, Mint и т.п.).
# Запускать от обычного пользователя, без sudo:
#
#   curl -fsSL https://i1yanov.github.io/fp/dia-server/install.sh | bash
#   curl -fsSL https://i1yanov.github.io/fp/dia-server/install.sh | bash -s -- 8766     (другой порт)
#
# Из скачанной папки репозитория: bash dia-server/install.sh [порт]
# Повторный запуск обновляет программу; фильмы в папке data не трогаются.
set -e

PORT="${1:-8766}"
NAME="${DIAFILM_NAME:-diafilm-helper}"      # имя службы и папки; менять нужно только для пробной установки
BASE_URL="${DIAFILM_BASE_URL:-https://i1yanov.github.io/fp/dia-server}"
MODEL="realesr-animevideov3.pth"
MODEL_URL="https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/$MODEL"
MODEL_SHA="b8a8376811077954d82ca3fcf476f1ac3da3e8a68a4f4d71363008000a18b75d"
DIR="$HOME/$NAME"
UNIT="$HOME/.config/systemd/user/$NAME.service"

say() { printf '\n▶ %s\n' "$*"; }
die() { printf '\nОшибка: %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" != 0 ] || die "запустите без sudo, от обычного пользователя"
case "$PORT" in ''|*[!0-9]*) die "порт — число, например 8766" ;; esac
for c in python3 curl systemctl ionice sha256sum; do command -v $c >/dev/null || die "не найдена программа $c"; done
python3 -c 'import sys; sys.exit(sys.version_info < (3, 10))' || die "нужен Python 3.10 или новее"
export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
systemctl --user show-environment >/dev/null 2>&1 || die "службы пользователя недоступны. Войдите на сервер под этим пользователем (не через su) и повторите"

say "Файлы помощника: $DIR"
mkdir -p "$DIR" "$(dirname "$UNIT")"
SRC=""
if [ -n "${BASH_SOURCE[0]}" ] && [ -f "$(dirname "${BASH_SOURCE[0]}")/server.py" ]; then
  SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
fi
for f in server.py worker.py requirements.txt install.sh LICENSE-Real-ESRGAN.txt README.md API.md; do
  if [ -z "$SRC" ]; then
    if curl -fsSL "$BASE_URL/$f" -o "$DIR/$f.new"; then
      mv "$DIR/$f.new" "$DIR/$f"
    else
      # GitHub Pages может не отдавать .md; описания для работы не нужны, остальное обязательно
      case "$f" in *.md) echo "  $f не скачался, он есть в репозитории" ;; *) die "не скачался $f" ;; esac
    fi
  elif [ "$SRC" != "$(cd "$DIR" && pwd -P)" ]; then
    cp "$SRC/$f" "$DIR/$f"
  fi
done

cd "$DIR"
model_ok() { [ -f "$1" ] && echo "$MODEL_SHA  $1" | sha256sum -c --status; }
if ! model_ok "$MODEL"; then
  say "Модель Real-ESRGAN (2,4 МБ)"
  if [ -n "$SRC" ] && model_ok "$SRC/$MODEL"; then
    cp "$SRC/$MODEL" "$MODEL"
  else
    for u in "$BASE_URL/$MODEL" "$MODEL_URL"; do
      curl -fsSL "$u" -o "$MODEL.new" && model_ok "$MODEL.new" && mv "$MODEL.new" "$MODEL" && break
    done
  fi
  model_ok "$MODEL" || die "модель не скачалась или повреждена"
fi

check() { venv/bin/python -c 'import torch, cv2, numpy' 2>/dev/null; }
if ! check; then
  say "Библиотеки Python (скачается около 300 МБ, это несколько минут)"
  rm -rf venv
  python3 -m venv --without-pip venv
  curl -fsSL https://bootstrap.pypa.io/get-pip.py -o get-pip.py
  venv/bin/python get-pip.py -q
  rm -f get-pip.py
  # проверенные версии; если для этой системы их уже нет — самые новые
  venv/bin/python -m pip install -q --no-cache-dir -r requirements.txt ||
    venv/bin/python -m pip install -q --no-cache-dir --extra-index-url https://download.pytorch.org/whl/cpu torch numpy opencv-python-headless
  check || die "библиотеки Python не установились"
fi

say "Служба $NAME, порт $PORT"
cat > "$UNIT" <<EOF
[Unit]
Description=Диафильмы — домашний помощник для улучшения кадров

[Service]
ExecStart="$DIR/venv/bin/python" -u "$DIR/server.py" --port $PORT
Restart=always
RestartSec=5
# Сам помощник почти не занимает памяти; предел относится к обработке.
MemoryMax=1800M
MemorySwapMax=0
OOMPolicy=continue
NoNewPrivileges=yes

[Install]
WantedBy=default.target
EOF
systemctl --user daemon-reload
systemctl --user enable -q "$NAME"
systemctl --user restart "$NAME"
me="$(id -un)"
linger() { [ "$(loginctl show-user "$me" -p Linger --value 2>/dev/null)" = yes ]; }
linger || loginctl --no-ask-password enable-linger "$me" 2>/dev/null || true

ok=""
for _ in 1 2 3 4 5 6 7 8 9 10; do
  sleep 1
  curl -fs "http://127.0.0.1:$PORT/api/status" 2>/dev/null | grep -q 'Диафильмы' && ok=1 && break
done
[ -n "$ok" ] || die "помощник не отвечает. Журнал: journalctl --user -u $NAME -n 50"

say "Готово, помощник работает."
ip="$(ip -4 route get 1.1.1.1 2>/dev/null | sed -n 's/.* src \([0-9.]*\).*/\1/p')"
echo "  Адрес для телевизора:  http://${ip:-IP-сервера}:$PORT"
echo "  Проверка в браузере:   тот же адрес + /api/status"
linger || printf '\nЧтобы помощник сам запускался при включении сервера, выполните один раз:\n  sudo loginctl enable-linger %s\n' "$me"
if command -v ufw >/dev/null; then
  echo "  Если включён брандмауэр ufw и телевизор не видит помощника: sudo ufw allow from 192.168.0.0/16 to any port $PORT proto tcp"
fi
