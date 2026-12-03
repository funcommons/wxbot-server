package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.task.dto.TaskAdminRequests.ScheduleCreateRequest;
import com.wechat.sync.server.task.dto.TaskAdminRequests.ScheduleUpdateRequest;
import com.wechat.sync.server.task.dto.TaskAdminRequests.TaskCreateRequest;
import com.wechat.sync.server.task.dto.TaskAdminVOs.ScheduleVO;
import com.wechat.sync.server.task.service.TaskService;
import com.wechat.sync.server.task.support.TaskIdParser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * admin 的任务与计划管理（MESSAGE_API_DESIGN §5.3 #18–#26，TASK_DISPATCH §6）：手工建任务、
 * 取消 / 死信重置、计划管理、任务与派发历史查询。
 *
 * <p>写操作一律走 {@link TaskService}（状态机与事务在 service）；列表也是 service 方法。
 * 不做账号归属校验（admin 令牌 claims 无 account，主体限定由消息接口网关按类型承担）。
 *
 * <p>归一化（MESSAGE_API_DESIGN §4.4）：原路径参数并入 {@code data}；建任务的裸标量响应包成
 * {@code {task_id}} / {@code {task_schedule_id}}；{@code payload} 进来时是 JSON 对象，绑定时转回
 * 现有 DTO 的 JSON 字符串。
 */
@Component
@RequiredArgsConstructor
public class TaskAdminMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final TaskService taskService;
    private final MessageCodec codec;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        // ------------------------------------------------------------ 任务
        binding.on(MessageType.TASK_CREATE, (principal, data) -> {
            TaskCreateRequest request = codec.bindRequired(
                    HandlerSupport.payloadAsString(data), TaskCreateRequest.class);
            return HandlerSupport.single("task_id", taskService.createTask(request.account(), request.taskType(),
                    request.target(), request.priority(), request.payload(), request.maxAttempts()));
        });
        binding.on(MessageType.TASK_CANCEL, (principal, data) -> {
            taskService.cancelTask(id(data, "task_id"));
            return null;
        });
        binding.on(MessageType.TASK_RESET, (principal, data) -> {
            taskService.resetDeadTask(id(data, "task_id"));
            return null;
        });
        binding.on(MessageType.TASK_LIST, (principal, data) -> taskService.listTasks(
                data.text("status"), data.text("account"), data.longOr("page", 1), data.longOr("page_size", 20)));
        binding.on(MessageType.TASK_RUN_LIST, (principal, data) -> {
            long page = data.longOr("page", 1);
            long pageSize = data.longOr("page_size", 20);
            Long taskId = TaskIdParser.parseOptional(data.text("task_id"), "task_id");
            return taskService.listRuns(taskId, data.text("account"), page, pageSize);
        });

        // ------------------------------------------------------------ 计划
        binding.on(MessageType.SCHEDULE_CREATE, (principal, data) -> {
            ScheduleCreateRequest request = codec.bindRequired(
                    HandlerSupport.payloadAsString(data), ScheduleCreateRequest.class);
            return HandlerSupport.single("task_schedule_id", taskService.createSchedule(request.account(),
                    request.taskType(), request.target(), request.intervalSeconds(), request.dailyAt(),
                    request.priority(), request.payload(), request.activityWindowDays(), request.enabled()));
        });
        binding.on(MessageType.SCHEDULE_LIST, (principal, data) ->
                taskService.listSchedules().stream().map(ScheduleVO::from).toList());
        binding.on(MessageType.SCHEDULE_GET, (principal, data) ->
                ScheduleVO.from(taskService.scheduleDetail(id(data, "task_schedule_id"))));
        binding.on(MessageType.SCHEDULE_UPDATE, this::updateSchedule);
    }

    /**
     * 改计划：可改字段 enabled / interval_seconds / daily_at / priority / payload / activity_window_days。
     * 校验次序与原入口一致（path-first）：先解析 {@code task_schedule_id}（非法 → 10102），再绑定载荷
     * （类型不合法 → 10100），最后由 service 拒空载荷（全部可更新字段皆 null → 10101）。
     */
    private Object updateSchedule(MessagePrincipal principal, MessageData data) {
        long scheduleId = id(data, "task_schedule_id");
        ScheduleUpdateRequest bound = codec.bindOptional(HandlerSupport.payloadAsString(
                MessageData.of(HandlerSupport.without(data, "task_schedule_id"), codec)),
                ScheduleUpdateRequest.class);
        ScheduleUpdateRequest request = bound == null
                ? new ScheduleUpdateRequest(null, null, null, null, null, null) : bound;
        taskService.updateSchedule(scheduleId, request.enabled(), request.intervalSeconds(),
                request.dailyAt(), request.priority(), request.payload(), request.activityWindowDays());
        return null;
    }

    /** 原路径参数：缺失 → 10101；非数字 → 10102（{@link TaskIdParser} 的文案）。 */
    private static long id(MessageData data, String field) {
        return TaskIdParser.parse(data.requiredText(field), field);
    }
}
