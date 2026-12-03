package com.wechat.sync.server.msg;

import com.wechat.sync.server.account.service.TokenService;
import com.wechat.sync.server.config.AdminUiStaticTokenService;
import com.wechat.sync.server.subscription.entity.WxConsumerEntity;
import com.wechat.sync.server.subscription.service.DeliveryService;
import fun.commons.framework4j.accesstoken.annotation.RequiresToken;
import fun.commons.framework4j.accesstoken.config.AccessTokenProperties;
import fun.commons.framework4j.accesstoken.context.TokenContext;
import fun.commons.framework4j.accesstoken.core.AccessTokenGenerator;
import fun.commons.framework4j.accesstoken.exception.AuthException;
import fun.commons.framework4j.accesstoken.interceptor.AccessTokenValidationStrategy;
import fun.commons.framework4j.accesstoken.interceptor.RefreshTokenValidationStrategy;
import fun.commons.framework4j.accesstoken.interceptor.RoleAuthorizer;
import fun.commons.framework4j.accesstoken.util.TokenUtils;
import fun.commons.framework4j.api.ApiCode;
import fun.commons.framework4j.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * 消息接口的令牌解析：一个令牌 → 一个 {@link MessagePrincipal}（MESSAGE_API_DESIGN §7.1）。
 *
 * <p>推送 / 拉取 / WebSocket 三处入口不带 {@code @RequiresToken}（{@code auth.register} 允许匿名），
 * 所以鉴权不能交给拦截器。这里<b>复用框架的同一套校验件</b>而不是另写一遍：
 * <ul>
 *   <li>{@link TokenUtils#parseToken} 验签并解出 claims；</li>
 *   <li>{@link AccessTokenValidationStrategy} / {@link RefreshTokenValidationStrategy} 做 Redis 会话、
 *       吊销、硬上限、重用检测并<b>续闲置窗口</b>（与拦截器同款，所以消息接口上的每次调用
 *       也等于一次轮询续期）；</li>
 *   <li>{@link RoleAuthorizer} 做角色校验（client 令牌须带 {@code client} 角色、admin 须带
 *       {@code admin}），与原 REST 控制器上的注解逐字段等价。</li>
 * </ul>
 * 两个策略的 {@code validate} 不读 Servlet 入参，传 null 即可。
 *
 * <p>可接受的令牌种类与 HTTP 相同：
 * <ul>
 *   <li>client access 令牌 → {@link MessagePrincipal.Kind#CLIENT}；</li>
 *   <li>client refresh 令牌 → {@link MessagePrincipal.Kind#CLIENT_REFRESH}（只能发 {@code auth.refresh}）；</li>
 *   <li>admin 令牌 → {@link MessagePrincipal.Kind#ADMIN}；</li>
 *   <li>管理台固定串 → 同 admin（服务端透明重签，主体视为无硬上限）；</li>
 *   <li>consumer 的 {@code poll_token} → {@link MessagePrincipal.Kind#CONSUMER}（非 JWT，走
 *       {@link DeliveryService#authenticateConsumer}）。</li>
 * </ul>
 * 令牌无效一律抛 {@link MessageAuthException}（整批拒绝）；没带令牌返回匿名主体，
 * 由网关按「批次里是否有 {@code auth.register} 之外的消息」决定 10200 还是放行。
 */
@Slf4j
@Component
public class MessageAuthenticator {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final String CLAIM_TYPE = TokenService.CLAIM_TYPE;
    private static final String TYPE_REFRESH = "refresh";

    /** 三个校验档（合成注解实例，仅供框架策略读取；属性与 framework4j {@code @RequiresToken} 的用法逐字段一致）。 */
    private final RequiresToken clientAccess = requiresToken(TokenService.CLIENT_TYPE, "access",
            new String[]{TokenService.ROLE_CLIENT});
    private final RequiresToken adminAccess = requiresToken(TokenService.ADMIN_TYPE, "access",
            new String[]{TokenService.ROLE_ADMIN});
    private final RequiresToken clientRefresh = requiresToken(TokenService.CLIENT_TYPE, TYPE_REFRESH, new String[0]);

    private final AccessTokenProperties properties;
    private final AccessTokenValidationStrategy accessStrategy;
    private final RefreshTokenValidationStrategy refreshStrategy;
    private final RoleAuthorizer roleAuthorizer = new RoleAuthorizer();
    private final DeliveryService deliveryService;
    private final AdminUiStaticTokenService staticTokenService;

    public MessageAuthenticator(AccessTokenProperties properties,
                                AccessTokenGenerator generator,
                                @Qualifier("accessTokenStringRedisTemplate") StringRedisTemplate redis,
                                DeliveryService deliveryService,
                                AdminUiStaticTokenService staticTokenService) {
        this.properties = properties;
        this.accessStrategy = new AccessTokenValidationStrategy(generator, redis);
        this.refreshStrategy = new RefreshTokenValidationStrategy(generator, redis);
        this.deliveryService = deliveryService;
        this.staticTokenService = staticTokenService;
    }

    /**
     * 从 {@code Authorization} 头解析：缺头或非 Bearer → 匿名；其余见 {@link #authenticate(String)}。
     */
    public MessagePrincipal fromAuthorizationHeader(String header) {
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return MessagePrincipal.ANONYMOUS;
        }
        return authenticate(header.substring(BEARER_PREFIX.length()));
    }

    /** 是否「没带令牌」（供调用方先判匿名再做类型检查）。 */
    public static boolean isAnonymous(MessagePrincipal principal) {
        return principal == null || principal.is(MessagePrincipal.Kind.ANONYMOUS);
    }

    /**
     * 解析一枚令牌。
     *
     * @throws MessageAuthException 令牌无效（码同现有接口：10201 / 10202 / 10207 / 10208 / 1021x / 10300）
     */
    public MessagePrincipal authenticate(String token) {
        String raw = token == null ? "" : token.trim();
        if (raw.isEmpty()) {
            return MessagePrincipal.ANONYMOUS;
        }
        // 管理台固定串：透明换成真实 admin JWT（可能当场重签），对客户端无感
        boolean managed = staticTokenService.matches(raw);
        String jwt = managed ? staticTokenService.resolveJwt() : raw;
        if (isJwtShaped(jwt)) {
            return authenticateJwt(jwt, managed);
        }
        return authenticateConsumer(raw);
    }

    // ------------------------------------------------------------------ JWT

    private MessagePrincipal authenticateJwt(String jwt, boolean managed) {
        Map<String, Object> claims;
        try {
            claims = TokenUtils.parseToken(jwt, properties.getSecretKey());
        } catch (AuthException e) {
            throw authFailure(e);
        }
        String type = claims.get(CLAIM_TYPE) == null ? "" : String.valueOf(claims.get(CLAIM_TYPE));
        RequiresToken gate;
        MessagePrincipal.Kind kind;
        switch (type) {
            case TokenService.CLIENT_TYPE -> {
                gate = clientAccess;
                kind = MessagePrincipal.Kind.CLIENT;
            }
            case TokenService.ADMIN_TYPE -> {
                gate = adminAccess;
                kind = MessagePrincipal.Kind.ADMIN;
            }
            case TYPE_REFRESH -> {
                gate = clientRefresh;
                kind = MessagePrincipal.Kind.CLIENT_REFRESH;
            }
            default -> throw new MessageAuthException(ApiCode.FORBIDDEN.getCode(), "令牌类型不受支持: " + type);
        }
        try {
            boolean ok = kind == MessagePrincipal.Kind.CLIENT_REFRESH
                    ? refreshStrategy.validate(gate, claims, null)
                    : accessStrategy.validate(gate, claims, null);
            if (ok && kind != MessagePrincipal.Kind.CLIENT_REFRESH) {
                // refresh 不声明角色（client refresh 令牌只换令牌对），其余按角色全匹配
                roleAuthorizer.check(gate);
            }
            TokenContext.ContextData context = TokenContext.getContext();
            Map<String, Object> sessionClaims = context == null ? claims : context.claims();
            return new MessagePrincipal(kind, subject(kind, sessionClaims), context == null ? type : context.tokenType(),
                    sessionClaims, managed ? 0 : hardExpireAt(claims, context));
        } catch (AuthException e) {
            throw authFailure(e);
        } catch (MessageAuthException e) {
            throw e;
        } catch (Exception e) {
            // 框架策略把存储访问等受检异常声明为 Exception：这不是「令牌无效」，不能报成 10202 让客户端丢令牌。
            // 自己抛的 MessageAuthException（10300 等）是确定性结论，照常上抛；其余才归为中间件故障并留痕
            log.warn("[Msg] 令牌校验异常（type={}）: {}", type, e.toString(), e);
            throw new MessageAuthException(ApiCode.MIDDLEWARE_ERROR.getCode(), "令牌校验失败（会话存储异常）");
        } finally {
            TokenContext.clear();    // 主体自己携带 claims，线程上下文由 MessagePrincipal#call 按需重绑
        }
    }

    /** 主体的稳定标识：client 取 claims.account，refresh 令牌回落 jti，admin 取 claims.uid。 */
    private String subject(MessagePrincipal.Kind kind, Map<String, Object> claims) {
        String key = kind == MessagePrincipal.Kind.ADMIN ? TokenService.CLAIM_UID : TokenService.CLAIM_ACCOUNT;
        Object value = claims.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            if (kind == MessagePrincipal.Kind.CLIENT_REFRESH) {
                Object jti = claims.get("jti");
                if (jti != null) {
                    return "refresh:" + jti;
                }
            }
            throw new MessageAuthException(ApiCode.FORBIDDEN.getCode(),
                    "令牌缺少 " + key + " claim，无法定位归属");
        }
        return String.valueOf(value);
    }

    /** 硬上限：JWT 的 exp（epoch 秒）；缺失时按会话剩余秒数估算。 */
    private long hardExpireAt(Map<String, Object> claims, TokenContext.ContextData context) {
        Object exp = claims.get("exp");
        if (exp instanceof Number n) {
            return n.longValue();
        }
        if (exp instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                // 落到会话估算
            }
        }
        return context == null || context.expireSeconds() <= 0
                ? 0 : Instant.now().getEpochSecond() + context.expireSeconds();
    }

    private MessageAuthException authFailure(AuthException e) {
        int code = e.getCode() > 0 ? e.getCode() : ApiCode.TOKEN_INVALID.getCode();
        String message = e.getMessage() == null || e.getMessage().isBlank()
                ? defaultMessage(code) : e.getMessage();
        return new MessageAuthException(code, message);
    }

    private static String defaultMessage(int code) {
        ApiCode apiCode = ApiCode.fromCode(code);
        return apiCode == null ? "认证失败，请重新登录" : apiCode.getMessage();
    }

    // ------------------------------------------------------------------ consumer

    private MessagePrincipal authenticateConsumer(String token) {
        try {
            WxConsumerEntity consumer = deliveryService.authenticateConsumer(token);
            return new MessagePrincipal(MessagePrincipal.Kind.CONSUMER, String.valueOf(consumer.getId()),
                    null, Map.of(), 0);
        } catch (ApiException e) {
            throw new MessageAuthException(e.getCode(), e.getMessage());
        }
    }

    /** JWT 形态：恰两段点分（{@code xxx.yyy.zzz}）。consumer poll_token 不含点，不会误判。 */
    static boolean isJwtShaped(String token) {
        int dots = 0;
        for (int i = 0; i < token.length(); i++) {
            if (token.charAt(i) == '.') {
                dots++;
            }
        }
        return dots == 2 && !token.startsWith(".") && !token.endsWith(".") && !token.contains("..");
    }

    /** 两枚令牌是否指向同一主体（WebSocket 续接时校验「主体必须与原会话相同」）。 */
    public static boolean sameSubject(MessagePrincipal a, MessagePrincipal b) {
        return a != null && b != null && a.kind() == b.kind() && Objects.equals(a.subject(), b.subject());
    }

    // ------------------------------------------------------------------ 合成注解

    /** 生成一枚 {@link RequiresToken} 注解实例（框架校验策略只认注解，这里按需合成）。 */
    static RequiresToken requiresToken(String tokenType, String type, String[] roles) {
        return (RequiresToken) Proxy.newProxyInstance(RequiresToken.class.getClassLoader(),
                new Class<?>[]{RequiresToken.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "value" -> tokenType;
                    case "type" -> type;
                    case "roles" -> roles;
                    case "anyRole" -> new String[0];
                    case "exception" -> AuthException.class;
                    case "annotationType" -> RequiresToken.class;
                    case "toString" -> "RequiresToken[value=" + tokenType + ", type=" + type + "]";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }
}
