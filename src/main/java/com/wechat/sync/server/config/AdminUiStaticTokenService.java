package com.wechat.sync.server.config;

import com.wechat.sync.server.account.dto.AccountTokenVO;
import com.wechat.sync.server.account.service.TokenService;
import fun.commons.framework4j.accesstoken.config.AccessTokenProperties;
import fun.commons.framework4j.accesstoken.core.AccessTokenGenerator;
import fun.commons.framework4j.accesstoken.core.TokenKeyBuilder;
import fun.commons.framework4j.accesstoken.util.TokenUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

/**
 * admin-ui 静态令牌的后端兑换：静态串（yml {@code wx-sync.admin-ui-token}）本身不是
 * JWT，过不了框架 accesstoken 校验——本服务把它兑换成一枚真实 admin JWT（uid=
 * {@value #STATIC_UID}，独立 policy key），缓存在内存里，SPA 全程只持静态串，无任何刷新动作。
 *
 * <p><b>缓存不能只看 JWT 的 {@code exp}</b>（2026-11-25 实测）：框架的 access 会话在 Redis 里是
 * <b>闲置滑动窗口</b>——键 TTL 等于策略的 {@code renew-increment}（1800 秒），每次鉴权通过才续满；
 * JWT 的 {@code exp}（admin 7200 秒）只是硬上限，写在会话的 {@code hardExpireAt} 里。管理台闲置
 * 超过 30 分钟，Redis 会话就先于 JWT 过期而消失，此时下游拦截器一律回 10201。所以复用缓存的 JWT
 * 之前先查一次会话键是否还在（一次 Redis {@code EXISTS}），不在就当场重签——否则要等到
 * {@link #RENEW_AFTER_MS} 才会换新，期间用同一个固定串重新登录也会失败。
 *
 * <p><b>会话键在，也未必还轮得到缓存的那一枚</b>（2026-11-28 实测）：会话是「一个主体同时只有一枚有效」，
 * 元数据里记着当前有效的 nonce。同一个主体在别处又签了一枚（另一个服务实例，或对着同一个 Redis 跑集成测试的
 * JVM），这边缓存的 JWT 就被框架判成 10205「账号已在别处登录」。只查会话键在不在的话，这个进程的管理台会一直
 * 被挡在外面，直到重启。所以取回元数据、对一下 nonce，对不上也当场重签。
 */
@Slf4j
@Service
public class AdminUiStaticTokenService {

    /** 静态串会话的主体（独立 policy key，与管理员手签的 admin 令牌互不影响）。 */
    static final String STATIC_UID = "admin-ui-static";

    /** 缓存 JWT 的最长复用时间：admin 策略 TTL 7200 秒，提前 200 秒换新。 */
    private static final long RENEW_AFTER_MS = 7000_000L;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final TokenService tokenService;
    private final AccessTokenGenerator accessTokenGenerator;
    private final AccessTokenProperties accessTokenProperties;
    private final StringRedisTemplate redis;

    @Value("${wx-sync.admin-ui-token:}")
    private String staticToken;

    /** 缓存的一枚兑换 JWT 与它的来历：整体替换，读到的这一份里各字段永远配套。 */
    record Cached(String jwt, String nonce, String staticToken, long mintedAt) {
        /** 还能不能原样复用：非空、对应同一个静态串、未到换新时间。 */
        boolean reusableFor(String want) {
            return !jwt.isEmpty() && staticToken.equals(want)
                    && System.currentTimeMillis() - mintedAt <= RENEW_AFTER_MS;
        }
    }

    private static final Cached NONE = new Cached("", null, "", 0);

    /** 内存缓存 */
    private final AtomicReference<Cached> cached = new AtomicReference<>(NONE);

    public AdminUiStaticTokenService(TokenService tokenService,
                                     AccessTokenGenerator accessTokenGenerator,
                                     AccessTokenProperties accessTokenProperties,
                                     @Qualifier("accessTokenStringRedisTemplate") StringRedisTemplate redis) {
        this.tokenService = tokenService;
        this.accessTokenGenerator = accessTokenGenerator;
        this.accessTokenProperties = accessTokenProperties;
        this.redis = redis;
    }

    /** 静态串是否命中配置（登录校验口径）。 */
    public boolean matches(String candidate) {
        return staticToken != null && !staticToken.isBlank() && staticToken.equals(candidate);
    }

    /** 静态串 → 可过 @RequiresToken 的真实 admin JWT（缓存 + 到期换新 + 会话失效自愈）。 */
    public String resolveJwt() {
        String want = String.valueOf(staticToken);
        Cached snap = cached.get();
        // 快路径不加锁：Redis 查询不串行化所有管理台请求
        if (snap.reusableFor(want) && isSessionCurrent(snap)) {
            return snap.jwt();
        }
        synchronized (this) {
            Cached now = cached.get();
            if (now != snap && now.reusableFor(want)) {
                return now.jwt();        // 等锁期间别的线程已经重签过
            }
            mint(want);
            return cached.get().jwt();
        }
    }

    /** JWT 剩余秒数（供日志/诊断；解析失败返 0）。 */
    public long jwtTtlSeconds(String jwt) {
        try {
            return Math.max(0, Long.parseLong(claim(jwt, "exp")) - System.currentTimeMillis() / 1000);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 缓存的那一枚是否还轮得到（键拼法与 {@code TokenService#revokeAccessSessions} 同源）。两种情况都要重签：
     * 会话键不在了（闲置超过滑动窗口、被吊销、硬过期后被框架删掉）；键在、但元数据里的 nonce 已经是别处新签的那一枚。
     *
     * <p>Redis 本身不可用时保守返回 true：交给下游拦截器裁决——重签同样依赖 Redis，必然失败，
     * 没必要在故障期间把缓存丢掉。
     */
    private boolean isSessionCurrent(Cached snap) {
        try {
            String keyHash = TokenUtils.calculateKeyHash(STATIC_UID, accessTokenProperties.getHashSalt());
            String key = TokenKeyBuilder.accessMetadata(
                    accessTokenGenerator.getAppName(), TokenService.ADMIN_TYPE, keyHash);
            String meta = redis.opsForValue().get(key);
            if (meta == null) {
                return false;
            }
            if (snap.nonce() == null || snap.nonce().isEmpty()) {
                return true;            // 解析不出这枚 JWT 的 nonce（不该发生）：退回只看会话在不在
            }
            JsonNode current = MAPPER.readTree(meta).path("nonce");
            return !current.isTextual() || current.asText().isEmpty() || snap.nonce().equals(current.asText());
        } catch (Exception e) {
            log.warn("[AdminUi] 检查会话存活失败，沿用缓存 JWT: {}", e.getMessage());
            return true;
        }
    }

    private void mint(String want) {
        AccountTokenVO pair = tokenService.issueAdminToken(STATIC_UID, null);
        cached.set(new Cached(pair.accessToken(), claim(pair.accessToken(), "nonce"), want, System.currentTimeMillis()));
        log.info("[AdminUi] 静态令牌已兑换 admin JWT（uid={}，ttl={}s）", STATIC_UID, pair.expiresAt());
    }

    /** JWT 载荷里的一个字符串声明；不是合法的 JWT、或没有这个声明时返回 null。 */
    private static String claim(String jwt, String name) {
        try {
            String[] parts = jwt.split("\\.");
            JsonNode value = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1])).get(name);
            return value == null || value.isNull() ? null : value.asText();
        } catch (Exception e) {
            return null;
        }
    }
}
