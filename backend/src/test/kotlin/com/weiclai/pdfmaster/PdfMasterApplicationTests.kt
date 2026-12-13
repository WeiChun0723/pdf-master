package com.weiclai.pdfmaster

import com.weiclai.pdfmaster.auth.FirebaseAuthController
import com.weiclai.pdfmaster.auth.UserController
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasItem
import org.hamcrest.Matchers.startsWith
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.web.csrf.DefaultCsrfToken
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.web.client.RestClient
import java.net.URI
import java.time.Instant

@SpringBootTest(
    properties = [
        "FIREBASE_PROJECT_ID=demo-project",
        "FIREBASE_WEB_API_KEY=test-api-key",
        "GOOGLE_CLIENT_ID=test-google-client-id",
        "GOOGLE_CLIENT_SECRET=test-google-client-secret",
    ],
)
@AutoConfigureMockMvc
class PdfMasterApplicationTests {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var userController: UserController

    @Test
    fun pdfApiRequiresCsrfAndAuthentication() {
        mockMvc
            .perform(post("/api/pdf/combine").contentType(MediaType.MULTIPART_FORM_DATA))
            .andExpect(status().isForbidden)

        val csrfCookie =
            mockMvc
                .perform(get("/auth/session"))
                .andReturn()
                .response
                .getCookie("XSRF-TOKEN")!!
        mockMvc
            .perform(
                post("/api/pdf/combine")
                    .cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.value)
                    .contentType(MediaType.MULTIPART_FORM_DATA),
            ).andExpect(status().isUnauthorized)
    }

    @Test
    fun loginUsesPkceAndSecureHttpOnlyFlowCookie() {
        mockMvc
            .perform(get("/auth/login"))
            .andExpect(status().isFound)
            .andExpect(
                header().string(
                    HttpHeaders.LOCATION,
                    allOf(
                        startsWith("https://accounts.google.com/o/oauth2/v2/auth?"),
                        containsString("client_id=test-google-client-id"),
                        containsString("response_type=code"),
                        containsString("code_challenge="),
                        containsString("code_challenge_method=S256"),
                        containsString("redirect_uri=http://localhost:8080/auth/callback"),
                        containsString("state="),
                    ),
                ),
            ).andExpect(cookie().exists("__Host-pdf-master-oauth"))
            .andExpect(cookie().httpOnly("__Host-pdf-master-oauth", true))
            .andExpect(cookie().path("__Host-pdf-master-oauth", "/"))
            .andExpect(cookie().secure("__Host-pdf-master-oauth", true))
            .andExpect(header().string("Clear-Site-Data", "\"storage\""))
    }

    @Test
    fun callbackRejectsInvalidStateAndClearsFlowCookie() {
        mockMvc
            .perform(get("/auth/callback").param("code", "fake-code").param("state", "wrong-state"))
            .andExpect(status().isFound)
            .andExpect(header().string(HttpHeaders.LOCATION, "/login.html?error=invalid_login"))
            .andExpect(cookie().maxAge("__Host-pdf-master-oauth", 0))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
    }

    @Test
    fun callbackAndSessionRefreshExchangeFirebaseTokens() {
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        server
            .expect(requestTo("https://oauth2.googleapis.com/token"))
            .andRespond(withSuccess("""{"id_token":"google-id-token"}""", MediaType.APPLICATION_JSON))
        server
            .expect(requestTo("https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp?key=test-api-key"))
            .andRespond(
                withSuccess(
                    """{"idToken":"fb-access","refreshToken":"fb-refresh","expiresIn":"1800"}""",
                    MediaType.APPLICATION_JSON,
                ),
            )
        server
            .expect(requestTo("https://securetoken.googleapis.com/v1/token?key=test-api-key"))
            .andRespond(
                withSuccess(
                    """{"id_token":"fb-access-2","refresh_token":"fb-refresh-2","expires_in":"3600"}""",
                    MediaType.APPLICATION_JSON,
                ),
            )

        val controller =
            FirebaseAuthController(
                firebaseApiKey = "test-api-key",
                googleClientId = "test-google-client-id",
                googleClientSecret = "test-google-client-secret",
                redirectUri = "http://localhost:8080/auth/callback",
                jwtDecoder = JwtDecoder { throw JwtException("expired") },
                restClient = builder.build(),
            )

        val callbackResponse = controller.callback("state123.verifier456", "auth-code", "state123", null)
        assertEquals(HttpStatus.FOUND, callbackResponse.statusCode)
        assertEquals(URI.create("/docs/index.html"), callbackResponse.headers.location)
        val callbackCookies = callbackResponse.headers[HttpHeaders.SET_COOKIE].orEmpty()
        assertTrue(callbackCookies.any { it.startsWith("__Host-pdf-master-access=fb-access;") })
        assertTrue(callbackCookies.any { it.startsWith("__Host-pdf-master-refresh=fb-refresh;") })
        assertTrue(callbackCookies.any { it.startsWith("__Host-pdf-master-oauth=;") && it.contains("Max-Age=0") })

        val servletResponse = MockHttpServletResponse()
        val sessionResponse =
            controller.session(
                accessToken = "expired-token",
                refreshToken = "fb-refresh",
                csrfToken = DefaultCsrfToken("X-XSRF-TOKEN", "_csrf", "csrf-val"),
                response = servletResponse,
            )
        assertEquals(HttpStatus.NO_CONTENT, sessionResponse.statusCode)
        val refreshedCookies = servletResponse.getHeaders(HttpHeaders.SET_COOKIE)
        assertTrue(refreshedCookies.any { it.startsWith("__Host-pdf-master-access=fb-access-2;") })
        assertTrue(refreshedCookies.any { it.startsWith("__Host-pdf-master-refresh=fb-refresh-2;") })
        server.verify()
    }

    @Test
    fun logoutClearsSessionCookies() {
        val csrfCookie =
            mockMvc
                .perform(get("/auth/session"))
                .andReturn()
                .response
                .getCookie("XSRF-TOKEN")!!

        mockMvc
            .perform(
                post("/auth/logout")
                    .cookie(csrfCookie)
                    .header("X-XSRF-TOKEN", csrfCookie.value),
            ).andExpect(status().isNoContent)
            .andExpect(cookie().maxAge("__Host-pdf-master-access", 0))
            .andExpect(cookie().maxAge("__Host-pdf-master-refresh", 0))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
    }

    @Test
    fun missingSessionCreatesCsrfCookieWithoutExposingTokens() {
        mockMvc
            .perform(get("/auth/session"))
            .andExpect(status().isUnauthorized)
            .andExpect(cookie().exists("XSRF-TOKEN"))
            .andExpect(header().stringValues(HttpHeaders.SET_COOKIE, hasItem(startsWith("XSRF-TOKEN="))))
            .andExpect(cookie().httpOnly("XSRF-TOKEN", false))
            .andExpect(cookie().secure("XSRF-TOKEN", true))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(
                header().string(
                    "Content-Security-Policy",
                    "default-src 'self'; base-uri 'none'; connect-src 'self'; font-src 'self'; form-action 'self'; frame-ancestors 'none'; img-src 'self' data:; object-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'",
                ),
            ).andExpect(header().string("Referrer-Policy", "no-referrer"))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
    }

    @Test
    fun crossOriginApiRequestsAreNotAllowed() {
        mockMvc
            .perform(
                options("/api/pdf/combine")
                    .header(HttpHeaders.ORIGIN, "https://attacker.example")
                    .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"),
            ).andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
    }

    @Test
    fun userInfoRequiresAuthentication() {
        mockMvc
            .perform(get("/api/user/me"))
            .andExpect(status().isUnauthorized)
    }

    @Test
    fun userInfoReturnsFirebaseJwtClaims() {
        val now = Instant.now()
        val jwt =
            Jwt
                .withTokenValue("test-token")
                .header("alg", "RS256")
                .subject("firebase-uid-123")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(3600))
                .claim("email", "user@example.com")
                .claim("email_verified", true)
                .claim("name", "Test User")
                .claim("picture", "https://example.com/avatar.png")
                .claim("firebase", mapOf("sign_in_provider" to "google.com"))
                .build()

        val response = userController.me(jwt)

        assertEquals("no-store", response.headers.cacheControl)
        assertEquals("firebase-uid-123", response.body?.uid)
        assertEquals("user@example.com", response.body?.email)
        assertEquals(true, response.body?.emailVerified)
        assertEquals("Test User", response.body?.name)
        assertEquals("https://example.com/avatar.png", response.body?.picture)
        assertEquals("google.com", response.body?.signInProvider)
    }

    @Test
    fun openApiExposesUserInfoWithoutJwtParameter() {
        mockMvc
            .perform(get("/openapi"))
            .andExpect(status().isOk)
            .andExpect(content().string(containsString("\"/api/user/me\"")))
    }

    @Test
    fun swaggerUiAndRootRedirectToAuthenticatedDocs() {
        for (path in listOf("/", "/docs", "/docs/", "/swagger-ui", "/swagger-ui/", "/swagger-ui/index.html")) {
            mockMvc
                .perform(get(path))
                .andExpect(status().isFound)
                .andExpect(header().string(HttpHeaders.LOCATION, "/docs/index.html"))
        }

        mockMvc
            .perform(get("/swagger-ui.html"))
            .andExpect(status().isFound)

        mockMvc
            .perform(get("/swagger-ui/swagger-ui.css"))
            .andExpect(status().isOk)
        mockMvc
            .perform(get("/swagger-ui/swagger-ui-bundle.js"))
            .andExpect(status().isOk)
    }
}
