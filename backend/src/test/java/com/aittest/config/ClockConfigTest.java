package com.aittest.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * 时钟 bean 的契约锁（D-33）。
 *
 * <p><b>为什么需要这个类</b>：整个仓库没有一个 {@code @SpringBootTest}（要连库，CI 跑不动），
 * 所以<b>容器里到底注入了什么</b>这件事在别处完全没有覆盖——业务代码全是构造器注入，
 * 换成 {@code Clock.fixed} 之类也编译得过，只有启动时才会露出问题。
 * 这里只装配 {@link ClockConfig} 一个类，不连库、不起 Web 容器，代价是几十毫秒。</p>
 *
 * <p><b>两条断言各自挡什么</b>：</p>
 * <ol>
 *   <li>{@code hasSize(1)}：挡住"后来又加了一个 {@code Clock} bean"。两个 Clock 会让
 *       构造器注入变成"按名字/顺序随便挑一个"，不同类可能拿到不同时钟，
 *       而这种错在单测里完全看不出来（每个类自己都"有钟"）。</li>
 *   <li>{@code getZone() == UTC}：挡住"改成按 JVM 默认时区取时的时钟"。那种写法在本机
 *       （CST）会把所有业务时间偏 8 小时，在容器里（UTC）又恰好正确——
 *       <b>体检全绿、上线才错，且没有任何报错</b>，是本轮唯一"看起来正常、实际全错"的改法。</li>
 * </ol>
 *
 * @author 寇豆码
 */
class ClockConfigTest {

    @Test
    @DisplayName("容器里只有唯一的 Clock，名字是 appClock，时区是 UTC（挡两个 Clock 与默认时区两种错）")
    void providesExactlyOneUtcClock() {
        try (AnnotationConfigApplicationContext ctx =
                     new AnnotationConfigApplicationContext(ClockConfig.class)) {
            Map<String, Clock> clocks = ctx.getBeansOfType(Clock.class);

            assertThat(clocks).hasSize(1);
            assertThat(clocks).containsOnlyKeys("appClock");

            Clock clock = clocks.get("appClock");
            assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
            // 是"系统时钟"而不是"冻住的测试时钟"：这一条不是形式检查——
            // 若有人把实现换成 Clock.fixed(...) 为了让某个测试过，生产时间就永久停住了
            assertThat(clock.instant()).isCloseTo(Instant.now(), within(5, ChronoUnit.SECONDS));
        }
    }
}
