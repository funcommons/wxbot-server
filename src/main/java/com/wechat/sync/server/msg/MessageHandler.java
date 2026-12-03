package com.wechat.sync.server.msg;

/**
 * 一种请求类型的处理器：把 {@code data} 绑定好交给 Service，返回回执的业务结果。
 *
 * <p>处理器是薄适配器——鉴权、幂等、限流、异常翻译、回执组装都在 {@link MessageGateway}，
 * 这里只管「这条消息对应哪个现有调用」。执行时线程上已绑好 {@code TokenContext}
 * （{@link MessagePrincipal#call}），现有代码读 {@code claims.account} 的地方照常工作。
 *
 * <p>返回值的回执口径：
 * <ul>
 *   <li>{@link fun.commons.framework4j.web.ApiResponse}：取其 {@code code / message / data / error}
 *       （用于保留现有接口自身的 0 / 10700 / 10100 信封语义，如消息批上报）；</li>
 *   <li>其它对象（VO / Map / JsonNode）：即回执 {@code data}；</li>
 *   <li>{@code null}：回执 {@code data: {}}（归一化 3：无返回值的写操作）。</li>
 */
@FunctionalInterface
public interface MessageHandler {

    /**
     * @param principal 已通过该类型主体校验的调用主体
     * @param data      请求的 {@code data}（缺失时 {@link MessageData#isPresent()} 为 false）
     * @return 回执业务结果；业务失败直接抛 {@link fun.commons.framework4j.web.ApiException}
     */
    Object handle(MessagePrincipal principal, MessageData data) throws Exception;
}
