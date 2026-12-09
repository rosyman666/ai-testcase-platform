#!/usr/bin/env bash
# =============================================================================
# 一键启动：建库 → 启动后端（Flyway 自动建表）→ 等健康检查 → 打印访问入口
#
# 用法：
#   scripts/init-demo.sh              # 建库 + 启动后端（前台，Ctrl-C 退出）
#   scripts/init-demo.sh --no-start   # 只做建库与前置检查，不启动
#
# demo 数据的位置与开关：
#   backend/src/main/resources/db/demo/*.sql  +  application-demo.yml
#   两者同时存在时，脚本会自动带上 demo profile，让 Flyway 把 demo 数据一起迁进去。
#   只存在其中之一时不带——半套配置比不带更危险：迁移脚本找不到、或 profile 空转，
#   都会让"数据没进来"变成静默结果。
#   不带 demo 也能登录能跑全链路（业务迁移自带默认账号与字典），只是看板全 0。
# =============================================================================
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/_lib.sh"

NO_START=0
for arg in "$@"; do
    case "$arg" in
        --no-start) NO_START=1 ;;
        -h|--help) awk 'NR>1 && /^#/ { sub(/^# ?/, ""); print; next } NR>1 { exit }' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) die "未知参数：$arg（可用：--no-start / --help）" ;;
    esac
done

need_cmd mysql "安装 MySQL 客户端，或把它的 bin 目录加入 PATH"
need_cmd curl "健康检查需要 curl"
load_env
db_defaults
require_safe_db_name
require_db_password
check_mysql_reachable

info "目标库：$DB_USERNAME@$DB_HOST:$DB_PORT/$DB_NAME"
create_db_if_absent

# ---------------------------------------------------------------- demo 数据开关
PROFILES="dev"
DEMO_SQL_DIR="$ROOT_DIR/backend/src/main/resources/db/demo"
DEMO_YML="$ROOT_DIR/backend/src/main/resources/application-demo.yml"
if compgen -G "$DEMO_SQL_DIR/*.sql" >/dev/null 2>&1 && [[ -f "$DEMO_YML" ]]; then
    PROFILES="dev,demo"
    info "检测到 demo 数据（db/demo/*.sql + application-demo.yml），将一并迁移"
else
    info "未检测到完整的 demo 数据配置，按空库启动（仅建表）"
fi

if (( NO_START == 1 )); then
    printf '\n'
    ok "库已就绪（空表）。启动后端时 Flyway 会自动建表："
    printf '    %s\n' "cd backend && mvn spring-boot:run"
    exit 0
fi

# ---------------------------------------------------------------- 端口占用
# 用 APP_PORT 而不是 SERVER_PORT：pom 给 `mvn spring-boot:run` 锁了
# -Dserver.port=${app.port}，系统属性优先级高于环境变量，SERVER_PORT 在 run 入口下不生效。
PORT="${APP_PORT:-8080}"
if (echo > "/dev/tcp/127.0.0.1/$PORT") >/dev/null 2>&1; then
    die "端口 $PORT 已被占用：请先停掉占用进程，或用 APP_PORT=18080 scripts/init-demo.sh 换端口"
fi

need_cmd mvn "安装 Maven 3.9+，或把它的 bin 目录加入 PATH"

printf '\n'
info "启动后端（profile=$PROFILES，端口=$PORT）——Ctrl-C 停止"
printf '\n'

# 子进程必须能收到 Ctrl-C：trap 里显式转给 mvn，否则脚本退出、后端变成孤儿进程
( cd "$ROOT_DIR/backend" && exec env SPRING_PROFILES_ACTIVE="$PROFILES" mvn spring-boot:run -Dapp.port="$PORT" ) &
BACKEND_PID=$!
cleanup() {
    if kill -0 "$BACKEND_PID" 2>/dev/null; then
        kill "$BACKEND_PID" 2>/dev/null || true
        wait "$BACKEND_PID" 2>/dev/null || true
    fi
}
trap 'cleanup; exit 130' INT TERM

if wait_for_health "$PORT"; then
    printf '\n'
    ok "后端已启动"
    printf '    %s\n' "接口文档： http://127.0.0.1:${PORT}/swagger-ui.html"
    printf '    %s\n' "健康检查： http://127.0.0.1:${PORT}/actuator/health"
    printf '    %s\n' "默认账号： admin / admin123"
    printf '\n'
    info "前端（另开一个终端）："
    printf '    %s\n' "cd frontend && npm install && npm run dev"
    printf '\n'
else
    warn "后端可能仍在启动中，请查看上面的日志；按 Ctrl-C 停止"
fi

wait "$BACKEND_PID"
