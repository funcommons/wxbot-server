package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.account.dto.AccountTokenRequest;
import com.wechat.sync.server.account.dto.AccountTokenVO;
import com.wechat.sync.server.account.service.RegCodeService;
import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.auth.dto.RefreshRequest;
import com.wechat.sync.server.auth.dto.RegisterRequest;
import com.wechat.sync.server.auth.dto.RegisterVO;
import com.wechat.sync.server.msg.MessageHandlerRegistry;
import com.wechat.sync.server.msg.MessageType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 自助认证类消息：{@code auth.register} / {@code auth.refresh}（MESSAGE_API_DESIGN §5.2 #1–#2，
 * TASK_DISPATCH §6）。
 *
 * <p>主体限定在目录里：{@code auth.register} 只许未带令牌的调用方（一次性码即凭证，6 次/分钟的限流防
 * 在线爆破 code_hash）；{@code auth.refresh} 只许 client 的 refresh 令牌。轮换语义
 * （一次性轮转 + 旧 refresh 被复用即撤销整族，失败码 10210 / 10211 / 10212 原样透传）全在
 * {@link TokenService#refreshForClient}。
 */
@Component
@RequiredArgsConstructor
public class AuthMessageHandlers implements MessageHandlerRegistry.Registrar {

    private final RegCodeService regCodeService;
    private final TokenService tokenService;

    @Override
    public void register(MessageHandlerRegistry.Binding binding) {
        binding.on(MessageType.AUTH_REGISTER, (principal, data) -> register(data.bind(RegisterRequest.class)));
        binding.on(MessageType.AUTH_REFRESH, (principal, data) ->
                tokenService.refreshForClient(data.bind(RefreshRequest.class).refreshToken()));
    }

    /**
     * 自助注册：一次性码换「账号 + 令牌对」。
     *
     * <p>事务边界：建号 + 注册码打点在 {@link RegCodeService#registerWithCode} 的一个事务里；
     * <b>签令牌放事务外</b>——令牌态在 Redis，无回滚语义，失败时账号已建不回滚（客户端换一枚码
     * 重注册会撞 10401，由管理员用 {@code token.issue} 补发令牌即可，属可接受的人工兜底）。
     * 签的是缺省 TTL（90 天，API_DESIGN §6）。
     */
    RegisterVO register(RegisterRequest request) {
        String account = regCodeService.registerWithCode(request);
        AccountTokenVO token = tokenService.issueForAccount(account, AccountTokenRequest.DEFAULT_TTL_SECONDS);
        return new RegisterVO(account, token.accessToken(), token.refreshToken(), token.expiresAt());
    }
}
