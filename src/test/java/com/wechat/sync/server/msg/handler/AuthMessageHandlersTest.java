package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.account.dto.AccountTokenRequest;
import com.wechat.sync.server.account.dto.AccountTokenVO;
import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.account.service.RegCodeService;
import com.wechat.sync.server.auth.dto.RegisterRequest;
import com.wechat.sync.server.auth.dto.RegisterVO;
import com.wechat.sync.server.msg.MessageHandler;
import com.wechat.sync.server.msg.MessagePrincipal;
import com.wechat.sync.server.msg.MessageType;
import com.wechat.sync.server.msg.MessageValidationException;
import fun.commons.framework4j.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@code auth.register} / {@code auth.refresh} 处理器单测（原 {@code AuthControllerTest} 的用例搬过来）：
 * 一次性码换「账号 + 令牌对」（签的是缺省 90 天）、码被拒不签令牌、续期把三字段整体透传、
 * 轮换族的失败码（10210 / 10211 / 10212）原样上抛。
 */
@ExtendWith(MockitoExtension.class)
class AuthMessageHandlersTest extends HandlerTestSupport {

    private static final String ACCOUNT = "wxid_t9test_a";

    @Mock private RegCodeService regCodeService;
    @Mock private TokenService tokenService;

    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() throws Exception {
        handlers = registered(new AuthMessageHandlers(regCodeService, tokenService));
    }

    @Test
    void registerTradesTheOneShotCodeForTheAccountPlusTokenPair() throws Exception {
        RegisterRequest request = new RegisterRequest("wxreg_t9", ACCOUNT, "wxid_t9", "host-t9", "4.2.0.11");
        given(regCodeService.registerWithCode(request)).willReturn(ACCOUNT);
        given(tokenService.issueForAccount(ACCOUNT, AccountTokenRequest.DEFAULT_TTL_SECONDS))
                .willReturn(new AccountTokenVO("acc-t9", "ref-t9", "2026-11-11T00:00:00Z"));

        Object result = handlers.get(MessageType.AUTH_REGISTER).handle(MessagePrincipal.ANONYMOUS, data(
                "{\"reg_code\":\"wxreg_t9\",\"account\":\"" + ACCOUNT + "\",\"wxid\":\"wxid_t9\","
                        + "\"hostname\":\"host-t9\",\"client_version\":\"4.2.0.11\"}"));

        assertThat(result).isEqualTo(new RegisterVO(ACCOUNT, "acc-t9", "ref-t9", "2026-11-11T00:00:00Z"));
    }

    /** 码不对（10400 / 10402 …由 service 定）就到此为止：令牌态在 Redis、无回滚语义，不能先签后建号。 */
    @Test
    void registerIssuesNoTokenWhenTheCodeIsRejected() throws Exception {
        given(regCodeService.registerWithCode(any())).willThrow(new ApiException(10400, "注册码不存在"));

        assertThatThrownBy(() -> handlers.get(MessageType.AUTH_REGISTER).handle(MessagePrincipal.ANONYMOUS,
                data("{\"reg_code\":\"wxreg_t9\",\"account\":\"" + ACCOUNT + "\",\"wxid\":\"wxid_t9\",\"hostname\":\"host-t9\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10400));
        verifyNoInteractions(tokenService);
    }

    /** 入参约束仍是原 {@code @Valid @RequestBody} 那一套：缺 data → 10103，缺必填 → 10100（网关翻译）。 */
    @Test
    void registerRequiresACompleteBody() throws Exception {
        assertThatThrownBy(() -> handlers.get(MessageType.AUTH_REGISTER).handle(MessagePrincipal.ANONYMOUS, data(null)))
                .as("整条消息没带 data")
                .isInstanceOf(HttpMessageNotReadableException.class);

        assertThatThrownBy(() -> handlers.get(MessageType.AUTH_REGISTER).handle(MessagePrincipal.ANONYMOUS,
                data("{\"client_version\":\"1.0\"}")))
                .isInstanceOfSatisfying(MessageValidationException.class,
                        e -> assertThat(rejectedFields(e))
                                .containsExactlyInAnyOrder("regCode", "account", "wxid", "hostname"));

        assertThatThrownBy(() -> handlers.get(MessageType.AUTH_REGISTER).handle(MessagePrincipal.ANONYMOUS,
                data("{\"reg_code\":\"c\",\"account\":\"bad account!\",\"wxid\":\"w\",\"hostname\":\"h\"}")))
                .isInstanceOfSatisfying(MessageValidationException.class,
                        e -> assertThat(rejectedFields(e)).as("account 的字符集约束").containsExactly("account"));
        verifyNoInteractions(regCodeService, tokenService);
    }

    @Test
    void refreshForwardsTheRefreshTokenAndPassesThePairThrough() throws Exception {
        AccountTokenVO rotated = new AccountTokenVO("acc-2", "ref-2", "2026-11-12T00:00:00Z");
        given(tokenService.refreshForClient("ref-t9")).willReturn(rotated);
        MessagePrincipal refresh = new MessagePrincipal(MessagePrincipal.Kind.CLIENT_REFRESH, ACCOUNT,
                TokenService.CLIENT_TYPE, Map.of(TokenService.CLAIM_ACCOUNT, ACCOUNT), 0);

        Object result = handlers.get(MessageType.AUTH_REFRESH).handle(refresh, data("{\"refresh_token\":\"ref-t9\"}"));

        assertThat(result).as("access / refresh / expires_at 三字段整体透传").isSameAs(rotated);
    }

    /** 旧 refresh 被复用 → 10211 且整族撤销：处理器不吞不换码，由 service 定。 */
    @Test
    void refreshPropagatesTheRotationFailures() throws Exception {
        given(tokenService.refreshForClient("ref-t9"))
                .willThrow(new ApiException(10211, "refresh token 已被使用，令牌族已撤销"));

        assertThatThrownBy(() -> handlers.get(MessageType.AUTH_REFRESH).handle(MessagePrincipal.ANONYMOUS,
                data("{\"refresh_token\":\"ref-t9\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10211));
    }

    @Test
    void refreshRequiresTheTokenField() throws Exception {
        assertThatThrownBy(() -> handlers.get(MessageType.AUTH_REFRESH).handle(MessagePrincipal.ANONYMOUS, data("{}")))
                .isInstanceOfSatisfying(MessageValidationException.class,
                        e -> assertThat(rejectedFields(e)).containsExactly("refreshToken"));
        for (String absent : new String[]{null, "null"}) {
            assertThatThrownBy(() -> handlers.get(MessageType.AUTH_REFRESH).handle(MessagePrincipal.ANONYMOUS, data(absent)))
                    .as("data=" + absent)
                    .isInstanceOf(HttpMessageNotReadableException.class);
        }
        verifyNoInteractions(tokenService);
    }

    private static List<String> rejectedFields(MessageValidationException e) {
        return e.violation().getBindingResult().getFieldErrors().stream().map(FieldError::getField).toList();
    }
}
