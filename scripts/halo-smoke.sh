#!/usr/bin/env bash
# 真实 Halo 冒烟测试：直链编码绕过、受控下载、上传回滚与磁盘残留。
set -euo pipefail

BASE="${BASE:-http://127.0.0.1:8090}"
: "${WORK_DIR:?WORK_DIR is required}"
# Halo 密码正则仅允许 A-Za-z0-9!@#$%^&*.?（不允许连字符）
ADMIN_PASSWORD='SmokeTest2026!'
COOKIE=$(mktemp)
TMP_DIR=$(mktemp -d)
cleanup() { rm -rf "$COOKIE" "$TMP_DIR"; }
trap cleanup EXIT

HALO_CONSOLE="$BASE/apis/api.console.halo.run/v1alpha1"
CONSOLE_API="$BASE/apis/console.api.sharemanager.foliagepeer.cn/v1alpha1"
PUBLIC_API="$BASE/apis/api.sharemanager.foliagepeer.cn/v1alpha1"
UPLOAD_DIR="$WORK_DIR/attachments/upload"

fail() {
  echo "FAIL: $*" >&2
  local log
  log="$(dirname "$WORK_DIR")/halo.log"
  if [ -f "$log" ]; then
    echo "---- halo.log tail ----" >&2
    tail -200 "$log" >&2 || true
  fi
  exit 1
}

http_code() { curl -s -o /dev/null -w '%{http_code}' --max-time 20 "$@"; }

expect_code() {
  local want=$1; shift
  local got
  got=$(http_code "$@" || true)
  [ "$got" = "$want" ] || fail "期望 HTTP $want，实际 $got：$*"
}

# 插件启动后索引仍在重建的短暂窗口内放行类断言可能 403，允许重试。
expect_code_retry() {
  local want=$1 times=$2; shift 2
  local got=''
  for _ in $(seq 1 "$times"); do
    got=$(http_code "$@" || true)
    [ "$got" = "$want" ] && return 0
    sleep 0.5
  done
  fail "期望 HTTP $want，重试 ${times} 次后实际 $got：$*"
}

json_get() {
  python3 -c 'import json,sys
d = json.load(sys.stdin)
for key in sys.argv[1:]:
    d = d[int(key)] if key.isdigit() else d[key]
print(d)' "$@"
}

url_path() {
  python3 -c 'import sys,urllib.parse
print(urllib.parse.urlsplit(sys.argv[1].strip()).path)' "$1"
}

assert_gone() {
  local pattern=$1 deadline=$((SECONDS + 10))
  # 目录不存在时 find 无输出，原实现会误判为「文件已消失」而空跑通过
  [ -d "$UPLOAD_DIR" ] || fail "上传目录不存在：$UPLOAD_DIR（无法执行残留断言）"
  while (( SECONDS < deadline )); do
    if ! find "$UPLOAD_DIR" -name "$pattern" -print -quit 2>/dev/null | grep -q .; then
      return 0
    fi
    sleep 0.5
  done
  find "$UPLOAD_DIR" -name "$pattern" 2>/dev/null >&2 || true
  fail "10 秒后仍存在文件：$pattern"
}

echo '== 初始化与登录 =='
setup_code=$(curl -s -o "$TMP_DIR/setup.json" -w '%{http_code}' -X POST "$BASE/system/setup" \
  --data-urlencode 'username=admin' \
  --data-urlencode "password=$ADMIN_PASSWORD" \
  --data-urlencode 'email=smoke@example.com' \
  --data-urlencode 'siteTitle=Smoke' \
  --data-urlencode 'language=zh-CN' \
  --data-urlencode "externalUrl=$BASE" || true)
case "$setup_code" in
  200|204) ;;
  *) cat "$TMP_DIR/setup.json" >&2 || true; fail "系统初始化失败 HTTP $setup_code" ;;
esac

# Halo 2.27 登录密码需用登录页内嵌的 RSA 公钥（RSA/ECB/PKCS1Padding）加密后再 Base64；
# CSRF 使用 XOR 掩码令牌，必须取页面表单里的 _csrf 值
LOGIN_HTML=$(curl -sS -c "$COOKIE" "$BASE/login")
CSRF=$(printf '%s' "$LOGIN_HTML" \
  | grep -o 'name="_csrf" value="[^"]*"' | head -1 \
  | sed 's/.*value="//;s/"$//')
[ -n "$CSRF" ] || fail "登录页未包含 CSRF 令牌"
PUBKEY_B64=$(printf '%s' "$LOGIN_HTML" \
  | grep -o 'const publicKey = "[^"]*"' | head -1 \
  | sed 's/^const publicKey = "//;s/"$//' \
  | sed 's|\\/|/|g')
[ -n "$PUBKEY_B64" ] || fail "登录页未包含公钥"
printf '%s' "$PUBKEY_B64" | base64 -d > "$TMP_DIR/pub.der"
openssl pkey -pubin -inform DER -in "$TMP_DIR/pub.der" -out "$TMP_DIR/pub.pem" 2>/dev/null \
  || fail "公钥格式转换失败"
ENC_PASSWORD=$(printf '%s' "$ADMIN_PASSWORD" \
  | openssl pkeyutl -encrypt -pubin -inkey "$TMP_DIR/pub.pem" \
      -pkeyopt rsa_padding_mode:pkcs1 2>/dev/null | base64 -w0)
[ -n "$ENC_PASSWORD" ] || fail "登录密码加密失败"
LOGIN_CODE=$(curl -sS -o "$TMP_DIR/login.json" -D "$TMP_DIR/login.headers" \
  -w '%{http_code}' -b "$COOKIE" -c "$COOKIE" -X POST "$BASE/login" \
  --data-urlencode 'username=admin' \
  --data-urlencode "password=$ENC_PASSWORD" \
  --data-urlencode "_csrf=$CSRF")
LOGIN_LOCATION=$(grep -i '^location:' "$TMP_DIR/login.headers" | tr -d '\r' | head -1 || true)
CHECK_CODE=$(http_code -b "$COOKIE" \
  "$HALO_CONSOLE/plugins?page=0&size=1&sort=metadata.creationTimestamp,desc" || true)
if [ "$CHECK_CODE" != 200 ]; then
  echo "登录 POST: $LOGIN_CODE $LOGIN_LOCATION" >&2
  echo "插件列表: $CHECK_CODE" >&2
  head -c 500 "$TMP_DIR/login.json" >&2 || true
  echo >&2
  fail "登录后访问插件列表失败"
fi

echo '== 安装并启用插件 =='
JAR=$(ls dist/plugin-sharemanager-*.jar | head -1)
[ -f "$JAR" ] || fail "找不到插件 jar"
JAR_PLUGIN_NAME=$(unzip -p "$JAR" plugin.yaml \
  | awk '/^metadata:/{m=1} m && /^  name:/{print $2; exit}' | tr -d '"')
[ -n "$JAR_PLUGIN_NAME" ] || fail "无法从 plugin.yaml 读取 metadata.name"
INSTALL_JSON=$(curl -sS -b "$COOKIE" -X POST "$HALO_CONSOLE/plugins/install" -F "file=@$JAR")
PLUGIN_NAME=$(printf '%s' "$INSTALL_JSON" | json_get metadata name)
[ "$PLUGIN_NAME" = "$JAR_PLUGIN_NAME" ] \
  || fail "安装返回插件名 $PLUGIN_NAME 与 jar 内 $JAR_PLUGIN_NAME 不一致"
expect_code 200 -b "$COOKIE" -X PUT "$HALO_CONSOLE/plugins/$PLUGIN_NAME/plugin-state" \
  -H 'Content-Type: application/json' -d '{"enable":true,"async":false}'

phase=''
for _ in $(seq 1 60); do
  phase=$(curl -sS -b "$COOKIE" \
    "$HALO_CONSOLE/plugins?page=0&size=50&sort=metadata.creationTimestamp,desc" \
    | python3 -c 'import json,sys
name = sys.argv[1]
for item in json.load(sys.stdin).get("items", []):
    if item.get("metadata", {}).get("name") == name:
        print(item.get("status", {}).get("phase", ""))
        break' "$PLUGIN_NAME" 2>/dev/null || true)
  [ "$phase" = "STARTED" ] && break
  sleep 2
done
[ "$phase" = "STARTED" ] || fail "插件未启动，phase=$phase"

echo '== 配置存储策略 =='
POLICIES=$(curl -sS -b "$COOKIE" \
  "$BASE/apis/storage.halo.run/v1alpha1/policies?page=0&size=10&sort=metadata.creationTimestamp,desc")
POLICY=$(printf '%s' "$POLICIES" | json_get items 0 metadata name)
[ -n "$POLICY" ] || fail "未找到可用的存储策略"
expect_code 204 -b "$COOKIE" -X PUT "$CONSOLE_API/config" \
  -H 'Content-Type: application/json' \
  -d "{\"attachmentPolicyName\":\"$POLICY\"}"

echo '== 创建带提取码的分享并上传受保护文件 =='
printf '%s' 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==' \
  | base64 -d > "$TMP_DIR/tiny.png"
printf 'not an image' > "$TMP_DIR/fake.bin"

SHARE_JSON=$(curl -sS -b "$COOKIE" -X POST "$CONSOLE_API/sharelinks" \
  -H 'Content-Type: application/json' \
  -d '{"title":"冒烟分享","description":"smoke","passwordEnabled":true,"password":"Ab3k","expiresAt":null,"enabled":true}')
SHARE=$(printf '%s' "$SHARE_JSON" | json_get name)
SLUG=$(printf '%s' "$SHARE_JSON" | json_get slug)

curl -sS -b "$COOKIE" -X POST "$CONSOLE_API/sharelinks/$SHARE/upload" \
  -F "files=@$TMP_DIR/tiny.png;filename=答案.png" \
  -F 'paths=答案.png' -o /dev/null
DETAIL=$(curl -sS -b "$COOKIE" "$CONSOLE_API/sharelinks/$SHARE")
ITEM_COUNT=$(printf '%s' "$DETAIL" | json_get itemCount)
[ "$ITEM_COUNT" = 1 ] || fail "上传后 itemCount 应为 1，实际 $ITEM_COUNT"
ITEM_ID=$(printf '%s' "$DETAIL" | json_get items 0 id)
ATT_NAME=$(printf '%s' "$DETAIL" | json_get items 0 attachmentName)

ATT_JSON=$(curl -sS -b "$COOKIE" "$BASE/apis/storage.halo.run/v1alpha1/attachments/$ATT_NAME")
PERMALINK=$(printf '%s' "$ATT_JSON" | json_get status permalink)
PERMALINK=$(url_path "$PERMALINK")
REST="${PERMALINK#/upload/}"
[ "$REST" != "$PERMALINK" ] || fail "permalink 不以 /upload/ 开头：$PERMALINK"

echo '== 直链拦截：编码前缀必须 403 =='
expect_code 403 --path-as-is "$BASE$PERMALINK"
for p in "/%75pload/$REST" "/uploa%64/$REST" "/%75%70%6c%6f%61%64/$REST"; do
  expect_code 403 --path-as-is "$BASE$p"
done
for p in "/upload;x=1/$REST" "//upload/$REST"; do
  got=$(http_code --path-as-is "$BASE$p" || true)
  case "$got" in
    400|403|404) : ;;
    *) fail "异常路径应被拒绝，实际 $got：$p" ;;
  esac
done

echo '== 公开图片与非 upload 路径 =='
PUB_JSON=$(curl -sS -b "$COOKIE" -X POST "$HALO_CONSOLE/attachments/upload" \
  -F "file=@$TMP_DIR/tiny.png;filename=public.png" -F "policyName=$POLICY")
PUB_PERMALINK=$(printf '%s' "$PUB_JSON" | json_get status permalink)
PUB_PERMALINK=$(url_path "$PUB_PERMALINK")
expect_code_retry 200 20 --path-as-is "$BASE$PUB_PERMALINK"
expect_code_retry 200 20 --path-as-is "$BASE/%75pload/${PUB_PERMALINK#/upload/}"
expect_code 200 -b "$COOKIE" --path-as-is "$BASE$PERMALINK"
for p in /uploads/x /Upload/x /x/upload/x; do
  expect_code 404 --path-as-is "$BASE$p"
done

echo '== 提取码与受控下载 =='
expect_code 403 -X POST "$PUBLIC_API/verifications" \
  -H 'Content-Type: application/json' -d "{\"slug\":\"$SLUG\",\"password\":\"nope\"}"
TOKEN=$(curl -sS -X POST "$PUBLIC_API/verifications" \
  -H 'Content-Type: application/json' -d "{\"slug\":\"$SLUG\",\"password\":\"Ab3k\"}" \
  | json_get token)
[ -n "$TOKEN" ] || fail "未取得访问令牌"
DOWNLOAD_URL="$PUBLIC_API/sharelinks/$SLUG/download?itemId=$ITEM_ID&token=$TOKEN"
DOWNLOAD_CODE=$(curl -sS -o "$TMP_DIR/download.bin" -w '%{http_code}' \
  "$DOWNLOAD_URL" || true)
[ "$DOWNLOAD_CODE" = 200 ] || fail "受控下载期望 200，实际 $DOWNLOAD_CODE"
[ -s "$TMP_DIR/download.bin" ] || fail "受控下载响应体为空"
RANGE_CODE=$(curl -sS -D "$TMP_DIR/range.headers" -o /dev/null -w '%{http_code}' \
  -H 'Range: bytes=0-9' "$DOWNLOAD_URL" || true)
[ "$RANGE_CODE" = 206 ] || fail "Range 下载期望 206，实际 $RANGE_CODE"
grep -qi '^content-range:' "$TMP_DIR/range.headers" || fail "Range 响应缺少 Content-Range"

echo '== HEAD 受控下载：200 且不计入统计 =='
STATS_URL="$CONSOLE_API/sharelinks/$SHARE/stats"
STATS_BEFORE=0
# recordDownload 为异步落库：先等前序 GET + Range 的计数稳定为 2
for _ in $(seq 1 20); do
  STATS_BEFORE=$(curl -sS -b "$COOKIE" "$STATS_URL" | json_get downloadCount || echo 0)
  [ "$STATS_BEFORE" = 2 ] && break
  sleep 0.25
done
[ "$STATS_BEFORE" = 2 ] || fail "GET/Range 下载统计未稳定落库，downloadCount=$STATS_BEFORE"
HEAD_CODE=$(curl -sS -I -o /dev/null -w '%{http_code}' "$DOWNLOAD_URL")
[ "$HEAD_CODE" = 200 ] || fail "HEAD 单文件下载期望 200，实际 $HEAD_CODE"
sleep 1
STATS_AFTER=$(curl -sS -b "$COOKIE" "$STATS_URL" | json_get downloadCount || echo 0)
[ "$STATS_BEFORE" = "$STATS_AFTER" ] \
  || fail "HEAD 不应计入下载统计：$STATS_BEFORE → $STATS_AFTER"
ZIP_HEAD_CODE=$(curl -sS -I -o /dev/null -w '%{http_code}' \
  "$PUBLIC_API/sharelinks/$SLUG/download?token=$TOKEN")
[ "$ZIP_HEAD_CODE" = 405 ] || fail "HEAD ZIP 下载期望 405，实际 $ZIP_HEAD_CODE"

echo '== 缩略图 via-uri 最终仍被拦截 =='
ENC=$(python3 -c 'import sys,urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$PERMALINK")
VIA_CODE=$(curl -sS -L --max-redirs 5 --path-as-is -o /dev/null -w '%{http_code}' \
  "$BASE/apis/api.storage.halo.run/v1alpha1/thumbnails/-/via-uri?uri=$ENC&size=M" || true)
[ "$VIA_CODE" = 403 ] || fail "via-uri 最终期望 403，实际 $VIA_CODE"

echo '== 分享到期后编码直链仍 403 =='
expect_code 200 -b "$COOKIE" -X PUT "$CONSOLE_API/sharelinks/$SHARE" \
  -H 'Content-Type: application/json' \
  -d '{"title":"冒烟分享","description":null,"passwordEnabled":null,"expiresAt":"2000-01-01T00:00:00Z","enabled":true,"slug":null}'
expect_code 403 --path-as-is "$BASE/%75pload/$REST"

echo '== 上传失败回滚：无孤儿附件与磁盘残留 =='
S2_JSON=$(curl -sS -b "$COOKIE" -X POST "$CONSOLE_API/sharelinks" \
  -H 'Content-Type: application/json' \
  -d '{"title":"回滚测试","description":null,"passwordEnabled":false,"expiresAt":null,"enabled":true}')
S2=$(printf '%s' "$S2_JSON" | json_get name)
BATCH_CODE=$(curl -sS -o "$TMP_DIR/batch.json" -w '%{http_code}' -b "$COOKIE" \
  -X POST "$CONSOLE_API/sharelinks/$S2/upload" \
  -F "files=@$TMP_DIR/tiny.png;filename=batch-a.png" -F 'paths=batch-a.png' \
  -F "files=@$TMP_DIR/fake.bin;filename=batch-b.png;type=text/plain" -F 'paths=batch-b.png' \
  || true)
[ "$BATCH_CODE" = 415 ] || {
  cat "$TMP_DIR/batch.json" >&2 || true
  fail "批次上传期望 415，实际 $BATCH_CODE"
}
S2_DETAIL=$(curl -sS -b "$COOKIE" "$CONSOLE_API/sharelinks/$S2")
S2_COUNT=$(printf '%s' "$S2_DETAIL" | json_get itemCount)
[ "$S2_COUNT" = 0 ] || fail "批次失败后 itemCount 应为 0，实际 $S2_COUNT"
assert_gone '*-batch-a.png'

echo '== 上传后立即删除分享：磁盘无残留 =='
curl -sS -b "$COOKIE" -X POST "$CONSOLE_API/sharelinks/$S2/upload" \
  -F "files=@$TMP_DIR/tiny.png;filename=del.png" -F 'paths=del.png' -o /dev/null
find "$UPLOAD_DIR" -name '*-del.png' -print -quit | grep -q . \
  || fail "上传后未找到 del.png 落盘文件"
expect_code 204 -b "$COOKIE" -X DELETE "$CONSOLE_API/sharelinks/$S2"
assert_gone '*-del.png'

echo '== 客户端中断上传：无游离附件 =='
S3_JSON=$(curl -sS -b "$COOKIE" -X POST "$CONSOLE_API/sharelinks" \
  -H 'Content-Type: application/json' \
  -d '{"title":"中断测试","description":null,"passwordEnabled":false,"expiresAt":null,"enabled":true}')
S3=$(printf '%s' "$S3_JSON" | json_get name)

# 36MB 在回环上约几十毫秒传完：去掉限速后 --max-time 掐断的是服务端处理阶段
# （顺序 attachmentService.upload + tagAttachment），不是请求体传输。
make_abort_files() { # $1=文件数
  rm -f "$TMP_DIR"/abortprobe-* 2>/dev/null || true
  for i in $(seq 1 "$1"); do
    dd if=/dev/zero of="$TMP_DIR/abortprobe-$i.png" bs=1M count=3 2>/dev/null
  done
}
labeled_attachment_count() {
  curl -sS -b "$COOKIE" \
    "$BASE/apis/storage.halo.run/v1alpha1/attachments?page=0&size=200&sort=metadata.creationTimestamp,desc" \
    | python3 -c 'import json,sys
name = sys.argv[1]
items = json.load(sys.stdin).get("items", [])
print(sum(1 for i in items
          if (i.get("metadata", {}).get("labels") or {}).get(
              "sharemanager.foliagepeer.cn/share-attachment") == name))' "$S3" 2>/dev/null || echo 0
}
HALO_LOG="$(dirname "$WORK_DIR")/halo.log"
# 服务端可观测信号：doOnCancel 执行回滚时打 log.info。
# 要求 attachments>=1：排除 body 传输阶段被切断（0 附件）造成的空跑。
rollback_marker_count() {
  [ -f "$HALO_LOG" ] || { echo 0; return 0; }
  local n
  n=$(grep -cE "上传已取消，执行回滚: share=$S3 attachments=[1-9][0-9]*" \
    "$HALO_LOG" 2>/dev/null || true)
  echo "${n:-0}"
}
wait_for_rollback_marker() { # $1=超时秒
  local deadline=$((SECONDS + $1))
  while (( SECONDS < deadline )); do
    if [ "$(rollback_marker_count)" -gt 0 ]; then
      return 0
    fi
    sleep 0.2
  done
  return 1
}
run_interrupt_probe() { # $1=文件数 $2=max-time 秒
  make_abort_files "$1"
  local args=()
  for i in $(seq 1 "$1"); do
    args+=(-F "files=@$TMP_DIR/abortprobe-$i.png;filename=abortprobe-$i.png;type=image/png" \
           -F "paths=abortprobe-$i.png")
  done
  curl -sS -b "$COOKIE" -X POST "$CONSOLE_API/sharelinks/$S3/upload" "${args[@]}" \
    --max-time "$2" -o /dev/null || true
  if wait_for_rollback_marker 10; then
    echo "中断测试观测: files=$1 max-time=$2 服务端已记录取消回滚（附件数>0）"
    return 0
  fi
  echo "中断测试观测: files=$1 max-time=$2 未观测到服务端取消回滚信号" >&2
  return 1
}
if ! run_interrupt_probe 12 0.7; then
  echo "中断测试无效：服务端未记录取消回滚，重试 20 文件 / max-time 1.0" >&2
  run_interrupt_probe 20 1.0 \
    || fail "中断测试无效：两次均未进入服务端处理阶段（halo.log 无执行回滚记录，附件数>0）"
fi
LEFTOVER=1
for _ in $(seq 1 20); do
  LEFTOVER=$(labeled_attachment_count)
  [ "$LEFTOVER" = 0 ] && break
  sleep 0.5
done
[ "$LEFTOVER" = 0 ] || fail "中断上传后仍有 $LEFTOVER 个游离附件"
S3_DETAIL=$(curl -sS -b "$COOKIE" "$CONSOLE_API/sharelinks/$S3")
S3_COUNT=$(printf '%s' "$S3_DETAIL" | json_get itemCount)
[ "$S3_COUNT" = 0 ] || fail "中断上传后 itemCount 应为 0，实际 $S3_COUNT（若中断过早，调大文件数或缩短 max-time）"
abortprobe_record_count() {
  curl -sS -b "$COOKIE" \
    "$BASE/apis/storage.halo.run/v1alpha1/attachments?page=0&size=200&sort=metadata.creationTimestamp,desc" \
    | python3 -c 'import json,sys
items = json.load(sys.stdin).get("items", [])
print(sum(1 for i in items
          if "abortprobe" in ((i.get("spec") or {}).get("displayName") or "")
          or "abortprobe" in (i.get("metadata", {}).get("name") or "")))' 2>/dev/null || echo 0
}
RECORDS=1
for _ in $(seq 1 20); do
  RECORDS=$(abortprobe_record_count)
  [ "$RECORDS" = 0 ] && break
  sleep 0.5
done
[ "$RECORDS" = 0 ] || fail "中断上传后仍有 $RECORDS 个 abortprobe 附件记录"
[ -d "$UPLOAD_DIR" ] || fail "上传目录不存在：$UPLOAD_DIR"
RESIDUE_FILES=$(find "$UPLOAD_DIR" -name '*-abortprobe-*' 2>/dev/null | wc -l)
[ "$RESIDUE_FILES" = 0 ] || echo "WARN: 存储层取消路径残留 $RESIDUE_FILES 个无记录临时文件（Halo 存储层行为，插件层无法清理）"

echo '== 列表筛选、排序与 totalAll =='
LIST_PREFIX='smoke-list-'
LIST_TOTAL_BEFORE=$(curl -sS -b "$COOKIE" "$CONSOLE_API/sharelinks?page=1&size=1" | json_get total)
[ -n "$LIST_TOTAL_BEFORE" ] || fail "创建列表样本前无法读取分享总数"

create_list_sample() { # $1=后缀 $2=passwordEnabled $3=expiresAt JSON 字面量 $4=enabled
  local payload name
  payload="{\"title\":\"${LIST_PREFIX}$1\",\"description\":null,\"passwordEnabled\":$2,\"password\":\"Ab3k\",\"expiresAt\":$3,\"enabled\":$4}"
  name=$(curl -sS -b "$COOKIE" -X POST "$CONSOLE_API/sharelinks" \
    -H 'Content-Type: application/json' -d "$payload" | json_get name)
  [ -n "$name" ] || fail "创建列表样本失败：$1"
  sleep 0.05
  printf '%s' "$name"
}

list_json() {
  local status
  status=$(curl -sS -o "$TMP_DIR/list.json" -w '%{http_code}' -b "$COOKIE" \
    "$CONSOLE_API/sharelinks?$1" || true)
  if [ "$status" != "200" ]; then
    cat "$TMP_DIR/list.json" >&2 || true
    fail "列表请求期望 200，实际 $status：$1"
  fi
}

list_assert_counts() { # $1=query $2=期望 total $3=期望 totalAll
  list_json "$1"
  python3 - "$TMP_DIR/list.json" "$2" "$3" <<'PY' || fail "列表计数不符：$1（期望 total=$2 totalAll=$3）"
import json,sys
d=json.load(open(sys.argv[1]))
for key in ("items","total","page","size","totalAll"):
    if key not in d:
        print("missing key:", key, file=sys.stderr)
        raise SystemExit(1)
if str(d["total"]) != sys.argv[2] or str(d["totalAll"]) != sys.argv[3]:
    print("got total/totalAll:", d["total"], d["totalAll"], file=sys.stderr)
    raise SystemExit(1)
PY
}

list_assert_total_eq_total_all() {
  list_json "$1"
  python3 -c 'import json,sys
d = json.load(open(sys.argv[1]))
for key in ("items", "total", "page", "size", "totalAll"):
    if key not in d:
        print("missing key:", key, file=sys.stderr)
        raise SystemExit(1)
if d["total"] != d["totalAll"]:
    print("got total/totalAll:", d["total"], d["totalAll"], file=sys.stderr)
    raise SystemExit(1)' "$TMP_DIR/list.json" || fail "仅排序场景 total 应等于 totalAll：$1"
}

list_assert_names() { # $1=query $2=期望名称 CSV $3=sorted|ordered
  list_json "$1"
  python3 - "$TMP_DIR/list.json" "$2" "$3" <<'PY' || fail "列表名称/顺序不符：$1（期望=$2，模式=$3）"
import json,sys
d = json.load(open(sys.argv[1]))
got = [item["name"] for item in d.get("items", [])]
want = [item for item in sys.argv[2].split(",") if item]
if sys.argv[3] == "sorted":
    got = sorted(got)
    want = sorted(want)
if got != want:
    print("got:", got, file=sys.stderr)
    print("want:", want, file=sys.stderr)
    raise SystemExit(1)
PY
}

# 创建 6 个隔离样本：active/permanent、active+未来到期、disabled、enabled+过期、disabled+过期、permanent
L_ACTIVE_PWD=$(create_list_sample "active-pwd" true null true)
L_ACTIVE_NOPWD=$(create_list_sample "active-nopwd" false '"2099-01-01T00:00:00Z"' true)
L_DISABLED_NOPWD=$(create_list_sample "disabled-nopwd" false null false)
L_EXPIRED_PWD=$(create_list_sample "expired-pwd" true '"2000-01-01T00:00:00Z"' true)
L_DISABLED_EXPIRED_NOPWD=$(create_list_sample "disabled-expired-nopwd" false '"2001-01-01T00:00:00Z"' false)
L_PERMANENT_PWD=$(create_list_sample "permanent-pwd" true null true)
LIST_TOTAL_AFTER=$((LIST_TOTAL_BEFORE + 6))

# keyword 前缀只命中 6 个样本；totalAll 仍为系统全量分享数
list_assert_counts "page=1&size=100&keyword=${LIST_PREFIX}" 6 "$LIST_TOTAL_AFTER"

# 4 种 enabled × expired 交集
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&enabled=true&expired=false" \
  "$L_ACTIVE_PWD,$L_ACTIVE_NOPWD,$L_PERMANENT_PWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&enabled=false&expired=false" \
  "$L_DISABLED_NOPWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&enabled=true&expired=true" \
  "$L_EXPIRED_PWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&enabled=false&expired=true" \
  "$L_DISABLED_EXPIRED_NOPWD" sorted

# 单维度正交：enabled / expired 各自独立生效
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&enabled=false" \
  "$L_DISABLED_NOPWD,$L_DISABLED_EXPIRED_NOPWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&expired=true" \
  "$L_EXPIRED_PWD,$L_DISABLED_EXPIRED_NOPWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&enabled=true" \
  "$L_ACTIVE_PWD,$L_ACTIVE_NOPWD,$L_EXPIRED_PWD,$L_PERMANENT_PWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&expired=false" \
  "$L_ACTIVE_PWD,$L_ACTIVE_NOPWD,$L_DISABLED_NOPWD,$L_PERMANENT_PWD" sorted

# 提取码筛选与 enabled + expired + passwordEnabled 组合
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&passwordEnabled=true" \
  "$L_ACTIVE_PWD,$L_EXPIRED_PWD,$L_PERMANENT_PWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&passwordEnabled=false" \
  "$L_ACTIVE_NOPWD,$L_DISABLED_NOPWD,$L_DISABLED_EXPIRED_NOPWD" sorted
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&enabled=true&expired=false&passwordEnabled=true" \
  "$L_ACTIVE_PWD,$L_PERMANENT_PWD" sorted

# 排序：expiresAt,asc 永久项排最后，expiresAt,desc 永久项排最前；同级按创建时间倒序
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&sort=expiresAt,asc" \
  "$L_EXPIRED_PWD,$L_DISABLED_EXPIRED_NOPWD,$L_ACTIVE_NOPWD,$L_PERMANENT_PWD,$L_DISABLED_NOPWD,$L_ACTIVE_PWD" ordered
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&sort=expiresAt,desc" \
  "$L_PERMANENT_PWD,$L_DISABLED_NOPWD,$L_ACTIVE_PWD,$L_ACTIVE_NOPWD,$L_DISABLED_EXPIRED_NOPWD,$L_EXPIRED_PWD" ordered
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&sort=title,asc" \
  "$L_ACTIVE_NOPWD,$L_ACTIVE_PWD,$L_DISABLED_EXPIRED_NOPWD,$L_DISABLED_NOPWD,$L_EXPIRED_PWD,$L_PERMANENT_PWD" ordered
list_assert_names "page=1&size=100&keyword=${LIST_PREFIX}&sort=createdAt,asc" \
  "$L_ACTIVE_PWD,$L_ACTIVE_NOPWD,$L_DISABLED_NOPWD,$L_EXPIRED_PWD,$L_DISABLED_EXPIRED_NOPWD,$L_PERMANENT_PWD" ordered

# 仅 sort 不算筛选：total == totalAll
list_assert_total_eq_total_all "page=1&size=100&sort=title,asc"

# 空白参数等价默认请求；非空非法参数 400
list_json "page=1&size=20"
DEFAULT_LIST_JSON=$(cat "$TMP_DIR/list.json")
list_json "enabled=&expired=&passwordEnabled=&sort="
BLANK_LIST_JSON=$(cat "$TMP_DIR/list.json")
[ "$DEFAULT_LIST_JSON" = "$BLANK_LIST_JSON" ] \
  || fail "空白筛选/排序参数应与默认列表响应一致"
expect_code 400 -b "$COOKIE" "$CONSOLE_API/sharelinks?enabled=maybe"
expect_code 400 -b "$COOKIE" "$CONSOLE_API/sharelinks?expired=maybe"
expect_code 400 -b "$COOKIE" "$CONSOLE_API/sharelinks?passwordEnabled=maybe"
expect_code 400 -b "$COOKIE" "$CONSOLE_API/sharelinks?sort=bad,asc"

for sample in "$L_ACTIVE_PWD" "$L_ACTIVE_NOPWD" "$L_DISABLED_NOPWD" \
  "$L_EXPIRED_PWD" "$L_DISABLED_EXPIRED_NOPWD" "$L_PERMANENT_PWD"; do
  expect_code 204 -b "$COOKIE" -X DELETE "$CONSOLE_API/sharelinks/$sample"
done

echo 'SMOKE OK'
