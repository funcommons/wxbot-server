package com.wechat.sync.server.config;

import com.wechat.sync.server.account.dto.AccountTokenVO;
import com.wechat.sync.server.account.service.TokenService;
import fun.commons.framework4j.accesstoken.config.AccessTokenProperties;
import fun.commons.framework4j.accesstoken.core.AccessTokenGenerator;
import fun.commons.framework4j.accesstoken.util.TokenUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

/**
 * admin-ui 静态令牌兑换服务的单测（纯 Mockito，零 Spring 上下文、零 Redis）。
 *
 * <p>锚定框架会话的实测语义（2026-11-25 / 2026-11-28）：access 会话在 Redis 里是 1800 秒闲置滑动窗口，
 * JWT 的 {@code exp} 只是硬上限；会话元数据是「一个主体一份」，里面记着当前有效那一枚的 nonce。
 * 两个回归用例：{@link #remintsOnceSessionGoneFromRedis}（会话键没了）与
 * {@link #remintsWhenAnotherTokenWasIssuedForTheSameSubject}（同一个主体在别处又签了一枚，缓存的那枚被判 10205）。
 */
@ExtendWith(MockitoExtension.class)
class AdminUiStaticTokenServiceTest {

    private static final String STATIC_TOKEN = "static-token-1";
    private static final String STATIC_UID = AdminUiStaticTokenService.STATIC_UID;
    private static final String SESSION_KEY =
            "wechat-sync-server:accesstoken:admin:" + TokenUtils.calculateKeyHash("admin-ui-static", "salt");

    @Mock private TokenService tokenService;
    @Mock private AccessTokenGenerator accessTokenGenerator;
    @Mock private AccessTokenProperties accessTokenProperties;
    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> session;

    private AdminUiStaticTokenService service;

    @BeforeEach
    void setUp() {
        service = new AdminUiStaticTokenService(tokenService, accessTokenGenerator,
                accessTokenProperties, redis);
        ReflectionTestUtils.setField(service, "staticToken", STATIC_TOKEN);
    }

    @Test
    void firstCallMintsForStaticUidWithoutTouchingRedis() {
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")));

        assertThat(service.resolveJwt()).isEqualTo(jwt("n1"));
        then(redis).shouldHaveNoInteractions();
    }

    @Test
    void reusesCachedJwtWhileSessionCurrent() {
        sessionIs("n1");
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")));
        String first = service.resolveJwt();

        assertThat(service.resolveJwt()).isEqualTo(first);

        then(tokenService).should(times(1)).issueAdminToken(STATIC_UID, null);
    }

    /** 回归用例（2026-11-25）：Redis 会话没了（管理台闲置超过滑动窗口）→ 立即重签，只重签一次。 */
    @Test
    void remintsOnceSessionGoneFromRedis() {
        stubSessionKey();
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")), pair(jwt("n2")));
        given(redis.opsForValue()).willReturn(session);
        given(session.get(SESSION_KEY)).willReturn(meta("n1"), null, meta("n2"));   // 活 → 没了 → 新会话活着
        String before = service.resolveJwt();

        assertThat(service.resolveJwt()).isEqualTo(before);                // 会话还在，继续复用
        String after = service.resolveJwt();                                // 会话已消失
        String again = service.resolveJwt();                                // 新会话活着，不再重签

        assertThat(after).isEqualTo(jwt("n2")).isNotEqualTo(before);
        assertThat(again).isEqualTo(jwt("n2"));
        then(tokenService).should(times(2)).issueAdminToken(STATIC_UID, null);
    }

    /**
     * 回归用例（2026-11-28）：会话键还在，但元数据里的 nonce 已经是别处新签的那一枚（另一个服务实例，或对着同一个
     * Redis 跑集成测试的 JVM）。只查会话键在不在时，缓存的那枚每次都被框架判 10205「账号已在别处登录」，
     * 管理台一直进不去，直到进程重启。现在：nonce 对不上就当场重签，之后照常复用。
     */
    @Test
    void remintsWhenAnotherTokenWasIssuedForTheSameSubject() {
        stubSessionKey();
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")), pair(jwt("n2")));
        given(redis.opsForValue()).willReturn(session);
        given(session.get(SESSION_KEY)).willReturn(meta("n1"), meta("n9"), meta("n2"));
        String before = service.resolveJwt();

        assertThat(service.resolveJwt()).isEqualTo(before);                // 会话里记的还是自己这一枚
        assertThat(service.resolveJwt()).isEqualTo(jwt("n2"));              // 换成了别处签的 n9：当场重签
        assertThat(service.resolveJwt()).isEqualTo(jwt("n2"));              // 新的这一枚是当前有效的：不再重签

        then(tokenService).should(times(2)).issueAdminToken(STATIC_UID, null);
    }

    /** 解析不出缓存 JWT 的 nonce（不该发生）：退回老口径——只看会话键在不在。 */
    @Test
    void fallsBackToExistenceCheckWhenNonceIsUnreadable() {
        stubSessionKey();
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair("not-a-jwt"), pair(jwt("n2")));
        given(redis.opsForValue()).willReturn(session);
        given(session.get(SESSION_KEY)).willReturn(meta("whatever"), null);

        assertThat(service.resolveJwt()).isEqualTo("not-a-jwt");
        assertThat(service.resolveJwt()).as("会话在，解析不出 nonce 就不折腾").isEqualTo("not-a-jwt");
        assertThat(service.resolveJwt()).as("会话没了照旧重签").isEqualTo(jwt("n2"));

        then(tokenService).should(times(2)).issueAdminToken(STATIC_UID, null);
    }

    /** 读的是这枚 JWT 自己的会话键（uid=admin-ui-static 的 admin 型会话），不是别的键。 */
    @Test
    void probesTheSessionKeyOfTheStaticUid() {
        stubSessionKey();
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")));
        given(redis.opsForValue()).willReturn(session);
        given(session.get(SESSION_KEY)).willReturn(meta("n1"));
        service.resolveJwt();

        service.resolveJwt();

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        then(session).should(times(1)).get(key.capture());
        assertThat(key.getValue())
                .startsWith("wechat-sync-server:accesstoken:admin:")
                .isNotEqualTo("wechat-sync-server:accesstoken:admin:"
                        + TokenUtils.calculateKeyHash("some-other-uid", "salt"));
    }

    /** Redis 故障时保守沿用缓存：重签同样依赖 Redis，丢缓存只会让故障更糟。 */
    @Test
    void keepsCachedJwtWhenRedisCheckFails() {
        stubSessionKey();
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")));
        service.resolveJwt();
        given(redis.opsForValue()).willReturn(session);
        given(session.get(SESSION_KEY)).willThrow(new DataAccessResourceFailureException("redis down"));

        assertThat(service.resolveJwt()).isEqualTo(jwt("n1"));
        then(tokenService).should(times(1)).issueAdminToken(STATIC_UID, null);
    }

    /** 元数据不是合法 JSON（读不出 nonce）：同样保守沿用缓存，交给下游拦截器裁决。 */
    @Test
    void keepsCachedJwtWhenSessionMetadataIsUnreadable() {
        stubSessionKey();
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")));
        service.resolveJwt();
        given(redis.opsForValue()).willReturn(session);
        given(session.get(SESSION_KEY)).willReturn("not json");

        assertThat(service.resolveJwt()).isEqualTo(jwt("n1"));
        then(tokenService).should(times(1)).issueAdminToken(STATIC_UID, null);
    }

    /** 到达换新时间（签发后 7000 秒）照旧重签——原有行为不变（此时不查 Redis）。 */
    @Test
    void remintsAfterRenewWindow() {
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")), pair(jwt("n2")));
        service.resolveJwt();
        @SuppressWarnings("unchecked")
        AtomicReference<AdminUiStaticTokenService.Cached> cached =
                (AtomicReference<AdminUiStaticTokenService.Cached>) ReflectionTestUtils.getField(service, "cached");
        cached.set(new AdminUiStaticTokenService.Cached(
                jwt("n1"), "n1", STATIC_TOKEN, System.currentTimeMillis() - 7001_000L));

        assertThat(service.resolveJwt()).isEqualTo(jwt("n2"));
        then(redis).shouldHaveNoInteractions();
    }

    /** 配置热改（静态串换了）→ 旧缓存作废，重签。原有行为不变。 */
    @Test
    void remintsWhenStaticTokenConfigChanged() {
        given(tokenService.issueAdminToken(STATIC_UID, null)).willReturn(pair(jwt("n1")), pair(jwt("n2")));
        service.resolveJwt();
        ReflectionTestUtils.setField(service, "staticToken", "static-token-2");

        assertThat(service.resolveJwt()).isEqualTo(jwt("n2"));
        assertThat(service.matches("static-token-1")).isFalse();
        assertThat(service.matches("static-token-2")).isTrue();
    }

    /** 诊断用：缓存 JWT 的剩余秒数按 exp 倒数；解析不了返 0。 */
    @Test
    void ttlOfCachedJwtCountsDownToItsExp() {
        assertThat(service.jwtTtlSeconds(jwt("n1"))).isGreaterThan(7100L);
        assertThat(service.jwtTtlSeconds("not-a-jwt")).isZero();
    }

    // ---------------------------------------------------------------- 夹具

    private void stubSessionKey() {
        given(accessTokenGenerator.getAppName()).willReturn("wechat-sync-server");
        given(accessTokenProperties.getHashSalt()).willReturn("salt");
    }

    /** Redis 里会话键的取值，之后每次读到的是 nonce 那一枚。 */
    private void sessionIs(String nonce) {
        stubSessionKey();
        given(redis.opsForValue()).willReturn(session);
        given(session.get(SESSION_KEY)).willReturn(meta(nonce));
    }

    /** 框架写在会话键里的元数据（节选）：当前有效那一枚的 nonce + 硬过期时间。 */
    private static String meta(String nonce) {
        return "{\"nonce\":\"" + nonce + "\",\"hardExpireAt\":1795800000,\"policySnapshot\":{\"maxUsage\":-1}}";
    }

    /** 一枚形态上说得过去的 JWT：只有载荷里的 exp / nonce 会被读到。 */
    private static String jwt(String nonce) {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String header = b64.encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8));
        String payload = b64.encodeToString(("{\"exp\":" + (System.currentTimeMillis() / 1000 + 7200)
                + ",\"type\":\"admin\",\"nonce\":\"" + nonce + "\"}").getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".sig";
    }

    private static AccountTokenVO pair(String accessToken) {
        return new AccountTokenVO(accessToken, "refresh-" + accessToken, "2026-11-28T02:00:00+08:00");
    }
}
