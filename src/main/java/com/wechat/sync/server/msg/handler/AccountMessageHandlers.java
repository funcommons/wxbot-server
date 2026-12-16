package com.wechat.sync.server.msg.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.wechat.sync.server.account.dto.AccountRegisterRequest;
import com.wechat.sync.server.account.dto.AccountTokenRequest;
import com.wechat.sync.server.account.dto.RegCodeIssueRequest;
import com.wechat.sync.server.account.service.AccountService;
import com.wechat.sync.server.account.service.RegCodeService;
import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.msg.MessageCodec;
import com.wechat.sync.server.msg.MessageData;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessageType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 账号与令牌类消息（admin，MESSAGE_API_DESIGN §5.3 #10–#17）：账号 CRUD、签发 / 轮换 client 令牌、注册码管理。
 * 原 REST 的路径参数（{@code account} / {@code reg_code_id}）并入 {@code data}，缺失 → 10101、非数字 → 10102。
 *
 * <p>几个只在此处成立的口径：
 * <ul>
 *   <li>{@code token.issue}：签发即顶掉该账号既有令牌（同主体在别处签了令牌，旧令牌 10205）；
 *       {@code ttl_seconds} 缺省 / null 都是 90 天；</li>
 *   <li>{@code reg_code.issue}：明文码只在这一次回执里出现，{@code reg_code.list} 的行不带；</li>
 *   <li>{@code account.delete} / {@code reg_code.revoke}：没有返回值，回执 {@code data: {}}。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class AccountMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final AccountService accountService;
    private final TokenService tokenService;
    private final RegCodeService regCodeService;
    private final MessageCodec codec;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        binding.on(MessageType.ACCOUNT_CREATE, (principal, data) ->
                accountService.register(data.bind(AccountRegisterRequest.class)));
        binding.on(MessageType.ACCOUNT_DELETE, (principal, data) -> {
            accountService.delete(data.requiredText("account"));
            return null;
        });
        binding.on(MessageType.TOKEN_ISSUE, (principal, data) -> {
            String account = data.requiredText("account");          // 路径参数先于请求体校验
            AccountTokenRequest body = tokenRequest(data);
            int ttl = body == null ? AccountTokenRequest.DEFAULT_TTL_SECONDS : body.effectiveTtlSeconds();
            return tokenService.issueForAccount(account, ttl);
        });
        binding.on(MessageType.ACCOUNT_LIST, (principal, data) ->
                accountService.list(data.longOr("page", 1), data.longOr("page_size", 20),
                        data.text("keyword"), data.optionalBoolean("online"), data.optionalBoolean("accepting_tasks")));
        binding.on(MessageType.ACCOUNT_GET, (principal, data) ->
                accountService.detail(data.requiredText("account")));

        binding.on(MessageType.REG_CODE_ISSUE, (principal, data) -> {
            RegCodeIssueRequest bound = data.bindOptional(RegCodeIssueRequest.class);
            RegCodeIssueRequest request = bound == null ? new RegCodeIssueRequest(null, null, null) : bound;
            return regCodeService.issueDetailed(request.label(), request.account(), request.expiresHours());
        });
        binding.on(MessageType.REG_CODE_REVOKE, (principal, data) -> {
            regCodeService.revoke(data.requiredLong("reg_code_id"));
            return null;
        });
        binding.on(MessageType.REG_CODE_LIST, (principal, data) ->
                regCodeService.list(data.longOr("page", 1), data.longOr("page_size", 20)));
    }

    /** {@code {account, ttl_seconds?}}：摘掉 {@code account} 后的剩余字段就是原请求体（全可空）。 */
    AccountTokenRequest tokenRequest(MessageData data) {
        JsonNode body = HandlerSupport.without(data, "account");
        return body == null || body.isEmpty() ? null : codec.bindRequired(body, AccountTokenRequest.class);
    }
}
