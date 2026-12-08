package com.aittest.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 全应用<b>唯一</b>的时钟 bean（D-33）。
 *
 * <p><b>为什么要有这一层</b>：改之前主代码里有 27 处直接取时间，业务时间与系统时间混在一起、
 * 也无法在测试里冻结。于是"某个时间字段应该等于 X"这类断言只能退化成
 * <i>在某区间内</i>——区间断言对"写早了一毫秒"和"写成了另一个字段"都不敏感，
 * 属于典型的看起来在测、实际测不出东西。注入时钟之后，业务时间可以写成等值断言，
 * 后续的 {@code TimezoneIT} 才有立足点。</p>
 *
 * <p><b>唯一允许的实现是 {@link Clock#systemUTC()}</b>。若换成"按 JVM 默认时区取时"的那个工厂
 * （{@code Clock} 上 {@code systemUTC} 之外、以 Zone 为参数的同类静态方法），所有业务时间字段
 * 都会集体按 JVM 默认时区取值：在 CST 机器上偏 8 小时，在容器里（多为 UTC）又是对的——
 * <b>本机体检全绿、上线才错</b>，而且没有任何报错，只有和库里的历史数据对不上时才会被发现。
 * 这是这轮改动里唯一"看起来正常、实际全错"的写法，因此这里只允许 UTC，
 * 单元测试用 {@link Clock#fixed(java.time.Instant, java.time.ZoneId)} 冻结，zone 一律
 * {@link java.time.ZoneOffset#UTC}。</p>
 *
 * <p>（上面刻意没有拼出那个默认时区工厂的方法名：仓库里有一条验收 grep 用来确认
 * "没人给容器接默认时区时钟"，注释里带上方法名会让那条 grep 从 0 变 1，
 * 把"代码真的用了"和"文档提了一句"混成一件事。）</p>
 *
 * <p><b>哪些时间不走它</b>：JWT 的 {@code exp}（{@code TokenService}）、模型价格缓存 TTL
 * （{@code ModelPriceCache}）、SSE 心跳 {@code ts}（{@code SseEmitterRegistry}）、
 * 健康检查与配置查询的"当前时间"。它们衡量的是<b>相对时长/实时性</b>，
 * 冻结时钟会让"缓存永不过期""token 永不过期"，测试会以"明明过期了却还能用"的形式失败，
 * 排查方向会被带偏到鉴权与缓存实现上。那条线要保持真实时间。</p>
 *
 * @author 寇豆码
 */
@Configuration
public class ClockConfig {

    /**
     * 业务时间唯一来源。
     *
     * @return 固定为 UTC 的系统时钟
     */
    @Bean
    public Clock appClock() {
        return Clock.systemUTC();
    }
}
