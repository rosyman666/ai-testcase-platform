#!/usr/bin/env bash
# =============================================================================
# scripts/ 公共函数库（被其它脚本 source，不单独执行）
#
# 三条约定：
#   ① 只在仓库根解析路径：脚本可能被从任意目录调用（`bash scripts/xxx.sh` 或 `./scripts/xxx.sh`），
#      所有相对路径一律以 ROOT_DIR 为基准，不依赖调用者的当前目录。
#   ② 已存在的环境变量优先于 .env：CI 或临时覆盖时不需要改文件。
#   ③ 密码不落到命令行参数：用 MYSQL_PWD 传给客户端，避免 `ps` 里能看到明文。
# =============================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export ROOT_DIR

# ---------------------------------------------------------------- 输出
_c() { printf '\033[%sm' "$1"; }
info() { printf '%s[信息]%s %s\n' "$(_c 36)" "$(_c 0)" "$1"; }
ok()   { printf '%s[完成]%s %s\n' "$(_c 32)" "$(_c 0)" "$1"; }
warn() { printf '%s[警告]%s %s\n' "$(_c 33)" "$(_c 0)" "$1" >&2; }
die()  { printf '%s[失败]%s %s\n' "$(_c 31)" "$(_c 0)" "$1" >&2; exit 1; }

# ---------------------------------------------------------------- 依赖检查
need_cmd() {
    command -v "$1" >/dev/null 2>&1 || die "缺少命令 $1：$2"
}

# ---------------------------------------------------------------- 配置
# 从仓库根 .env 读取本地配置；已设置的环境变量不覆盖（外部注入优先）。
load_env() {
    local file="$ROOT_DIR/.env"
    if [[ ! -f "$file" ]]; then
        warn "未找到 $file（本地开发配置），将只使用环境变量"
        return 0
    fi
    local line key value
    while IFS= read -r line || [[ -n "$line" ]]; do
        # 跳过注释与空行（.env 里允许 # 注释，与 Spring 的 [.properties] 解析一致）
        [[ "$line" =~ ^[[:space:]]*# ]] && continue
        [[ "$line" =~ ^[[:space:]]*$ ]] && continue
        key="${line%%=*}"
        value="${line#*=}"
        key="${key//[[:space:]]/}"
        [[ -z "$key" ]] && continue
        # 已存在则不覆盖
        if [[ -n "${!key:-}" ]]; then
            continue
        fi
        export "$key=$value"
    done < "$file"
}

# 统一补默认值（与 application.yml 的 ${ENV:默认} 保持同一口径）
db_defaults() {
    export DB_HOST="${DB_HOST:-127.0.0.1}"
    export DB_PORT="${DB_PORT:-3306}"
    export DB_NAME="${DB_NAME:-ai_testcase}"
    export DB_USERNAME="${DB_USERNAME:-root}"
}

# 库名只允许字母数字下划线：库名会被拼进 DROP/CREATE 语句，
# 不做白名单校验就等于把 .env 当 SQL 注入入口
require_safe_db_name() {
    [[ "$DB_NAME" =~ ^[A-Za-z0-9_]+$ ]] || die "DB_NAME 只能包含字母/数字/下划线，当前值：$DB_NAME"
}

require_db_password() {
    [[ -n "${DB_PASSWORD:-}" ]] || die "未配置 DB_PASSWORD：请在仓库根 .env 里写 DB_PASSWORD=... 或 export DB_PASSWORD=..."
}

# ---------------------------------------------------------------- MySQL
# 用 MYSQL_PWD 传密码：`mysql -p<密码>` 会让密码出现在进程列表里
mysql_cli() {
    MYSQL_PWD="${DB_PASSWORD:-}" mysql \
        --protocol=TCP \
        -h"$DB_HOST" -P"$DB_PORT" -u"$DB_USERNAME" \
        --default-character-set=utf8mb4 \
        --connect-timeout=10 \
        "$@"
}

# 连通性自检：连不上就早点报，别等 DROP 到一半
check_mysql_reachable() {
    mysql_cli -N -B -e "SELECT 1" >/dev/null 2>&1 \
        || die "连不上 MySQL（$DB_USERNAME@$DB_HOST:$DB_PORT）：请确认服务已启动、账号密码正确"
}

db_exists() {
    local found
    found="$(mysql_cli -N -B -e \
        "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME='$DB_NAME'")"
    [[ -n "$found" ]]
}

create_db_if_absent() {
    if db_exists; then
        info "库 $DB_NAME 已存在，跳过创建"
        return 0
    fi
    mysql_cli -e "CREATE DATABASE \`$DB_NAME\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci"
    ok "已创建库 $DB_NAME（utf8mb4 / utf8mb4_0900_ai_ci）"
}

# ---------------------------------------------------------------- 其它
# 健康检查：必须 --noproxy，否则会走本机代理拿到 502（本项目实测过这个坑）
#
# 端口从参数取，不读 SERVER_PORT：pom 里给 `mvn spring-boot:run` 锁了
# -Dserver.port=${app.port}，系统属性优先级高于环境变量，SERVER_PORT 在这个入口下是失效的
# （见 backend/pom.xml:177 的注释）。脚本统一用 APP_PORT 表达"我要跑在哪个端口"。
wait_for_health() {
    local port="${1:-${APP_PORT:-8080}}"
    local url="http://127.0.0.1:${port}/actuator/health"
    local waited=0
    local limit=90
    info "等待后端健康检查：$url（最多 ${limit}s）"
    while (( waited < limit )); do
        if curl -fsS --noproxy '*' --max-time 2 "$url" >/dev/null 2>&1; then
            ok "后端已就绪：http://127.0.0.1:${port}"
            return 0
        fi
        sleep 1
        waited=$((waited + 1))
    done
    warn "健康检查 ${limit}s 未通过，请查看上面的启动日志"
    return 1
}
