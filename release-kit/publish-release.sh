#!/usr/bin/env bash
# 汇星桥一键发版：创建 android-vX.Y.Z 正式 Release 并上传 APK。
#
# App 的内置更新按以下规则识别新版本，脚本严格遵守并在最后自检：
#   - Tag 必须是 android-v<版本号>，例如 android-v0.3.43
#   - 附件名必须是 GGGateway-Android-v<版本号>.apk，且已上传完成、大小 > 0
#   - 必须是正式 Release（不能是 Draft 或 Pre-release）
#
# 用法：
#   export GH_TOKEN=ghp_xxx
#   export HXQ_REPOSITORY=yourname/GGGateway
#   ./publish-release.sh 0.3.43
#
# 可选：APK=路径 NOTES=说明 ./publish-release.sh 0.3.43

set -euo pipefail

VERSION="${1:-}"
APK="${APK:-}"
REPOSITORY="${HXQ_REPOSITORY:-}"
TOKEN="${GH_TOKEN:-${GITHUB_TOKEN:-}}"
NOTES="${NOTES:-}"
SEARCH_DIR="${SEARCH_DIR:-dist}"

fail() { printf '\033[31m✗ %s\033[0m\n' "$1" >&2; exit 1; }
info() { printf '%s\n' "$1"; }

[[ -n "$VERSION" ]] || fail "用法：./publish-release.sh <版本号>，例如 0.3.43"
[[ "$VERSION" =~ ^[0-9]+(\.[0-9]+)+$ ]] || fail "版本号格式不合法：$VERSION（应形如 0.3.43，不带 v）"
[[ -n "$REPOSITORY" ]] || fail "未指定仓库：请 export HXQ_REPOSITORY=用户名/仓库名"
[[ "$REPOSITORY" =~ ^[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+$ ]] || fail "仓库格式不合法：$REPOSITORY"
[[ -n "$TOKEN" ]] || fail "未找到 GitHub Token：请 export GH_TOKEN=ghp_xxx"

command -v curl >/dev/null 2>&1 || fail "缺少 curl"
command -v python3 >/dev/null 2>&1 || command -v python >/dev/null 2>&1 || fail "缺少 python（用于解析 JSON）"
PY=$(command -v python3 || command -v python)

TAG="android-v${VERSION}"
ASSET_NAME="GGGateway-Android-v${VERSION}.apk"

if [[ -z "$APK" ]]; then
    APK="${SEARCH_DIR}/${ASSET_NAME}"
    [[ -f "$APK" ]] || fail "找不到 APK：${APK}（可用 APK=路径 指定，或放到 ${SEARCH_DIR}/ 并命名为 ${ASSET_NAME}）"
fi
[[ -f "$APK" ]] || fail "APK 不存在：${APK}"
SIZE=$(wc -c < "$APK" | tr -d ' ')
[[ "$SIZE" -gt 0 ]] || fail "APK 大小为 0：${APK}"
if [[ "$(basename "$APK")" != "$ASSET_NAME" ]]; then
    printf '\033[33m提示：本地文件名为 %s，上传时会重命名为 %s（App 只认这个名字）。\033[0m\n' "$(basename "$APK")" "$ASSET_NAME"
fi

API="https://api.github.com"
CURL=(curl -sS -H "Authorization: Bearer ${TOKEN}" -H "Accept: application/vnd.github+json"
      -H "X-GitHub-Api-Version: 2022-11-28" -H "User-Agent: huixingqiao-publish/${VERSION}")

# 把 JSON 里的 message 字段取出来，用于报错
json_msg() { "$PY" -c 'import json,sys
try:
    d=json.load(sys.stdin)
    print(d.get("message") or d.get("error") or "")
except Exception:
    print("")'; }

json_get() { "$PY" -c 'import json,sys
d=json.load(sys.stdin)
cur=d
for k in sys.argv[1].split("."):
    if isinstance(cur,list):
        cur=cur[int(k)]
    else:
        cur=cur.get(k) if isinstance(cur,dict) else None
    if cur is None:
        break
print("" if cur is None else cur)' "$1"; }

info "→ 校验仓库 ${REPOSITORY} …"
REPO_JSON=$("${CURL[@]}" "${API}/repos/${REPOSITORY}") || fail "请求仓库信息失败"
if [[ "$(printf '%s' "$REPO_JSON" | json_get 'message')" != "" && "$(printf '%s' "$REPO_JSON" | json_get 'full_name')" == "" ]]; then
    fail "仓库不可访问：$(printf '%s' "$REPO_JSON" | json_msg)"
fi
DEFAULT_BRANCH=$(printf '%s' "$REPO_JSON" | json_get 'default_branch')
[[ -n "$DEFAULT_BRANCH" ]] || fail "仓库不可访问：$(printf '%s' "$REPO_JSON" | json_msg)"
if [[ "$(printf '%s' "$REPO_JSON" | json_get 'private')" == "True" ]]; then
    printf '\033[33m  注意：仓库是私有的，App 的更新检查会 404，请改为公开仓库。\033[0m\n'
fi
info "  ✓ 仓库存在（默认分支 ${DEFAULT_BRANCH}）"

info "→ 检查是否已存在 ${TAG} …"
EXISTING=$("${CURL[@]}" -o /dev/null -w '%{http_code}' "${API}/repos/${REPOSITORY}/releases/tags/${TAG}")
if [[ "$EXISTING" == "200" ]]; then
    fail "Release ${TAG} 已存在：https://github.com/${REPOSITORY}/releases/tag/${TAG}（请先删除或换版本号）"
fi

if [[ -z "$NOTES" ]]; then
    MB=$("$PY" -c "print(round(${SIZE}/1048576, 1))")
    NOTES="汇星桥 v${VERSION}

安装包：\`${ASSET_NAME}\`（${MB} MB）

独立包名共存版（`com.huixingqiao.app`）：可与旧 GG Gateway（`com.gggateway.app`）同时安装，数据独立，不会覆盖旧版。"
fi

info "→ 创建 Release ${TAG} …"
BODY=$("$PY" - "$TAG" "$VERSION" "$NOTES" "$DEFAULT_BRANCH" <<'PYEOF'
import json, sys
tag, version, notes, branch = sys.argv[1:5]
print(json.dumps({
    "tag_name": tag,
    "name": f"汇星桥 v{version}",
    "body": notes,
    "draft": False,
    "prerelease": False,
    "target_commitish": branch,
}, ensure_ascii=False))
PYEOF
)
RELEASE_JSON=$("${CURL[@]}" -X POST -H "Content-Type: application/json" -d "$BODY" "${API}/repos/${REPOSITORY}/releases") || fail "创建 Release 失败"
UPLOAD_URL=$(printf '%s' "$RELEASE_JSON" | json_get 'upload_url')
[[ -n "$UPLOAD_URL" ]] || fail "创建 Release 失败：$(printf '%s' "$RELEASE_JSON" | json_msg)"
UPLOAD_URL="${UPLOAD_URL%%\{*}"
info "  ✓ Release 已创建"

info "→ 上传 ${ASSET_NAME}（$(("$PY" -c "print(round(${SIZE}/1048576,1))")) MB）…"
UPLOAD_JSON=$("${CURL[@]}" -X POST -H "Content-Type: application/vnd.android.package-archive" \
    --data-binary "@${APK}" \
    "${UPLOAD_URL}?name=${ASSET_NAME}") || fail "上传失败（Release 已创建但缺 APK，可在网页补传，文件名必须是 ${ASSET_NAME}）"
if [[ "$(printf '%s' "$UPLOAD_JSON" | json_get 'name')" != "$ASSET_NAME" ]]; then
    fail "上传失败：$(printf '%s' "$UPLOAD_JSON" | json_msg)（可在网页补传，文件名必须是 ${ASSET_NAME}）"
fi
info "  ✓ 上传完成"

info "→ 自检（模拟 App 的更新检查）…"
RELEASES=$("${CURL[@]}" "${API}/repos/${REPOSITORY}/releases?per_page=30") || fail "自检失败：读取 Release 列表出错"
SELF_CHECK=$(HXQ_RELEASES_JSON="$RELEASES" "$PY" -c '
import json, os, sys
tag, asset = sys.argv[1], sys.argv[2]
data = json.loads(os.environ["HXQ_RELEASES_JSON"])
for rel in data if isinstance(data, list) else []:
    if rel.get("tag_name") != tag:
        continue
    if rel.get("draft") or rel.get("prerelease"):
        print("INVALID:Release 被标记为草稿或预发布，App 会忽略它")
        break
    for a in rel.get("assets", []):
        if a.get("name") == asset and a.get("state") == "uploaded" and (a.get("size") or 0) > 0:
            print("OK|%s|%s" % (a.get("browser_download_url", ""), a.get("size", 0)))
            break
    else:
        print("INVALID:附件 %s 不存在、未上传完成或大小为 0" % asset)
    break
else:
    print("INVALID:Release 列表里找不到刚创建的版本")
' "$TAG" "$ASSET_NAME")
case "$SELF_CHECK" in
    OK\|*)
        IFS='|' read -r _ DOWNLOAD_URL ASSET_SIZE <<< "$SELF_CHECK"
        ;;
    *)
        fail "自检失败：${SELF_CHECK#INVALID:}"
        ;;
esac

printf '\n\033[32m✓ 发版完成，App 的「检查更新」现在能发现这个版本。\033[0m\n'
info "  版本页面：https://github.com/${REPOSITORY}/releases/tag/${TAG}"
info "  APK 直链：${DOWNLOAD_URL}"
info "  附件大小：${ASSET_SIZE} 字节"
printf '\n在 App 里确认更新源为：%s\n' "$REPOSITORY"
