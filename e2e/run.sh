#!/usr/bin/env bash
#
# Man10ItemBank の e2e 検証。
#
#   ./e2e/run.sh            前回のPaperダウンロードを再利用して実行
#   ./e2e/run.sh --clean    サーバーデータも消してまっさらから実行
#   ./e2e/run.sh --keep     終了後もコンテナを残す(ログを見たい時)
#
# 前提: docker / docker compose が使えること。初回は Paper のダウンロードで外部通信が発生する。
#       Man10MarketService のリポジトリが、このリポジトリの隣(../Man10MarketService)にあること。
#       別の場所にある場合は MARKET_SERVICE_DIR で指定する。
#
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
cd "$HERE"

MARKET_SERVICE_DIR="${MARKET_SERVICE_DIR:-$ROOT/../Man10MarketService}"

CLEAN=0
KEEP=0
for arg in "$@"; do
    case "$arg" in
        --clean) CLEAN=1 ;;
        --keep)  KEEP=1 ;;
        *) echo "不明な引数: $arg"; exit 2 ;;
    esac
done

COMPOSE="docker compose"
MYSQL="$COMPOSE exec -T mysql mysql -h127.0.0.1 --protocol=tcp -uroot -prootpw man10_market -N -B"
RCON="$COMPOSE exec -T paper rcon-cli"

PENDING_UUID="99999999-9999-9999-9999-999999999999"
COLLECT_UUID="88888888-8888-8888-8888-888888888888"
SCENARIOS=16

FAILURES=0

step() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ok()   { printf '  \033[32m[OK]\033[0m %s\n' "$*"; }
ng()   { printf '  \033[31m[NG]\033[0m %s\n' "$*"; FAILURES=$((FAILURES + 1)); }
info() { printf '       %s\n' "$*"; }

cleanup() {
    if [ "$KEEP" -eq 1 ]; then
        step "コンテナは残しています ( $COMPOSE -f $HERE/docker-compose.yml down -v で削除 )"
    else
        step "後片付け"
        $COMPOSE down -v --remove-orphans >/dev/null 2>&1
    fi
}
trap cleanup EXIT

# 期待する "Done (" の出現回数に達するまで待つ。
# 再起動後もログには前回分が残るため、回数で判定する。
wait_for_server() {
    local want="$1" timeout="${2:-420}" start=$SECONDS count
    while (( SECONDS - start < timeout )); do
        count=$($COMPOSE logs paper 2>/dev/null | grep -c 'Done (' || true)
        if [ "$count" -ge "$want" ]; then
            return 0
        fi
        if ! $COMPOSE ps --status running --format '{{.Service}}' 2>/dev/null | grep -qx paper; then
            ng "paperコンテナが停止しました"
            $COMPOSE logs --tail 40 paper
            return 1
        fi
        sleep 3
    done
    ng "サーバーが${timeout}秒以内に起動しませんでした"
    $COMPOSE logs --tail 40 paper
    return 1
}

paper_logs() { $COMPOSE logs paper 2>/dev/null; }

# ログに、指定した文字列が want 回以上出るまで待つ
wait_for_log() {
    local pattern="$1" want="${2:-1}" timeout="${3:-60}" start=$SECONDS
    while (( SECONDS - start < timeout )); do
        if [ "$(paper_logs | grep -c -- "$pattern" || true)" -ge "$want" ]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

expect_sql() {
    local what="$1" expected="$2" sql="$3" actual
    actual=$($MYSQL -e "$sql" 2>/dev/null | tr -d '[:space:]')
    if [ "$actual" = "$expected" ]; then
        ok "$what = $actual"
    else
        ng "$what : expected=$expected actual=${actual:-<空>}"
    fi
}

# 在庫操作のシナリオを実行し、全て通ったかを確かめる
run_scenarios() {
    local what="$1"

    rm -f data/mibtest-result.txt
    $RCON mibtest run >/dev/null 2>&1

    for _ in $(seq 1 120); do
        [ -f data/mibtest-result.txt ] && grep -q 'RESULT' data/mibtest-result.txt && break
        sleep 2
    done

    if [ -f data/mibtest-result.txt ] && grep -q "RESULT pass=$SCENARIOS fail=0" data/mibtest-result.txt; then
        ok "$what: $(grep 'RESULT' data/mibtest-result.txt)"
        return 0
    fi

    ng "$what: $(grep RESULT data/mibtest-result.txt 2>/dev/null || echo '結果なし')"
    grep '^FAIL' data/mibtest-result.txt 2>/dev/null | sed 's/^/       /'
    return 1
}

# プラグインからサービスへ到達できるようになるまで待つ
wait_for_ping() {
    local mark
    mark=$(paper_logs | grep -c 'PING ok' || true)

    for _ in $(seq 1 30); do
        $RCON mibtest ping >/dev/null 2>&1
        sleep 2
        if [ "$(paper_logs | grep -c 'PING ok' || true)" -gt "$mark" ]; then
            return 0
        fi
    done
    return 1
}

########################################
# 1. ビルド
########################################
step "プラグインとサービスをビルド"

if ! (cd "$ROOT" && ./gradlew build -q --console=plain); then
    ng "Man10ItemBank のビルドに失敗しました"
    exit 1
fi
# jar の名前は版で変わるので、build.gradle から読む(版を上げるたびに、ここを直さなくて済むように)
ITEMBANK_JAR="Man10ItemBank-$(sed -n "s/^version = '\(.*\)'/\1/p" "$ROOT/build.gradle").jar"
ok "$ITEMBANK_JAR"

if ! (cd "$ROOT" && ./gradlew -p e2e/mibtest build -q --console=plain); then
    ng "MibTest のビルドに失敗しました"
    exit 1
fi
ok "MibTest-1.0.jar (kotlin-stdlib同梱)"

if [ ! -f "$MARKET_SERVICE_DIR/Dockerfile" ]; then
    ng "Man10MarketService が見つかりません: $MARKET_SERVICE_DIR (MARKET_SERVICE_DIR で指定してください)"
    exit 1
fi

if ! docker build -q -t man10-market-service:e2e "$MARKET_SERVICE_DIR" >/dev/null; then
    ng "Man10MarketService のイメージをビルドできませんでした"
    exit 1
fi
ok "man10-market-service:e2e ($(cd "$MARKET_SERVICE_DIR" && git rev-parse --short HEAD 2>/dev/null || echo '?'))"

########################################
# 2. サーバーデータの準備
########################################
step "サーバーデータを準備"

$COMPOSE down -v --remove-orphans >/dev/null 2>&1

if [ "$CLEAN" -eq 1 ]; then
    rm -rf data
    info "data/ を削除しました(Paperを再ダウンロードします)"
fi

# プラグインとワールドは毎回まっさらにする(DBはコンテナごと作り直される)
rm -rf data/plugins data/world data/world_nether data/world_the_end data/logs
# 以前の版が libraries: で取得したものを消す(今の版が取得していないことを確かめるため)
rm -rf data/libraries/com/zaxxer
rm -f data/mibtest-result.txt
mkdir -p data/plugins/Man10ItemBank data/plugins/MibTest

cp "$ROOT/build/libs/$ITEMBANK_JAR" data/plugins/
cp "$ROOT/e2e/mibtest/build/libs/MibTest-1.0.jar" data/plugins/
cp plugin-config/Man10ItemBank-config.yml data/plugins/Man10ItemBank/config.yml
ok "plugins/ を配置"

########################################
# 3. 起動
########################################
step "コンテナ起動"

if ! $COMPOSE up -d; then
    ng "コンテナを起動できませんでした"
    exit 1
fi

wait_for_server 1 || exit 1
ok "サーバー起動完了"

########################################
# 4. 起動時の検証
########################################
step "起動処理の検証"

if wait_for_log 'Man10MarketService から価格を取得しています' 1 60; then
    ok "サービスに接続し、価格の取得を始めた"
else
    ng "サービスへの接続を確認できませんでした"
    $COMPOSE logs --tail 20 market
fi

LOGS=$(paper_logs)

if grep -q 'Disabling Man10ItemBank' <<<"$LOGS"; then
    ng "Man10ItemBank が無効化されています"
    grep -E 'Man10ItemBank|SEVERE' <<<"$LOGS" | tail -20
else
    ok "Man10ItemBank は無効化されていない"
fi

if grep -q 'NoClassDefFoundError\|ClassNotFoundException' <<<"$LOGS"; then
    ng "クラス未解決のエラーがあります"
    grep -E 'NoClassDefFoundError|ClassNotFoundException' <<<"$LOGS" | head -5
else
    ok "クラス未解決のエラーなし"
fi

# プラグインはDBに接続しないので、接続プールもドライバも要らない
if [ -d data/libraries/com/zaxxer ]; then
    ng "HikariCP が libraries: で取得されています(プラグインはDBに接続しないため不要)"
else
    ok "DB接続用のライブラリを取得していない"
fi

if grep -q 'に拒否されました' <<<"$LOGS"; then
    ng "API キーが拒否されています"
else
    ok "API キーが受け付けられている"
fi

########################################
# 5. 銘柄の反映
########################################
step "他の経路で登録された銘柄が、再起動なしで反映されるか"

$RCON mibtest seed >/dev/null 2>&1

if wait_for_log 'SEED inserted\|SEED already-present' 1 20; then
    ok "item_index へ登録した"
else
    ng "seed が完了しませんでした"
fi

# 別のゲームサーバーが銘柄を登録した場合と同じ。次の定期取得で読み込まれる
if wait_for_log 'ItemIndexを読み込みました (1件)' 1 15; then
    ok "再起動せずに銘柄を読み込んだ"
else
    ng "銘柄が読み込まれませんでした"
fi

########################################
# 6. 在庫操作のシナリオ
########################################
step "在庫操作の検証を実行"

if run_scenarios "在庫操作"; then
    echo
    sed 's/^/  /' data/mibtest-result.txt
    echo
fi

########################################
# 7. スループット (正常時)
########################################
step "正常時のスループット"

$RCON mibtest bench 300 >/dev/null 2>&1
wait_for_log 'BENCH count=300' 1 120

BENCH_OK=$(paper_logs | grep -m1 'BENCH count=300' || true)

if [ -n "$BENCH_OK" ]; then
    info "${BENCH_OK#*BENCH }"
    HEALTHY_RATE=$(sed -E 's/.*perSec=([0-9-]+).*/\1/' <<<"$BENCH_OK")
    # 想定は平常時 5〜10 req/s、集中時 30〜50 req/s
    if [ "${HEALTHY_RATE:-0}" -ge 50 ]; then
        ok "正常時は ${HEALTHY_RATE} 件/秒 (想定の集中時 50 req/s 以上)"
    else
        ng "正常時のスループットが低すぎます (${HEALTHY_RATE} 件/秒)"
    fi
    if grep -q 'BENCH count=300 ok=300' <<<"$BENCH_OK"; then
        ok "300件すべて成功した"
    else
        ng "失敗した操作があります: $BENCH_OK"
    fi
else
    ng "ベンチの結果が出ませんでした"
fi

########################################
# 8. 応答が無い間に送った操作
########################################
step "サービスが応答しない間に送った操作が、二重に実行されないか"

# 一時停止中も接続は確立するので、要求は送られるが応答が返らない(結果が分からない状態になる)
$COMPOSE pause market >/dev/null 2>&1

$RCON mibtest pending >/dev/null 2>&1

if wait_for_log '同じ requestId で再送します' 1 30; then
    ok "応答が無いことを検出し、再送に切り替えた"
else
    ng "再送に切り替わりませんでした"
fi

# paper_logs | grep -q は、一致した時点で grep が先に終わり、pipefail で失敗扱いになるので使わない
LOGS=$(paper_logs)

if grep -q 'PENDING done' <<<"$LOGS"; then
    ng "結果が分からないうちに、操作を確定させています"
else
    ok "結果が分かるまで、操作を確定させていない"
fi

$COMPOSE unpause market >/dev/null 2>&1

if wait_for_log 'PENDING done Updated(amount=7)' 1 60; then
    ok "サービスの再開後に、結果が確定した"
else
    ng "再開後も結果が確定しませんでした: $(paper_logs | grep 'PENDING done' | tail -1)"
fi

# 最初の要求と再送の両方がサービスに届いても、加算は1回だけであること
expect_sql "在庫は1回分だけ増えている" "7" \
    "SELECT COALESCE(SUM(amount), 0) FROM item_storage WHERE uuid='$PENDING_UUID'"
expect_sql "台帳の行も1件だけ" "1" \
    "SELECT COUNT(*) FROM storage_log WHERE target_uuid='$PENDING_UUID'"

if wait_for_ping; then
    ok "再開後、プラグインからサービスへ到達できる"
else
    ng "再開後もプラグインからサービスへ到達できませんでした"
fi

########################################
# 9. サービス停止中の挙動
########################################
step "サービス停止中の挙動"

$COMPOSE stop market >/dev/null 2>&1

$RCON mibtest run >/dev/null 2>&1
wait_for_log 'RESULT pass=' 2 120

OUTAGE_LOGS=$(paper_logs)

if grep -q 'Man10MarketService に接続できません' <<<"$OUTAGE_LOGS"; then
    ok "サービスに接続できないことを検出した"
else
    ng "接続できないことを示すログがありません"
fi

# 続けて失敗したら、1件ずつタイムアウトを待たずに即座に失敗させる
if grep -q '即座に失敗させます' <<<"$OUTAGE_LOGS"; then
    ok "連続失敗を検出して即時失敗へ切り替えた"
else
    ng "サーキットブレーカーが作動していません"
fi

if grep -q 'Man10MarketService から価格を取得できません' <<<"$OUTAGE_LOGS"; then
    ok "価格を取得できないことをログに出した"
else
    ng "価格を取得できないことを示すログがありません"
fi

if $COMPOSE ps --status running --format '{{.Service}}' 2>/dev/null | grep -qx paper; then
    ok "サービスが落ちていてもサーバーは動き続けている"
else
    ng "サービスの停止でサーバーが停止しました"
fi

$RCON mibtest bench 300 >/dev/null 2>&1
wait_for_log 'BENCH count=300' 2 120

OUTAGE_BENCH=$(paper_logs | grep 'BENCH count=300' | tail -1)

if [ -n "$OUTAGE_BENCH" ]; then
    info "${OUTAGE_BENCH#*BENCH }"
    OUTAGE_RATE=$(sed -E 's/.*perSec=([0-9-]+).*/\1/' <<<"$OUTAGE_BENCH")
    if [ "${OUTAGE_RATE:-0}" -ge 50 ]; then
        ok "停止中でも ${OUTAGE_RATE} 件/秒で失敗を返せている (詰まらない)"
    else
        ng "停止中の処理が遅く、操作が詰まります (${OUTAGE_RATE} 件/秒)"
    fi
    if grep -q 'ok=0 ' <<<"$OUTAGE_BENCH" && grep -q 'queue=0' <<<"$OUTAGE_BENCH"; then
        ok "全て失敗として返り、処理中の操作が残っていない"
    else
        ng "停止中のはずが成功した操作、または残っている操作があります: $OUTAGE_BENCH"
    fi
else
    ng "停止中のベンチ結果が出ませんでした"
fi

$COMPOSE start market >/dev/null 2>&1

if wait_for_ping; then
    ok "サービスの復帰をプラグイン側から確認した"
else
    ng "サービスの復帰後もプラグインから到達できませんでした"
fi

LOGS=$(paper_logs)

if grep -q 'Man10MarketService への接続が復帰しました' <<<"$LOGS"; then
    ok "復帰したことをログに出した"
else
    ng "復帰のログがありません"
fi

run_scenarios "サービス復帰後に全シナリオが再び通る"

########################################
# 10. 再起動と停止
########################################
step "再起動しても銘柄を読み込み直し、停止時に溜めた分を送るか"

# 自動回収の溜め置きに入れたまま止める。停止時に送られること
$RCON mibtest collect >/dev/null 2>&1
wait_for_log 'COLLECT added' 1 20

# 再起動は onDisable → onEnable の検証も兼ねる
$COMPOSE restart paper >/dev/null 2>&1
wait_for_server 2 || exit 1
ok "再起動完了"

expect_sql "停止時に、自動回収で溜めた分が倉庫に入った" "64" \
    "SELECT COALESCE(SUM(amount), 0) FROM item_storage WHERE uuid='$COLLECT_UUID'"

if wait_for_log 'ItemIndexを読み込みました (1件)' 2 60; then
    ok "再起動後に銘柄を読み込み直した"
else
    ng "再起動後に銘柄が読み込まれませんでした"
fi

run_scenarios "再起動後に全シナリオが通る"

$COMPOSE stop paper >/dev/null 2>&1

LOGS=$(paper_logs)

if grep -q '結果を確認できないまま停止します' <<<"$LOGS"; then
    ng "停止時に、結果を確認できない操作が残りました"
    grep '結果を確認できないまま停止します' <<<"$LOGS" | tail -3
else
    ok "結果を確認できない操作は残らなかった"
fi

if grep -q '確認できないまま停止します\|自動回収の未確認分' <<<"$LOGS"; then
    ng "停止時に、送れなかった自動回収があります"
else
    ok "送れなかった自動回収は無い"
fi

if grep -q '以内に完了しませんでした' <<<"$LOGS"; then
    ng "停止処理が時間内に終わりませんでした"
else
    ok "停止処理が時間内に終わった"
fi

########################################
# 11. まとめ
########################################
step "まとめ"

if [ "$FAILURES" -eq 0 ]; then
    printf '  \033[32m全ての検証を通過しました\033[0m\n'
    exit 0
else
    printf '  \033[31m%d件の検証に失敗しました\033[0m\n' "$FAILURES"
    exit 1
fi
