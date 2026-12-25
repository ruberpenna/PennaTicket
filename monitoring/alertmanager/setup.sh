#!/usr/bin/env bash
# 경보 메일 설정 (모니터링 서버에서 한 번만 실행). 다시 실행하면 새 값으로 바꾼다.
#   bash alertmanager/setup.sh
# 만드는 파일 (둘 다 git 제외, Alertmanager 컨테이너만 읽을 수 있음)
#   alertmanager.yml     받을 메일 주소가 들어간 설정
#   gmail_app_password   Gmail 앱 비밀번호
set -euo pipefail
cd "$(dirname "$0")"

CONTAINER_USER=65534 # 컨테이너 안의 실행 계정(nobody)

read -r -p "경보를 받을 Gmail 주소: " email
if [[ ! "$email" =~ ^[A-Za-z0-9._+-]+@[A-Za-z0-9.-]+$ ]]; then
  echo "메일 주소 형식이 아닙니다." >&2
  exit 1
fi

read -r -s -p "Gmail 앱 비밀번호 16자리 (화면에 보이지 않음): " password
echo
password="${password//[[:space:]]/}" # 구글은 4자리씩 띄어서 보여 준다
if [[ ! "$password" =~ ^[a-z]{16}$ ]]; then
  echo "앱 비밀번호는 영문 소문자 16자리입니다. 구글 계정 비밀번호가 아닙니다." >&2
  exit 1
fi

tmp=$(mktemp) # 나만 읽을 수 있는(600) 임시 파일
trap 'rm -f "$tmp"' EXIT

save() { sudo install -m 400 -o "$CONTAINER_USER" "$tmp" "$1"; }

sed "s/ALERT_EMAIL/$email/g" alertmanager.example.yml > "$tmp"
save alertmanager.yml
printf '%s' "$password" > "$tmp"
save gmail_app_password
echo "저장했습니다."
