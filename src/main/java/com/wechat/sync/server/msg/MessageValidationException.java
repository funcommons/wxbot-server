package com.wechat.sync.server.msg;

import org.springframework.web.bind.MethodArgumentNotValidException;

/**
 * {@code data} 绑定后的 Bean 校验失败的 unchecked 包装。
 *
 * <p>MVC 里校验失败抛的是受检异常 {@link MethodArgumentNotValidException}；消息接口的处理器与
 * 函数式接口不便透传受检异常，所以包一层。翻译时拆开交给框架
 * {@code GlobalExceptionHandler#handleValidationException}——得到的 10100 信封与现有接口逐字相同。
 */
public class MessageValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient MethodArgumentNotValidException violation;

    public MessageValidationException(MethodArgumentNotValidException violation) {
        super(violation.getMessage(), violation);
        this.violation = violation;
    }

    /** 原始的校验异常（携 BindingResult / FieldError）。 */
    public MethodArgumentNotValidException violation() {
        return violation;
    }
}
