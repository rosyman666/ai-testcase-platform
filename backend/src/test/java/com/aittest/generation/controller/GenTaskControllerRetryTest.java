package com.aittest.generation.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aittest.auth.TokenService;
import com.aittest.common.ApiResponse;
import com.aittest.generation.dto.GenTaskRetryReq;
import com.aittest.generation.service.GenTaskService;
import com.aittest.generation.service.ProgressPublisher;
import com.aittest.generation.service.SseEmitterRegistry;
import com.aittest.generation.service.SseErrorResponder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * {@code POST /api/tasks/{id}/retry} 的<b>入参归一</b>契约锁（§4.2 #28）。
 *
 * <p><b>为什么这个也要单独测</b>：契约里 body 是<b>可选</b>的，而"可选 body"最容易出两种错——
 * ① 直接 {@code req.onlyFailed()} → {@code NullPointerException} → 500，用户看到"系统内部错误"；
 * ② 把"没传"当成 {@code false} → 静默把 {@code SKIPPED} 也重投了（多花钱，且用户没要求）。</p>
 *
 * <p>状态判断与落库不在本类：{@code GenTaskService#retry} 负责状态机与事务，
 * {@code TaskRetryMysqlTest} 负责 SQL 落库。这里只断言"controller 把什么交给了 service"。</p>
 *
 * @author 寇豆码
 */
@ExtendWith(MockitoExtension.class)
class GenTaskControllerRetryTest {

    private static final Long TASK_ID = 7_500_001L;

    @Mock
    private GenTaskService genTaskService;

    @Mock
    private ProgressPublisher progressPublisher;

    @Mock
    private SseEmitterRegistry sseEmitterRegistry;

    @Mock
    private TokenService tokenService;

    @Mock
    private SseErrorResponder sseErrorResponder;

    @InjectMocks
    private GenTaskController controller;

    @Test
    @DisplayName("不带 body（null）→ 按 onlyFailed=true 处理，返回 data.requeued，不 NPE")
    void nullBodyDefaultsToOnlyFailed() {
        when(genTaskService.retry(TASK_ID, null, true)).thenReturn(2);

        ApiResponse<Map<String, Object>> resp = controller.retry(TASK_ID, null);

        assertThat(resp.getCode()).isEqualTo(ApiResponse.CODE_OK);
        assertThat(resp.getData()).containsEntry("requeued", 2);
        verify(genTaskService).retry(TASK_ID, null, true);
    }

    @Test
    @DisplayName("body 里只给 itemIds（onlyFailed 为 null）→ 仍按 true")
    void missingOnlyFailedFieldDefaultsToTrue() {
        List<Long> ids = List.of(11L, 12L);
        when(genTaskService.retry(TASK_ID, ids, true)).thenReturn(2);

        ApiResponse<Map<String, Object>> resp = controller.retry(TASK_ID, new GenTaskRetryReq(ids, null));

        assertThat(resp.getData()).containsEntry("requeued", 2);
        verify(genTaskService).retry(TASK_ID, ids, true);
    }

    @Test
    @DisplayName("显式 onlyFailed=false 必须原样传到 service（否则 SKIPPED 永远重投不到）")
    void explicitFalseIsPassedThrough() {
        when(genTaskService.retry(TASK_ID, null, false)).thenReturn(3);

        ApiResponse<Map<String, Object>> resp = controller.retry(TASK_ID, new GenTaskRetryReq(null, false));

        assertThat(resp.getData()).containsEntry("requeued", 3);
        verify(genTaskService).retry(TASK_ID, null, false);
    }
}
