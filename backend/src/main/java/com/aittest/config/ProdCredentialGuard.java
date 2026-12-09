package com.aittest.config;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * prod 启动前的凭据闸门：<b>缺环境变量就拒绝启动</b>（T14 可运行性验收）。
 *
 * <p><b>为什么不能只靠 {@code ${DB_PASSWORD}} 没有默认值</b>：占位符解析不到确实会失败，
 * 但 {@code application.yml} 里有 {@code spring.config.import: optional:file:./.env}，
 * 那个文件一旦存在，占位符就从 <b>.env</b> 解析成功了——实测「{@code env -u DB_PASSWORD}
 * 之后用 prod 启动」照样能起来。于是"没配密码必须失败"这条验收在开发机上<b>永远绿</b>，
 * 而真正到了没有 .env 的部署机上才红，红在最不该出事的时刻。</p>
 *
 * <p><b>判据是"外部注入"，不是"环境里有值"</b>：只认 OS 环境变量与 {@code -D} 系统属性
 * （两者都是部署平台的标准注入方式），不认 .env 载入的配置属性。语义是
 * 「生产凭据必须由部署环境提供，不能来自工作目录里的本地文件」——.env 被 gitignore，
 * 部署机上本来就不该有它。</p>
 *
 * <p><b>为什么用 {@link EnvironmentPostProcessor} 而不是 {@code ApplicationRunner}</b>：
 * 后者跑在容器就绪之后，那时 Flyway 已经连过库、迁移可能已经写了一半；要在"碰数据库之前"
 * 就停住，只能用环境准备阶段这个钩子。它也不吃 {@code @Profile}（那是 Bean 层的东西），
 * 所以这里自己判 {@code matchesProfiles("prod")}。</p>
 *
 * <p><b>登记方式</b>：{@code META-INF/spring.factories} 里的
 * {@code org.springframework.boot.env.EnvironmentPostProcessor} 键——Spring Boot 3
 * 没有为这个扩展点提供 {@code .imports} 写法，仍是 spring.factories。</p>
 *
 * @author 寇豆码
 */
public class ProdCredentialGuard implements EnvironmentPostProcessor {

    /** 生产必须由外部注入的键。缺任意一个都不许启动。 */
    static final List<String> REQUIRED_KEYS = List.of("DB_USERNAME", "DB_PASSWORD", "AUTH_TOKEN_SECRET");

    /** prod profile 名。 */
    private static final String PROD_PROFILE = "prod";

    /** 取值方式（生产走 {@link System#getenv}，测试可注入假实现）。 */
    private final Function<String, String> externalLookup;

    public ProdCredentialGuard() {
        this(ProdCredentialGuard::lookupExternal);
    }

    /**
     * 测试用构造器：注入假的"外部取值"函数。
     *
     * @param externalLookup 键 → 外部注入的值（不存在返回 {@code null}）
     */
    ProdCredentialGuard(Function<String, String> externalLookup) {
        this.externalLookup = externalLookup;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.matchesProfiles(PROD_PROFILE)) {
            return;
        }
        List<String> missing = new ArrayList<>();
        for (String key : REQUIRED_KEYS) {
            String value = externalLookup.apply(key);
            if (value == null || value.isBlank()) {
                missing.add(key);
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        // 消息里写清"为什么不认 .env"，否则下一个人会以为是 Spring 读不到配置而去改 yml
        throw new IllegalStateException("prod profile 缺少必需的外部注入项：" + String.join(", ", missing)
                + "。生产凭据只认部署环境注入的环境变量或 -D 系统属性，不读取工作目录的 .env"
                + "（那是本地开发用的，已被 .gitignore 忽略，部署机上不应存在）。"
                + "请 export 上述变量后重启，例如："
                + "export DB_USERNAME=****** DB_PASSWORD=****** AUTH_TOKEN_SECRET=******");
    }

    /**
     * 读"外部注入"的值：先 {@code -D} 系统属性，再 OS 环境变量。
     *
     * <p>两者都算外部注入，而 .env 载入的是 Spring 的配置属性（不进 System），
     * 所以这条判据能把"本地文件"与"部署平台"区分开。</p>
     *
     * @param key 键名
     * @return 非空值；都没有返回 {@code null}
     */
    private static String lookupExternal(String key) {
        String fromProperty = System.getProperty(key);
        if (fromProperty != null && !fromProperty.isBlank()) {
            return fromProperty;
        }
        return System.getenv(key);
    }
}
