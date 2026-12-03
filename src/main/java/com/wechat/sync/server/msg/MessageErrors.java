package com.wechat.sync.server.msg;

import fun.commons.framework4j.accesstoken.exception.AuthException;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import fun.commons.framework4j.web.ApiResponse;
import fun.commons.framework4j.web.exception.DataAccessExceptionAdvice;
import fun.commons.framework4j.web.exception.GlobalExceptionHandler;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.stereotype.Component;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 异常 → 信封的翻译（HTTP 与 WebSocket 共用）。
 *
 * <p>现有接口的响应信封由三个 advice 协作产生：框架 {@link GlobalExceptionHandler}
 * （业务异常 / 参数校验 / 路由层 / 兜底）、框架 {@link DataAccessExceptionAdvice}（唯一键等数据约束）、
 * 本服务 {@code AuthExceptionMapping}（102xx 认证码透传）。消息接口是进程内调用、不经过 DispatcherServlet，
 * 所以这里按<b>同一优先级</b>直接调用它们的同名方法——保证同一种失败在旧端点与消息回执里
 * 是同一个 code、同样的 {@code error[]}、同样的文案。
 */
@Component
public class MessageErrors {

    private final GlobalExceptionHandler errors = new GlobalExceptionHandler();
    private final DataAccessExceptionAdvice dataErrors = new DataAccessExceptionAdvice();

    /** 翻译任意异常（顺序与 advice 链一致：业务异常 → 数据约束 → 认证 → 校验 → 路由层 → 兜底）。 */
    public ApiResponse<?> translate(Throwable e) {
        if (e instanceof ApiException api) {
            return errors.handleApiException(api);
        }
        if (e instanceof DuplicateKeyException duplicate) {
            return dataErrors.handleDuplicateKeyException(duplicate);
        }
        if (e instanceof BadSqlGrammarException badSql) {
            return dataErrors.handleBadSqlGrammarException(badSql);
        }
        if (e instanceof DataIntegrityViolationException integrity) {
            return dataErrors.handleDataIntegrityViolationException(integrity);
        }
        if (e instanceof AuthException auth) {
            // 与 AuthExceptionMapping 同口径：码原样透传，≤ 0 折到 10202；文案空白回退标准文案
            int code = auth.getCode() > 0 ? auth.getCode() : ApiCode.TOKEN_INVALID.getCode();
            return ApiResponse.fail(code, auth.getMessage() == null || auth.getMessage().isBlank()
                    ? "认证失败，请重新登录" : auth.getMessage());
        }
        if (e instanceof MessageValidationException validation) {
            return errors.handleValidationException(validation.violation());
        }
        if (e instanceof HttpMessageNotReadableException unreadable) {
            return errors.handleHttpMessageNotReadableException(unreadable);
        }
        if (e instanceof MethodArgumentTypeMismatchException mismatch) {
            return errors.handleMethodArgumentTypeMismatchException(mismatch);
        }
        return errors.handleException(e instanceof Exception ex ? ex : new IllegalStateException(e));
    }
}
