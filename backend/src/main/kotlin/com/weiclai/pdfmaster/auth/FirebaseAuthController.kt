package com.weiclai.pdfmaster.auth

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.util.MultiValueMap
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.util.UriComponentsBuilder
import java.net.URI
import java.net.URLEncoder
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
private val BASE64_URL: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

private data class GoogleTokenResponse(
    @param:JsonProperty("id_token") val idToken: String? = null,
)

private data class FirebaseTokenResponse(
    @param:JsonAlias("id_token") val idToken: String? = null,
    @param:JsonAlias("refresh_token") val refreshToken: String? = null,
    @param:JsonAlias("expires_in") val expiresIn: String? = null,
) {
    fun toSession(): FirebaseSession? {
        val id = idToken?.takeIf(String::isNotBlank) ?: return null
        val refresh = refreshToken?.takeIf(String::isNotBlank) ?: return null
        val ttl = expiresIn?.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_TOKEN_TTL_SECONDS
        return FirebaseSession(id, refresh, ttl)
    }
}

private data class FirebaseSession(
    val idToken: String,
    val refreshToken: String,
    val expiresIn: Long,
)

@RestController
@RequestMapping("/auth")
class FirebaseAuthController(
    @param:Value("\${firebase.auth.api-key}") private val firebaseApiKey: String,
    @param:Value("\${firebase.auth.google-client-id}") private val googleClientId: String,
    @param:Value("\${firebase.auth.google-client-secret}") private val googleClientSecret: String,
    @param:Value("\${firebase.auth.redirect-uri}") private val redirectUri: String,
    private val jwtDecoder: JwtDecoder,
    private val restClient: RestClient,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val random = SecureRandom()

    @GetMapping("/login")
    fun login(): ResponseEntity<Void> {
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

        return redirect(authorizeUrl, cookie(OAUTH_FLOW_COOKIE, "$state.$verifier", OAUTH_COOKIE_AGE)) {
            header("Clear-Site-Data", "\"storage\"")
        }
    }

    @GetMapping("/callback")
    fun callback(
        @CookieValue(name = OAUTH_FLOW_COOKIE, required = false) flowCookie: String?,
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) error: String?,
    ): ResponseEntity<Void> {
        val clearFlow = clearCookie(OAUTH_FLOW_COOKIE)
        val flow = flowCookie?.split('.', limit = 2)
        if (
            error != null ||
            code.isNullOrBlank() ||
            state.isNullOrBlank() ||
            flow?.size != 2 ||
            flow[1].isBlank() ||
            !sameValue(flow[0], state)
        ) {
            return redirect("/login.html?error=invalid_login", clearFlow)
        }

        val session =
            try {
                exchangeGoogleIdToken(code, flow[1])
                    ?.takeIf(String::isNotBlank)
                    ?.let(::signInWithGoogleIdToken)
                    ?: run {
                        log.warn("Firebase login exchange returned an empty session")
                        null
                    }
            } catch (ex: RestClientException) {
                log.warn("Firebase login exchange failed: {}", ex.javaClass.simpleName)
                null
            }
        return if (session != null) {
            redirect("/docs/index.html", clearFlow, *sessionCookies(session))
        } else {
            redirect("/login.html?error=login_failed", clearFlow)
        }
    }

    @GetMapping("/session")
    fun session(
        @CookieValue(name = ACCESS_TOKEN_COOKIE, required = false) accessToken: String?,
        @CookieValue(name = REFRESH_TOKEN_COOKIE, required = false) refreshToken: String?,
        csrfToken: CsrfToken,
        response: HttpServletResponse,
    ): ResponseEntity<Void> {
        csrfToken.token
        if (accessToken != null && validForAnotherMinute(accessToken)) {
            return noStore(HttpStatus.NO_CONTENT)
        }

        val refreshed =
            refreshToken?.let { token ->
                try {
                    refreshSession(token)
                } catch (ex: RestClientException) {
                    log.info("Firebase session refresh failed: {}", ex.javaClass.simpleName)
                    null
                }
            }
        return if (refreshed != null) {
            addCookies(response, *sessionCookies(refreshed))
            noStore(HttpStatus.NO_CONTENT)
        } else {
            addCookies(response, *clearSessionCookies())
            noStore(HttpStatus.UNAUTHORIZED)
        }
    }

    @PostMapping("/logout")
    fun logout(): ResponseEntity<Void> = noStore(HttpStatus.NO_CONTENT, *clearSessionCookies())

    private fun validForAnotherMinute(accessToken: String): Boolean =
        runCatching {
            jwtDecoder.decode(accessToken).expiresAt?.isAfter(Instant.now().plusSeconds(60)) == true
        }.getOrDefault(false)

    private fun exchangeGoogleIdToken(
        code: String,
        codeVerifier: String,
    ): String? =
        restClient
            .post()
            .uri(GOOGLE_TOKEN_URL)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(
                MultiValueMap.fromSingleValue(
                    mapOf(
                        "code" to code,
                        "client_id" to googleClientId,
                        "client_secret" to googleClientSecret,
                        "redirect_uri" to redirectUri,
                        "grant_type" to "authorization_code",
                        "code_verifier" to codeVerifier,
                    ),
                ),
            ).retrieve()
            .body(GoogleTokenResponse::class.java)
            ?.idToken

    private fun signInWithGoogleIdToken(googleIdToken: String): FirebaseSession? {
        val encodedToken = URLEncoder.encode(googleIdToken, Charsets.UTF_8)
        return restClient
            .post()
            .uri("$FIREBASE_SIGN_IN_WITH_IDP_URL?key={apiKey}", firebaseApiKey)
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                mapOf(
                    "postBody" to "id_token=$encodedToken&providerId=google.com",
                    "requestUri" to redirectUri,
                    "returnIdpCredential" to false,
                    "returnSecureToken" to true,
                ),
            ).retrieve()
            .body(FirebaseTokenResponse::class.java)
            ?.toSession()
    }

    private fun refreshSession(refreshToken: String): FirebaseSession? =
        restClient
            .post()
            .uri("$FIREBASE_REFRESH_TOKEN_URL?key={apiKey}", firebaseApiKey)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(
                MultiValueMap.fromSingleValue(
                    mapOf(
                        "grant_type" to "refresh_token",
                        "refresh_token" to refreshToken,
                    ),
                ),
            ).retrieve()
            .body(FirebaseTokenResponse::class.java)
            ?.toSession()

    private fun sessionCookies(session: FirebaseSession): Array<ResponseCookie> =
        arrayOf(
            cookie(ACCESS_TOKEN_COOKIE, session.idToken, Duration.ofSeconds(session.expiresIn)),
            cookie(REFRESH_TOKEN_COOKIE, session.refreshToken, REFRESH_COOKIE_AGE),
        )

    private fun clearSessionCookies() = arrayOf(clearCookie(ACCESS_TOKEN_COOKIE), clearCookie(REFRESH_TOKEN_COOKIE))

    private fun cookie(
        name: String,
        value: String,
        maxAge: Duration,
    ): ResponseCookie =
        ResponseCookie
            .from(name, value)
            .httpOnly(true)
            .secure(true)
            .sameSite("Lax")
            .path("/")
            .maxAge(maxAge)
            .build()

    private fun clearCookie(name: String): ResponseCookie = cookie(name, "", Duration.ZERO)

    private fun addCookies(
        response: HttpServletResponse,
        vararg cookies: ResponseCookie,
    ) = cookies.forEach { response.addHeader(HttpHeaders.SET_COOKIE, it.toString()) }

    private fun redirect(
        location: String,
        vararg cookies: ResponseCookie,
        block: ResponseEntity.BodyBuilder.() -> Unit = {},
    ): ResponseEntity<Void> =
        noStore(HttpStatus.FOUND, *cookies) {
            location(URI.create(location))
            block()
        }

    private fun noStore(
        status: HttpStatus,
        vararg cookies: ResponseCookie,
        block: ResponseEntity.BodyBuilder.() -> Unit = {},
    ): ResponseEntity<Void> =
        ResponseEntity
            .status(status)
            .cacheControl(CacheControl.noStore())
            .apply {
                cookies.forEach { header(HttpHeaders.SET_COOKIE, it.toString()) }
                block()
            }.build()

    private fun randomValue(): String = BASE64_URL.encodeToString(ByteArray(32).also(random::nextBytes))

    private fun sha256(value: String): String =
        BASE64_URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.US_ASCII)))

    private fun sameValue(
        expected: String,
        actual: String,
    ): Boolean = MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())
}
