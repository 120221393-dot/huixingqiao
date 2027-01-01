#!/usr/bin/env bash
# 解密发布签名证书 vgateway.jks.enc -> vgateway.jks，并校验 SHA-256。
# 用法:
#   bash signing/unlock-signing.sh [输出路径，默认 ./signing/vgateway.jks]
# 口令来源:
#   交互输入（不回显）；或环境变量 HXQ_SIGNING_PASSPHRASE（适合脚本/CI）。
# 说明:
#   加密口令与 keystore 口令都不在仓库中，请向维护者索取。
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" && pwd)"
enc="$here/vgateway.jks.enc"
out="${1:-$here/vgateway.jks}"
expect="298ce4b8b16524264148d7b7f8d8c17fdaf4cd1f06655f4f7514ddc59c839ea8"

if [ ! -f "$enc" ]; then
  echo "ERROR: 找不到 $enc" >&2
  exit 1
fi

if [ -n "${HXQ_SIGNING_PASSPHRASE:-}" ]; then
  PASS="$HXQ_SIGNING_PASSPHRASE"
else
  read -r -s -p "Signing passphrase: " PASS
  echo
fi
if [ -z "$PASS" ]; then
  echo "ERROR: 口令为空" >&2
  exit 1
fi

mkdir -p "$(dirname "$out")"
if ! printf '%s\n' "$PASS" | openssl enc -d -aes-256-cbc -pbkdf2 -iter 600000 -md sha256 \
      -in "$enc" -out "$out" -pass stdin; then
  echo "ERROR: 解密失败（口令不对或文件损坏）" >&2
  rm -f "$out"
  exit 1
fi

got="$(sha256sum "$out" | awk '{print $1}')"
if [ "$got" != "$expect" ]; then
  echo "ERROR: 校验失败，SHA-256=$got" >&2
  rm -f "$out"
  exit 1
fi
echo "OK: $out"
echo "   SHA-256 = $got"

# Windows Git Bash 下把路径转换成 Java 可用的 Windows 形式
if command -v cygpath >/dev/null 2>&1; then
  keypath="$(cygpath -m "$out")"
else
  keypath="$out"
fi
cat <<EOF

接着在同一个 shell 里执行（口令向维护者索取，不要写进仓库/日志）:

  export ANDROID_KEYSTORE_PATH="$keypath"
  export ANDROID_KEY_ALIAS=vgateway
  export ANDROID_KEYSTORE_PASSWORD='<keystore password>'
  export ANDROID_KEY_PASSWORD='<keystore password>'

  cd Android && ./gradlew --offline :app:assembleRelease

用完可删除还原出的证书文件。
EOF
