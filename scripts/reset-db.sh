#!/usr/bin/env bash
# =============================================================================
# 清空并重建数据库（**破坏性操作**）
#
# 做的事：DROP DATABASE → CREATE DATABASE（utf8mb4）
# 不做的事：不建表、不灌数据 —— 建表由 Flyway 在应用启动时完成，
#           demo 数据由 scripts/init-demo.sh 负责。这样"重置"与"初始化"各管一段，
#           重置脚本永远不需要知道表结构长什么样。
#
# 用法：
#   scripts/reset-db.sh                 # 交互确认（要求手输库名）
#   scripts/reset-db.sh --yes           # 跳过确认（CI / 演示前重置）
#   scripts/reset-db.sh --yes --purge-files   # 同时清掉 uploads/ 与 exports/
#
# 为什么要 --purge-files：doc_source.storage_path 指向 uploads/ 下的真实文件，
# 库被清空后这些文件就成了孤儿（库里查不到、磁盘上占着）。不清也只是垃圾，
# 不会让系统出错，所以默认不动、需要时显式开。
# =============================================================================
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/_lib.sh"

ASSUME_YES=0
PURGE_FILES=0

for arg in "$@"; do
    case "$arg" in
        --yes|-y) ASSUME_YES=1 ;;
        --purge-files) PURGE_FILES=1 ;;
        -h|--help) awk 'NR>1 && /^#/ { sub(/^# ?/, ""); print; next } NR>1 { exit }' "${BASH_SOURCE[0]}"; exit 0 ;;
        *) die "未知参数：$arg（可用：--yes / --purge-files / --help）" ;;
    esac
done

need_cmd mysql "安装 MySQL 客户端，或把它的 bin 目录加入 PATH"
load_env
db_defaults
require_safe_db_name
require_db_password
check_mysql_reachable

printf '\n'
warn "即将清空数据库：$DB_USERNAME@$DB_HOST:$DB_PORT/$DB_NAME"
warn "该库里的全部表、任务、用例、评审与台账都会被删除，且无法恢复。"
printf '\n'

if (( ASSUME_YES == 0 )); then
    read -r -p "确认请输入库名（$DB_NAME）后回车，其它任意输入将取消：" answer
    [[ "$answer" == "$DB_NAME" ]] || die "输入不匹配，已取消（数据库未改动）"
fi

info "删除库 $DB_NAME ..."
mysql_cli -e "DROP DATABASE IF EXISTS \`$DB_NAME\`"
ok "已删除"

mysql_cli -e "CREATE DATABASE \`$DB_NAME\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci"
ok "已重建空库 $DB_NAME（utf8mb4 / utf8mb4_0900_ai_ci）"

if (( PURGE_FILES == 1 )); then
    for dir in uploads exports; do
        target="$ROOT_DIR/$dir"
        if [[ -d "$target" ]]; then
            # 只删目录内容，保留目录本身：应用的 StorageProperties 会自己 mkdir，
            # 但留着目录可以让"目录存在但为空"与"目录不存在"两种情况都不影响启动
            find "$target" -mindepth 1 -maxdepth 1 -exec rm -rf {} +
            ok "已清空 $dir/"
        fi
    done
fi

printf '\n'
info "下一步（任选其一）："
printf '    %s\n' "① 灌 demo 数据并启动： scripts/init-demo.sh"
printf '    %s\n' "② 只启动空库（启动时自动建表）： cd backend && mvn spring-boot:run"
ok "重置完成"
