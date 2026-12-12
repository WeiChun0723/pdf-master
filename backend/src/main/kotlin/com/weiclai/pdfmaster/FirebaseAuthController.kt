package com.weiclai.pdfmaster

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseCookie
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.util.UriComponentsBuilder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64

internal const val ACCESS_TOKEN_COOKIE = "__Host-pdf-master-access"
private const val REFRESH_TOKEN_COOKIE = "__Host-pdf-master-refresh"
private const val OAUTH_FLOW_COOKIE = "__Host-pdf-master-oauth"
private const val GOOGLE_AUTHORIZE_URL = "https://accounts.google.com/o/oauth2/v2/auth"
private const val GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
private const val FIREBASE_SIGN_IN_WITH_IDP_URL =
    "https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp"
private const val FIREBASE_REFRESH_TOKEN_URL = "https://securetoken.googleapis.com/v1/token"
private const val DEFAULT_TOKEN_TTL_SECONDS = 3600L
private val REFRESH_COOKIE_AGE: Duration = Duration.ofDays(30)
private val OAUTH_COOKIE_AGE: Duration = Duration.ofMinutes(10)

private data class GoogleTokenResponse(
    val id_token: String? = null,
)

private data class FirebaseSignInResponse(
    val idToken: String? = null,
    val refreshToken: String? = null,
    val expiresIn: String? = null,
)

private data class FirebaseRefreshResponse(
    val id_token: String? = null,
    val refresh_token: String? = null,
    val expires_in: String? = null,
)

private data class FirebaseSession(
    val idToken: String,
    val refreshToken: String,
    val expiresIn: Long,
)

@RestController
class FirebaseAuthController(
    @param:Value("\${firebase.auth.api-key}") private val firebaseApiKey: String,
    @param:Value("\${firebase.auth.google-client-id}") private val googleClientId: String,
    @param:Value("\${firebase.auth.google-client-secret}") private val googleClientSecret: String,
    @param:Value("\${firebase.auth.redirect-uri}") private val redirectUri: String,
    private val jwtDecoder: JwtDecoder,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val random = SecureRandom()
    private val restClient = RestClient.builder().build()

    @GetMapping("/auth/login")
    fun login(response: HttpServletResponse) {
        val state = randomValue()
        val verifier = randomValue()
        val authorizeUrl =
            UriComponentsBuilder
                .fromUriString(GOOGLE_AUTHORIZE_URL)
                .queryParam("client_id", googleClientId)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("response_type", "code")
                .queryParam("scope", "openid email profile")
                .queryParam("state", state)
                .queryParam("code_challenge", sha256(verifier))
                .queryParam("code_challenge_method", "S256")
                .queryParam("prompt", "select_account")
                .build()
                .encode()
                .toUriString()

        noStore(response)
        response.setHeader("Clear-Site-Data", "\"storage\"")
        setCookie(response, OAUTH_FLOW_COOKIE, "$state.$verifier", OAUTH_COOKIE_AGE)
        response.sendRedirect(authorizeUrl)
    }

    @GetMapping("/auth/callback")
    fun callback(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) error: String?,
    ) {
        noStore(response)
        val flow = cookie(request, OAUTH_FLOW_COOKIE)?.split('.', limit = 2)
        clearCookie(response, OAUTH_FLOW_COOKIE)
        if (error != null || code == null || state == null || flow?.size != 2 || !sameValue(flow[0], state)) {
            response.sendRedirect("/login.html?error=invalid_login")
            return
        }

        try {
            val googleIdToken = exchangeGoogleIdToken(code, flow[1])
            if (googleIdToken.isNullOrBlank()) {
                log.warn("Google token exchange returned an empty ID token")
                response.sendRedirect("/login.html?error=login_failed")
                return
            }
            val session = signInWithGoogleIdToken(googleIdToken)
            if (session == null) {
                log.warn("Firebase login exchange returned an empty session")
                response.sendRedirect("/login.html?error=login_failed")
                return
            }
            setSessionCookies(response, session)
            response.sendRedirect("/docs/index.html")
        } catch (exception: RestClientException) {
            log.warn("Firebase login exchange failed: {}", exception.javaClass.simpleName)
            response.sendRedirect("/login.html?error=login_failed")
        }
    }

    @GetMapping("/auth/session")
    fun session(
        request: HttpServletRequest,
        response: HttpServletResponse,
        csrfToken: CsrfToken,
    ) {
        noStore(response)
        csrfToken.token
        val accessToken = cookie(request, ACCESS_TOKEN_COOKIE)
        if (accessToken != null && validForAnotherMinute(accessToken)) {
            response.status = HttpStatus.NO_CONTENT.value()
            return
        }

        val refreshToken = cookie(request, REFRESH_TOKEN_COOKIE)
        if (refreshToken == null) {
            clearSessionCookies(response)
            response.status = HttpStatus.UNAUTHORIZED.value()
            return
        }

        try {
            val refreshed = refreshSession(refreshToken)
            if (refreshed == null) {
                clearSessionCookies(response)
                response.status = HttpStatus.UNAUTHORIZED.value()
                return
            }
            setSessionCookies(response, refreshed)
            response.status = HttpStatus.NO_CONTENT.value()
        } catch (exception: RestClientException) {
            log.info("Firebase session refresh failed: {}", exception.javaClass.simpleName)
            clearSessionCookies(response)
            response.status = HttpStatus.UNAUTHORIZED.value()
        }
    }

    @PostMapping("/auth/logout")
    fun logout(response: HttpServletResponse) {
        noStore(response)
        clearSessionCookies(response)
        response.status = HttpStatus.NO_CONTENT.value()
    }

    private fun validForAnotherMinute(accessToken: String): Boolean =
        runCatching {
            jwtDecoder.decode(accessToken).expiresAt?.isAfter(Instant.now().plusSeconds(60)) == true
        }.getOrDefault(false)

    private fun setSessionCookies(
        response: HttpServletResponse,
        session: FirebaseSession,
    ) {
        setCookie(response, ACCESS_TOKEN_COOKIE, session.idToken, Duration.ofSeconds(session.expiresIn))
        setCookie(response, REFRESH_TOKEN_COOKIE, session.refreshToken, REFRESH_COOKIE_AGE)
    }

    private fun clearSessionCookies(response: HttpServletResponse) {
        clearCookie(response, ACCESS_TOKEN_COOKIE)
        clearCookie(response, REFRESH_TOKEN_COOKIE)
    }

    private fun exchangeGoogleIdToken(
        code: String,
        codeVerifier: String,
    ): String? {
        val form =
            LinkedMultiValueMap<String, String>().apply {
                add("code", code)
                add("client_id", googleClientId)
                add("client_secret", googleClientSecret)
                add("redirect_uri", redirectUri)
                add("grant_type", "authorization_code")
                add("code_verifier", codeVerifier)
            }
        return restClient
            .post()
            .uri(GOOGLE_TOKEN_URL)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(form)
            .retrieve()
            .body(GoogleTokenResponse::class.java)
            ?.id_token
    }

    private fun signInWithGoogleIdToken(googleIdToken: String): FirebaseSession? {
        val encodedToken = URLEncoder.encode(googleIdToken, StandardCharsets.UTF_8)
        val payload =
            mapOf(
                "postBody" to "id_token=$encodedToken&providerId=google.com",
                "requestUri" to redirectUri,
                "returnIdpCredential" to false,
                "returnSecureToken" to true,
            )
        val response =
            restClient
                .post()
                .uri("$FIREBASE_SIGN_IN_WITH_IDP_URL?key={apiKey}", firebaseApiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(FirebaseSignInResponse::class.java)
                ?: return null

        val idToken = response.idToken?.takeIf { it.isNotBlank() } ?: return null
        val refreshToken = response.refreshToken?.takeIf { it.isNotBlank() } ?: return null
        val expiresIn = response.expiresIn?.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_TOKEN_TTL_SECONDS
        return FirebaseSession(idToken = idToken, refreshToken = refreshToken, expiresIn = expiresIn)
    }

    private fun refreshSession(refreshToken: String): FirebaseSession? {
        val form =
            LinkedMultiValueMap<String, String>().apply {
                add("grant_type", "refresh_token")
                add("refresh_token", refreshToken)
            }
        val response =
            restClient
                .post()
                .uri("$FIREBASE_REFRESH_TOKEN_URL?key={apiKey}", firebaseApiKey)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(FirebaseRefreshResponse::class.java)
                ?: return null

        val idToken = response.id_token?.takeIf { it.isNotBlank() } ?: return null
        val newRefreshToken = response.refresh_token?.takeIf { it.isNotBlank() } ?: return null
        val expiresIn = response.expires_in?.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_TOKEN_TTL_SECONDS
        return FirebaseSession(idToken = idToken, refreshToken = newRefreshToken, expiresIn = expiresIn)
    }

    private fun setCookie(
        response: HttpServletResponse,
        name: String,
        value: String,
        maxAge: Duration,
    ) {
        response.addHeader(
            HttpHeaders.SET_COOKIE,
            ResponseCookie
                .from(name, value)
                .httpOnly(true)
                .secure(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(maxAge)
                .build()
                .toString(),
        )
    }

    private fun clearCookie(
        response: HttpServletResponse,
        name: String,
    ) = setCookie(response, name, "", Duration.ZERO)

    private fun cookie(
        request: HttpServletRequest,
        name: String,
    ): String? = request.cookies?.firstOrNull { it.name == name }?.value

    private fun randomValue(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256(value: String): String =
        Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.US_ASCII)))

    private fun sameValue(
        expected: String,
        actual: String,
    ): Boolean =
        MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.US_ASCII),
            actual.toByteArray(StandardCharsets.US_ASCII),
        )

    private fun noStore(response: HttpServletResponse) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        response.setHeader(HttpHeaders.PRAGMA, "no-cache")
    }
}
