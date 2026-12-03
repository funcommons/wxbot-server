package com.wechat.sync.server.msg;

import fun.commons.framework4j.web.ApiException;

/**
 * 令牌层面的鉴权失败（整批拒绝，MESSAGE_API_DESIGN §6.1「鉴权分两级」的第一级）。
 *
 * <p>与「令牌有效但无权发某类型」（条级 10300，不抛本异常）区分：本异常只在
 * {@link MessageAuthenticator} 解析令牌时抛出，码与现有接口一致
 * （10200 未带令牌 / 10201 过期 / 10202 无效 / 10208 已吊销 / 10300 consumer_token 无效）。
 */
public class MessageAuthException extends ApiException {

    private static final long serialVersionUID = 1L;

    public MessageAuthException(int code, String message) {
        super(code, message);
    }
}
