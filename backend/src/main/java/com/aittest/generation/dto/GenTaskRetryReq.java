package com.aittest.generation.dto;

import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * 重投失败子项入参（{@code POST /api/tasks/{id}/retry}，§4.2 #28）。
 *
 * <p><b>整个 body 是可选的</b>：不带 body 等价于 {@code {onlyFailed: true}}——
 * "把失败的再跑一遍"是这个端点的主用法，要求前端必须带一个 {@code {"onlyFailed":true}}
 * 才能用，只会让最常用的调用方式多一个失败面。</p>
 *
 * <p><b>{@code itemIds} 与 {@code onlyFailed} 不是"二选一必须传一个"的关系</b>，
 * 而是"显式清单优先"：给了 {@code itemIds} 就只重投这些（并逐个校验它们可重投），
 * {@code onlyFailed} 被忽略。这与建任务时 {@code unitRefs}/{@code testPointIds} 的
 * 二选一不同——那里两种入参描述的是两种完全不同的任务，混用会产生
 * "这条 item 到底对应什么"的歧义；这里两者描述的是同一个集合的不同来源，
 * 显式清单只是更窄的那个，不存在歧义。</p>
 *
 * @param itemIds    指定重投的子项（仅允许 {@code FAILED}/{@code SKIPPED}；空/不传 = 按状态选）
 * @param onlyFailed 未指定 {@code itemIds} 时是否只选 {@code FAILED}（缺省 {@code true}；
 *                   传 {@code false} 表示连 {@code SKIPPED} 一起重投）
 * @author 寇豆码
 */
public record GenTaskRetryReq(@Size(max = 200, message = "单次最多重投 200 个子项")
                              List<Long> itemIds,

                              Boolean onlyFailed) {

    /**
     * 取 {@code onlyFailed} 的生效值。
     *
     * <p>用 {@code Boolean} 而不是 {@code boolean}：{@code false} 与"没传"必须区分开——
     * 用基本类型会让"没传"被默认成 {@code false}，于是前端少传一个字段就静默把
     * {@code SKIPPED} 也重投了（多花钱、且用户没要求）。{@code null} 一律按 {@code true}。</p>
     *
     * @return 生效的 {@code onlyFailed}
     */
    public boolean onlyFailedOrDefault() {
        return onlyFailed == null || onlyFailed;
    }
}
