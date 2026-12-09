package com.aittest.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * prod 凭据闸门的判定表（T14 可运行性验收 ①）。
 *
 * <p>为什么不写成"启动一次 prod 看会不会失败"的集成测试：那需要另起一个 JVM 并且真的
 * 清掉环境变量，成本高且与构建环境强耦合。这里把"外部取值"抽成一个函数注入，
 * 判定逻辑本身就能被穷举——四种情况（非 prod / 缺一个 / 空白值 / 齐全）全覆盖。</p>
 *
 * @author 寇豆码
 */
class ProdCredentialGuardTest {

    /**
     * 造一个带假"外部注入"的闸门。
     *
     * @param external 键 → 外部注入值（不在表里视为未注入）
     * @return 闸门
     */
    private static ProdCredentialGuard guardWith(Map<String, String> external) {
        return new ProdCredentialGuard(external::get);
    }

    /**
     * 造一个指定激活 profile 的环境。
     *
     * @param profile profile 名
     * @return Mock 环境
     */
    private static MockEnvironment envWith(String profile) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profile);
        return env;
    }

    @Test
    @DisplayName("非 prod profile 一律放行：dev / test 起不来才是真 bug")
    void skipsWhenProfileIsNotProd() {
        MockEnvironment env = envWith("dev");
        assertThatCode(() -> guardWith(Map.of()).postProcessEnvironment(env, null))
                .as("dev 没有外部注入项也必须能启动")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("prod 缺任一必填项即拒绝启动，且消息点名缺的是哪一个")
    void rejectsWhenAnyKeyMissing() {
        MockEnvironment env = envWith("prod");
        Map<String, String> external = Map.of("AUTH_TOKEN_SECRET", "secret");
        assertThatThrownBy(() -> guardWith(external).postProcessEnvironment(env, null))
                .as("账号与口令都缺时必须拒绝，且按顺序点名，不能只报一个")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少必需的外部注入项：DB_USERNAME, DB_PASSWORD");
    }

    @Test
    @DisplayName("空白值等同于没配：`export DB_PASSWORD=` 是最常见的写法")
    void treatsBlankAsMissing() {
        MockEnvironment env = envWith("prod");
        Map<String, String> external = new HashMap<>();
        external.put("DB_USERNAME", "root");
        external.put("DB_PASSWORD", "   ");
        external.put("AUTH_TOKEN_SECRET", "secret");
        assertThatThrownBy(() -> guardWith(external).postProcessEnvironment(env, null))
                .as("空字符串会让 Spring 占位符解析成功，但连库必然失败——必须在这里拦住")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少必需的外部注入项：DB_PASSWORD");
    }

    @Test
    @DisplayName("prod 三项齐全则放行")
    void allowsWhenAllPresent() {
        MockEnvironment env = envWith("prod");
        Map<String, String> external = Map.of(
                "DB_USERNAME", "app", "DB_PASSWORD", "pwd", "AUTH_TOKEN_SECRET", "secret");
        assertThatCode(() -> guardWith(external).postProcessEnvironment(env, null))
                .as("凭据齐全时不应干扰启动")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("多个 profile 同时激活时仍按 prod 校验（dev,prod 这种组合不能漏网）")
    void checksWhenProdIsOneOfSeveralProfiles() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev", "prod");
        assertThatThrownBy(() -> guardWith(Map.of()).postProcessEnvironment(env, null))
                .isInstanceOf(IllegalStateException.class);
    }
}
