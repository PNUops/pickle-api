package kr.ac.pusan.pickle.auth;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import kr.ac.pusan.pickle.orgs.OrgAdministrationLock;
import kr.ac.pusan.pickle.orgs.OrgAccountStatusChanges;
import kr.ac.pusan.pickle.profile.ProfileValidator;
import kr.ac.pusan.pickle.profile.StudentNoUniqueness;
import kr.ac.pusan.pickle.audit.AuditService;
import kr.ac.pusan.pickle.auth.dto.AuthTokenResponse;
import kr.ac.pusan.pickle.auth.dto.LoginRequest;
import kr.ac.pusan.pickle.auth.dto.MessageResponse;
import kr.ac.pusan.pickle.auth.dto.SignupRequest;
import kr.ac.pusan.pickle.auth.dto.UserSummaryResponse;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.common.error.ErrorCodes;
import kr.ac.pusan.pickle.common.text.Texts;
import kr.ac.pusan.pickle.config.AuthProperties;
import kr.ac.pusan.pickle.consent.TermsService;
import kr.ac.pusan.pickle.workspace.InvitationClaimService;
import kr.ac.pusan.pickle.workspace.PersonalWorkspaceService;
import kr.ac.pusan.pickle.mfa.MfaLoginToken;
import kr.ac.pusan.pickle.mfa.MfaService;
import kr.ac.pusan.pickle.mail.AsyncMailDispatcher;
import kr.ac.pusan.pickle.mail.VerificationMailComposer;
import kr.ac.pusan.pickle.notification.NotificationEvent;
import kr.ac.pusan.pickle.notification.NotificationService;
import kr.ac.pusan.pickle.security.JwtService;
import kr.ac.pusan.pickle.user.User;
import kr.ac.pusan.pickle.user.UserRepository;
import kr.ac.pusan.pickle.user.UserStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Signup / verification / login / refresh-rotation / logout. */
@Service
public class AuthService {

    /**
     * Outcome of {@code POST /auth/login}: either a full token pair
     * ({@link AuthResult}) or, for an enrolled account, an MFA step-up challenge
     * ({@link MfaChallenge}) — no cookies/tokens are issued in the latter case.
     */
    public sealed interface LoginOutcome permits AuthResult, MfaChallenge {
    }

    /** Access token + user summary + raw refresh token for the cookie. */
    public record AuthResult(AuthTokenResponse body, String refreshToken) implements LoginOutcome {
    }

    /** 2FA 1단계 통과: caller must complete via {@code POST /auth/mfa} with this token. */
    public record MfaChallenge(String mfaToken) implements LoginOutcome {
    }

    /** Burned once for unknown accounts so login timing does not leak existence. */
    private static final String TIMING_EQUALIZER_HASH =
            "$2a$12$C6UzMDM.H6dfI/f/IKcEeO7uHhZ8mCEyXbNP9qhrPQicvBSl2Fx16";

    /** Suppression window for the already-registered notice mail (1 per hour). */
    private static final String NOTICE_SCOPE = "signup_notice:acct";

    private final UserRepository userRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final RefreshTokenService refreshTokenService;
    private final PersonalWorkspaceService personalWorkspaceService;
    private final InvitationClaimService invitationClaimService;
    private final PasswordEncoder passwordEncoder;
    private final PasswordPolicy passwordPolicy;
    private final ProfileValidator profileValidator;
    private final StudentNoUniqueness studentNoUniqueness;
    private final RateLimitService rateLimitService;
    private final AuditService auditService;
    private final NotificationService notificationService;
    private final JwtService jwtService;
    private final AsyncMailDispatcher mailDispatcher;
    private final VerificationMailComposer verificationMailComposer;
    private final AuthProperties authProperties;
    private final MfaService mfaService;
    private final TermsService termsService;
    private final TransactionTemplate transactionTemplate;
    private final OrgAdministrationLock administrationLock;
    private final OrgAccountStatusChanges accountStatusChanges;

    public AuthService(UserRepository userRepository,
            EmailVerificationRepository emailVerificationRepository,
            RefreshTokenService refreshTokenService,
            PersonalWorkspaceService personalWorkspaceService,
            InvitationClaimService invitationClaimService,
            PasswordEncoder passwordEncoder,
            PasswordPolicy passwordPolicy, ProfileValidator profileValidator,
            StudentNoUniqueness studentNoUniqueness,
            RateLimitService rateLimitService,
            AuditService auditService,
            NotificationService notificationService,
            JwtService jwtService,
            AsyncMailDispatcher mailDispatcher,
            VerificationMailComposer verificationMailComposer,
            AuthProperties authProperties,
            MfaService mfaService,
            TermsService termsService,
            PlatformTransactionManager transactionManager,
            OrgAdministrationLock administrationLock, OrgAccountStatusChanges accountStatusChanges) {
        this.userRepository = userRepository;
        this.emailVerificationRepository = emailVerificationRepository;
        this.refreshTokenService = refreshTokenService;
        this.personalWorkspaceService = personalWorkspaceService;
        this.invitationClaimService = invitationClaimService;
        this.passwordEncoder = passwordEncoder;
        this.passwordPolicy = passwordPolicy;
        this.profileValidator = profileValidator;
        this.studentNoUniqueness = studentNoUniqueness;
        this.rateLimitService = rateLimitService;
        this.auditService = auditService;
        this.notificationService = notificationService;
        this.jwtService = jwtService;
        this.mailDispatcher = mailDispatcher;
        this.verificationMailComposer = verificationMailComposer;
        this.authProperties = authProperties;
        this.mfaService = mfaService;
        this.termsService = termsService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.administrationLock = administrationLock;
        this.accountStatusChanges = accountStatusChanges;
    }

    /**
     * Signup. Anti-enumeration: the response is the same 202 whether or not the
     * address is already on file, matching login (uniform 401) and password reset
     * (uniform 202). An address that already has an account (in any status,
     * including the permanently retained WITHDRAWN one) creates nothing and gets a
     * notice mail instead, so the person who actually owns the address learns of
     * the attempt while the requester learns nothing.
     *
     * <p>Not transactional as a whole: the unique-email race below has to answer
     * 202 after the failed insert, which a rollback-only outer transaction could
     * not commit. Account creation itself runs in {@link #transactionTemplate} so
     * an incomplete consent set (422) still rolls the user back and sends no mail.</p>
     */
    public MessageResponse signup(SignupRequest request, String ip) {
        String email = normalize(request.email());
        rateLimitService.hit("signup:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        rateLimitService.hit("signup:acct", email, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        // Every request-shape rejection has to happen before the address is
        // looked at, or the validation order becomes the enumeration oracle the
        // uniform 202 below is meant to remove.
        passwordPolicy.validate(request.password());
        profileValidator.validate(request.position(), request.studentNo(), request.departmentCode(),
                request.departmentOther());
        termsService.validateSignupConsents(request.consents());

        if (userRepository.existsByEmail(email)) {
            // Burn the same BCrypt cost the creation path pays, so the two paths
            // are not told apart by response time (cf. TIMING_EQUALIZER_HASH).
            passwordEncoder.encode(request.password());
            sendAlreadyRegisteredNotice(email);
            return signupAccepted();
        }
        try {
            transactionTemplate.executeWithoutResult(status -> createAccount(request, email, ip, true));
        } catch (DataIntegrityViolationException integrityViolation) {
            if (StudentNoUniqueness.isViolation(integrityViolation)) {
                // Another account saved this 학번 after createAccount looked.
                // Signup does not answer "taken" (see StudentNoUniqueness), so
                // the account is created without the profile, as it would have
                // been had the number already been held when it looked.
                try {
                    transactionTemplate.executeWithoutResult(
                            status -> createAccount(request, email, ip, false));
                } catch (DataIntegrityViolationException secondViolation) {
                    // The address was taken in between, which answers exactly as
                    // the unique-email race below does.
                    if (!userRepository.existsByEmail(email)) {
                        throw secondViolation;
                    }
                    sendAlreadyRegisteredNotice(email);
                }
                return signupAccepted();
            }
            // Only the unique-email race answers 202; any other constraint failure
            // is a real fault and must not be dressed up as a completed signup.
            if (!userRepository.existsByEmail(email)) {
                throw integrityViolation;
            }
            sendAlreadyRegisteredNotice(email);
        }
        return signupAccepted();
    }

    private void createAccount(SignupRequest request, String email, String ip, boolean withProfile) {
        User user = new User(email, passwordEncoder.encode(request.password()), request.name().strip());
        if (withProfile) {
            studentNoUniqueness.applyAtSignup(user, request.position(), request.studentNo(),
                    request.departmentCode(), request.departmentOther());
        }
        user = userRepository.save(user);
        // Consent completeness is validated here (422 rolls the whole tx back, so
        // no verification mail is sent for an incomplete signup).
        termsService.recordSignupConsents(user.getId(), request.consents());
        sendVerificationMail(user);
        auditService.record(user.getId(), user.getRole().name(), AuditService.AUTH_SIGNUP,
                "user", user.getPublicId(), Map.of("email", user.getEmail()), ip);
    }

    private static MessageResponse signupAccepted() {
        return new MessageResponse("메일함에서 가입 안내를 확인해 주세요.");
    }

    @Transactional
    public MessageResponse verifyEmail(String rawToken, String ip) {
        rateLimitService.hit("verify:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);

        EmailVerification verification = emailVerificationRepository
                .findByTokenHashAndPurpose(TokenHasher.sha256Hex(rawToken), VerificationPurpose.SIGNUP)
                .orElseThrow(AuthService::verificationTokenGone);
        Instant now = Instant.now();
        if (verification.isExpired(now)) {
            throw verificationTokenGone();
        }
        administrationLock.acquire();
        // Conditional consume: a concurrent (or repeated) use of the same
        // token loses the UPDATE and gets 410, so activation runs only once.
        if (emailVerificationRepository.consume(verification.getId(), now) == 0) {
            throw verificationTokenGone();
        }

        User user = userRepository.findById(verification.getUserId())
                .orElseThrow(AuthService::verificationTokenGone);
        activateAccount(user, now);
        auditService.record(user.getId(), user.getRole().name(), AuditService.AUTH_VERIFY,
                "user", user.getPublicId(), Map.of("email", user.getEmail()), ip);
        return new MessageResponse("이메일 인증을 마쳤어요. 로그인해 주세요.");
    }

    /**
     * Turns a PENDING_VERIFICATION account into a usable one: ACTIVE, stamped
     * as verified, and holding the personal workspace.
     *
     * <p>Extracted because three paths reach this state — mail verification,
     * Google registration, and a Google sign-in that finds a still-pending
     * account. {@code ensurePersonalWorkspace} is idempotent, but idempotence
     * does not help a path that forgets to call it: that account simply has no
     * workspace, and nothing notices until the user tries to use one.
     *
     * <p>The same reasoning puts the invitation claim here: an owner who
     * invited this address, or a 학번 the signup carried, is waiting on the
     * account becoming usable, and all three paths are that moment. The claim
     * reads only the user's id, email and 학번. Callers load the user after
     * acquiring the administration lock and reload after context clearing.</p>
     */
    @Transactional
    public void activateAccount(User user, Instant when) {
        administrationLock.acquire();
        UserStatus previous = user.getStatus();
        if (user.getStatus() == UserStatus.PENDING_VERIFICATION) {
            user.setStatus(UserStatus.ACTIVE);
            user.setEmailVerifiedAt(when);
            userRepository.flush();
            accountStatusChanges.record(user.getId(), user.getPublicId(), previous, user.getStatus(),
                    user.getId(), user.getRole().name(), "email_verified", null);
        }
        personalWorkspaceService.ensurePersonalWorkspace(user);
        invitationClaimService.claimByEmail(user);
        invitationClaimService.claimByStudentNo(user);
    }

    /**
     * Expires the account's unspent signup verification links.
     *
     * <p>Called when a Google sign-in activates a still-pending account. Whoever
     * created that account received a verification link by mail; if that was not
     * the account holder, the link must stop working the moment the real holder
     * proves the address is theirs. Activating without this leaves the earlier
     * link live against a now-ACTIVE account.
     */
    public void invalidateOpenSignupVerifications(long userId) {
        emailVerificationRepository.invalidateOpen(userId, VerificationPurpose.SIGNUP, Instant.now());
    }

    @Transactional
    public MessageResponse resendVerification(String email, String ip) {
        String normalized = normalize(email);
        rateLimitService.hit("resend:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        rateLimitService.hit("resend:acct", normalized, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);

        // Anti-enumeration: identical 202 whether or not the account exists.
        userRepository.findByEmail(normalized)
                .filter(user -> user.getStatus() == UserStatus.PENDING_VERIFICATION)
                .ifPresent(this::sendVerificationMail);
        return new MessageResponse("인증 메일 재발송 요청을 받았어요. 메일함을 확인해 주세요.");
    }

    @Transactional
    public LoginOutcome login(LoginRequest request, String ip, String userAgent) {
        String email = normalize(request.email());
        rateLimitService.hit("login:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        rateLimitService.hit("login:acct", email, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        rateLimitService.checkLoginLock(email, ip);

        Optional<User> found = userRepository.findByEmail(email);
        // filter(Objects::nonNull) is the whole of what keeps a Google-only
        // account out of the response, and the reason is timing, not an
        // exception: AbstractValidatingPasswordEncoder.matches returns false
        // immediately for a null hash, without running BCrypt at all. A
        // passwordless account would therefore answer measurably faster than a
        // wrong password on an ordinary account, which is exactly the oracle
        // the equaliser hash exists to close. Burning the equaliser instead
        // makes the two indistinguishable. (Checked against
        // spring-security-crypto 7.1.0; do not remove this on the belief that
        // the encoder would have thrown.)
        String passwordHash = found.map(User::getPasswordHash)
                .filter(Objects::nonNull)
                .orElse(TIMING_EQUALIZER_HASH);
        boolean passwordMatches = passwordEncoder.matches(request.password(), passwordHash);

        if (found.isEmpty() || !passwordMatches) {
            rateLimitService.registerLoginFailure(email, ip);
            auditService.record(found.map(User::getId).orElse(null),
                    found.map(u -> u.getRole().name()).orElse(null), AuditService.AUTH_LOGIN_FAILED,
                    "user", found.map(User::getPublicId).orElse(null),
                    Map.of("email", email, "reason", "bad_credentials"), ip);
            throw invalidCredentials();
        }

        User user = found.get();
        if (user.getStatus() == UserStatus.PENDING_VERIFICATION) {
            auditService.record(user.getId(), user.getRole().name(), AuditService.AUTH_LOGIN_FAILED,
                    "user", user.getPublicId(), Map.of("email", email, "reason", "email_not_verified"), ip);
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.AUTH_EMAIL_NOT_VERIFIED,
                    "이메일 인증이 필요해요", "가입 시 발송된 인증 메일을 확인한 뒤 다시 로그인해 주세요.");
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            // Uniform 401: do not disclose DISABLED/WITHDRAWN state.
            auditService.record(user.getId(), user.getRole().name(), AuditService.AUTH_LOGIN_FAILED,
                    "user", user.getPublicId(),
                    Map.of("email", email, "reason", "status_" + user.getStatus().name().toLowerCase(Locale.ROOT)),
                    ip);
            throw invalidCredentials();
        }

        // Enrolled accounts stop at stage 1: return a step-up challenge, issue no
        // tokens/cookies, and keep the login-failure counter (the login is not
        // complete until POST /auth/mfa). Non-enrolled accounts complete here.
        if (mfaService.isEnrolled(user.getId())) {
            return new MfaChallenge(mfaService.issueLoginChallenge(user.getId()));
        }

        rateLimitService.clearLoginFailures(email, ip);
        return issueSession(user, ip, userAgent, Map.of("email", email));
    }

    /**
     * Mints the token pair that IS a session here: the access token, the user
     * summary, and the rotating refresh token the controller turns into a
     * cookie.
     *
     * <p>Shared with the Google sign-in path rather than copied, so that what
     * counts as a session — and what a successful login writes to the audit
     * log — has one definition. The caller decides whether the account was
     * entitled to it; this only issues.
     */
    public AuthResult issueSession(User user, String ip, String userAgent, Map<String, Object> auditMetadata) {
        var issued = refreshTokenService.issue(user.getId(), authProperties.refreshTokenTtl(), null, userAgent, ip);
        auditService.record(user.getId(), user.getRole().name(), AuditService.AUTH_LOGIN,
                "user", user.getPublicId(), auditMetadata, ip);
        return new AuthResult(
                new AuthTokenResponse(jwtService.createAccessToken(user), UserSummaryResponse.from(user)),
                issued.rawToken());
    }

    /**
     * Login stage 2 ({@code POST /auth/mfa}): validates the step-up token and a
     * TOTP/recovery code, then issues the token pair exactly as {@link #login}
     * would. A wrong code keeps the token (401) and counts toward the login
     * lockout; an expired/consumed token is 410 (restart login).
     */
    @Transactional
    public AuthResult completeMfaLogin(String mfaToken, String code, String recoveryCode,
            String ip, String userAgent) {
        // The escalating lockout is keyed on (account, client address), so it bounds
        // one address and nothing else. Every other code-taking endpoint pairs it
        // with a per-minute window that bounds the account across addresses; this one
        // had no window at all, which made it the only place where the account-wide
        // cap the lockout's own contract promises did not exist. The address window
        // goes first because it needs no identity; the account one waits until the
        // challenge has resolved to a user.
        rateLimitService.hit("mfa_login:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        MfaService.requireExactlyOneCode(code, recoveryCode);
        MfaLoginToken challenge = mfaService.loadChallengeOrThrow(mfaToken);
        User user = userRepository.findById(challenge.getUserId())
                .filter(u -> u.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(AuthService::invalidCredentials);

        // The lock is checked BEFORE the account window is charged, and the order is
        // the whole of what keeps this window from becoming a remote lock-out lever.
        // The lock is keyed on (account, address) precisely so one client's failures
        // cannot shut the owner out; an account-wide budget has no such protection, so
        // a client that is already locked must not go on spending it. Charging first
        // lets one address burn the account's whole minute and answer the owner's
        // correct code with 429.
        rateLimitService.checkLoginLock(user.getEmail(), ip);
        rateLimitService.hit("mfa_login:acct", user.getEmail(), RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        if (!mfaService.verifyEnrolledCode(user.getId(), code, recoveryCode)) {
            rateLimitService.registerLoginFailure(user.getEmail(), ip);
            auditService.record(user.getId(), user.getRole().name(), AuditService.AUTH_LOGIN_FAILED,
                    "user", user.getPublicId(), Map.of("email", user.getEmail(), "reason", "mfa_code"), ip);
            throw MfaService.loginCodeInvalid();
        }
        mfaService.consumeChallenge(challenge);
        rateLimitService.clearLoginFailures(user.getEmail(), ip);

        var issued = refreshTokenService.issue(user.getId(), authProperties.refreshTokenTtl(), null, userAgent, ip);
        auditService.record(user.getId(), user.getRole().name(), AuditService.AUTH_LOGIN,
                "user", user.getPublicId(), Map.of("email", user.getEmail(), "stage", "mfa"), ip);
        return new AuthResult(
                new AuthTokenResponse(jwtService.createAccessToken(user), UserSummaryResponse.from(user)),
                issued.rawToken());
    }

    /**
     * Refresh-token rotation. Not transactional as a whole: revocations must
     * commit (via {@link RefreshTokenService}) before the 401 is thrown.
     */
    public AuthResult refresh(String rawToken, String ip, String userAgent) {
        if (rawToken == null || rawToken.isBlank()) {
            throw refreshTokenInvalid();
        }
        RefreshToken current = refreshTokenService.findByRawToken(rawToken)
                .orElseThrow(AuthService::refreshTokenInvalid);

        if (current.isRevoked()) {
            // Theft signal: reuse of a rotated token revokes the whole chain.
            refreshTokenService.revokeChainFrom(current.getId());
            auditService.record(current.getUserId(), null, AuditService.AUTH_REFRESH_REUSE_DETECTED,
                    "refresh_token", null, Map.of(), ip);
            throw refreshTokenInvalid();
        }
        if (current.isExpired(Instant.now())) {
            refreshTokenService.revoke(current.getId());
            throw refreshTokenInvalid();
        }

        User user = userRepository.findById(current.getUserId())
                .filter(u -> u.getStatus() == UserStatus.ACTIVE)
                .orElseThrow(() -> {
                    refreshTokenService.revokeChainFrom(current.getId());
                    return refreshTokenInvalid();
                });

        var rotated = refreshTokenService
                .rotate(current, authProperties.refreshTokenTtl(), userAgent, ip)
                .orElseThrow(() -> {
                    // Lost a race with another rotation of the same token: reuse.
                    refreshTokenService.revokeChainFrom(current.getId());
                    auditService.record(current.getUserId(), null, AuditService.AUTH_REFRESH_REUSE_DETECTED,
                            "refresh_token", null, Map.of(), ip);
                    return refreshTokenInvalid();
                });
        return new AuthResult(
                new AuthTokenResponse(jwtService.createAccessToken(user), UserSummaryResponse.from(user)),
                rotated.rawToken());
    }

    /** Idempotent: 204 whether or not a valid cookie was presented. */
    public void logout(String rawToken, String ip) {
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        refreshTokenService.findByRawToken(rawToken).ifPresent(token -> {
            refreshTokenService.revoke(token.getId());
            auditService.record(token.getUserId(), null, AuditService.AUTH_LOGOUT,
                    "refresh_token", null, Map.of(), ip);
        });
    }

    /**
     * Self-service password change ({@code PUT /me/password}): the current
     * session survives via the fresh token pair this returns, while the
     * version bump + refresh-token revocation invalidate every other session.
     */
    @Transactional
    public AuthResult changePassword(long userId, String currentPassword, String newPassword,
            String ip, String userAgent) {
        User user = userRepository.findById(userId).orElseThrow(AuthService::sessionUserGone);
        rateLimitService.hit("password_change:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        rateLimitService.hit("password_change:acct", user.getEmail(), RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        // Deliberately NOT gated on the login lockout: changing the password is
        // how someone answers a brute-force attempt on their account, and an
        // attacker hammering login must not be able to block that from an
        // already-valid session. The sliding window above still bounds the rate.

        PasswordCredential.require(user);
        if (!passwordEncoder.matches(currentPassword, user.getPasswordHash())) {
            // Same counter as login and the other re-verification points, so a
            // hijacked session cannot switch endpoints to keep guessing.
            rateLimitService.registerLoginFailure(user.getEmail(), ip);
            auditService.record(user.getId(), user.getRole().name(), AuditService.ACCOUNT_PASSWORD_CHANGE,
                    "user", user.getPublicId(), Map.of("result", "mismatch"), ip);
            throw passwordMismatch();
        }
        rateLimitService.clearLoginFailures(user.getEmail(), ip);
        passwordPolicy.validate(newPassword);

        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.bumpTokenVersion();
        // Other sessions: access tokens die on the version bump, refresh tokens
        // are revoked here; then issue a fresh pair for this session.
        refreshTokenService.revokeAllForUser(user.getId());
        var issued = refreshTokenService.issue(user.getId(), authProperties.refreshTokenTtl(), null, userAgent, ip);

        auditService.recordAfterCommit(user.getId(), user.getRole().name(),
                AuditService.ACCOUNT_PASSWORD_CHANGE, "user", user.getPublicId(), Map.of(), ip);
        notificationService.publish(user.getId(), NotificationEvent.ACCOUNT_PASSWORD_CHANGED, Map.of(),
                "account_password_changed:" + user.getId() + ":" + user.getTokenVersion());
        return new AuthResult(
                new AuthTokenResponse(jwtService.createAccessToken(user), UserSummaryResponse.from(user)),
                issued.rawToken());
    }

    // A first-time password set for a Google-only account used to live here
    // ({@code POST /me/password}, v0.46.0). It could not ask for a current
    // password, so the sudo-mode gate on the controller was the whole of its
    // authorisation, and when that gate went the endpoint went with it rather
    // than be left resting on a session cookie alone. Such an account sets its
    // password through the reset mail below, which proves control of the
    // mailbox — the path it used before v0.46.0.

    /**
     * Password-reset request ({@code POST /auth/password-reset}). Uniform 202:
     * a non-existent or non-ACTIVE account is a silent no-op so account
     * existence is not disclosed.
     */
    @Transactional
    public MessageResponse requestPasswordReset(String email, String ip) {
        String normalized = normalize(email);
        rateLimitService.hit("password_reset:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);
        rateLimitService.hit("password_reset:acct", normalized, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);

        userRepository.findByEmail(normalized)
                .filter(user -> user.getStatus() == UserStatus.ACTIVE)
                .ifPresent(this::sendPasswordResetMail);
        return new MessageResponse("비밀번호 재설정 요청을 받았어요. 메일함을 확인해 주세요.");
    }

    /**
     * Password-reset confirm ({@code POST /auth/password-reset/confirm}):
     * single-use token, invalidates every session (version bump + refresh
     * revocation) and clears the login-failure lockout.
     */
    @Transactional
    public MessageResponse confirmPasswordReset(String rawToken, String newPassword, String ip) {
        rateLimitService.hit("password_reset_confirm:ip", ip, RateLimitService.DEFAULT_LIMIT_PER_MINUTE);

        EmailVerification verification = emailVerificationRepository
                .findByTokenHashAndPurpose(TokenHasher.sha256Hex(rawToken), VerificationPurpose.PASSWORD_RESET)
                .orElseThrow(AuthService::resetTokenGone);
        Instant now = Instant.now();
        if (verification.isExpired(now)) {
            throw resetTokenGone();
        }
        User user = userRepository.findById(verification.getUserId())
                .orElseThrow(AuthService::resetTokenGone);
        passwordPolicy.validate(newPassword);
        // Single-use guard: a concurrent/repeated confirm loses the UPDATE → 410.
        if (emailVerificationRepository.consume(verification.getId(), now) == 0) {
            throw resetTokenGone();
        }

        // consume() runs with clearAutomatically, detaching the entity above —
        // reload so the mutations below are tracked and flushed.
        user = userRepository.findById(verification.getUserId())
                .orElseThrow(AuthService::resetTokenGone);
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.bumpTokenVersion();
        refreshTokenService.revokeAllForUser(user.getId());
        rateLimitService.clearLoginFailures(user.getEmail(), ip);

        auditService.recordAfterCommit(user.getId(), user.getRole().name(),
                AuditService.ACCOUNT_PASSWORD_RESET, "user", user.getPublicId(), Map.of(), ip);
        notificationService.publish(user.getId(), NotificationEvent.ACCOUNT_PASSWORD_CHANGED, Map.of(),
                "account_password_reset:" + user.getId() + ":" + user.getTokenVersion());
        return new MessageResponse("비밀번호를 변경했어요. 새 비밀번호로 로그인해 주세요.");
    }

    private void sendVerificationMail(User user) {
        String recipient = user.getEmail();
        String rawToken = TokenHasher.newToken();
        String tokenHash = TokenHasher.sha256Hex(rawToken);
        Instant expiresAt = Instant.now().plus(authProperties.verificationTokenTtl());
        emailVerificationRepository.save(new EmailVerification(user.getId(), tokenHash,
                VerificationPurpose.SIGNUP, expiresAt));
        mailDispatcher.dispatch(verificationMailComposer.compose(recipient, user.getName(), rawToken),
                "account.signup_verification", user.getPublicId(), expiresAt,
                () -> emailVerificationRepository.usableForMailRetry(tokenHash, VerificationPurpose.SIGNUP,
                        recipient, UserStatus.PENDING_VERIFICATION, Instant.now()));
    }

    /**
     * Tells the owner of an already-registered address that someone tried to sign
     * up with it, and how to recover the account. Deliberately identical for every
     * account status (WITHDRAWN included) and carries no link or token — it is a
     * notice, not an action mail.
     */
    private void sendAlreadyRegisteredNotice(String email) {
        try {
            // At most one notice per address per hour: the response is uniform, so
            // signup must not become a way to flood a mailbox either. Suppression
            // is silent — the caller still gets the same 202, and just as fast,
            // because the send itself never runs on the request thread.
            rateLimitService.hitHourly(NOTICE_SCOPE, email, 1);
        } catch (ApiException suppressed) {
            return;
        }
        mailDispatcher.dispatch(verificationMailComposer.composeAlreadyRegistered(email),
                "account.already_registered", null, null);
    }

    private void sendPasswordResetMail(User user) {
        String recipient = user.getEmail();
        Instant now = Instant.now();
        // Only the last link stays valid: invalidate the user's open reset rows.
        emailVerificationRepository.invalidateOpen(user.getId(), VerificationPurpose.PASSWORD_RESET, now);
        String rawToken = TokenHasher.newToken();
        String tokenHash = TokenHasher.sha256Hex(rawToken);
        Instant expiresAt = now.plus(authProperties.passwordResetTokenTtl());
        emailVerificationRepository.save(new EmailVerification(user.getId(), tokenHash,
                VerificationPurpose.PASSWORD_RESET, expiresAt));
        mailDispatcher.dispatch(
                verificationMailComposer.composePasswordReset(recipient, user.getName(), rawToken),
                "account.password_reset", user.getPublicId(), expiresAt,
                () -> emailVerificationRepository.usableForMailRetry(tokenHash, VerificationPurpose.PASSWORD_RESET,
                        recipient, UserStatus.ACTIVE, Instant.now()));
    }

    private static String normalize(String email) {
        return Texts.normalizeEmail(email);
    }

    private static ApiException verificationTokenGone() {
        return new ApiException(HttpStatus.GONE, ErrorCodes.AUTH_VERIFICATION_TOKEN_EXPIRED,
                "인증 링크를 사용할 수 없어요", "인증 링크가 만료됐거나 이미 사용됐어요. 인증 메일을 다시 요청해 주세요.");
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, ErrorCodes.AUTH_INVALID_CREDENTIALS,
                "로그인하지 못했어요", "이메일과 비밀번호를 확인해 주세요.");
    }

    private static ApiException refreshTokenInvalid() {
        return new ApiException(HttpStatus.UNAUTHORIZED, ErrorCodes.AUTH_REFRESH_TOKEN_INVALID,
                "로그인이 만료됐어요", "다시 로그인해 주세요.");
    }

    private static ApiException passwordMismatch() {
        return new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.AUTH_PASSWORD_MISMATCH,
                "현재 비밀번호가 올바르지 않아요", "현재 비밀번호를 다시 확인해 주세요.");
    }

    private static ApiException resetTokenGone() {
        return new ApiException(HttpStatus.GONE, ErrorCodes.AUTH_RESET_TOKEN_EXPIRED,
                "재설정 링크를 사용할 수 없어요",
                "재설정 링크가 만료됐거나 이미 사용됐어요. 비밀번호 재설정을 다시 요청해 주세요.");
    }

    private static ApiException sessionUserGone() {
        return new ApiException(HttpStatus.UNAUTHORIZED, ErrorCodes.AUTH_TOKEN_INVALID,
                "인증이 필요해요", "액세스 토큰이 없거나 만료됐어요. 토큰을 갱신한 뒤 다시 시도해 주세요.");
    }
}
