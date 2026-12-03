package com.wechat.sync.server.msg;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import fun.commons.framework4j.web.ApiError;

import java.util.List;

/**
 * 消息信封（MESSAGE_API_DESIGN §4.1）：请求 / 回执 / 下发三种形态共用同一个结构。
 *
 * <p>字段顺序即线上字段顺序（{@code v mid type ts data reply_to code message error trace_id seq}），
 * 回执专用字段（{@code reply_to} / {@code code} / {@code message} / {@code error}）与
 * {@code trace_id} / {@code seq} 在请求与不带这些字段的消息里为 null，序列化时省略。
 * 字段名驼峰，线上由 framework4j-web 全局转 snake_case；{@code ts} / {@code seq} 是 String
 * （框架 Long→String 线上纪律，与 {@code timestamp} / {@code total} 同口径）。
 *
 * <p>{@code data}：请求里是客户端给的 JSON 对象（反序列化成 Map），回执里是业务数据
 * （现有接口响应的 {@code data} 原样），下发里是任务 / 投递 / 事件载荷。
 *
 * @param v       信封格式版本，缺省 {@link #VERSION}
 * @param mid     消息 ID，发送方生成；请求里同时是幂等键
 * @param type    消息类型（{@link MessageType} / 下发类型 / 通道级保留字）
 * @param ts      发送方时间，epoch 毫秒字符串
 * @param data    载荷
 * @param replyTo 回执：所指请求的 {@code mid}
 * @param code    回执：0 成功，其余同现有错误码
 * @param message 回执：成功为 {@code success}，失败为可读原因
 * @param error   回执：字段级错误，元素结构同现有 {@code error[]}
 * @param traceId 服务端产生的消息：链路追踪 ID
 * @param seq     游标型流的下发：流内单调递增序号
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@JsonIgnoreProperties(ignoreUnknown = true)
public record MessageEnvelope(
        Integer v,
        String mid,
        String type,
        String ts,
        Object data,
        @JsonInclude(JsonInclude.Include.NON_NULL) String replyTo,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer code,
        @JsonInclude(JsonInclude.Include.NON_NULL) String message,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<ApiError> error,
        @JsonInclude(JsonInclude.Include.NON_NULL) String traceId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String seq) {

    /** 当前信封格式版本 */
    public static final int VERSION = 1;

    public MessageEnvelope {
        if (v == null) {
            v = VERSION;
        }
    }

    /** 客户端 → 服务端的请求（HTTP 推送批的一项，或 WebSocket 的一帧）。 */
    public static MessageEnvelope request(String mid, String type, String ts, Object data) {
        return new MessageEnvelope(VERSION, mid, type, ts, data, null, null, null, null, null, null);
    }

    /** 服务端 → 客户端的回执。 */
    public static MessageEnvelope reply(MessageEnvelope request, String mid, String ts, String traceId,
                                        int code, String message, List<ApiError> error, Object data) {
        return new MessageEnvelope(VERSION, mid, request.type(), ts, data, request.mid(), code, message,
                error, traceId, null);
    }

    /** 服务端 → 客户端的下发（经拉取接口）。 */
    public static MessageEnvelope dispatch(String mid, String type, String ts, String traceId,
                                           String seq, Object data) {
        return new MessageEnvelope(VERSION, mid, type, ts, data, null, null, null, null, traceId, seq);
    }

    /** 是否回执形态（只读视图，不进线上形态）。 */
    @JsonIgnore
    public boolean isReply() {
        return replyTo != null;
    }

    /** 是否成功回执（只读视图，不进线上形态）。 */
    @JsonIgnore
    public boolean isOk() {
        return code != null && code == 0;
    }

    /** 回执专用字段与 {@code seq} 在请求里出现会被忽略：还原成纯请求形态。 */
    public MessageEnvelope asRequest() {
        return new MessageEnvelope(v, mid, type, ts, data, null, null, null, null, null, null);
    }
}
