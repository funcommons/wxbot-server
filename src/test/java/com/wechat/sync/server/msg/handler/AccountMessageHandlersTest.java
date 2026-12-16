package com.wechat.sync.server.msg.handler;

import com.wechat.sync.server.account.dto.AccountRegisterRequest;
import com.wechat.sync.server.account.dto.AccountTokenRequest;
import com.wechat.sync.server.account.dto.AccountTokenVO;
import com.wechat.sync.server.account.dto.AccountVO;
import com.wechat.sync.server.account.dto.RegCodeIssueVO;
import com.wechat.sync.server.account.dto.RegCodeVO;
import com.wechat.sync.server.account.service.AccountService;
import com.wechat.sync.server.account.service.RegCodeService;
import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.common.PageVO;
import com.wechat.sync.server.msg.MessageHandler;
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

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 账号 / 令牌 / 注册码类处理器单测（原 {@code AccountAdminControllerTest} 与 {@code AuthControllerTest} 的
 * 注册码管理段搬过来）：原路径参数并入 data 后的必填与格式口径（缺失 → 10101、非数字 → 10102），
 * {@code token.issue} 的 TTL 归一化与「account 先于请求体校验」，无返回值的写操作回 {@code null}
 * （网关落成 {@code data: {}}）。
 */
@ExtendWith(MockitoExtension.class)
class AccountMessageHandlersTest extends HandlerTestSupport {

    private static final String ACCOUNT = "wxid_example0001_8316";

    @Mock private AccountService accountService;
    @Mock private TokenService tokenService;
    @Mock private RegCodeService regCodeService;

    private Map<MessageType, MessageHandler> handlers;

    @BeforeEach
    void setUp() throws Exception {
        handlers = registered(new AccountMessageHandlers(accountService, tokenService, regCodeService, codec));
    }

    // ------------------------------------------------------------ account.create / delete

    @Test
    void accountCreateBindsTheBodyAndReturnsTheVoItself() throws Exception {
        AccountRegisterRequest request = new AccountRegisterRequest(ACCOUNT, "wxid_plain");
        AccountVO vo = accountVo();
        given(accountService.register(request)).willReturn(vo);

        Object result = handlers.get(MessageType.ACCOUNT_CREATE).handle(admin(),
                data("{\"account\":\"" + ACCOUNT + "\",\"wxid\":\"wxid_plain\"}"));

        assertThat(result).isSameAs(vo);
    }

    @Test
    void accountCreateKeepsTheRequiredAccountConstraint() throws Exception {
        assertThatThrownBy(() -> handlers.get(MessageType.ACCOUNT_CREATE).handle(admin(), data("{\"wxid\":\"w\"}")))
                .isInstanceOfSatisfying(MessageValidationException.class, e ->
                        assertThat(e.violation().getBindingResult().getFieldErrors().stream()
                                .map(FieldError::getField).toList()).containsExactly("account"));
        verifyNoInteractions(accountService);
    }

    @Test
    void accountDeleteForwardsTheAccountAndHasNoReturnData() throws Exception {
        assertThat(handlers.get(MessageType.ACCOUNT_DELETE).handle(admin(), data("{\"account\":\"" + ACCOUNT + "\"}"))).isNull();
        verify(accountService).delete(ACCOUNT);

        assertThatThrownBy(() -> handlers.get(MessageType.ACCOUNT_DELETE).handle(admin(), data("{}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        verify(accountService).delete(ACCOUNT);                       // 仍然只调过上面那一次
    }

    // ------------------------------------------------------------ token.issue

    private AccountTokenVO token() {
        return new AccountTokenVO("acc", "ref", "expires");
    }

    @Test
    void tokenIssueDefaultsTheTtlToNinetyDaysWhenAbsentOrNull() throws Exception {
        AccountTokenVO vo = token();
        given(tokenService.issueForAccount(ACCOUNT, AccountTokenRequest.DEFAULT_TTL_SECONDS)).willReturn(vo);

        assertThat(handlers.get(MessageType.TOKEN_ISSUE).handle(admin(), data("{\"account\":\"" + ACCOUNT + "\"}")))
                .isSameAs(vo);
        assertThat(handlers.get(MessageType.TOKEN_ISSUE).handle(admin(),
                data("{\"account\":\"" + ACCOUNT + "\",\"ttl_seconds\":null}")))
                .as("ttl_seconds=null 也回退缺省（effectiveTtlSeconds）").isSameAs(vo);
    }

    @Test
    void tokenIssueForwardsAnExplicitTtl() throws Exception {
        AccountTokenVO vo = token();
        given(tokenService.issueForAccount(ACCOUNT, 3600)).willReturn(vo);

        assertThat(handlers.get(MessageType.TOKEN_ISSUE).handle(admin(),
                data("{\"account\":\"" + ACCOUNT + "\",\"ttl_seconds\":3600}")))
                .isSameAs(vo);
    }

    @Test
    void tokenIssueKeepsTheBodyConstraintsOfTheOldRequestRecord() throws Exception {
        assertThatThrownBy(() -> handlers.get(MessageType.TOKEN_ISSUE).handle(admin(),
                data("{\"account\":\"" + ACCOUNT + "\",\"ttl_seconds\":30}")))
                .as("ttl_seconds 最小 60 秒 → 10100")
                .isInstanceOfSatisfying(MessageValidationException.class, e ->
                        assertThat(e.violation().getBindingResult().getFieldErrors().stream()
                                .map(FieldError::getField).toList()).containsExactly("ttlSeconds"));
        assertThatThrownBy(() -> handlers.get(MessageType.TOKEN_ISSUE).handle(admin(),
                data("{\"account\":\"" + ACCOUNT + "\",\"ttl_seconds\":\"soon\"}")))
                .as("绑不上 → 10103")
                .isInstanceOf(HttpMessageNotReadableException.class);
        verifyNoInteractions(tokenService);
    }

    /** 原路径参数先于请求体校验：account 缺失 → 10101，哪怕请求体本身也不合法。 */
    @Test
    void tokenIssueReportsAMissingAccountBeforeLookingAtTheBody() throws Exception {
        for (String body : new String[]{"{}", "{\"ttl_seconds\":30}", "{\"ttl_seconds\":\"soon\"}"}) {
            assertThatThrownBy(() -> handlers.get(MessageType.TOKEN_ISSUE).handle(admin(), data(body)))
                    .as("body=%s", body)
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        }
        verifyNoInteractions(tokenService);
    }

    // ------------------------------------------------------------ account.list / account.get

    @Test
    void accountListAndGetForwardTheArguments() throws Exception {
        PageVO<AccountVO> page = new PageVO<>(List.of(accountVo()), 1, 3, 50, false);
        given(accountService.list(3L, 50L, null, null, null)).willReturn(page);
        given(accountService.list(1L, 20L, null, null, null)).willReturn(page);
        given(accountService.list(2L, 30L, "wxid_a", true, true)).willReturn(page);

        assertThat(handlers.get(MessageType.ACCOUNT_LIST).handle(admin(), data("{\"page\":3,\"page_size\":50}")))
                .isSameAs(page);
        assertThat(handlers.get(MessageType.ACCOUNT_LIST).handle(admin(), data(null)))
                .as("分页缺省 page=1 / page_size=20").isSameAs(page);
        assertThat(handlers.get(MessageType.ACCOUNT_LIST).handle(admin(), data("{\"page\":2,\"page_size\":30,"
                + "\"keyword\":\"wxid_a\",\"online\":true,\"accepting_tasks\":true}")))
                .as("在线 / 可接单与全量关键字筛选都透传").isSameAs(page);

        AccountVO vo = accountVo();
        given(accountService.detail(ACCOUNT)).willReturn(vo);
        assertThat(handlers.get(MessageType.ACCOUNT_GET).handle(admin(), data("{\"account\":\"" + ACCOUNT + "\"}")))
                .isSameAs(vo);
        assertThatThrownBy(() -> handlers.get(MessageType.ACCOUNT_GET).handle(admin(), data("{}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
    }

    // ------------------------------------------------------------ reg_code.*

    @Test
    void regCodeIssueTreatsEveryFieldAsOptional() throws Exception {
        RegCodeIssueVO vo = new RegCodeIssueVO("wxreg_plain", 5L, OffsetDateTime.now());
        given(regCodeService.issueDetailed(null, null, null)).willReturn(vo);

        assertThat(handlers.get(MessageType.REG_CODE_ISSUE).handle(admin(), data(null)))
                .as("整条消息不带 data").isSameAs(vo);
        assertThat(handlers.get(MessageType.REG_CODE_ISSUE).handle(admin(), data("{}"))).isSameAs(vo);

        given(regCodeService.issueDetailed("ops", "wxid_pre_0001", 48)).willReturn(vo);
        handlers.get(MessageType.REG_CODE_ISSUE).handle(admin(),
                data("{\"label\":\"ops\",\"account\":\"wxid_pre_0001\",\"expires_hours\":48}"));
        verify(regCodeService).issueDetailed("ops", "wxid_pre_0001", 48);
    }

    @Test
    void regCodeRevokeParsesTheIdAndReturnsNoData() throws Exception {
        assertThat(handlers.get(MessageType.REG_CODE_REVOKE).handle(admin(), data("{\"reg_code_id\":\"9\"}"))).isNull();
        verify(regCodeService).revoke(9L);
        handlers.get(MessageType.REG_CODE_REVOKE).handle(admin(), data("{\"reg_code_id\":10}"));
        verify(regCodeService).revoke(10L);

        // 非数字：原端点这里是 @PathVariable long id，框架的类型不匹配文案（10102）原样保留
        assertThatThrownBy(() -> handlers.get(MessageType.REG_CODE_REVOKE).handle(admin(), data("{\"reg_code_id\":\"abc\"}")))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(10102);
                    assertThat(e.getMessage()).isEqualTo("参数 [reg_code_id] 类型不匹配，需要类型: long");
                });
        assertThatThrownBy(() -> handlers.get(MessageType.REG_CODE_REVOKE).handle(admin(), data("{}")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getCode()).isEqualTo(10101));
        verify(regCodeService, org.mockito.Mockito.times(2)).revoke(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void regCodeListForwardsPagingAndReturnsThePageItself() throws Exception {
        PageVO<RegCodeVO> page = new PageVO<>(List.of(), 0, 2, 10, false);
        given(regCodeService.list(2L, 10L)).willReturn(page);

        assertThat(handlers.get(MessageType.REG_CODE_LIST).handle(admin(), data("{\"page\":2,\"page_size\":10}")))
                .isSameAs(page);
    }

    // ------------------------------------------------------------ 夹具

    private AccountVO accountVo() {
        OffsetDateTime created = OffsetDateTime.parse("2026-12-01T08:00:00Z");
        return new AccountVO(100L, ACCOUNT, "wxid_example0001", "dev-1", "4.0.0",
                OffsetDateTime.parse("2026-12-03T10:15:30+08:00"), OffsetDateTime.parse("2026-12-03T10:16:00+08:00"),
                created, created, false, "NEVER", null, "UNKNOWN", false, null, false, List.of(), false,
                null, null, null, null, null, null, 0L, 0L, 0L);
    }
}
