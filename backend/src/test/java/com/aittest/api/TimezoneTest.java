package com.aittest.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.aittest.auth.domain.AppUser;
import com.aittest.auth.mapper.AppUserMapper;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.TimeZone;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

/**
 * 时区回归测试（T13 ⑤，MySQL-only）。
 *
 * <p><b>为什么连真库</b>：本类要验的是"应用实际连接的会话时区被钉在 UTC"以及
 * "JVM 默认时区漂移时 MP 审计字段仍是 UTC"。H2 既不支持 {@code @@session.time_zone}、
 * {@code UTC_TIMESTAMP(3)}，其 {@code FOR UPDATE SKIP LOCKED} 语义也与 MySQL 不同，
 * 用 H2 测出来的绿是假绿（见 §11.1 D-18、T13 ⑥）。所以本类<b>绝不切 H2</b>。</p>
 *
 * <p><b>两条缺一不可</b>（T13 ⑤）：
 * <ul>
 *   <li>(I) DB 侧：会话是否钉在 UTC——从容器里枚举所有 {@link DataSource} bean 逐条取裸连接断言；</li>
 *   <li>(II) JVM 侧：把 JVM 默认时区临时切到 Asia/Shanghai，做一次 MP insert，查回
 *       {@code created_at} 仍接近 UTC——抓的是"有人把审计填充的无 Zone now() 换回去"。</li>
 * </ul>
 * 只做 (I) 则 JVM 时钟无人看管；只做 (II) 则会话侧无人看管。早期版本只断言表里的
 * {@code created_at}，那恰好是唯一不受会话影响的一条路径，会话漂 +8 照样绿（§3.2.1.1）。</p>
 *
 * <p><b>为什么不用 JdbcTemplate</b>：枚举 DataSource 后要逐条 getConnection，若用容器里
 * 同一个池的 JdbcTemplate 做断言，池已被自己的断言占满，再取连接会卡到 connectionTimeout
 * 后抛 {@code SQLTransientConnectionException}，测试会以一个与时区无关的异常红掉。</p>
 *
 * <p><b>运行方式</b>（未设置环境变量则整类跳过，并打 WARN 说明原因，CI 不会因缺库失败）：
 * <pre>{@code
 * IT_DB_PASSWORD=your_password mvn test -Dtest=TimezoneTest
 * }</pre>
 *
 * @author 寇豆码
 */
@Tag("mysql")
@SpringBootTest(properties = {
        // 覆盖 .env 里的 openai-compatible：测试一律 mock，绝不碰外网/API Key
        "ai.provider=mock",
        "ai.api-key=",
        // 真库已由 dev profile 建好表，测试不重建
        "spring.flyway.enabled=false"
})
@ActiveProfiles("test")
@EnabledIf("com.aittest.api.TimezoneTest#mysqlAvailable")
class TimezoneTest {

    private static final Logger log = LoggerFactory.getLogger(TimezoneTest.class);

    /** 环境变量开关：提供密码即视为"允许连真库跑时区回归"。 */
    private static final String DB_PASSWORD_ENV = "IT_DB_PASSWORD";

    /** 会话时区与 UTC 时钟允许的最大偏差（秒）。 */
    private static final long MAX_SKEW_SECONDS = 2L;

    /**
     * 条件方法：环境变量缺失时打 WARN 说明跳过原因，避免"静默 skip 让绿变成没跑过"。
     * 必须是 static 且返回 boolean，由 JUnit 在决定是否加载类之前调用。
     */
    static boolean mysqlAvailable() {
        String pwd = System.getenv(DB_PASSWORD_ENV);
        if (pwd == null || pwd.isBlank()) {
            log.warn("未检测到 {}，跳过时区回归（MySQL-only，T13 ⑤）："
                    + "设 IT_DB_PASSWORD=<本机MySQL密码> 后重跑即可覆盖 DB 侧与 JVM 侧", DB_PASSWORD_ENV);
            return false;
        }
        return true;
    }

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private AppUserMapper appUserMapper;

    @Test
    @DisplayName("DB 侧：枚举所有 DataSource bean，逐条裸连接断言会话时区钉在 UTC")
    void everyDataSourceSessionIsPinnedToUtc() {
        var beans = applicationContext.getBeansOfType(DataSource.class);
        // 即使当前只有一个 bean 也必须校验；不允许"没有 bean 也算通过"的空集绿
        assertThat(beans).as("容器中至少要有一个 DataSource bean").isNotEmpty();

        int checked = 0;
        for (var entry : beans.entrySet()) {
            String beanName = entry.getKey();
            DataSource ds = entry.getValue();
            // 逐条取裸连接；try-with-resources 保证归还，不占满池
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement()) {
                try (ResultSet rs = stmt.executeQuery(
                        "SELECT @@session.time_zone, CURRENT_TIMESTAMP(3), UTC_TIMESTAMP(3)")) {
                    assertThat(rs.next()).as("%s 查询应返回一行", beanName).isTrue();
                    String sessionTz = rs.getString(1);
                    Instant currentTs = rs.getTimestamp(2).toInstant();
                    Instant utcTs = rs.getTimestamp(3).toInstant();
                    long skewSeconds = Math.abs(currentTs.getEpochSecond() - utcTs.getEpochSecond());

                    log.warn("[TZ-IT][DB 侧] bean={} session.time_zone={} skew={}s",
                            beanName, sessionTz, skewSeconds);
                    // 会话时钟被强制钉在 UTC 时 MySQL 报 "+00:00"（不是 "UTC"/"SYSTEM"）
                    assertThat(sessionTz).as("%s 的会话时区必须钉在 +00:00", beanName)
                            .isEqualTo("+00:00");
                    assertThat(skewSeconds).as("%s 的 CURRENT_TIMESTAMP 与 UTC_TIMESTAMP 偏差", beanName)
                            .isLessThan(MAX_SKEW_SECONDS);
                    checked++;
                }
            } catch (SQLException e) {
                throw new AssertionError("DataSource bean=" + beanName + " 取连接/查询失败", e);
            }
        }
        // N 以实际 acquire 到的条数为准，不硬编码；但要确保真的逐条查过
        assertThat(checked).as("至少校验到一条实际取到的连接").isPositive();
        log.warn("[TZ-IT][DB 侧] 已完成 {} 个 DataSource bean 的会话时区校验", checked);
    }

    @Test
    @DisplayName("JVM 侧：默认时区切到 Asia/Shanghai 后 MP insert 的 created_at 仍是 UTC")
    void auditTimestampStaysUtcWhenJvmZoneDrifts() {
        TimeZone original = TimeZone.getDefault();
        AppUser probe = new AppUser();
        String username = "tz-it-" + UUID.randomUUID().toString().substring(0, 8);
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
            probe.setUsername(username);
            probe.setPasswordHash("tz-it-probe");
            probe.setDisplayName("时区回归探针");
            probe.setEnabled(true);
            // MP insert → AuditMetaObjectHandler 用注入 Clock(systemUTC) 填 createdAt；
            // 若有人换成无 Zone 的 now()，此刻会取 Asia/Shanghai，下面断言立刻红 8 小时
            appUserMapper.insert(probe);
            assertThat(probe.getCreatedAt()).as("MP 应由审计填充器写入 createdAt").isNotNull();
            assertThat(probe.getId()).as("MP 应回填雪花主键").isNotNull();

            DataSource ds = applicationContext.getBean(DataSource.class);
            Instant utcNow = Instant.now();
            try (Connection conn = ds.getConnection();
                 Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(
                         "SELECT created_at, UTC_TIMESTAMP(3) FROM app_user WHERE id = " + probe.getId())) {
                assertThat(rs.next()).as("刚插入的探针行应可查回").isTrue();
                Instant createdAt = rs.getTimestamp(1).toInstant();
                Instant utcTs = rs.getTimestamp(2).toInstant();
                long skewSeconds = Math.abs(createdAt.getEpochSecond() - utcTs.getEpochSecond());
                log.warn("[TZ-IT][JVM 侧] JVM默认时区={} createdAt={} utcTs={} skew={}s",
                        TimeZone.getDefault().getID(), createdAt, utcTs, skewSeconds);
                assertThat(skewSeconds).as("审计 created_at 必须与 UTC 时钟一致（不受 JVM 默认时区影响）")
                        .isLessThan(MAX_SKEW_SECONDS);
                // 双重确认：与测试自身的 UTC 时刻也应接近，防止 UTC_TIMESTAMP 本身被改写
                assertThat(Math.abs(createdAt.getEpochSecond() - utcNow.getEpochSecond()))
                        .as("created_at 与测试 UTC 时刻的偏差").isLessThan(MAX_SKEW_SECONDS + 3L);
            } catch (SQLException e) {
                throw new AssertionError("JVM 侧回查探针行失败", e);
            }
        } finally {
            TimeZone.setDefault(original);
            // 只删自己造的探针行，不触碰任何真实数据
            if (probe.getId() != null) {
                appUserMapper.deleteById(probe.getId());
            }
        }
    }
}
