package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.msg.MessageValidationException;
import com.wechat.sync.server.task.dto.TaskAdminVOs.ScheduleVO;
import com.wechat.sync.server.task.dto.TaskAdminVOs.TaskRunVO;
import com.wechat.sync.server.task.dto.TaskAdminVOs.TaskVO;
import com.wechat.sync.server.task.entity.WxTaskScheduleEntity;
import com.wechat.sync.server.task.service.TaskService;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;

import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * admin 的任务 / 计划管理处理器单测（原 {@code TaskControllersTest} 的 admin 段搬过来）：建任务的裸标量响应
 * 包成 {@code {task_id}}、取消 / 重置无返回值、列表转发过滤与分页、计划 CRUD 的字段透传，以及
 * 原路径参数并入 data 后的口径（缺失 → 10101、非数字 → 10102，两者都在 service 之前拦）。
 * 列表的映射与状态校验已下沉到 {@code TaskService}（见 {@code TaskServiceAdminTest}）。
 */
@ExtendWith(MockitoExtension.class)
class TaskAdminMessageHandlersTest extends HandlerTestSupport {

    private static final String ACCOUNT = "wxid_t9test_a";

    @Mock private TaskService taskService;

    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() {
        handlers = registered(new TaskAdminMessageHandlers(taskService, codec));
    }

    private Object handle(MessageType type, String json) throws Exception {
        return handlers.get(type).handle(admin(), data(json));
    }

    private static List<String> fields(MessageValidationException e) {
        return e.violation().getBindingResult().getFieldErrors().stream().map(FieldError::getField).toList();
    }

    // ------------------------------------------------------------ 任务

    @Test
    void taskCreateForwardsEveryFieldAndWrapsTheBareId() throws Exception {
        given(taskService.createTask(ACCOUNT, "PROBE", "t9test_x", 2, "{\"k\":1}", 5)).willReturn(77L);

        Object result = handle(MessageType.TASK_CREATE, "{\"task_type\":\"PROBE\",\"account\":\"" + ACCOUNT
                + "\",\"target\":\"t9test_x\",\"priority\":2,\"payload\":{\"k\":1},\"max_attempts\":5}");

        assertThat(result).as("归一化 2：裸标量响应包成单键对象").isEqualTo(Map.of("task_id", 77L));
    }

    @Test
    void taskCreateAcceptsAPayloadWrittenAsAJsonStringAndDefaultsTheRest() throws Exception {
        given(taskService.createTask(ACCOUNT, "PROBE", null, null, "{\"k\":1}", null)).willReturn(1L);

        handle(MessageType.TASK_CREATE, "{\"task_type\":\"PROBE\",\"account\":\"" + ACCOUNT
                + "\",\"payload\":\"{\\\"k\\\":1}\"}");

        verify(taskService).createTask(ACCOUNT, "PROBE", null, null, "{\"k\":1}", null);
    }

    @Test
    void taskCreateRejectsAPayloadThatIsNotAnObjectAndAnIncompleteBody() {
        assertThatThrownBy(() -> handle(MessageType.TASK_CREATE, "{\"task_type\":\"PROBE\",\"account\":\"" + ACCOUNT
                + "\",\"payload\":[1,2]}"))
                .as("payload 既不是对象也不是字符串")
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10102));

        assertThatThrownBy(() -> handle(MessageType.TASK_CREATE, "{\"task_type\":\"PROBE\"}"))
                .as("account 缺失：仍是原请求体的校验（网关译成 10100）")
                .isInstanceOfSatisfying(MessageValidationException.class, e -> assertThat(fields(e)).containsExactly("account"));
        assertThatThrownBy(() -> handle(MessageType.TASK_CREATE, "{}"))
                .isInstanceOfSatisfying(MessageValidationException.class,
                        e -> assertThat(fields(e)).containsExactlyInAnyOrder("taskType", "account"));
        assertThatThrownBy(() -> handle(MessageType.TASK_CREATE, null))
                .as("整条消息不带 data")
                .isInstanceOf(HttpMessageNotReadableException.class);
        verifyNoInteractions(taskService);
    }

    @Test
    void taskCancelAndResetForwardTheParsedIdAndReturnNoData() throws Exception {
        assertThat(handle(MessageType.TASK_CANCEL, "{\"task_id\":\"3\"}")).isNull();
        verify(taskService).cancelTask(3L);
        assertThat(handle(MessageType.TASK_RESET, "{\"task_id\":4}")).as("数字写法也认").isNull();
        verify(taskService).resetDeadTask(4L);
    }

    @Test
    void taskListForwardsStatusAccountAndPaging() throws Exception {
        PageVO<TaskVO> page = new PageVO<>(List.of(), 0, 1, 20, false);
        given(taskService.listTasks(null, null, 1L, 20L)).willReturn(page);
        given(taskService.listTasks("DEAD", ACCOUNT, 2L, 50L)).willReturn(page);

        assertThat(handle(MessageType.TASK_LIST, "{}")).as("缺省 page=1 / page_size=20，不过滤").isSameAs(page);
        assertThat(handle(MessageType.TASK_LIST, null)).isSameAs(page);
        assertThat(handle(MessageType.TASK_LIST,
                "{\"status\":\"DEAD\",\"account\":\"" + ACCOUNT + "\",\"page\":\"2\",\"page_size\":50}"))
                .as("分页的数字字符串 / 数字两种写法都落成 long").isSameAs(page);

        assertThatThrownBy(() -> handle(MessageType.TASK_LIST, "{\"page\":\"x\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage()).contains("参数 [page] 类型不匹配");
                });
    }

    @Test
    void taskRunListParsesTheOptionalTaskId() throws Exception {
        PageVO<TaskRunVO> page = new PageVO<>(List.of(), 0, 1, 20, false);
        given(taskService.listRuns(null, null, 1L, 20L)).willReturn(page);
        given(taskService.listRuns(null, ACCOUNT, 1L, 20L)).willReturn(page);
        given(taskService.listRuns(41L, ACCOUNT, 1L, 20L)).willReturn(page);

        assertThat(handle(MessageType.TASK_RUN_LIST, "{}")).as("不带 task_id = 不过滤").isSameAs(page);
        assertThat(handle(MessageType.TASK_RUN_LIST, "{\"task_id\":\"  \",\"account\":\"" + ACCOUNT + "\"}"))
                .as("空白等价不过滤").isSameAs(page);
        handle(MessageType.TASK_RUN_LIST, "{\"task_id\":\"41\",\"account\":\"" + ACCOUNT + "\"}");
        verify(taskService).listRuns(41L, ACCOUNT, 1L, 20L);

        assertThatThrownBy(() -> handle(MessageType.TASK_RUN_LIST, "{\"task_id\":\"abc\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage()).isEqualTo("task_id 必须是数字: abc");
                });
    }

    // ------------------------------------------------------------ 计划

    private WxTaskScheduleEntity sched() {
        WxTaskScheduleEntity s = new WxTaskScheduleEntity();
        s.setId(9L);
        s.setAccount(null);
        s.setTaskType("SYNC_RELATIONS");
        s.setTarget("*");
        s.setIntervalSeconds(86400);
        s.setEnabled(1);
        return s;
    }

    @Test
    void scheduleCreateForwardsAllNineFieldsAndWrapsTheBareId() throws Exception {
        given(taskService.createSchedule(ACCOUNT, "SYNC_RELATIONS", "*", 300, null, 1, "{\"k\":1}", 15, true))
                .willReturn(9L);

        Object result = handle(MessageType.SCHEDULE_CREATE, "{\"account\":\"" + ACCOUNT + "\",\"task_type\":\"SYNC_RELATIONS\","
                + "\"target\":\"*\",\"interval_seconds\":300,\"priority\":1,\"payload\":{\"k\":1},"
                + "\"activity_window_days\":15,\"enabled\":true}");

        assertThat(result).isEqualTo(Map.of("task_schedule_id", 9L));
    }

    @Test
    void scheduleDailyAtBindsFromItsWireForm() throws Exception {
        given(taskService.createSchedule(null, "SYNC_RELATIONS", null, null, LocalTime.of(9, 30),
                null, null, null, null)).willReturn(9L);

        handle(MessageType.SCHEDULE_CREATE, "{\"task_type\":\"SYNC_RELATIONS\",\"daily_at\":\"09:30\"}");

        verify(taskService).createSchedule(null, "SYNC_RELATIONS", null, null, LocalTime.of(9, 30),
                null, null, null, null);
    }

    @Test
    void scheduleListAndGetMapTheRowsAndPropagateNotFound() throws Exception {
        given(taskService.listSchedules()).willReturn(List.of(sched()));
        assertThat(handle(MessageType.SCHEDULE_LIST, "{}")).isEqualTo(List.of(ScheduleVO.from(sched())));

        given(taskService.scheduleDetail(9L)).willReturn(sched());
        ScheduleVO detail = (ScheduleVO) handle(MessageType.SCHEDULE_GET, "{\"task_schedule_id\":\"9\"}");
        assertThat(detail.id()).isEqualTo(9L);
        assertThat(detail.intervalSeconds()).isEqualTo(86400);

        given(taskService.scheduleDetail(8L)).willThrow(new ApiException(ApiCode.NOT_FOUND, "计划不存在: 8"));
        assertThatThrownBy(() -> handle(MessageType.SCHEDULE_GET, "{\"task_schedule_id\":\"8\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10400));
    }

    @Test
    void scheduleUpdateForwardsTheMutableFieldsOnly() throws Exception {
        handle(MessageType.SCHEDULE_UPDATE, "{\"task_schedule_id\":\"6\",\"enabled\":true,\"interval_seconds\":300,"
                + "\"daily_at\":\"09:30\",\"priority\":1,\"payload\":{\"k\":1},\"activity_window_days\":15}");

        verify(taskService).updateSchedule(6L, Boolean.TRUE, 300, LocalTime.of(9, 30), 1, "{\"k\":1}", 15);
    }

    /** 空载荷（没带任何可更新字段）原样交给 service——「至少一键」的 10101 在 service 里拒（TaskServiceAdminTest）。 */
    @Test
    void scheduleUpdatePassesAnEmptyBodyThroughToTheService() throws Exception {
        handle(MessageType.SCHEDULE_UPDATE, "{\"task_schedule_id\":\"6\"}");
        handle(MessageType.SCHEDULE_UPDATE, "{\"task_schedule_id\":\"6\",\"enabled\":null,\"payload\":null}");

        verify(taskService, times(2)).updateSchedule(6L, null, null, null, null, null, null);
    }

    /** 校验次序 path-first：非数字 id → 10102、缺失 → 10101，都在 service 之前。 */
    @Test
    void idsThatCameFromPathParametersAreValidatedBeforeTheService() {
        for (MessageType type : List.of(MessageType.TASK_CANCEL, MessageType.TASK_RESET)) {
            assertThatThrownBy(() -> handle(type, "{}"))
                    .as("%s：task_id 缺失".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        }
        for (MessageType type : List.of(MessageType.SCHEDULE_GET, MessageType.SCHEDULE_UPDATE)) {
            assertThatThrownBy(() -> handle(type, "{}"))
                    .as("%s：task_schedule_id 缺失".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
            assertThatThrownBy(() -> handle(type, "{\"task_schedule_id\":\"abc\",\"enabled\":true}"))
                    .as("%s：task_schedule_id 非数字".formatted(type))
                    .isInstanceOfSatisfying(ApiException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(10102);
                        assertThat(e.getMessage()).isEqualTo("task_schedule_id 必须是数字: abc");
                    });
        }
        assertThatThrownBy(() -> handle(MessageType.TASK_CANCEL, "{\"task_id\":\"abc\"}"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getMessage()).contains("task_id 必须是数字"));
        verifyNoInteractions(taskService);
    }
}
